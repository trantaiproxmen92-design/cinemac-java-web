package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import io.github.givimad.whisperjni.WhisperContext;
import io.github.givimad.whisperjni.WhisperFullParams;
import io.github.givimad.whisperjni.WhisperJNI;
import io.github.givimad.whisperjni.WhisperSamplingStrategy;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * In-process Whisper C++ speech recognition via whisper-jni (zero PATH dependency).
 * Mirrors CineMac's bundled faster-whisper architecture:
 * - Native DLL bundled inside JAR
 * - Auto-downloads GGML model on first use
 * - Caches WhisperContext in RAM across videos
 * - Applies Energy VAD pre-segmentation to skip silence/music and prevent hallucinations
 */
@Service
public class WhisperInProcessService {

    private static final int SAMPLE_RATE = 16000;
    private static final int VAD_FRAME_SAMPLES = 480; // 30ms at 16kHz
    private static final int VAD_PAD_FRAMES = 6;      // 180ms
    private static final int VAD_BRIDGE_FRAMES = 14;  // ~420ms
    private static final int TARGET_CHUNK_SAMPLES = 22 * SAMPLE_RATE;
    private static final int MIN_SPLIT_SAMPLES = 12 * SAMPLE_RATE;
    private static final int MAX_CHUNK_SAMPLES = 26 * SAMPLE_RATE;
    private static final List<String> SUPPORTED_MODELS = List.of(
            "large-v3-turbo-q5_0", "large-v3-turbo", "large-v3", "medium-q5_0", "medium", "small", "base", "tiny"
    );
    private static final List<String> HALLUCINATION_PHRASES = List.of(
            "请不吝点赞", "订阅", "转发", "打赏", "明镜与点点", "字幕由", "amara.org",
            "thank you for watching", "thanks for watching", "subtitles by", "mbc 뉴스",
            "请订阅", "由amara", "字幕制作", "索兰娅", "字幕by", "黑派出现剧场",
            "yoyo television", "television series exclusive",
            "字幕志愿者", "李宗盛", "杨栋梁", "优优独播", "感谢收看", "感谢观看", "中文字幕", "《沙发》",
            "请使用简体中文", "加上标点符号", "普通话电影对白", "作词统话",
            "未经许可", "不得翻唱", "翻唱或使用"
    );

    private final CineMacProperties props;
    private final AppLogService appLog;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    private final Object lock = new Object();
    private final Map<String, Object> downloadLocks = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean libraryLoaded = false;
    private WhisperJNI whisper;
    private volatile String loadedModelName;
    private volatile boolean loadingInRam = false;
    private volatile String downloadingModel;
    private WhisperContext cachedContext;

