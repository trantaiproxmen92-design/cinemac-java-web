package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * TTS Voiceover service supporting:
 * 1. Edge Neural TTS (pure Java 17 WebSocket client with hedged parallel wave retry + automatic Google TTS fallback)
 * 2. Google Translate TTS (fast, reliable HTTP MP3 endpoint)
 * 3. Piper local offline TTS (via ProcessBuilder invoking piper-tts CLI + .onnx model)
 * 4. Concurrent synthesis, clip disk cache, pronunciation dictionary, FFmpeg atempo time-sync, and EBU R128 loudnorm.
 */
@Service
public class VoiceoverService {

    private static final String EDGE_TTS_WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken="
                    + EdgeTtsDrm.TRUSTED_CLIENT_TOKEN;
    private static final String GOOGLE_TTS_URL =
            "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=%s&q=%s";
    private static final String DEFAULT_PREVIEW_TEXT =
            "Xin chào, đây là giọng đọc thử nghiệm từ CineMac Java Studio.";
    private static final DateTimeFormatter EDGE_TS_FORMATTER = DateTimeFormatter
            .ofPattern("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private final CineMacProperties props;
    private final AppLogService appLog;
    private final VoiceCatalogService voiceCatalog;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(6))
            .build();
    private final ExecutorService edgeHedgeExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "edge-tts-hedge");
        t.setDaemon(true);
        return t;
    });

    public VoiceoverService(CineMacProperties props, AppLogService appLog) {
        this(props, appLog, new VoiceCatalogService(props));
    }

    @Autowired
    public VoiceoverService(CineMacProperties props, AppLogService appLog, VoiceCatalogService voiceCatalog) {
        this.props = props;
        this.appLog = appLog;
        this.voiceCatalog = voiceCatalog;
    }

    public static String toFullEdgeVoiceName(String shortVoice) {
        if (shortVoice == null || shortVoice.isBlank()) {
            return "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)";
        }
        String trimmed = shortVoice.trim();
        if (trimmed.startsWith("Microsoft Server Speech")) {
            return trimmed;
        }
        String[] parts = trimmed.split("-");
        if (parts.length >= 3) {
            String locale = parts[0] + "-" + parts[1];
            StringBuilder name = new StringBuilder();
            for (int i = 2; i < parts.length; i++) {
                if (i > 2) name.append('-');
                name.append(parts[i]);
            }
            return "Microsoft Server Speech Text to Speech Voice (" + locale + ", " + name + ")";
        }
        return trimmed;
    }

    public static boolean isPiperVoiceRef(String voiceId) {
        if (voiceId == null || voiceId.isBlank()) return false;
        String v = voiceId.trim().toLowerCase(Locale.ROOT);
        return "piper_local".equals(v) || v.startsWith("piper:") || v.endsWith(".onnx");
    }

    public byte[] synthesizePreview(String text, StudioSettings settings) throws Exception {
        return synthesizePreview(text, null, null, null, settings);
    }

    public byte[] synthesizePreview(String text, String voiceOverride, Double speedOverride,
                                    Integer pitchOverride, StudioSettings settings) throws Exception {
        String safeText = (text == null || text.isBlank()) ? DEFAULT_PREVIEW_TEXT : text.trim();
        safeText = applyPronunciationDict(safeText, settings.getPronunciationDict());

        String chosenVoice = (voiceOverride != null && !voiceOverride.isBlank())
                ? voiceOverride : settings.getVoiceId();
        VoiceCatalogService.VoicePreset preset = voiceCatalog.resolvePreset(chosenVoice);
        String engine = resolveEffectiveEngine(settings.getVoiceEngine(), preset, chosenVoice);
        double speed = resolveEffectiveSpeed(speedOverride, settings.getVoiceSpeed(), preset);
        int pitchHz = (pitchOverride != null ? pitchOverride : settings.getVoicePitchHz()) + preset.defaultPitchHz();

        appLog.info("TTS", "Nghe thử giọng (" + engine + " / " + preset.id() + ")");
        if ("piper".equals(engine)) {
            Path tmp = Files.createTempFile("piper_preview_", ".wav");
            try {
                synthesizeWithPiper(safeText, chosenVoice, speed, tmp);
                return Files.readAllBytes(tmp);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        if ("google_tts".equals(engine)) {
            return synthesizeWithGoogleTts(safeText, extractLangFromVoice(preset.baseVoice(), preset.lang()));
        }
        return synthesizeWithEdgeNeural(safeText, preset.baseVoice(), speed, pitchHz);
    }

    public Path buildFullVoiceoverTrack(String jobId, List<SubtitleSegment> segments, StudioSettings settings,
                                        java.util.function.Consumer<String> log) throws Exception {
        Path segDir = Paths.get(props.getDataDir(), "tam", jobId, "tts");
        Files.createDirectories(segDir);

        Map<String, String> autoAssigned = new ConcurrentHashMap<>();
        int total = segments.size();
        String configuredEngine = settings.getVoiceEngine() != null ? settings.getVoiceEngine() : "edge_neural";
        boolean anyEdge = "edge_neural".equals(configuredEngine);
        int threadCount = anyEdge
                ? Math.max(1, Math.min(2, settings.getTtsThreads()))
                : Math.max(1, Math.min(4, settings.getTtsThreads()));
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        AtomicInteger completedCount = new AtomicInteger(0);

        record SynthesizedClip(int segIndex, Path file, double bd, double kt, double clipDuration, double postSpeed) {}

        List<Future<SynthesizedClip>> futures = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            final int idx = i;
            final SubtitleSegment seg = segments.get(i);
            futures.add(pool.submit(() -> {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Đã dừng tạo lồng tiếng.");
                }
                String rawText = seg.getTranslated() != null && !seg.getTranslated().isBlank()
                        ? seg.getTranslated() : seg.getChu();
                if (rawText == null || rawText.isBlank() || "...".equals(rawText.trim())) {
                    return null;
                }
                String spokenText = applyPronunciationDict(rawText.trim(), settings.getPronunciationDict());
                if (spokenText.isBlank()) return null;

                String selectedVoiceId = (seg.getVoiceId() != null && !seg.getVoiceId().isBlank())
                        ? seg.getVoiceId()
                        : voiceCatalog.pickVoiceForRole(seg.getRole(), seg.getGender(), settings, autoAssigned);
                VoiceCatalogService.VoicePreset preset = voiceCatalog.resolvePreset(selectedVoiceId);
                String engine = resolveEffectiveEngine(configuredEngine, preset, selectedVoiceId);

                double speed = resolveEffectiveSpeed(null, settings.getVoiceSpeed(), preset);
                int pitchHz = settings.getVoicePitchHz() + preset.defaultPitchHz();
                double clampedSpeed = Math.max(0.5, Math.min(2.0, speed));
                String rateStr = String.format(Locale.ROOT, "%+d%%", Math.round((clampedSpeed - 1.0) * 100));

                boolean isPiper = "piper".equals(engine);
                boolean isGoogle = "google_tts".equals(engine);
                String voiceCacheTag = isGoogle
                        ? extractLangFromVoice(preset.baseVoice(), preset.lang())
                        : preset.baseVoice();
                String cacheKey = shortSha256Hex(spokenText + "|" + engine + "|" + voiceCacheTag
                        + "|" + (isGoogle ? "g1" : rateStr) + "|" + (isPiper || isGoogle ? 0 : pitchHz)
                        + (isPiper ? "|v2" : ""));

                Path rawClip = segDir.resolve(String.format(Locale.ROOT, "seg_%04d_%s.%s", idx + 1, cacheKey, isPiper ? "wav" : "mp3"));
                if (Files.isRegularFile(rawClip) && Files.size(rawClip) > 500) {
                    appLog.info("TTS", "Dùng lại cache clip câu #" + (idx + 1) + " (" + rawClip.getFileName() + ")");
                } else if (isPiper) {
                    synthesizeWithPiper(spokenText, selectedVoiceId, clampedSpeed, rawClip);
                } else if (isGoogle) {
                    byte[] audio = synthesizeWithGoogleTts(spokenText, extractLangFromVoice(preset.baseVoice(), preset.lang()));
                    if (audio.length == 0) return null;
                    Files.write(rawClip, audio);
                } else {
                    byte[] audio = synthesizeWithEdgeNeural(spokenText, preset.baseVoice(), clampedSpeed, pitchHz);
                    if (audio.length == 0) return null;
                    Files.write(rawClip, audio);
                }

                if (!Files.exists(rawClip) || Files.size(rawClip) == 0) return null;
                double clipDur = probeDurationSec(rawClip);
                int doneNow = completedCount.incrementAndGet();
                if (doneNow % 15 == 0 || doneNow == total) {
                    String msg = "Đã tạo giọng đọc TTS: " + doneNow + "/" + total + " câu";
                    log.accept(msg);
                    appLog.info("TTS", msg);
                }
                return new SynthesizedClip(idx, rawClip, seg.getBd(), seg.getKt(), clipDur, isGoogle ? clampedSpeed : 1.0);
            }));
        }

        List<SynthesizedClip> validClips = new ArrayList<>();
        try {
            for (Future<SynthesizedClip> f : futures) {
                SynthesizedClip clip = f.get();
                if (clip != null) validClips.add(clip);
            }
        } catch (ExecutionException ee) {
            pool.shutdownNow();
            if (ee.getCause() instanceof Exception ex) throw ex;
            throw new IllegalStateException(ee.getMessage(), ee);
        } catch (InterruptedException ie) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
            throw ie;
        } finally {
            pool.shutdown();
        }

        if (validClips.isEmpty()) {
            throw new IllegalStateException("Không có câu thoại nào để tạo lồng tiếng.");
        }

        // Merge all delayed (+ time-synced) clips into one voiceover track via FFmpeg
        Path mergedVoice = segDir.resolve("voiceover_merged.wav");
        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-y");
        for (SynthesizedClip clip : validClips) {
            cmd.add("-i");
            cmd.add(clip.file().toString());
        }

        String syncMode = settings.getSyncMode() != null ? settings.getSyncMode() : "smart";
        double maxTempo = Math.max(1.0, Math.min(2.0, settings.getMaxSyncSpeed()));
        double gapSec = Math.max(0.0, Math.min(2.0, settings.getSilenceGapSec()));

        StringBuilder filter = new StringBuilder();
        String finalPad = settings.isLoudnormEnabled() ? "[preout]" : "[outa]";
        double prevEndSec = 0.0;

        for (int i = 0; i < validClips.size(); i++) {
            SynthesizedClip clip = validClips.get(i);
            double startSec = clip.bd();
            if (startSec < prevEndSec + 0.03) {
                startSec = Math.min(clip.bd() + 0.20, prevEndSec + 0.03);
            }
            long delayMs = Math.max(0L, Math.round(startSec * 1000.0));

            double nextStart = (i + 1 < validClips.size()) ? validClips.get(i + 1).bd() : -1;
            double slotDur = computeSlotDuration(startSec, Math.max(startSec + 0.2, clip.kt()), nextStart, gapSec, syncMode);
            double tempo = clip.postSpeed();
            double effectiveDur = (tempo > 0.05) ? (clip.clipDuration() / tempo) : clip.clipDuration();
            if (clip.clipDuration() > 0.05 && slotDur > 0.15) {
                if ("strict".equals(syncMode)) {
                    tempo = Math.max(0.5, Math.min(maxTempo, clip.clipDuration() / slotDur));
                } else if ("smart".equals(syncMode) && effectiveDur > slotDur) {
                    tempo = Math.max(0.5, Math.min(maxTempo, clip.clipDuration() / slotDur));
                }
            }
            double finalClipDur = (tempo > 0.05) ? (clip.clipDuration() / tempo) : clip.clipDuration();
            prevEndSec = startSec + finalClipDur;

            String outLabel = (validClips.size() == 1) ? finalPad : "[a" + i + "]";
            filter.append("[").append(i).append(":a]");
            if (Math.abs(tempo - 1.0) >= 0.03) {
                filter.append(String.format(Locale.ROOT, "atempo=%.3f,", tempo));
            }
            filter.append("adelay=").append(delayMs).append("|").append(delayMs).append(outLabel).append(";");
        }

        if (validClips.size() > 1) {
            for (int i = 0; i < validClips.size(); i++) {
                filter.append("[a").append(i).append("]");
            }
            filter.append("amix=inputs=").append(validClips.size()).append(":normalize=0").append(finalPad).append(";");
        }

        if (settings.isLoudnormEnabled()) {
            filter.append(finalPad).append("loudnorm=I=-16:TP=-1.5:LRA=11,aresample=44100[outa]");
        } else if (filter.charAt(filter.length() - 1) == ';') {
            filter.setLength(filter.length() - 1);
        }

        Path filterScript = segDir.resolve("filter_complex.txt");
        String filterGraph = filter.toString();
        Files.writeString(filterScript, filterGraph, StandardCharsets.UTF_8);

        if (filterGraph.length() < 12_000) {
            cmd.add("-filter_complex");
            cmd.add(filterGraph);
        } else {
            cmd.add("-/filter_complex");
            cmd.add(filterScript.toAbsolutePath().toString());
        }
        cmd.add("-map");
        cmd.add("[outa]");
        cmd.add(mergedVoice.toString());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("FFmpeg ghép voiceover lỗi: " + out);
        }
        return mergedVoice;
    }

    private static String resolveEffectiveEngine(String settingsEngine, VoiceCatalogService.VoicePreset preset, String voiceId) {
        if ("piper".equals(settingsEngine) || "piper".equals(preset.engine()) || isPiperVoiceRef(voiceId)) {
            return "piper";
        }
        if ("google_tts".equals(settingsEngine) || "google_tts".equals(preset.engine())) {
            return "google_tts";
        }
        return "edge_neural";
    }

    private static String extractLangFromVoice(String voiceOrLang, String presetLang) {
        if (voiceOrLang != null) {
            String v = voiceOrLang.trim();
            if (v.length() >= 2 && v.length() <= 5 && !v.contains("Neural")) {
                return v.toLowerCase(Locale.ROOT);
            }
            int dash = v.indexOf('-');
            if (dash > 0) {
                return v.substring(0, dash).toLowerCase(Locale.ROOT);
            }
        }
        return (presetLang != null && !presetLang.isBlank()) ? presetLang : "vi";
    }

    public static String applyPronunciationDict(String text, String dict) {
        if (text == null || dict == null || dict.isBlank()) return text;
        String result = text;
        for (String line : dict.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || !trimmed.contains("=")) continue;
            int eq = trimmed.indexOf('=');
            String key = trimmed.substring(0, eq).trim();
            String val = trimmed.substring(eq + 1).trim();
            if (!key.isEmpty() && !val.isEmpty()) {
                result = Pattern.compile(Pattern.quote(key), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                        .matcher(result)
                        .replaceAll(Matcher.quoteReplacement(val));
            }
        }
        return result;
    }

    private static double computeSlotDuration(double bd, double kt, double nextBd, double gapSec, String syncMode) {
        double subDur = (kt > bd) ? (kt - bd) : 0.0;
        if ("strict".equals(syncMode) && subDur > 0.1) {
            return subDur;
        }
        if (nextBd > bd) {
            return Math.max(0.2, (nextBd - bd) - gapSec);
        }
        return subDur;
    }

    private static double resolveEffectiveSpeed(Double speedOverride, double settingsSpeed,
                                                VoiceCatalogService.VoicePreset preset) {
        if (speedOverride != null) return speedOverride;
        if (Math.abs(settingsSpeed - 1.0) > 0.01) return settingsSpeed;
        return preset.defaultSpeed();
    }

    private double probeDurationSec(Path audioFile) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    props.getFfprobePath(), "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    audioFile.toString()
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.waitFor() == 0 && !out.isBlank()) {
                return Double.parseDouble(out.lines().findFirst().orElse("0").trim());
            }
        } catch (Exception ignored) {}
        try {
            ProcessBuilder pb = new ProcessBuilder(props.getFfmpegPath(), "-i", audioFile.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            Matcher m = Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(out);
            if (m.find()) {
                return Integer.parseInt(m.group(1)) * 3600.0
                        + Integer.parseInt(m.group(2)) * 60.0
                        + Double.parseDouble(m.group(3));
            }
        } catch (Exception ignored) {}
        return 0.0;
    }

    private Path resolvePiperExecutable() {
        List<String> candidates = new ArrayList<>();
        if (props.getPiperCmd() != null && !props.getPiperCmd().isBlank()) {
            candidates.add(props.getPiperCmd().trim());
        }
        if (props.getDataDir() != null && !props.getDataDir().isBlank()) {
            candidates.add(Paths.get(props.getDataDir(), "piper_venv", "Scripts", "piper.exe").toString());
            candidates.add(Paths.get(props.getDataDir(), "piper", "piper.exe").toString());
        }
        candidates.add("./du_lieu/piper_venv/Scripts/piper.exe");
        candidates.add("./du_lieu/piper/piper.exe");

        for (String c : candidates) {
            try {
                Path p = Paths.get(c).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) {
                    return p;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private String resolvePiperModelPath(String voiceIdOrPath) {
        String raw = voiceIdOrPath != null ? voiceIdOrPath.trim() : "";
        boolean explicitOnnx = !raw.isEmpty()
                && !raw.startsWith("piper:")
                && !"piper_local".equalsIgnoreCase(raw)
                && raw.toLowerCase(Locale.ROOT).endsWith(".onnx");
        if (explicitOnnx) {
            Path direct = Paths.get(raw);
            if (Files.isRegularFile(direct)) {
                return direct.toAbsolutePath().normalize().toString();
            }
            Path inModelDir = resolveInModelDirs(direct.getFileName().toString());
            if (inModelDir != null) {
                return inModelDir.toString();
            }
            throw new IllegalStateException("Không chạy được Piper TTS: không tìm thấy model " + raw);
        }

        if (raw.startsWith("piper:")) {
            String targetName = raw.substring("piper:".length()).trim();
            Path resolved = resolveInModelDirs(targetName);
            if (resolved != null) {
                return resolved.toString();
            }
            throw new IllegalStateException("Không chạy được Piper TTS: không tìm thấy model " + targetName);
        }

        // Auto-select first .onnx file when user switched engine to "piper" from another voice ID
        for (Path dir : piperModelSearchDirs()) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.list(dir)) {
                Optional<Path> first = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".onnx"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .findFirst();
                if (first.isPresent()) {
                    return first.get().toAbsolutePath().normalize().toString();
                }
            } catch (Exception ignored) {}
        }
        throw new IllegalStateException("Không chạy được Piper TTS: chưa tìm thấy file model .onnx trong du_lieu/giong_piper.");
    }

    private List<Path> piperModelSearchDirs() {
        List<Path> dirs = new ArrayList<>();
        if (props.getPiperModelDir() != null && !props.getPiperModelDir().isBlank()) {
            dirs.add(Paths.get(props.getPiperModelDir()).toAbsolutePath().normalize());
        }
        if (props.getDataDir() != null && !props.getDataDir().isBlank()) {
            dirs.add(Paths.get(props.getDataDir(), "giong_piper").toAbsolutePath().normalize());
        }
        dirs.add(Paths.get("./du_lieu/giong_piper").toAbsolutePath().normalize());
        return dirs;
    }

    private Path resolveInModelDirs(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        for (Path dir : piperModelSearchDirs()) {
            Path p = dir.resolve(fileName).normalize();
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private void synthesizeWithPiper(String text, String voiceIdOrPath, double speed, Path outWav) throws Exception {
        String modelPath = resolvePiperModelPath(voiceIdOrPath);
        Path piperExe = resolvePiperExecutable();
        String cmdExe = piperExe != null
                ? piperExe.toString()
                : (props.getPiperCmd() != null && !props.getPiperCmd().isBlank() ? props.getPiperCmd() : "piper");

        double clampedSpeed = Math.max(0.5, Math.min(2.0, speed));
        double lengthScale = Math.max(0.5, Math.min(2.0, 1.0 / clampedSpeed));

        Path tmpInput = Files.createTempFile("piper_in_", ".txt");
        try {
            Files.writeString(tmpInput, text + "\n", StandardCharsets.UTF_8);
            ProcessBuilder pb = new ProcessBuilder(
                    cmdExe,
                    "--model", modelPath,
                    "--length_scale", String.format(Locale.ROOT, "%.3f", lengthScale),
                    "--input_file", tmpInput.toAbsolutePath().toString(),
                    "--output_file", outWav.toAbsolutePath().toString()
            );
            if (piperExe != null && piperExe.getParent() != null) {
                pb.directory(piperExe.getParent().toFile());
            }
            pb.environment().put("PYTHONUTF8", "1");
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.redirectErrorStream(true);
            Process p;
            try {
                p = pb.start();
            } catch (Exception e) {
                throw new IllegalStateException("Không chạy được Piper TTS (" + cmdExe + "): " + e.getMessage(), e);
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            if (code != 0 || !Files.exists(outWav) || Files.size(outWav) <= 44) {
                throw new IllegalStateException("Không chạy được Piper TTS (mã " + code + "): " + out);
            }
            trimWavSilence(outWav);
            appLog.info("TTS", "Piper TTS tạo xong " + Files.size(outWav) + " bytes WAV (" + Paths.get(modelPath).getFileName() + ")");
        } finally {
            Files.deleteIfExists(tmpInput);
        }
    }

    private byte[] synthesizeWithGoogleTts(String text, String lang) throws Exception {
        List<String> chunks = splitTtsChunks(text, 180);
        if (chunks.isEmpty()) return new byte[0];
        String safeLang = (lang == null || lang.isBlank()) ? "vi" : lang.trim();
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        for (String chunk : chunks) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Đã dừng tạo lồng tiếng.");
            }
            String encoded = URLEncoder.encode(chunk, StandardCharsets.UTF_8);
            URI uri = URI.create(String.format(Locale.ROOT, GOOGLE_TTS_URL, safeLang, encoded));
            Exception lastErr = null;
            byte[] part = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    HttpRequest req = HttpRequest.newBuilder(uri)
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                            .timeout(Duration.ofSeconds(10))
                            .GET()
                            .build();
                    HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                    if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 200) {
                        part = resp.body();
                        break;
                    }
                    lastErr = new IllegalStateException("HTTP " + resp.statusCode());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ie;
                } catch (Exception e) {
                    lastErr = e;
                }
                Thread.sleep(200L * attempt);
            }
            if (part == null) {
                throw new IllegalStateException("Google TTS lỗi: " + (lastErr != null ? lastErr.getMessage() : "empty audio"), lastErr);
            }
            combined.writeBytes(part);
        }
        byte[] result = combined.toByteArray();
        appLog.info("TTS", "Google TTS tạo xong " + result.length + " bytes MP3 (lang=" + safeLang + ")");
        return result;
    }

    private static List<String> splitTtsChunks(String text, int maxLen) {
        String clean = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return List.of();
        if (clean.length() <= maxLen) return List.of(clean);

        List<String> out = new ArrayList<>();
        int start = 0;
        while (start < clean.length()) {
            int end = Math.min(clean.length(), start + maxLen);
            if (end < clean.length()) {
                int split = -1;
                for (int i = end; i > start + 20; i--) {
                    char c = clean.charAt(i - 1);
                    if (c == '.' || c == ',' || c == ';' || c == '?' || c == '!' || c == '…') {
                        split = i;
                        break;
                    }
                }
                if (split < 0) {
                    for (int i = end; i > start + 20; i--) {
                        if (clean.charAt(i - 1) == ' ') {
                            split = i - 1;
                            break;
                        }
                    }
                }
                if (split > start) end = split;
            }
            String piece = clean.substring(start, end).trim();
            if (!piece.isEmpty()) out.add(piece);
            start = end;
            while (start < clean.length() && clean.charAt(start) == ' ') start++;
        }
        return out;
    }

    private static String shortSha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    /**
     * Pure Java 17 WebSocket client for Microsoft Edge Neural TTS using hedged parallel wave attempts
     * and automatic Google TTS fallback so Bing TCP resets cannot stall exports.
     */
    private byte[] synthesizeWithEdgeNeural(String text, String voice, double speed, int pitchHz) throws Exception {
        final int totalWaves = 3;
        final int hedgeWidth = 3;
        Exception lastEx = null;

        for (int wave = 1; wave <= totalWaves; wave++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Đã dừng tạo lồng tiếng.");
            }
            AtomicBoolean waveCancelled = new AtomicBoolean(false);
            List<WebSocket> waveSockets = Collections.synchronizedList(new ArrayList<>());
            ExecutorCompletionService<byte[]> ecs = new ExecutorCompletionService<>(edgeHedgeExecutor);
            List<Future<byte[]>> waveFutures = new ArrayList<>(hedgeWidth);
            for (int k = 0; k < hedgeWidth; k++) {
                waveFutures.add(ecs.submit(() -> synthesizeWithEdgeNeuralOnce(
                        text, voice, speed, pitchHz, waveCancelled, waveSockets)));
            }

            try {
                for (int received = 0; received < hedgeWidth; received++) {
                    Future<byte[]> done = ecs.take();
                    try {
                        byte[] audio = done.get();
                        if (audio != null && audio.length > 0) {
                            return audio;
                        }
                    } catch (ExecutionException ee) {
                        if (isInterrupted(ee)) {
                            throw new InterruptedException("Đã dừng tạo lồng tiếng.");
                        }
                        lastEx = unwrapExecution(ee);
                    }
                }
            } catch (InterruptedException ie) {
                waveCancelled.set(true);
                abortSockets(waveSockets);
                for (Future<byte[]> f : waveFutures) f.cancel(true);
                Thread.currentThread().interrupt();
                throw ie;
            } finally {
                waveCancelled.set(true);
                for (Future<byte[]> f : waveFutures) {
                    if (!f.isDone()) f.cancel(true);
                }
                abortSockets(waveSockets);
            }

            if (wave < totalWaves) {
                String reason = (lastEx != null && lastEx.getMessage() != null)
                        ? lastEx.getMessage()
                        : (lastEx != null ? lastEx.getClass().getSimpleName() : "Connection reset");
                appLog.warn("TTS", "Edge Neural TTS đợt " + wave + "/" + totalWaves + " chưa ổn định (" + reason + "), đang thử lại...");
                Thread.sleep(150L + ThreadLocalRandom.current().nextLong(100, 180));
            }
        }

        String lang = extractLangFromVoice(voice, "vi");
        appLog.warn("TTS", "Edge Neural bị ngắt liên tiếp sau " + totalWaves + " đợt thử, tự động dùng Google TTS dự phòng cho câu này.");
        return synthesizeWithGoogleTts(text, lang);
    }

    private static void abortSockets(List<WebSocket> sockets) {
        synchronized (sockets) {
            for (WebSocket ws : sockets) {
                if (ws != null) {
                    try { ws.abort(); } catch (Exception ignored) {}
                }
            }
            sockets.clear();
        }
    }

    private static boolean isInterrupted(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof InterruptedException) return true;
        }
        return false;
    }

    private static Exception unwrapExecution(Exception e) {
        if (e instanceof ExecutionException ee && ee.getCause() instanceof Exception cause) {
            return cause;
        }
        return e;
    }

    private byte[] synthesizeWithEdgeNeuralOnce(String text, String voice, double speed, int pitchHz,
                                                AtomicBoolean cancelled, List<WebSocket> activeSockets) throws Exception {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Hedged attempt cancelled");
        }
        String reqId = UUID.randomUUID().toString().replace("-", "");
        double clampedSpeed = Math.max(0.5, Math.min(2.0, speed));
        int clampedPitch = Math.max(-25, Math.min(25, pitchHz));
        String ratePct = String.format(Locale.ROOT, "%+d%%", Math.round((clampedSpeed - 1.0) * 100));
        String pitchAttr = String.format(Locale.ROOT, "%+dHz", clampedPitch);
        String safeText = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String fullVoice = toFullEdgeVoiceName(voice);

        String wssUrl = EDGE_TTS_WSS_BASE
                + "&Sec-MS-GEC=" + EdgeTtsDrm.generateSecMsGecV2()
                + "&Sec-MS-GEC-Version=" + EdgeTtsDrm.SEC_MS_GEC_VERSION
                + "&ConnectionId=" + reqId;

        CompletableFuture<byte[]> done = new CompletableFuture<>();
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream();
        ByteArrayOutputStream binaryFrameBuf = new ByteArrayOutputStream();
        StringBuilder textFrameBuf = new StringBuilder();

        WebSocket ws = null;
        boolean normalClosed = false;
        try {
            ws = httpClient.newWebSocketBuilder()
                    .header("Pragma", "no-cache")
                    .header("Cache-Control", "no-cache")
                    .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                    .header("User-Agent", EdgeTtsDrm.USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cookie", "muid=" + EdgeTtsDrm.generateMuid() + ";")
                    .buildAsync(URI.create(wssUrl), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            textFrameBuf.append(data);
                            if (last) {
                                String msg = textFrameBuf.toString();
                                textFrameBuf.setLength(0);
                                if (msg.contains("Path:turn.end")) {
                                    done.complete(audioOut.toByteArray());
                                }
                            }
                            return WebSocket.Listener.super.onText(webSocket, data, last);
                        }

                        @Override
                        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                            byte[] chunk = new byte[data.remaining()];
                            data.get(chunk);
                            binaryFrameBuf.writeBytes(chunk);
                            if (last) {
                                byte[] arr = binaryFrameBuf.toByteArray();
                                binaryFrameBuf.reset();
                                // Edge TTS binary frame: 2-byte header length + header + MP3 payload
                                if (arr.length > 2) {
                                    int headerLen = ((arr[0] & 0xFF) << 8) | (arr[1] & 0xFF);
                                    int offset = 2 + headerLen;
                                    if (offset < arr.length) {
                                        audioOut.write(arr, offset, arr.length - offset);
                                    }
                                }
                            }
                            return WebSocket.Listener.super.onBinary(webSocket, data, last);
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            if (!done.isDone()) {
                                done.completeExceptionally(new IllegalStateException(
                                        "Kết nối Edge TTS bị đóng sớm (" + statusCode + "): " + reason));
                            }
                            return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
                        }

                        @Override
                        public void onError(WebSocket webSocket, Throwable error) {
                            done.completeExceptionally(error);
                        }
                    }).get(6, TimeUnit.SECONDS);

            activeSockets.add(ws);
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Hedged attempt cancelled");
            }

            String ts = EDGE_TS_FORMATTER.format(Instant.now());
            String configMsg = "X-Timestamp:" + ts + "\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n"
                    + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},"
                    + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n";
            ws.sendText(configMsg, true).get(4, TimeUnit.SECONDS);

            String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                    + "<voice name='" + fullVoice + "'><prosody pitch='" + pitchAttr + "' rate='" + ratePct + "' volume='+0%'>"
                    + safeText + "</prosody></voice></speak>";
            String ssmlMsg = "X-RequestId:" + reqId + "\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:" + ts + "\r\nPath:ssml\r\n\r\n" + ssml;
            ws.sendText(ssmlMsg, true).get(4, TimeUnit.SECONDS);

            long readTimeoutSec = Math.max(9L, Math.min(20L, 6L + safeText.length() / 15L));
            byte[] result = done.get(readTimeoutSec, TimeUnit.SECONDS);
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "ok");
                normalClosed = true;
            } catch (Exception ignored) {}
            if (result.length == 0) {
                throw new IllegalStateException("Edge Neural TTS trả về âm thanh rỗng cho câu: " + safeText);
            }
            if (!cancelled.get()) {
                appLog.info("TTS", "Edge Neural TTS tạo xong " + result.length + " bytes MP3 (" + voice + ", rate=" + ratePct + ", pitch=" + pitchAttr + ")");
            }
            return result;
        } finally {
            if (ws != null) {
                activeSockets.remove(ws);
                if (!normalClosed) {
                    try {
                        ws.abort();
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    /**
     * Trims leading and trailing dead silence from a 16-bit mono PCM WAV file so TTS speech starts on time.
     */
    public static void trimWavSilence(Path wavPath) {
        try {
            byte[] all = Files.readAllBytes(wavPath);
            if (all.length < 44
                    || !"RIFF".equals(new String(all, 0, 4, StandardCharsets.US_ASCII))
                    || !"WAVE".equals(new String(all, 8, 4, StandardCharsets.US_ASCII))) {
                return;
            }

            int pos = 12;
            int audioFormat = -1;
            int channels = -1;
            int sampleRate = -1;
            int bitsPerSample = -1;
            int dataStart = -1;
            int dataSize = 0;

            while (pos + 8 <= all.length) {
                String chunkId = new String(all, pos, 4, StandardCharsets.US_ASCII);
                int chunkLen = ByteBuffer.wrap(all, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (chunkLen < 0 || pos + 8 + chunkLen > all.length) break;
                if ("fmt ".equals(chunkId) && chunkLen >= 16) {
                    ByteBuffer fmt = ByteBuffer.wrap(all, pos + 8, 16).order(ByteOrder.LITTLE_ENDIAN);
                    audioFormat = fmt.getShort() & 0xFFFF;
                    channels = fmt.getShort() & 0xFFFF;
                    sampleRate = fmt.getInt();
                    fmt.getInt(); // byteRate
                    fmt.getShort(); // blockAlign
                    bitsPerSample = fmt.getShort() & 0xFFFF;
                } else if ("data".equals(chunkId)) {
                    dataStart = pos + 8;
                    dataSize = chunkLen;
                    break;
                }
                int paddedLen = (chunkLen & 1) == 1 ? chunkLen + 1 : chunkLen;
                pos += 8 + paddedLen;
            }

            if (audioFormat != 1 || channels != 1 || bitsPerSample != 16 || sampleRate <= 0 || dataStart < 0) {
                return;
            }
            int totalSamples = dataSize / 2;
            if (totalSamples <= (int) (sampleRate * 0.15)) {
                return;
            }

            int frameSamples = Math.max(1, sampleRate / 100);
            int totalFrames = (totalSamples + frameSamples - 1) / frameSamples;
            ByteBuffer pcm = ByteBuffer.wrap(all, dataStart, totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
            short[] samples = new short[totalSamples];
            for (int i = 0; i < totalSamples; i++) {
                samples[i] = pcm.getShort();
            }

            int firstActive = -1;
            int lastActive = -1;
            for (int f = 0; f < totalFrames; f++) {
                int s = f * frameSamples;
                int e = Math.min(totalSamples, s + frameSamples);
                double sumSq = 0.0;
                for (int i = s; i < e; i++) {
                    double v = samples[i] / 32768.0;
                    sumSq += v * v;
                }
                double rms = Math.sqrt(sumSq / Math.max(1, e - s));
                if (rms > 0.008) {
                    if (firstActive < 0) firstActive = f;
                    lastActive = f;
                }
            }
            if (firstActive < 0) {
                return;
            }

            int leadPad = (int) (sampleRate * 0.025);
            int trailPad = (int) (sampleRate * 0.040);
            int startSample = Math.max(0, firstActive * frameSamples - leadPad);
            int endSample = Math.min(totalSamples, (lastActive + 1) * frameSamples + trailPad);
            int trimmedSamples = endSample - startSample;
            if (trimmedSamples <= 0 || trimmedSamples >= totalSamples - (sampleRate / 20)) {
                return;
            }

            int trimmedDataBytes = trimmedSamples * 2;
            ByteBuffer out = ByteBuffer.allocate(44 + trimmedDataBytes).order(ByteOrder.LITTLE_ENDIAN);
            out.put("RIFF".getBytes(StandardCharsets.US_ASCII));
            out.putInt(36 + trimmedDataBytes);
            out.put("WAVE".getBytes(StandardCharsets.US_ASCII));
            out.put("fmt ".getBytes(StandardCharsets.US_ASCII));
            out.putInt(16);
            out.putShort((short) 1);
            out.putShort((short) 1);
            out.putInt(sampleRate);
            out.putInt(sampleRate * 2);
            out.putShort((short) 2);
            out.putShort((short) 16);
            out.put("data".getBytes(StandardCharsets.US_ASCII));
            out.putInt(trimmedDataBytes);
            for (int i = startSample; i < endSample; i++) {
                out.putShort(samples[i]);
            }
            Files.write(wavPath, out.array());
        } catch (Exception ignored) {
            // Keep original WAV unchanged if trimming fails
        }
    }
}
