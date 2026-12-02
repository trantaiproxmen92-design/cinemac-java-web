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
        Path cacheFile = Paths.get(props.getDataDir(), "bo_dem", jobId + ".json");
        Files.createDirectories(cacheFile.getParent());
        if (Files.exists(cacheFile)) {
            String msg = "Đã tìm thấy cache phụ đề trong bo_dem/" + jobId + ".json";
            log.accept(msg);
            appLog.info("Subtitle", msg);
            return mapper.readValue(cacheFile.toFile(), new TypeReference<>() {});
        }

        String mode = settings.getSubtitleMode() != null ? settings.getSubtitleMode() : "auto";
        Path tempDir = Paths.get(props.getDataDir(), "tam", jobId);
        Files.createDirectories(tempDir);

        if ("rapid_ocr".equals(mode)) {
            List<SubtitleSegment> ocrSegs = rapidOcrService.extractHardsub(jobId, videoPath, settings, log);
            mapper.writeValue(cacheFile.toFile(), ocrSegs);
            return ocrSegs;
        }

        if ("auto".equals(mode)) {
            Path softSrt = tempDir.resolve("softsub.srt");
            if (hasSubtitleStream(videoPath)) {
                log.accept("Phát hiện phụ đề mềm, đang tách bằng FFmpeg...");
                runProcess(List.of(props.getFfmpegPath(), "-y", "-i", videoPath.toString(), "-map", "0:s:0", softSrt.toString()));
                if (Files.exists(softSrt) && Files.size(softSrt) > 0) {
                    List<SubtitleSegment> segs = parseSrt(Files.readString(softSrt, StandardCharsets.UTF_8));
                    mapper.writeValue(cacheFile.toFile(), segs);
                    return segs;
                }
            }
        }

        // In-process Whisper JNI (zero PATH)
        String wavMsg = "Đang tách âm thanh 16kHz WAV để nhận dạng giọng nói bằng Whisper JNI...";
        log.accept(wavMsg);
        appLog.info("Subtitle", wavMsg);
        Path wavPath = tempDir.resolve("audio_16k.wav");
        runProcess(List.of(
                props.getFfmpegPath(), "-y", "-i", videoPath.toString(),
                "-vn", "-acodec", "pcm_s16le", "-ar", "16000", "-ac", "1", wavPath.toString()
        ));

        List<SubtitleSegment> segs = whisperService.transcribe(wavPath, settings, log);
        mapper.writeValue(cacheFile.toFile(), segs);
        return segs;
    }

    public List<SubtitleSegment> parseSrt(String srtContent) {
        List<SubtitleSegment> result = new ArrayList<>();
        String[] blocks = srtContent.replace("\r\n", "\n").split("\n\n+");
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
        StringBuilder sb = new StringBuilder();
        int i = 1;
        for (SubtitleSegment s : segments) {
            String txt = useTranslated && s.getTranslated() != null && !s.getTranslated().isBlank()
                    ? s.getTranslated() : s.getChu();
            sb.append(i++).append("\n")
              .append(formatSrtTime(s.getBd())).append(" --> ").append(formatSrtTime(s.getKt())).append("\n")
              .append(txt).append("\n\n");
        }
        return sb.toString();
    }

    private boolean hasSubtitleStream(Path videoPath) {
        try {
            String out = runProcess(List.of(
                    props.getFfprobePath(), "-v", "quiet",
                    "-print_format", "json", "-show_streams", "-select_streams", "s",
                    videoPath.toString()
            ));
            JsonNode root = mapper.readTree(out);
            return root.path("streams").isArray() && root.path("streams").size() > 0;
        } catch (Exception e) {
            return false;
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
