package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SubtitleService {

    private static final Pattern SRT_TIME = Pattern.compile(
            "(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})");

    private final CineMacProperties props;
    private final ObjectMapper mapper;
    private final WhisperInProcessService whisperService;
    private final RapidOcrService rapidOcrService;
    private final AppLogService appLog;

    public SubtitleService(CineMacProperties props,
                           ObjectMapper mapper,
                           WhisperInProcessService whisperService,
                           RapidOcrService rapidOcrService,
                           AppLogService appLog) {
        this.props = props;
        this.mapper = mapper;
        this.whisperService = whisperService;
        this.rapidOcrService = rapidOcrService;
        this.appLog = appLog;
    }

    public List<SubtitleSegment> extractSubtitles(String jobId, Path videoPath, StudioSettings settings,
                                                  java.util.function.Consumer<String> log) throws Exception {
        return extractSubtitles(jobId, videoPath, settings, false, log);
    }

    public List<SubtitleSegment> extractSubtitles(String jobId, Path videoPath, StudioSettings settings,
                                                  boolean forceReextract,
                                                  java.util.function.Consumer<String> log) throws Exception {
        String mode = settings.getSubtitleMode() != null ? settings.getSubtitleMode() : "auto";
        if ("srt_only".equals(mode) || "srt_translated".equals(mode)) {
            throw new IllegalStateException("Chế độ " + mode + " yêu cầu đính kèm tệp .srt vào video trước khi chạy.");
        }
        final boolean kepV5 = "kep_v5".equals(mode);
        String modelTag = "rapid_ocr".equals(mode)
                ? "ocr"
                : WhisperInProcessService.sanitizeModelName(settings.getWhisperModel());
        Path cacheFile = Paths.get(props.getDataDir(), "bo_dem", jobId + "_" + mode + "_" + modelTag + "_v2.json");
        Files.createDirectories(cacheFile.getParent());
        if (!forceReextract && Files.exists(cacheFile)) {
            List<SubtitleSegment> cached = mapper.readValue(cacheFile.toFile(), new TypeReference<>() {});
            if (cached != null && !cached.isEmpty()) {
                String msg = "Đã tìm thấy cache phụ đề trong bo_dem/" + cacheFile.getFileName();
                log.accept(msg);
                appLog.info("Subtitle", msg);
                return cached;
            }
        }

        Path tempDir = Paths.get(props.getDataDir(), "tam", jobId);
        Files.createDirectories(tempDir);

        if ("rapid_ocr".equals(mode)) {
            List<SubtitleSegment> ocrSegs = rapidOcrService.extractHardsub(jobId, videoPath, settings, log);
            if (!ocrSegs.isEmpty()) {
                mapper.writeValue(cacheFile.toFile(), ocrSegs);
            }
            return ocrSegs;
        }

        if ("auto".equals(mode) || kepV5) {
            Path softSrt = tempDir.resolve("softsub.srt");
            if (hasStream(videoPath, "s")) {
                log.accept("Phát hiện phụ đề mềm, đang tách bằng FFmpeg...");
                runProcess(List.of(props.getFfmpegPath(), "-y", "-i", videoPath.toString(), "-map", "0:s:0", softSrt.toString()));
                if (Files.exists(softSrt) && Files.size(softSrt) > 0) {
                    List<SubtitleSegment> segs = parseSrt(Files.readString(softSrt, StandardCharsets.UTF_8));
                    if (!segs.isEmpty()) {
                        mapper.writeValue(cacheFile.toFile(), segs);
                        return segs;
                    }
                }
            }
        }

        if (!hasStream(videoPath, "a")) {
            throw new IllegalStateException("Video không có luồng âm thanh để nhận dạng Whisper. Hãy chọn chế độ RapidOCR (Hardsub) hoặc đính kèm file .srt.");
        }

        // In-process Whisper JNI (zero PATH) with speech-band denoising pre-filter
        String wavMsg = "Đang tách & lọc nhiễu âm thanh 16kHz WAV để nhận dạng Whisper JNI...";
        log.accept(wavMsg);
        appLog.info("Subtitle", wavMsg);
        Path wavPath = tempDir.resolve("audio_16k.wav");
        runProcess(List.of(
                props.getFfmpegPath(), "-y", "-i", videoPath.toString(),
                "-vn", "-af", "highpass=f=85,lowpass=f=7600,afftdn=nf=-25",
                "-acodec", "pcm_s16le", "-ar", "16000", "-ac", "1", wavPath.toString()
        ));

        StudioSettings whisperSettings = settings;
        if (kepV5) {
            // Kép v5: bật VAD cắt khoảng lặng trước khi đưa vào whisper-jni + bù chữ cứng bằng RapidOCR
            whisperSettings = mapper.convertValue(settings, StudioSettings.class);
            whisperSettings.setVadEnabled(true);
            String m = "Kép v5: Whisper BeamSearch+VAD (" + WhisperInProcessService.sanitizeModelName(settings.getWhisperModel())
                    + ") + Bù Chữ Cứng OCR";
            log.accept(m);
            appLog.info("Subtitle", m);
        }

        List<SubtitleSegment> segs = whisperService.transcribe(wavPath, whisperSettings, log);

        if (kepV5) {
            try {
                log.accept("Kép v5: đang quét chữ cứng RapidOCR để bù câu Whisper nghe sót...");
                List<SubtitleSegment> ocrSegs = rapidOcrService.extractHardsub(jobId, videoPath, settings, log);
                int before = segs.size();
                segs = mergeOcrIntoWhisper(segs, ocrSegs, settings.getSourceLang());
                int ocrCleanCount = (int) ocrSegs.stream()
                        .filter(o -> o != null && o.getChu() != null && !normalizeForCompare(o.getChu()).isEmpty())
                        .count();
                String m = (ocrCleanCount >= 6 && ocrCleanCount >= (int) Math.ceil(before * 0.45))
                        ? "Kép v5: Khóa mốc & chữ theo chữ cứng OCR (" + ocrSegs.size() + " dòng) + Whisper (" + before + " câu) → tổng " + segs.size() + " câu."
                        : "Kép v5: Whisper " + before + " câu + OCR bù thêm " + Math.max(0, segs.size() - before) + " câu → tổng " + segs.size() + " câu.";
                log.accept(m);
                appLog.info("Subtitle", m);
            } catch (Exception e) {
                appLog.warn("Subtitle", "Kép v5: bước bù OCR lỗi, giữ kết quả Whisper (" + e.getMessage() + ")");
            }
        }

        if (!segs.isEmpty()) {
            mapper.writeValue(cacheFile.toFile(), segs);
        }
        return segs;
    }

    public static List<SubtitleSegment> mergeOcrIntoWhisper(List<SubtitleSegment> whisper, List<SubtitleSegment> ocr) {
        return mergeOcrIntoWhisper(whisper, ocr, null);
    }

    /**
     * Gộp kết quả OCR chữ cứng vào danh sách Whisper: chỉ chèn thêm các câu OCR sạch mà Whisper
     * không có (thời gian không trùng và nội dung không giống câu Whisper lân cận).
     */
    public static List<SubtitleSegment> mergeOcrIntoWhisper(List<SubtitleSegment> whisper,
                                                            List<SubtitleSegment> ocr,
                                                            String sourceLang) {
        List<SubtitleSegment> base = new ArrayList<>(whisper != null ? whisper : List.of());
        if (ocr == null || ocr.isEmpty()) return base;
        boolean cjkMode = "zh".equalsIgnoreCase(sourceLang) || "ja".equalsIgnoreCase(sourceLang);

        List<SubtitleSegment> cleanOcr = new ArrayList<>();
        for (SubtitleSegment o : ocr) {
            if (o == null || o.getChu() == null) continue;
            String raw = o.getChu().trim();
            if (raw.contains("未经许可") || raw.contains("不得翻唱") || raw.contains("翻唱或使用")) continue;
            String on = normalizeForCompare(raw);
            double dur = o.getKt() - o.getBd();
            if (on.isEmpty() || dur < 0.35) continue;
            if (cjkMode) {
                int cjkCount = countCjkChars(raw);
                if (cjkCount == 0) continue;
                if (cjkCount == 1 && (dur < 0.45 || raw.length() > 3)) continue;
            } else if (on.length() < 2 || dur < 0.55) {
                continue;
            }
            cleanOcr.add(new SubtitleSegment(0, o.getBd(), o.getKt(), raw));
        }

        if (cleanOcr.size() >= 6 && (base.isEmpty() || cleanOcr.size() >= (int) Math.ceil(base.size() * 0.45))) {
            List<SubtitleSegment> result = new ArrayList<>(cleanOcr);
            for (SubtitleSegment w : base) {
                if (w == null || w.getChu() == null) continue;
                double wDur = Math.max(0.1, w.getKt() - w.getBd());
                String wn = normalizeForCompare(w.getChu());
                if (wn.isEmpty() || wDur < 0.4) continue;

                double ov = 0.0;
                boolean hasSimilarOcr = false;
                for (SubtitleSegment o : cleanOcr) {
                    ov += Math.max(0, Math.min(w.getKt(), o.getKt()) - Math.max(w.getBd(), o.getBd()));
                    if (!hasSimilarOcr && Math.abs(o.getBd() - w.getBd()) <= 12.0
                            && isTextRoughlySimilar(wn, normalizeForCompare(o.getChu()))) {
                        hasSimilarOcr = true;
                    }
                }
                if (ov / wDur < 0.25 && !hasSimilarOcr) {
                    result.add(new SubtitleSegment(0, w.getBd(), w.getKt(), w.getChu().trim()));
                }
            }
            return normalizeAndRenumber(result);
        }

        double[] origBd = new double[base.size()];
        double[] origKt = new double[base.size()];
        boolean[] snapped = new boolean[base.size()];
        for (int i = 0; i < base.size(); i++) {
            origBd[i] = base.get(i).getBd();
            origKt[i] = base.get(i).getKt();
        }
        List<SubtitleSegment> result = new ArrayList<>(base);
        for (SubtitleSegment o : cleanOcr) {
            String raw = o.getChu();
            String on = normalizeForCompare(raw);
            double dur = o.getKt() - o.getBd();
            if (on.length() < 2 || dur < 0.55) continue;
            if (cjkMode && countCjkChars(raw) < 2) continue;

            double overlap = 0;
            boolean similar = false;
            int matchedIdx = -1;
            double bestDist = Double.MAX_VALUE;
            for (int i = 0; i < base.size(); i++) {
                SubtitleSegment w = base.get(i);
                double ov = Math.max(0, Math.min(w.getKt(), o.getKt()) - Math.max(w.getBd(), o.getBd()));
                overlap += ov;
                String wn = normalizeForCompare(w.getChu());
                boolean textMatch = !wn.isEmpty() && (wn.equals(on) || (on.length() >= 3 && (wn.contains(on) || on.contains(wn))));
                double dist = Math.abs(w.getBd() - o.getBd());
                if (textMatch && (ov > 0 || dist <= 14.0) && dist < bestDist) {
                    similar = true;
                    matchedIdx = i;
                    bestDist = dist;
                }
            }
            if (matchedIdx >= 0) {
                SubtitleSegment matchedWhisper = base.get(matchedIdx);
                double wDur = matchedWhisper.getKt() - matchedWhisper.getBd();
                // Nếu Whisper bị lệch mốc (> 2.5s) hoặc kéo dài câu bất thường so với chữ cứng trên màn hình, khóa theo mốc OCR chuẩn
                if (bestDist > 2.5 || (wDur > dur * 1.5 && wDur - dur > 1.0)) {
                    matchedWhisper.setBd(o.getBd());
                    matchedWhisper.setKt(o.getKt());
                    snapped[matchedIdx] = true;
                }
                continue;
            }
            if (similar || overlap / dur >= 0.4) continue;
            result.add(new SubtitleSegment(0, o.getBd(), o.getKt(), raw));
        }
        // Giữ nguyên thứ tự các vế liên tiếp của Whisper nếu câu trước vừa được OCR kéo tiến lên phía trước
        for (int i = 0; i + 1 < base.size(); i++) {
            SubtitleSegment prev = base.get(i);
            SubtitleSegment cur = base.get(i + 1);
            if (!snapped[i + 1] && (origBd[i + 1] - origKt[i]) <= 1.0 && cur.getBd() < prev.getKt()) {
                double dur = Math.max(0.45, Math.min(1.8, origKt[i + 1] - origBd[i + 1]));
                cur.setBd(prev.getKt());
                if (cur.getKt() <= cur.getBd()) {
                    cur.setKt(cur.getBd() + dur);
                }
            }
        }
        return normalizeAndRenumber(result);
    }

    private static List<SubtitleSegment> normalizeAndRenumber(List<SubtitleSegment> result) {
        result.sort(java.util.Comparator.comparingDouble(SubtitleSegment::getBd));
        for (int i = 0; i < result.size(); i++) {
            SubtitleSegment cur = result.get(i);
            if (i + 1 < result.size()) {
                SubtitleSegment next = result.get(i + 1);
                if (cur.getKt() > next.getBd()) {
                    if (next.getBd() - cur.getBd() >= 0.35) {
                        cur.setKt(next.getBd());
                    } else {
                        cur.setKt(Math.max(cur.getBd() + 0.35, Math.min(cur.getKt(), next.getBd() + 0.35)));
                        next.setBd(cur.getKt());
                        if (next.getKt() <= next.getBd()) {
                            next.setKt(next.getBd() + 0.35);
                        }
                    }
                }
            }
            cur.setIndex(i + 1);
        }
        return result;
    }

    private static boolean isTextRoughlySimilar(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        int minLen = Math.min(a.length(), b.length());
        if (minLen >= 2 && (a.contains(b) || b.contains(a))) return true;
        if (a.length() >= 3 && b.length() >= 3) {
            java.util.Set<Character> setA = new java.util.HashSet<>();
            for (int i = 0; i < a.length(); i++) setA.add(a.charAt(i));
            int shared = 0;
            for (int i = 0; i < b.length(); i++) {
                if (setA.contains(b.charAt(i))) shared++;
            }
            return (shared / (double) Math.max(a.length(), b.length())) >= 0.55;
        }
        return false;
    }

    private static int countCjkChars(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) n++;
        }
        return n;
    }

    private static String normalizeForCompare(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    public List<SubtitleSegment> parseSrt(String srtContent) {
        List<SubtitleSegment> result = new ArrayList<>();
        if (srtContent == null || srtContent.isBlank()) return result;
        String normalized = srtContent.replace("\uFEFF", "").replace("\r\n", "\n").replace("\r", "\n");
        String[] blocks = normalized.split("\n\\s*\n+");
        int idx = 1;
        for (String block : blocks) {
            String[] lines = block.trim().split("\n");
            if (lines.length < 2) continue;
            int timeLineIdx = -1;
            Matcher m = null;
            for (int i = 0; i < Math.min(2, lines.length); i++) {
                Matcher cand = SRT_TIME.matcher(lines[i].trim());
                if (cand.find()) {
                    m = cand;
                    timeLineIdx = i;
                    break;
                }
            }
            if (m == null) continue;
            double bd = toSeconds(m.group(1), m.group(2), m.group(3), m.group(4));
            double kt = toSeconds(m.group(5), m.group(6), m.group(7), m.group(8));
            StringBuilder text = new StringBuilder();
            for (int i = timeLineIdx + 1; i < lines.length; i++) {
                if (!text.isEmpty()) text.append(" ");
                text.append(lines[i].trim());
            }
            if (!text.isEmpty()) {
                result.add(new SubtitleSegment(idx++, bd, kt, text.toString()));
            }
        }
        return result;
    }

    public String toSrt(List<SubtitleSegment> segments, boolean useTranslated) {
        return toSrt(segments, useTranslated, false);
    }

    public String toSrt(List<SubtitleSegment> segments, boolean useTranslated, boolean keepRoleTags) {
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (SubtitleSegment s : segments) {
            String txt = useTranslated && s.getTranslated() != null && !s.getTranslated().isBlank()
                    ? s.getTranslated() : s.getChu();
            if (keepRoleTags && s.getRole() != null && !s.getRole().isBlank()
                    && !"Narrator".equalsIgnoreCase(s.getRole())) {
                String g = (s.getGender() != null && !s.getGender().isBlank())
                        ? ("M".equalsIgnoreCase(s.getGender()) ? " | Nam" : " | Nữ") : "";
                txt = "[NV: " + s.getRole() + g + "] " + txt;
            }
            sb.append(i++).append("\n")
              .append(formatSrtTime(s.getBd())).append(" --> ").append(formatSrtTime(s.getKt())).append("\n")
              .append(txt).append("\n\n");
        }
        return sb.toString();
    }

    private boolean hasStream(Path videoPath, String streamType) {
        try {
            String out = runProcess(List.of(
                    props.getFfprobePath(), "-v", "quiet",
                    "-print_format", "json", "-show_streams", "-select_streams", streamType,
                    videoPath.toString()
            ));
            JsonNode root = mapper.readTree(out);
            return root.path("streams").isArray() && root.path("streams").size() > 0;
        } catch (Exception e) {
            try {
                ProcessBuilder pb = new ProcessBuilder(props.getFfmpegPath(), "-i", videoPath.toString());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor();
                String needle = switch (streamType) {
                    case "a" -> "Audio:";
                    case "v" -> "Video:";
                    case "s" -> "Subtitle:";
                    default -> "Stream #";
                };
                return out.contains(needle);
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    private String runProcess(List<String> cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Lệnh thất bại (" + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
        return output;
    }

    private double toSeconds(String h, String m, String s, String ms) {
        return Integer.parseInt(h) * 3600.0 + Integer.parseInt(m) * 60.0
                + Integer.parseInt(s) + Integer.parseInt(ms) / 1000.0;
    }

    private String formatSrtTime(double sec) {
        long totalMs = Math.max(0, Math.round(sec * 1000));
        long h = totalMs / 3600000;
        long m = (totalMs % 3600000) / 60000;
        long s = (totalMs % 60000) / 1000;
        long ms = totalMs % 1000;
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d", h, m, s, ms);
    }
}
