package com.cinemac.service;

import com.benjaminwan.ocrlibrary.OcrResult;
import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import io.github.mymonstercat.Model;
import io.github.mymonstercat.ocr.InferenceEngine;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * In-process RapidOCR ONNX service (zero PATH dependency).
 * Mirrors CineMac's bundled rapidocr_onnxruntime for extracting hardcoded subtitles (hardsub).
 */
@Service
public class RapidOcrService {

    private final CineMacProperties props;
    private final AppLogService appLog;
    private volatile InferenceEngine engine;
    private final Object engineLock = new Object();

    public RapidOcrService(CineMacProperties props, AppLogService appLog) {
        this.props = props;
        this.appLog = appLog;
    }

    public List<SubtitleSegment> extractHardsub(String jobId, Path videoPath, StudioSettings settings,
                                                Consumer<String> log) throws Exception {
        double fps = settings.getOcrFps() > 0 ? settings.getOcrFps() : 2.0;
        Path framesDir = Paths.get(props.getDataDir(), "tam", jobId, "ocr_frames");
        cleanupDir(framesDir);
        Files.createDirectories(framesDir);

        int x;
        int w;
        if (settings.isBlurEnabled() && settings.getBlurW() >= 45) {
            x = Math.max(0, Math.min(99, settings.getBlurX()));
            w = Math.max(1, Math.min(100 - x, settings.getBlurW()));
        } else {
            x = 4;
            w = 92;
        }

        int h;
        int y;
        if (settings.isBlurEnabled() && settings.getBlurH() > 0) {
            int rawY = Math.max(0, Math.min(99, settings.getBlurY()));
            int rawH = Math.max(1, Math.min(100 - rawY, settings.getBlurH()));
            // Ensure thin blur bars (e.g. 5%) get padded slightly so OCR captures tall or 2-line hardsubs cleanly
            h = Math.max(rawH, Math.min(100, 14));
            y = Math.max(0, Math.min(100 - h, rawY - (h - rawH) / 2));
        } else {
            int centerY = (settings.getBlurY() >= 55 && settings.getBlurY() <= 92)
                    ? (settings.getBlurY() + Math.max(0, settings.getBlurH()) / 2)
                    : 82;
            h = 18;
            y = Math.max(0, Math.min(100 - h, centerY - h / 2));
        }

        String vf = String.format(Locale.ROOT,
                "fps=%.2f,crop=iw*%d/100:ih*%d/100:iw*%d/100:ih*%d/100", fps, w, h, x, y);

        String msg1 = String.format(Locale.ROOT, "RapidOCR: đang trích khung hình vùng sub (%.1f fps)...", fps);
        log.accept(msg1);
        appLog.info("OCR", msg1);
        Path pattern = framesDir.resolve("frame_%06d.jpg");
        runProcess(List.of(
                props.getFfmpegPath(), "-y", "-i", videoPath.toString(),
                "-vf", vf, "-q:v", "3", pattern.toString()
        ));

        List<Path> frames;
        try (Stream<Path> s = Files.list(framesDir)) {
            frames = s.filter(p -> p.getFileName().toString().endsWith(".jpg"))
                      .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                      .toList();
        }

        if (frames.isEmpty()) {
            return List.of();
        }

        log.accept("RapidOCR ONNX: đang quét chữ cứng trên " + frames.size() + " khung hình...");
        List<SubtitleSegment> segments = new ArrayList<>();
        String currentText = "";
        double currentStart = 0;
        double frameStep = 1.0 / fps;
        int idx = 1;

        try {
            for (int i = 0; i < frames.size(); i++) {
                String text = cleanOcrText(recognizeImage(frames.get(i)));
                double t = i * frameStep;

                if (text.isEmpty()) {
                    if (!currentText.isEmpty()) {
                        if (t - currentStart >= 0.3) {
                            segments.add(new SubtitleSegment(idx++, currentStart, t, currentText));
                        }
                        currentText = "";
                    }
                } else if (currentText.isEmpty()) {
                    currentText = text;
                    currentStart = t;
                } else if (similarity(currentText, text) >= 0.80) {
                    if (text.length() > currentText.length()) {
                        currentText = text;
                    }
                } else {
                    if (t - currentStart >= 0.3) {
                        segments.add(new SubtitleSegment(idx++, currentStart, t, currentText));
                    }
                    currentText = text;
                    currentStart = t;
                }

                if ((i + 1) % 50 == 0 || i == frames.size() - 1) {
                    String prog = "RapidOCR đã quét: " + (i + 1) + "/" + frames.size() + " khung hình";
                    log.accept(prog);
                    appLog.info("OCR", prog);
                }
            }

            if (!currentText.isEmpty()) {
                double end = frames.size() * frameStep;
                if (end - currentStart >= 0.3) {
                    segments.add(new SubtitleSegment(idx, currentStart, end, currentText));
                }
            }
        } finally {
            cleanupDir(framesDir);
        }

        return segments;
    }

    public String recognizeImage(Path imagePath) {
        InferenceEngine eng = getEngine();
        OcrResult result = eng.runOcr(imagePath.toAbsolutePath().toString());
        return result != null && result.getStrRes() != null ? result.getStrRes().trim() : "";
    }

    private InferenceEngine getEngine() {
        if (engine == null) {
            synchronized (engineLock) {
                if (engine == null) {
                    engine = InferenceEngine.getInstance(Model.ONNX_PPOCR_V4);
                }
            }
        }
        return engine;
    }

    private void runProcess(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("FFmpeg tách khung hình OCR lỗi:\n" + output);
        }
    }

    private static void cleanupDir(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String cleanOcrText(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("\\s+", " ").trim();
        if (cleaned.contains("未经许可") || cleaned.contains("不得翻唱") || cleaned.contains("翻唱或使用")) {
            return "";
        }
        return cleaned;
    }

    private static double similarity(String a, String b) {
        if (a.equals(b)) return 1.0;
        int maxLen = Math.max(a.length(), b.length());
        if (maxLen == 0) return 1.0;
        int dist = levenshtein(a, b);
        return 1.0 - (dist / (double) maxLen);
    }

    private static int levenshtein(String a, String b) {
        int[] dp = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) dp[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int prev = dp[0];
            dp[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int tmp = dp[j];
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                dp[j] = Math.min(Math.min(dp[j] + 1, dp[j - 1] + 1), prev + cost);
                prev = tmp;
            }
        }
        return dp[b.length()];
    }
}