    public WhisperInProcessService(CineMacProperties props, AppLogService appLog) {
        this.props = props;
        this.appLog = appLog;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void preloadDefaultModelAsync() {
        if (!props.isWhisperPreload()) {
            appLog.info("Whisper", "Tắt tự động nạp sẵn Whisper khi khởi động (whisper-preload=false).");
            return;
        }
        String modelName = sanitizeModelName(props.getWhisperDefaultModel());
        Thread t = new Thread(() -> {
            long start = System.currentTimeMillis();
            try {
                appLog.info("Whisper", "Khởi động nền: đang kiểm tra & nạp sẵn model (" + modelName + ") vào RAM...");
                Path modelPath = ensureModelAvailable(modelName, msg -> appLog.info("Whisper", msg));
                synchronized (lock) {
                    getOrLoadContext(modelName, modelPath, msg -> appLog.info("Whisper", msg));
                }
                long elapsed = System.currentTimeMillis() - start;
                appLog.info("Whisper", "Model Whisper (" + modelName + ") đã sẵn sàng trong RAM sau " + elapsed + " ms.");
            } catch (Exception e) {
                appLog.error("Whisper", "Lỗi nạp sẵn model Whisper (" + modelName + ") khi khởi động", e);
            }
        }, "whisper-preload");
        t.setDaemon(true);
        t.start();
    }

    public record SpeechChunk(int startSample, int endSample) {
        public double startSeconds() {
            return startSample / (double) SAMPLE_RATE;
        }
    }

    public List<SubtitleSegment> transcribe(Path wavPath, StudioSettings settings, Consumer<String> log) throws Exception {
        String modelName = sanitizeModelName(settings.getWhisperModel());
        Path modelPath = ensureModelAvailable(modelName, log);
        float[] samples = readWav16kMonoFloat(wavPath);
        if (samples.length == 0) {
            return List.of();
        }

        double[] frameRms = computeFrameRms(samples);
        double adaptiveThold = computeAdaptiveThreshold(frameRms);
        List<SpeechChunk> chunks = detectSpeechChunks(samples, frameRms, adaptiveThold, settings.isVadEnabled());
        String vadMsg = String.format(Locale.ROOT, "Whisper JNI (%s | Beam5): %d phân đoạn thoại (VAD=%s, ngưỡng=%.4f)",
                modelName, chunks.size(), settings.isVadEnabled() ? "Thích nghi" : "Tắt", adaptiveThold);
        log.accept(vadMsg);
        appLog.info("Whisper", vadMsg);

        List<SubtitleSegment> rawSegments = new ArrayList<>();
        int index = 1;

        synchronized (lock) {
            WhisperContext ctx = getOrLoadContext(modelName, modelPath, log);
            WhisperFullParams params = buildParams(settings);

            for (int c = 0; c < chunks.size(); c++) {
                SpeechChunk chunk = chunks.get(c);
                float[] slice = Arrays.copyOfRange(samples, chunk.startSample(), chunk.endSample());
                int rc = whisper.full(ctx, params, slice, slice.length);
                if (rc != 0) {
                    throw new IllegalStateException("WhisperJNI lỗi mã " + rc + " ở phân đoạn " + (c + 1));
                }

                double offsetSec = chunk.startSeconds();
                int n = whisper.fullNSegments(ctx);
                for (int i = 0; i < n; i++) {
                    String text = cleanTranscript(whisper.fullGetSegmentText(ctx, i));
                    if (text.isEmpty()) continue;

                    // whisper.cpp timestamps are in centiseconds (10ms units)
                    double bd = offsetSec + (whisper.fullGetSegmentTimestamp0(ctx, i) / 100.0);
                    double kt = offsetSec + (whisper.fullGetSegmentTimestamp1(ctx, i) / 100.0);
                    if (kt <= bd) {
                        kt = bd + 0.5;
                    }
                    rawSegments.add(new SubtitleSegment(index++, bd, kt, text));
                }

                if ((c + 1) % 5 == 0 || c == chunks.size() - 1) {
                    String prog = "Whisper JNI đã nghe: " + (c + 1) + "/" + chunks.size() + " phân đoạn";
                    log.accept(prog);
                    appLog.info("Whisper", prog);
                }
            }
        }
        return postProcessSegments(rawSegments, frameRms, adaptiveThold, settings.getSourceLang());
    }

    public Map<String, Object> getModelStatus() {
        Path dir = Paths.get(props.getWhisperModelDir());
        Map<String, Boolean> downloaded = new LinkedHashMap<>();
        for (String m : SUPPORTED_MODELS) {
            Path f = dir.resolve("ggml-" + m + ".bin");
            downloaded.put(m, Files.exists(f));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelDir", dir.toAbsolutePath().toString());
        result.put("loadingInRam", loadingInRam);
        result.put("loadedInRam", loadedModelName);
        result.put("downloadingModel", downloadingModel);
        result.put("downloaded", downloaded);
        return result;
    }

    private WhisperContext getOrLoadContext(String modelName, Path modelPath, Consumer<String> log) throws IOException {
        ensureLibraryLoaded();
        if (cachedContext != null && modelName.equals(loadedModelName)) {
            appLog.info("Whisper", "Dùng lại model Whisper (" + modelName + ") đang có sẵn trong RAM.");
            return cachedContext;
        }
        if (cachedContext != null) {
            cachedContext.close();
            cachedContext = null;
            loadedModelName = null;
        }
        loadingInRam = true;
        try {
            long t0 = System.currentTimeMillis();
            String msg = "Đang nạp model Whisper (" + modelName + ") vào RAM...";
            log.accept(msg);
            appLog.info("Whisper", msg);
            cachedContext = whisper.init(modelPath);
            loadedModelName = modelName;
            appLog.info("Whisper", "Nạp xong model (" + modelName + ") vào RAM trong " + (System.currentTimeMillis() - t0) + " ms.");
            return cachedContext;
        } finally {
            loadingInRam = false;
        }
    }

    private void ensureLibraryLoaded() throws IOException {
        if (!libraryLoaded) {
            synchronized (lock) {
                if (!libraryLoaded) {
                    WhisperJNI.loadLibrary();
                    WhisperJNI.setLibraryLogger(null);
                    whisper = new WhisperJNI();
                    libraryLoaded = true;
                }
            }
        }
    }

    private Path ensureModelAvailable(String modelName, Consumer<String> log) throws Exception {
        Object dlLock = downloadLocks.computeIfAbsent(modelName, k -> new Object());
        synchronized (dlLock) {
            Path dir = Paths.get(props.getWhisperModelDir());
            Files.createDirectories(dir);
            String fileName = "ggml-" + modelName + ".bin";
            Path target = dir.resolve(fileName);
            if (Files.exists(target) && Files.size(target) > 1_000_000L) {
                return target;
            }

            downloadingModel = modelName;
            try {
                String baseUrl = props.getWhisperModelBaseUrl().replaceAll("/+$", "");
                String url = baseUrl + "/" + fileName;
                log.accept("Chưa có model " + fileName + ", đang tải tự động từ HuggingFace...");

                Path tmp = dir.resolve(fileName + ".tmp");
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMinutes(15))
                        .GET()
                        .build();

                HttpResponse<InputStream> res = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (res.statusCode() >= 400) {
                    throw new IllegalStateException("Không tải được model " + fileName + " (HTTP " + res.statusCode() + ")");
                }

                long totalBytes = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
                long downloaded = 0;
                long nextReportAt = 10 * 1024 * 1024L;

                try (InputStream in = res.body(); OutputStream out = Files.newOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        downloaded += n;
                        if (downloaded >= nextReportAt) {
                            String msg = totalBytes > 0
                                    ? String.format(Locale.ROOT, "Đang tải %s: %.1f / %.1f MB (%.0f%%)",
                                            fileName, downloaded / 1048576.0, totalBytes / 1048576.0, (downloaded * 100.0) / totalBytes)
                                    : String.format(Locale.ROOT, "Đang tải %s: %.1f MB", fileName, downloaded / 1048576.0);
                            log.accept(msg);
                            nextReportAt += 10 * 1024 * 1024L;
                        }
                    }
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                log.accept("Đã tải xong model " + fileName);
                return target;
            } finally {
                downloadingModel = null;
            }
        }
    }

    private WhisperFullParams buildParams(StudioSettings settings) {
        WhisperFullParams params = new WhisperFullParams(WhisperSamplingStrategy.BEAN_SEARCH);
        String lang = settings.getSourceLang();
        params.language = (lang == null || lang.isBlank() || "auto".equalsIgnoreCase(lang)) ? null : lang;
        params.translate = false;
        params.nThreads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 2));
        params.beamSearchBeamSize = 5;
        params.beamSearchPatience = 1.0f;
        params.noContext = true;
        params.temperature = 0.0f;
        params.temperatureInc = 0.2f;
        params.entropyThold = 2.4f;
        params.logprobThold = -1.0f;
        params.suppressBlank = true;
        params.suppressNonSpeechTokens = true;
        params.noSpeechThold = 0.6f;
        params.initialPrompt = buildInitialPrompt(settings);
        params.printProgress = false;
        params.printRealtime = false;
        params.printTimestamps = false;
        return params;
    }

    private static String buildInitialPrompt(StudioSettings settings) {
        String lang = settings != null && settings.getSourceLang() != null
                ? settings.getSourceLang().toLowerCase(Locale.ROOT).trim() : "zh";
        String base = switch (lang) {
            case "zh" -> "简体中文。";
            case "ja" -> "日本語。";
            case "ko" -> "한국어。";
            case "vi" -> "Tiếng Việt.";
            default -> "";
        };
        if (settings != null && settings.getGlossary() != null && !settings.getGlossary().isBlank()) {
            List<String> terms = new ArrayList<>();
            for (String line : settings.getGlossary().split("[\\r\\n;]+")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                int eq = trimmed.indexOf('=');
                String term = eq > 0 ? trimmed.substring(0, eq).trim() : trimmed;
                if (!term.isEmpty()) {
                    terms.add(term);
                    if (terms.size() >= 10) break;
                }
            }
            if (!terms.isEmpty() && "zh".equals(lang)) {
                return base + " 专有名词：" + String.join("、", terms) + "。";
            }
        }
        return base;
    }

    /**
     * Reads a 16kHz 16-bit PCM WAV file by scanning chunks until the "data" subchunk is found.
     */
    public static float[] readWav16kMonoFloat(Path wavPath) throws IOException {
        byte[] all = Files.readAllBytes(wavPath);
        if (all.length < 12 || !"RIFF".equals(new String(all, 0, 4, StandardCharsets.US_ASCII))
                || !"WAVE".equals(new String(all, 8, 4, StandardCharsets.US_ASCII))) {
            throw new IOException("File WAV không hợp lệ: " + wavPath);
        }

        int pos = 12;
        int dataStart = -1;
        int dataSize = 0;

        while (pos + 8 <= all.length) {
            String chunkId = new String(all, pos, 4, StandardCharsets.US_ASCII);
            int chunkLen = ByteBuffer.wrap(all, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if ("data".equals(chunkId)) {
                dataStart = pos + 8;
                dataSize = Math.min(Math.max(0, chunkLen), all.length - dataStart);
                break;
            }
            int paddedLen = (chunkLen & 1) == 1 ? chunkLen + 1 : chunkLen;
            if (chunkLen < 0 || pos + 8 + paddedLen > all.length) {
                break;
            }
            pos += 8 + paddedLen;
        }

        if (dataStart < 0 || dataSize <= 0) {
            throw new IOException("Không tìm thấy chunk 'data' trong WAV: " + wavPath);
        }

        int sampleCount = dataSize / 2;
        float[] samples = new float[sampleCount];
        ByteBuffer bb = ByteBuffer.wrap(all, dataStart, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < sampleCount; i++) {
            samples[i] = bb.getShort() / 32768.0f;
        }
        return samples;
    }

    public static double[] computeFrameRms(float[] samples) {
        if (samples == null || samples.length == 0) return new double[0];
        int totalFrames = (int) Math.ceil(samples.length / (double) VAD_FRAME_SAMPLES);
        double[] frameRms = new double[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            int s = f * VAD_FRAME_SAMPLES;
            int e = Math.min(samples.length, s + VAD_FRAME_SAMPLES);
            double sumSq = 0;
            for (int i = s; i < e; i++) {
                sumSq += samples[i] * samples[i];
            }
            frameRms[f] = Math.sqrt(sumSq / Math.max(1, e - s));
        }
        return frameRms;
    }

    public static double computeAdaptiveThreshold(double[] frameRms) {
        if (frameRms == null || frameRms.length == 0) return 0.012;
        double[] sorted = Arrays.copyOf(frameRms, frameRms.length);
        Arrays.sort(sorted);
        double p10 = sorted[Math.min(sorted.length - 1, (int) (sorted.length * 0.10))];
        double p90 = sorted[Math.min(sorted.length - 1, (int) (sorted.length * 0.90))];
        double th = Math.max(0.008, p10 * 1.35);
        if (p10 <= 0.030) {
            th = Math.min(0.032, th);
            if (p90 > 0.02 && th > p90 * 0.35) {
                th = Math.max(0.008, p90 * 0.20);
            }
        } else if (p90 > 0.02) {
            th = Math.min(th, Math.max(0.008, p90 * 0.42));
        }
        return th;
    }

    /**
     * Adaptive energy-based VAD pre-segmentation that drops noise floors and splits long dialogue
     * only at quiet energy valleys (< 30s) rather than mid-word hard cuts.
     */
    public static List<SpeechChunk> detectSpeechChunks(float[] samples, boolean vadEnabled) {
        double[] frameRms = computeFrameRms(samples);
        double th = computeAdaptiveThreshold(frameRms);
        return detectSpeechChunks(samples, frameRms, th, vadEnabled);
    }

    public static List<SpeechChunk> detectSpeechChunks(float[] samples, double[] frameRms,
                                                         double threshold, boolean vadEnabled) {
        if (samples.length == 0) return List.of();
        double effectiveThold = vadEnabled ? threshold : Math.max(0.004, threshold * 0.45);
        int padFrames = vadEnabled ? VAD_PAD_FRAMES : 10;
        int bridgeFrames = vadEnabled ? VAD_BRIDGE_FRAMES : 24;

        int totalFrames = frameRms.length;
        boolean[] active = new boolean[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            active[f] = frameRms[f] >= effectiveThold;
        }

        // Drop isolated < 3 frame noise spikes
        int i = 0;
        while (i < totalFrames) {
            if (!active[i]) {
                i++;
                continue;
            }
            int j = i;
            while (j < totalFrames && active[j]) j++;
            if (j - i < (vadEnabled ? 3 : 2)) {
                for (int k = i; k < j; k++) active[k] = false;
            }
            i = j;
        }

        // Bridge short silent pauses
        int lastActive = -1;
        for (int f = 0; f < totalFrames; f++) {
            if (active[f]) {
                if (lastActive >= 0 && f - lastActive - 1 <= bridgeFrames) {
                    for (int k = lastActive + 1; k < f; k++) active[k] = true;
                }
                lastActive = f;
            }
        }

        // Pad active regions & split long spans cleanly at quiet energy valleys
        boolean[] padded = new boolean[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            if (active[f]) {
                int from = Math.max(0, f - padFrames);
                int to = Math.min(totalFrames - 1, f + padFrames);
                for (int k = from; k <= to; k++) padded[k] = true;
            }
        }

        List<SpeechChunk> result = new ArrayList<>();
        int f = 0;
        while (f < totalFrames) {
            if (!padded[f]) {
                f++;
                continue;
            }
            int startFrame = f;
            while (f < totalFrames && padded[f]) f++;
            int endFrame = f;

            int startSample = startFrame * VAD_FRAME_SAMPLES;
            int endSample = Math.min(samples.length, endFrame * VAD_FRAME_SAMPLES);
            result.addAll(splitAtQuietValleys(startSample, endSample, frameRms));
        }
        return result.isEmpty() ? splitAtQuietValleys(0, samples.length, frameRms) : result;
    }

    private static List<SpeechChunk> splitAtQuietValleys(int startSample, int endSample, double[] frameRms) {
        List<SpeechChunk> list = new ArrayList<>();
        int cur = startSample;
        while (endSample - cur > TARGET_CHUNK_SAMPLES) {
            int searchStartSample = cur + MIN_SPLIT_SAMPLES;
            int searchEndSample = Math.min(endSample - 2 * SAMPLE_RATE, cur + MAX_CHUNK_SAMPLES);
            int splitSample;
            if (searchEndSample <= searchStartSample || frameRms == null || frameRms.length == 0) {
                splitSample = Math.min(endSample, cur + TARGET_CHUNK_SAMPLES);
            } else {
                int fStart = Math.max(0, searchStartSample / VAD_FRAME_SAMPLES);
                int fEnd = Math.min(frameRms.length - 1, searchEndSample / VAD_FRAME_SAMPLES);
                int bestFrame = findLowestMovingAvgFrame(frameRms, fStart, fEnd, 10);
                splitSample = Math.max(cur + MIN_SPLIT_SAMPLES, Math.min(endSample, bestFrame * VAD_FRAME_SAMPLES));
            }
            list.add(new SpeechChunk(cur, splitSample));
            cur = splitSample;
        }
        if (cur < endSample) {
            list.add(new SpeechChunk(cur, endSample));
        }
        return list;
    }

    private static int findLowestMovingAvgFrame(double[] frameRms, int fStart, int fEnd, int windowFrames) {
        int bestFrame = (fStart + fEnd) / 2;
        double bestAvg = Double.MAX_VALUE;
        int half = Math.max(1, windowFrames / 2);
        for (int f = fStart; f <= fEnd; f++) {
            int lo = Math.max(0, f - half);
            int hi = Math.min(frameRms.length - 1, f + half);
            double sum = 0;
            for (int k = lo; k <= hi; k++) {
                sum += frameRms[k];
            }
            double avg = sum / Math.max(1, hi - lo + 1);
            if (avg < bestAvg) {
                bestAvg = avg;
                bestFrame = f;
            }
        }
        return bestFrame;
    }

    /**
     * Post-processes raw Whisper segments: filters hallucinations & repeats, trims silence tails,
     * and splits multi-clause segments on punctuation snapping boundaries to audio energy valleys.
     */
    public static List<SubtitleSegment> postProcessSegments(List<SubtitleSegment> raw,
                                                            double[] frameRms,
                                                            double adaptiveThold) {
        return postProcessSegments(raw, frameRms, adaptiveThold, null);
    }

    public static List<SubtitleSegment> postProcessSegments(List<SubtitleSegment> raw,
                                                            double[] frameRms,
                                                            double adaptiveThold,
                                                            String sourceLang) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<SubtitleSegment> out = new ArrayList<>();
        String prevNorm = "";
        String lang = sourceLang != null ? sourceLang.toLowerCase(Locale.ROOT).trim() : "";

        for (SubtitleSegment seg : raw) {
            if (seg == null || seg.getChu() == null) continue;
            String text = seg.getChu().trim();
            if (text.isEmpty() || isHallucination(text) || matchesWrongScriptHallucination(text, lang)) continue;

            String norm = text.replaceAll("[\\s\\p{Punct}，。！？、；：]+", "").toLowerCase(Locale.ROOT);
            if (!norm.isEmpty() && norm.equals(prevNorm)) continue;
            prevNorm = norm;

            double[] bounds = trimSegmentToSpeechBounds(seg.getBd(), seg.getKt(), text, frameRms, adaptiveThold);
            double bd = bounds[0];
            double kt = bounds[1];

            List<SubtitleSegment> pieces = splitSegmentByPunctuationAndValleys(text, bd, kt, frameRms, adaptiveThold);
            for (SubtitleSegment p : pieces) {
                if (!out.isEmpty()) {
                    SubtitleSegment prev = out.get(out.size() - 1);
                    if (p.getBd() < prev.getKt()) {
                        p.setBd(prev.getKt());
                    }
                    if (p.getKt() <= p.getBd()) {
                        p.setKt(p.getBd() + 0.35);
                    }
                }
                p.setIndex(out.size() + 1);
                out.add(p);
            }
        }
        return out;
    }

    private static boolean isHallucination(String text) {
        String lower = text.toLowerCase(Locale.ROOT).trim();
        for (String phrase : HALLUCINATION_PHRASES) {
            if (lower.contains(phrase)) return true;
        }
        // Filter Whisper single-syllable stutter loops (e.g. "诶 诶 诶 诶 诶 诶")
        String[] tokens = lower.split("[\\s,，。！？!?.、]+");
        if (tokens.length >= 4) {
            Set<String> uniq = new HashSet<>();
            for (String tk : tokens) {
                if (!tk.isEmpty()) uniq.add(tk);
            }
            if (uniq.size() <= 1) return true;
        }
        return false;
    }

    private static boolean matchesWrongScriptHallucination(String text, String lang) {
        if ("zh".equals(lang) || "ja".equals(lang)) {
            return !containsCjk(text);
        }
        if ("ko".equals(lang)) {
            for (int i = 0; i < text.length(); i++) {
                if (Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HANGUL) return false;
            }
            return true;
        }
        return false;
    }

    private static double[] trimSegmentToSpeechBounds(double bd, double kt, String text,
                                                      double[] frameRms, double adaptiveThold) {
        if (frameRms == null || frameRms.length == 0 || kt - bd <= 0.6) {
            return new double[]{bd, Math.max(bd + 0.45, kt)};
        }
        double frameSec = VAD_FRAME_SAMPLES / (double) SAMPLE_RATE;
        int startF = Math.max(0, (int) Math.floor(bd / frameSec));
        int endF = Math.min(frameRms.length - 1, (int) Math.floor(kt / frameSec));
        if (endF <= startF) {
            return new double[]{bd, Math.max(bd + 0.45, kt)};
        }
        double segPeak = 0.0;
        for (int f = startF; f <= endF; f++) {
            if (frameRms[f] > segPeak) segPeak = frameRms[f];
        }

        double expectedMaxDur = estimateMaxSpeechSeconds(text);
        boolean overLong = (kt - bd) > Math.max(2.5, expectedMaxDur * 1.6);
        double localThold = overLong
                ? Math.max(adaptiveThold * 1.15, segPeak * 0.25)
                : Math.max(adaptiveThold, segPeak * 0.20);

        List<int[]> islands = collectIslands(frameRms, startF, endF, localThold);
        if (islands.isEmpty()) {
            return new double[]{bd, Math.max(bd + 0.45, kt)};
        }

        int firstActive;
        int lastActive;
        if (islands.size() > 1 && overLong) {
            int[] best = pickStrongestIsland(islands, frameRms, expectedMaxDur, frameSec);
            firstActive = best[0];
            lastActive = best[1];
        } else {
            firstActive = islands.get(0)[0];
            lastActive = islands.get(islands.size() - 1)[1];
        }

        // If loud BGM kept the span much longer than the spoken text, raise threshold to isolate speech peaks
        if (overLong && ((lastActive - firstActive + 1) * frameSec) > expectedMaxDur * 1.45) {
            double strictThold = Math.max(localThold, segPeak * 0.38);
            List<int[]> strictIslands = collectIslands(frameRms, firstActive, lastActive, strictThold);
            if (!strictIslands.isEmpty()) {
                int[] bestStrict = strictIslands.size() > 1
                        ? pickStrongestIsland(strictIslands, frameRms, expectedMaxDur, frameSec)
                        : strictIslands.get(0);
                firstActive = bestStrict[0];
                lastActive = bestStrict[1];
            }
            if (((lastActive - firstActive + 1) * frameSec) > expectedMaxDur * 1.45) {
                int winFrames = Math.max(1, (int) Math.round(expectedMaxDur / frameSec));
                int span = lastActive - firstActive + 1;
                if (winFrames < span) {
                    double curSum = 0.0;
                    for (int f = firstActive; f < firstActive + winFrames; f++) {
                        curSum += frameRms[f] * frameRms[f];
                    }
                    double bestSum = curSum;
                    int bestStart = firstActive;
                    for (int f = firstActive + 1; f + winFrames - 1 <= lastActive; f++) {
                        curSum += (frameRms[f + winFrames - 1] * frameRms[f + winFrames - 1])
                                - (frameRms[f - 1] * frameRms[f - 1]);
                        if (curSum > bestSum) {
                            bestSum = curSum;
                            bestStart = f;
                        }
                    }
                    firstActive = bestStart;
                    lastActive = bestStart + winFrames - 1;
                }
            }
        }

        double newBd = Math.max(bd, (firstActive * frameSec) - 0.12);
        double newKt = Math.min(kt, ((lastActive + 1) * frameSec) + 0.15);
        if (newKt - newBd < 0.45) {
            newKt = Math.min(kt, newBd + 0.45);
            if (newKt - newBd < 0.45) {
                newBd = Math.max(bd, newKt - 0.45);
            }
        }
        return new double[]{newBd, newKt};
    }

    private static List<int[]> collectIslands(double[] frameRms, int startF, int endF, double thold) {
        List<int[]> islands = new ArrayList<>();
        int curStart = -1;
        int curEnd = -1;
        for (int f = startF; f <= endF; f++) {
            if (frameRms[f] >= thold) {
                if (curStart < 0) {
                    curStart = f;
                    curEnd = f;
                } else if (f - curEnd - 1 <= VAD_BRIDGE_FRAMES) {
                    curEnd = f;
                } else {
                    islands.add(new int[]{curStart, curEnd});
                    curStart = f;
                    curEnd = f;
                }
            }
        }
        if (curStart >= 0) {
            islands.add(new int[]{curStart, curEnd});
        }
        return islands;
    }

    private static int[] pickStrongestIsland(List<int[]> islands, double[] frameRms,
                                             double expectedMaxDur, double frameSec) {
        int[] best = islands.get(0);
        double bestScore = -1.0;
        int capFrames = Math.max(1, (int) Math.round(expectedMaxDur / frameSec));
        for (int[] isl : islands) {
            double energy = 0.0;
            for (int f = isl[0]; f <= isl[1]; f++) {
                energy += frameRms[f] * frameRms[f];
            }
            int len = Math.max(1, isl[1] - isl[0] + 1);
            double meanPower = energy / len;
            double score = meanPower * Math.min(len, capFrames);
            if (score > bestScore) {
                bestScore = score;
                best = isl;
            }
        }
        return best;
    }

    private static double estimateMaxSpeechSeconds(String text) {
        if (text == null || text.isBlank()) return 2.5;
        String stripped = text.replaceAll("[\\s\\p{Punct}，。！？、；：]+", "");
        int len = stripped.length();
        if (containsCjk(text)) {
            return Math.max(1.8, len * 0.45 + 0.6);
        }
        return Math.max(2.0, len * 0.12 + 0.8);
    }

    private static List<SubtitleSegment> splitSegmentByPunctuationAndValleys(
            String text, double bd, double kt, double[] frameRms, double adaptiveThold) {
        List<String> initialParts = new ArrayList<>();
        for (String line : text.split("\\R+")) {
            for (String clause : line.trim().split("(?<=[。！？.!?;；])")) {
                String c = clause.trim();
                if (!c.isEmpty()) initialParts.add(c);
            }
        }
        if (initialParts.isEmpty()) {
            initialParts.add(text);
        }

        double totalDur = Math.max(0.45, kt - bd);
        boolean singleLongPause = initialParts.size() == 1 && totalDur > 3.5;
        List<String> expanded = new ArrayList<>();
        for (String part : initialParts) {
            if ((totalDur > 3.5 && isLongClause(part))
                    || (singleLongPause && (part.contains("，") || part.contains(",")))) {
                for (String sub : part.split("(?<=[，,、])|\\s{2,}")) {
                    String s = sub.trim();
                    if (!s.isEmpty()) expanded.add(s);
                }
            } else {
                expanded.add(part);
            }
        }

        // Merge tiny fragments with neighbor unless it's a single long multi-pause segment (e.g. "爸爸,是爸爸?")
        List<String> merged = new ArrayList<>();
        for (String p : expanded) {
            if (!singleLongPause && !merged.isEmpty() && (isTinyFragment(merged.get(merged.size() - 1)) || isTinyFragment(p))) {
                int lastIdx = merged.size() - 1;
                merged.set(lastIdx, joinClauses(merged.get(lastIdx), p));
            } else {
                merged.add(p);
            }
        }

        if (merged.size() <= 1) {
            return List.of(new SubtitleSegment(1, bd, kt, merged.isEmpty() ? text : merged.get(0)));
        }

        int totalWeight = 0;
        int[] weights = new int[merged.size()];
        for (int i = 0; i < merged.size(); i++) {
            int w = Math.max(1, merged.get(i).replaceAll("\\s+", "").length());
            weights[i] = w;
            totalWeight += w;
        }

        double[] boundaries = new double[merged.size() + 1];
        boundaries[0] = bd;
        boundaries[merged.size()] = kt;
        double frameSec = VAD_FRAME_SAMPLES / (double) SAMPLE_RATE;

        int cumWeight = 0;
        for (int i = 1; i < merged.size(); i++) {
            cumWeight += weights[i - 1];
            double tEst = bd + totalDur * (cumWeight / (double) totalWeight);
            double minAllowed = boundaries[i - 1] + 0.45;
            int remainingParts = merged.size() - i;
            double maxAllowed = kt - (remainingParts * 0.45);
            if (maxAllowed < minAllowed) {
                boundaries[i] = tEst;
                continue;
            }
            double snapped = tEst;
            if (frameRms != null && frameRms.length > 0) {
                double winStart = Math.max(minAllowed, tEst - 0.55);
                double winEnd = Math.min(maxAllowed, tEst + 0.55);
                if (winEnd > winStart) {
                    int fStart = Math.max(0, (int) Math.floor(winStart / frameSec));
                    int fEnd = Math.min(frameRms.length - 1, (int) Math.ceil(winEnd / frameSec));
                    if (fEnd >= fStart) {
                        int bestF = findLowestMovingAvgFrame(frameRms, fStart, fEnd, 5);
                        snapped = Math.max(minAllowed, Math.min(maxAllowed, bestF * frameSec));
                    }
                }
            } else {
                snapped = Math.max(minAllowed, Math.min(maxAllowed, tEst));
            }
            boundaries[i] = snapped;
        }

        List<SubtitleSegment> result = new ArrayList<>(merged.size());
        for (int i = 0; i < merged.size(); i++) {
            double[] tightened = trimSegmentToSpeechBounds(boundaries[i], boundaries[i + 1], merged.get(i), frameRms, adaptiveThold);
            result.add(new SubtitleSegment(i + 1, tightened[0], tightened[1], merged.get(i)));
        }
        return result;
    }

    private static boolean isLongClause(String text) {
        boolean hasCjk = containsCjk(text);
        int len = text.replaceAll("\\s+", "").length();
        return hasCjk ? len > 16 : text.trim().length() > 45;
    }

    private static boolean isTinyFragment(String text) {
        if (text.contains("!") || text.contains("！") || text.contains("?") || text.contains("？")) {
            return false;
        }
        boolean hasCjk = containsCjk(text);
        int strippedLen = text.replaceAll("[\\s\\p{Punct}，。！？、；：]+", "").length();
        return hasCjk ? strippedLen < 4 : strippedLen < 10;
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static String joinClauses(String left, String right) {
        if (containsCjk(left) || containsCjk(right)) {
            return left + right;
        }
        return left + " " + right;
    }

    private static String cleanTranscript(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("(") && t.endsWith(")"))) {
            return "";
        }
        return t;
    }

    public static String sanitizeModelName(String model) {
        if (model == null) return "large-v3-turbo";
        String m = model.toLowerCase(Locale.ROOT).trim();
        return SUPPORTED_MODELS.contains(m) ? m : "large-v3-turbo";
    }

    @PreDestroy
    public void shutdown() {
        synchronized (lock) {
            if (cachedContext != null) {
                cachedContext.close();
                cachedContext = null;
                loadedModelName = null;
            }
        }
    }
}
