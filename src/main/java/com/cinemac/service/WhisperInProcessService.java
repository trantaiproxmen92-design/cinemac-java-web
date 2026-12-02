package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import io.github.givimad.whisperjni.WhisperContext;
import io.github.givimad.whisperjni.WhisperFullParams;
import io.github.givimad.whisperjni.WhisperJNI;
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
    private static final float VAD_RMS_THRESHOLD = 0.012f;
    private static final int VAD_PAD_FRAMES = 10;     // 300ms
    private static final int VAD_BRIDGE_FRAMES = 16;  // ~480ms
    private static final int MAX_CHUNK_SAMPLES = 30 * SAMPLE_RATE;

    private final CineMacProperties props;
    private final AppLogService appLog;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    private final Object lock = new Object();
    private volatile boolean libraryLoaded = false;
    private WhisperJNI whisper;
    private volatile String loadedModelName;
    private volatile boolean loadingInRam = false;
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

        List<SpeechChunk> chunks = detectSpeechChunks(samples, settings.isVadEnabled());
        String vadMsg = String.format(Locale.ROOT, "Whisper JNI (%s): %d phân đoạn thoại (VAD=%s)",
                modelName, chunks.size(), settings.isVadEnabled() ? "Bật" : "Tắt");
        log.accept(vadMsg);
        appLog.info("Whisper", vadMsg);

        List<SubtitleSegment> segments = new ArrayList<>();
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
                    segments.add(new SubtitleSegment(index++, bd, kt, text));
                }

                if ((c + 1) % 5 == 0 || c == chunks.size() - 1) {
                    String prog = "Whisper JNI đã nghe: " + (c + 1) + "/" + chunks.size() + " phân đoạn";
                    log.accept(prog);
                    appLog.info("Whisper", prog);
                }
            }
        }
        return segments;
    }

    public Map<String, Object> getModelStatus() {
        Path dir = Paths.get(props.getWhisperModelDir());
        List<String> supported = List.of("tiny", "base", "small", "medium");
        Map<String, Boolean> downloaded = new LinkedHashMap<>();
        for (String m : supported) {
            Path f = dir.resolve("ggml-" + m + ".bin");
            downloaded.put(m, Files.exists(f));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelDir", dir.toAbsolutePath().toString());
        result.put("loadingInRam", loadingInRam);
        result.put("loadedInRam", loadedModelName);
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
        Path dir = Paths.get(props.getWhisperModelDir());
        Files.createDirectories(dir);
        String fileName = "ggml-" + modelName + ".bin";
        Path target = dir.resolve(fileName);
        if (Files.exists(target) && Files.size(target) > 1_000_000L) {
            return target;
        }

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
    }

    private WhisperFullParams buildParams(StudioSettings settings) {
        WhisperFullParams params = new WhisperFullParams();
        String lang = settings.getSourceLang();
        params.language = (lang == null || lang.isBlank() || "auto".equalsIgnoreCase(lang)) ? null : lang;
        params.translate = false;
        params.nThreads = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
        params.noContext = true;
        params.suppressBlank = true;
        params.suppressNonSpeechTokens = true;
        params.noSpeechThold = 0.6f;
        params.printProgress = false;
        params.printRealtime = false;
        params.printTimestamps = false;
        return params;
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

    /**
     * Energy-based VAD pre-segmentation so silent/music-only stretches are skipped.
     */
    public static List<SpeechChunk> detectSpeechChunks(float[] samples, boolean vadEnabled) {
        if (samples.length == 0) return List.of();
        if (!vadEnabled) {
            return splitByMaxLength(0, samples.length);
        }

        int totalFrames = (int) Math.ceil(samples.length / (double) VAD_FRAME_SAMPLES);
        boolean[] active = new boolean[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            int s = f * VAD_FRAME_SAMPLES;
            int e = Math.min(samples.length, s + VAD_FRAME_SAMPLES);
            double sumSq = 0;
            for (int i = s; i < e; i++) {
                sumSq += samples[i] * samples[i];
            }
            double rms = Math.sqrt(sumSq / Math.max(1, e - s));
            active[f] = rms >= VAD_RMS_THRESHOLD;
        }

        // Bridge short silent pauses (< VAD_BRIDGE_FRAMES)
        int lastActive = -1;
        for (int f = 0; f < totalFrames; f++) {
            if (active[f]) {
                if (lastActive >= 0 && f - lastActive - 1 <= VAD_BRIDGE_FRAMES) {
                    for (int k = lastActive + 1; k < f; k++) active[k] = true;
                }
                lastActive = f;
            }
        }

        // Pad active regions & build merged chunks capped at MAX_CHUNK_SAMPLES
        boolean[] padded = new boolean[totalFrames];
        for (int f = 0; f < totalFrames; f++) {
            if (active[f]) {
                int from = Math.max(0, f - VAD_PAD_FRAMES);
                int to = Math.min(totalFrames - 1, f + VAD_PAD_FRAMES);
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
            result.addAll(splitByMaxLength(startSample, endSample));
        }
        return result;
    }

    private static List<SpeechChunk> splitByMaxLength(int start, int end) {
        List<SpeechChunk> list = new ArrayList<>();
        int cur = start;
        while (cur < end) {
            int next = Math.min(end, cur + MAX_CHUNK_SAMPLES);
            list.add(new SpeechChunk(cur, next));
            cur = next;
        }
        return list;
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

    private static String sanitizeModelName(String model) {
        if (model == null) return "small";
        return switch (model.toLowerCase(Locale.ROOT).trim()) {
            case "tiny", "base", "small", "medium" -> model.toLowerCase(Locale.ROOT).trim();
            default -> "small";
        };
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
