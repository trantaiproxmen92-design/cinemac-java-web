package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * FFmpeg post-processing & export service:
 * - Audio ducking (lowers original audio when TTS voiceover speaks)
 * - Optional blur box to cover hardcoded original subtitles
 * - Subtitle burn-in (.srt)
 */
@Service
public class VideoRenderService {

    private final CineMacProperties props;
    private final SubtitleService subtitleService;
    private final AppLogService appLog;

    public VideoRenderService(CineMacProperties props, SubtitleService subtitleService, AppLogService appLog) {
        this.props = props;
        this.subtitleService = subtitleService;
        this.appLog = appLog;
    }

    public Path renderVideo(String jobId, Path inputVideo, List<SubtitleSegment> segments,
                            Path voiceoverTrack, StudioSettings settings,
                            java.util.function.Consumer<String> log) throws Exception {
        Path outDir = Paths.get(props.getDataDir(), "xuat");
        Files.createDirectories(outDir);
        Path outputMp4 = outDir.resolve(jobId + "_dubbed.mp4");

        Path tempDir = Paths.get(props.getDataDir(), "tam", jobId);
        Files.createDirectories(tempDir);
        Path srtFile = tempDir.resolve("translated.srt");
        Files.writeString(srtFile, subtitleService.toSrt(segments, true), StandardCharsets.UTF_8);

        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-y");
        cmd.add("-i");
        cmd.add(inputVideo.toString());

        boolean hasVoice = voiceoverTrack != null && Files.exists(voiceoverTrack);
        if (hasVoice) {
            cmd.add("-i");
            cmd.add(voiceoverTrack.toString());
        }

        // Video filter: optional blur box + burn-in SRT
        List<String> vFilters = new ArrayList<>();
        if (settings.isBlurEnabled()) {
            // Simple delogo/boxblur region using percentage coordinates
            String blurExpr = String.format(
                    "split[main][tmp];[tmp]crop=iw*%d/100:ih*%d/100:iw*%d/100:ih*%d/100,boxblur=10:2[blurred];[main][blurred]overlay=W*%d/100:H*%d/100",
                    settings.getBlurW(), settings.getBlurH(), settings.getBlurX(), settings.getBlurY(),
                    settings.getBlurX(), settings.getBlurY());
            vFilters.add(blurExpr);
        }
        if (settings.isBurnSubtitles()) {
            String escapedSrt = srtFile.toAbsolutePath().toString()
                    .replace("\\", "/")
                    .replace(":", "\\:");
            vFilters.add("subtitles='" + escapedSrt + "':force_style='FontName=" + settings.getFontName()
                    + ",FontSize=" + Math.max(16, settings.getFontSize() / 2) + "'");
        }

        StringBuilder filterComplex = new StringBuilder();
        String vOutMap = "0:v";
        if (!vFilters.isEmpty()) {
            filterComplex.append("[0:v]").append(String.join(",", vFilters)).append("[vout];");
            vOutMap = "[vout]";
        }

        String aOutMap = "0:a?";
        if (hasVoice) {
            double origVol = Math.max(0.0, settings.getOriginalVolume() / 100.0);
            if (settings.isDuckingEnabled()) {
                filterComplex.append("[0:a]volume=").append(origVol).append("[orig];")
                        .append("[1:a]asplit=2[vo1][vo2];")
                        .append("[orig][vo1]sidechaincompress=threshold=0.02:ratio=6:attack=50:release=300[ducked];")
                        .append("[ducked][vo2]amix=inputs=2:duration=first:normalize=0[aout]");
            } else {
                filterComplex.append("[0:a]volume=").append(origVol).append("[orig];")
                        .append("[orig][1:a]amix=inputs=2:duration=first:normalize=0[aout]");
            }
            aOutMap = "[aout]";
        }

        if (!filterComplex.isEmpty()) {
            String fc = filterComplex.toString();
            if (fc.endsWith(";")) fc = fc.substring(0, fc.length() - 1);
            cmd.add("-filter_complex");
            cmd.add(fc);
        }

        cmd.add("-map");
        cmd.add(vOutMap);
        cmd.add("-map");
        cmd.add(aOutMap);
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("fast");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add(outputMp4.toString());

        String msg = "Đang xuất video hậu kỳ bằng FFmpeg -> " + outputMp4.getFileName();
        log.accept(msg);
        appLog.info("Render", msg);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("FFmpeg xuất video lỗi:\n" + out);
        }
        return outputMp4;
    }
}
