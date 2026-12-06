package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * FFmpeg post-processing & export service:
 * - Audio ducking (sidechaincompress) or full mute of original audio
 * - Optional blur box (boxblur or delogo) to cover hardcoded original subtitles
 * - Horizontal flip & output resolution scaling presets (1080p, 720p, 9:16 portrait)
 * - Styled ASS/SRT subtitle burn-in (colors, outline, background box, vertical position Y%)
 */
@Service
public class VideoRenderService {

    private final CineMacProperties props;
    private final SubtitleService subtitleService;
    private final AppLogService appLog;
    private final ObjectMapper mapper;
    private volatile Boolean nvencSupported;

    public VideoRenderService(CineMacProperties props, SubtitleService subtitleService,
                              AppLogService appLog, ObjectMapper mapper) {
        this.props = props;
        this.subtitleService = subtitleService;
        this.appLog = appLog;
        this.mapper = mapper;
    }

    public Path renderVideo(String jobId, Path inputVideo, List<SubtitleSegment> segments,
                            Path voiceoverTrack, StudioSettings settings,
                            java.util.function.Consumer<String> log) throws Exception {
        Path outDir = Paths.get(props.getDataDir(), "xuat");
        Files.createDirectories(outDir);
        Path outputMp4 = outDir.resolve(jobId + "_dubbed.mp4");

        Path tempDir = Paths.get(props.getDataDir(), "tam", jobId);
        Files.createDirectories(tempDir);
        List<SubtitleSegment> renderSegs = segments != null ? segments : List.of();
        if (Math.abs(settings.getSubDelaySec()) >= 0.01 && !renderSegs.isEmpty()) {
            double shift = settings.getSubDelaySec();
            List<SubtitleSegment> shifted = new ArrayList<>(renderSegs.size());
            for (SubtitleSegment s : renderSegs) {
                SubtitleSegment copy = new SubtitleSegment(
                        s.getIndex(),
                        Math.max(0.0, s.getBd() + shift),
                        Math.max(0.1, s.getKt() + shift),
                        s.getChu()
                );
                copy.setTranslated(s.getTranslated());
                copy.setRole(s.getRole());
                copy.setGender(s.getGender());
                shifted.add(copy);
            }
            renderSegs = shifted;
        }
        String srtContent = subtitleService.toSrt(renderSegs, true, false);
        Path srtFile = tempDir.resolve("translated.srt");
        Files.writeString(srtFile, srtContent, StandardCharsets.UTF_8);

        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-y");
        if (settings.isLoopVideoIfShort() && voiceoverTrack != null && Files.exists(voiceoverTrack)) {
            cmd.add("-stream_loop");
            cmd.add("-1");
        }
        if (settings.getTrimStartSec() > 0.05) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.2f", settings.getTrimStartSec()));
        }
        if (settings.getTrimEndSec() > settings.getTrimStartSec() + 0.2) {
            cmd.add("-to");
            cmd.add(String.format(Locale.ROOT, "%.2f", settings.getTrimEndSec()));
        }
        cmd.add("-i");
        cmd.add(inputVideo.toString());

        int nextInputIdx = 1;
        boolean hasVoice = voiceoverTrack != null && Files.exists(voiceoverTrack);
        int voiceIdx = -1;
        if (hasVoice) {
            voiceIdx = nextInputIdx++;
            cmd.add("-i");
            cmd.add(voiceoverTrack.toString());
        }

        Path bgmFile = existingRegularPath(settings.getBgmPath());
        int bgmIdx = -1;
        if (bgmFile != null) {
            bgmIdx = nextInputIdx++;
            if (settings.isBgmLoop()) {
                cmd.add("-stream_loop");
                cmd.add("-1");
            }
            cmd.add("-i");
            cmd.add(bgmFile.toString());
        }

        Path frameFile = settings.isFrameEnabled() ? existingRegularPath(settings.getFramePath()) : null;
        int frameIdx = -1;
        if (frameFile != null) {
            frameIdx = nextInputIdx++;
            cmd.add("-i");
            cmd.add(frameFile.toString());
        }

        Path logoFile = settings.isLogoEnabled() ? existingRegularPath(settings.getLogoPath()) : null;
        int logoIdx = -1;
        if (logoFile != null) {
            logoIdx = nextInputIdx++;
            cmd.add("-i");
            cmd.add(logoFile.toString());
        }

        boolean inputHasAudio = hasAudioStream(inputVideo);
        int[] dims = probeVideoDimensions(inputVideo);
        double videoDur = probeVideoDurationSec(inputVideo);

        boolean antiAll = settings.isAntiCopyAll();
        boolean antiMicro = antiAll || settings.isAntiCopyMicroShift();
        boolean antiGrain = antiAll || settings.isAntiCopyGrain();
        boolean antiColor = antiAll || settings.isAntiCopyColorShift();
        boolean antiAudio = antiAll || settings.isAntiCopyAudioMod();
        boolean antiGop = antiAll || settings.isAntiCopyGop();
        boolean antiOverscan = antiAll || settings.isAntiCopyOverscan();

        // Linear video filters before overlays
        List<String> vFilters = new ArrayList<>();
        if (settings.isFlipHorizontal()) {
            vFilters.add("hflip");
        }
        if (settings.getZoomPercent() > 100) {
            double z = Math.max(1.0, Math.min(1.5, settings.getZoomPercent() / 100.0));
            vFilters.add(String.format(Locale.ROOT,
                    "scale=trunc(iw*%.3f/2)*2:trunc(ih*%.3f/2)*2:flags=lanczos,crop=trunc(iw/%.3f/2)*2:trunc(ih/%.3f/2)*2",
                    z, z, z, z));
        }
        if (Math.abs(settings.getRotateDeg()) >= 0.05) {
            double rad = Math.toRadians(Math.max(-5.0, Math.min(5.0, settings.getRotateDeg())));
            vFilters.add(String.format(Locale.ROOT, "rotate=%.5f:fillcolor=black", rad));
        }
        if (antiMicro) {
            vFilters.add("crop=iw-2:ih-2:1:1,scale=iw+2:ih+2:flags=lanczos");
        }
        if (antiOverscan) {
            vFilters.add("scale=trunc(iw*1.02/2)*2:trunc(ih*1.02/2)*2:flags=lanczos,crop=trunc(iw/1.02/2)*2:trunc(ih/1.02/2)*2");
        }
        if (antiGrain) {
            vFilters.add("noise=alls=3:allf=t+u");
        }
        if (antiColor || settings.getBrightness() != 0 || settings.getContrast() != 100 || settings.getSaturation() != 100) {
            double br = Math.max(-0.3, Math.min(0.3, settings.getBrightness() / 100.0)) + (antiColor ? 0.012 : 0.0);
            double ct = Math.max(0.7, Math.min(1.5, settings.getContrast() / 100.0)) + (antiColor ? 0.02 : 0.0);
            double sat = Math.max(0.6, Math.min(1.6, settings.getSaturation() / 100.0)) + (antiColor ? 0.03 : 0.0);
            double gam = antiColor ? 1.01 : 1.0;
            vFilters.add(String.format(Locale.ROOT,
                    "eq=brightness=%.3f:contrast=%.3f:saturation=%.3f:gamma=%.3f",
                    br, ct, sat, gam));
        }

        String ce = settings.getColorEffect() != null ? settings.getColorEffect().trim().toLowerCase(Locale.ROOT) : "none";
        if ("vignette".equals(ce)) {
            vFilters.add("vignette=PI/5");
        } else if ("sharpen".equals(ce)) {
            vFilters.add("unsharp=5:5:0.8:5:5:0.0");
        } else if ("vintage".equals(ce)) {
            vFilters.add("colorchannelmixer=.393:.769:.189:0:.349:.686:.168:0:.272:.534:.131");
        } else if ("soft_blur".equals(ce)) {
            vFilters.add("gblur=sigma=0.65");
        }

        if (settings.isBlurEnabled()) {
            boolean appliedDelogo = false;
            if ("delogo".equalsIgnoreCase(settings.getBlurMode())) {
                if (dims != null && dims[0] >= 8 && dims[1] >= 8) {
                    int vw = dims[0];
                    int vh = dims[1];
                    int px = Math.max(1, Math.min(vw - 3, (int) Math.round(vw * (settings.getBlurX() / 100.0))));
                    int py = Math.max(1, Math.min(vh - 3, (int) Math.round(vh * (settings.getBlurY() / 100.0))));
                    int pw = Math.max(2, Math.min(vw - px - 1, (int) Math.round(vw * (settings.getBlurW() / 100.0))));
                    int ph = Math.max(2, Math.min(vh - py - 1, (int) Math.round(vh * (settings.getBlurH() / 100.0))));
                    vFilters.add(String.format(Locale.ROOT,
                            "delogo=x=%d:y=%d:w=%d:h=%d:show=0",
                            px, py, pw, ph));
                    appliedDelogo = true;
                }
            }
            if (!appliedDelogo) {
                int x = Math.max(0, Math.min(99, settings.getBlurX()));
                int y = Math.max(0, Math.min(99, settings.getBlurY()));
                int w = Math.max(1, Math.min(100 - x, settings.getBlurW()));
                int h = Math.max(1, Math.min(100 - y, settings.getBlurH()));
                int rad = Math.max(4, Math.min(50, settings.getBlurStrength()));
                String blurExpr = String.format(Locale.ROOT,
                        "split[main][tmp];[tmp]crop=iw*%d/100:ih*%d/100:iw*%d/100:ih*%d/100,"
                                + "boxblur=lr='max(1,min(%d,floor(min(w,h)/2)-1))':lp=2:cr='max(1,min(%d,floor(min(cw,ch)/2)-1))':cp=2[blurred];"
                                + "[main][blurred]overlay=W*%d/100:H*%d/100",
                        w, h, x, y, rad, rad, x, y);
                vFilters.add(blurExpr);
            }
        }

        String preset = settings.getOutputPreset() != null ? settings.getOutputPreset() : "original";
        int effWidth = dims != null ? dims[0] : 1280;
        if ("1080p".equals(preset)) {
            vFilters.add("scale=-2:1080");
            if (dims != null && dims[1] > 0) effWidth = (int) Math.round(dims[0] * (1080.0 / dims[1]));
        } else if ("2k".equals(preset)) {
            vFilters.add("scale=-2:1440");
            if (dims != null && dims[1] > 0) effWidth = (int) Math.round(dims[0] * (1440.0 / dims[1]));
        } else if ("4k".equals(preset)) {
            vFilters.add("scale=-2:2160");
            if (dims != null && dims[1] > 0) effWidth = (int) Math.round(dims[0] * (2160.0 / dims[1]));
        } else if ("720p".equals(preset)) {
            vFilters.add("scale=-2:720");
            if (dims != null && dims[1] > 0) effWidth = (int) Math.round(dims[0] * (720.0 / dims[1]));
        } else if ("portrait_9_16".equals(preset)) {
            vFilters.add("scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920:(ow-iw)/2:(oh-ih)/2");
            effWidth = 1080;
        }
        if (settings.getOutputFps() > 0) {
            vFilters.add("fps=" + Math.max(15, Math.min(120, settings.getOutputFps())));
        }

        StringBuilder filterComplex = new StringBuilder();
        String curV = "0:v";
        if (!vFilters.isEmpty()) {
            filterComplex.append("[0:v]").append(String.join(",", vFilters)).append("[v_base];");
            curV = "[v_base]";
        }

        if (frameIdx >= 0) {
            String baseIn = curV.startsWith("[") ? curV : "[" + curV + "]";
            filterComplex.append("[").append(frameIdx).append(":v]").append(baseIn)
                    .append("scale2ref[frm_s][v_fbase];[v_fbase][frm_s]overlay=0:0[v_frm];");
            curV = "[v_frm]";
        }

        if (logoIdx >= 0) {
            int logoPx = Math.max(24, (int) Math.round(Math.max(320, effWidth) * (settings.getLogoSize() / 100.0)));
            int lx = Math.max(0, Math.min(90, settings.getLogoX()));
            int ly = Math.max(0, Math.min(90, settings.getLogoY()));
            double delay = Math.max(0.0, settings.getLogoDelaySec());
            String baseIn = curV.startsWith("[") ? curV : "[" + curV + "]";
            filterComplex.append("[").append(logoIdx).append(":v]scale=").append(logoPx).append(":-1[lg_s];")
                    .append(baseIn).append("[lg_s]overlay=W*").append(lx).append("/100:H*").append(ly).append("/100");
            if (delay > 0.01) {
                filterComplex.append(String.format(Locale.ROOT, ":enable='gte(t,%.2f)'", delay));
            }
            filterComplex.append("[v_lg];");
            curV = "[v_lg]";
        }

        List<String> vPost = new ArrayList<>();
        String fontArg = Files.exists(Paths.get("C:/Windows/Fonts/arial.ttf"))
                ? "fontfile='C\\:/Windows/Fonts/arial.ttf':" : "";

        if (settings.isStaticTextEnabled() && settings.getStaticText() != null && !settings.getStaticText().isBlank()) {
            String txt = escapeDrawtext(settings.getStaticText().trim());
            String col = normalizeCssHex(settings.getStaticTextColor(), "#FFFFFF");
            int stSize = Math.max(12, Math.min(80, settings.getStaticTextSize()));
            int stY = Math.max(2, Math.min(96, settings.getStaticTextY()));
            vPost.add(String.format(Locale.ROOT,
                    "drawtext=%stext='%s':fontcolor=%s:fontsize=%d:borderw=2:bordercolor=black@0.8:x='(w-tw)/2':y='h*%d/100'",
                    fontArg, txt, col, stSize, stY));
        }

        if (settings.isWatermarkEnabled() && settings.getWatermarkText() != null && !settings.getWatermarkText().isBlank()) {
            String txt = escapeDrawtext(settings.getWatermarkText().trim());
            String col = normalizeCssHex(settings.getWatermarkColor(), "#FFFFFF");
            String wmMode = settings.getWatermarkMode() != null ? settings.getWatermarkMode() : "bounce";
            String xy = switch (wmMode) {
                case "wave" -> "x='mod(t*80,w+tw)-tw':y='h*0.5+h*0.18*sin(t*1.5)'";
                case "corners" -> "x='if(lt(mod(floor(t/4),4),1),20,if(lt(mod(floor(t/4),4),2),w-tw-20,if(lt(mod(floor(t/4),4),3),w-tw-20,20)))':y='if(lt(mod(floor(t/4),4),1),20,if(lt(mod(floor(t/4),4),2),20,if(lt(mod(floor(t/4),4),3),h-th-20,h-th-20)))'";
                case "fixed" -> "x='w-tw-20':y='h*0.06'";
                default -> "x='abs(mod(t*70,(w-tw)*2)-(w-tw))':y='abs(mod(t*45,(h-th)*2)-(h-th))'";
            };
            vPost.add("drawtext=" + fontArg + "text='" + txt + "':fontcolor=" + col
                    + "@0.62:fontsize=20:borderw=1:bordercolor=black@0.65:" + xy);
        }

        if (settings.isBurnSubtitles() && segments != null && !segments.isEmpty() && !srtContent.isBlank()) {
            String escapedSrt = srtFile.toAbsolutePath().toString()
                    .replace("\\", "/")
                    .replace(":", "\\:")
                    .replace("'", "\\'");
            String safeFont = settings.getFontName() != null && !settings.getFontName().isBlank()
                    ? settings.getFontName().replace("'", "") : "Arial";
            String primaryAss = hexToAssColor(settings.getSubTextColor(), "&H00FFFFFF&");
            String outlineAss = hexToAssColor(settings.getSubOutlineColor(), "&H00000000&");
            int outlineW = Math.max(0, Math.min(8, settings.getSubOutlineWidth()));
            int posY = Math.max(10, Math.min(98, settings.getPosY()));
            int marginV = Math.max(8, (int) Math.round((100 - posY) * 2.8));

            int scaledPx = (int) Math.round(settings.getFontSize() * (Math.max(50, Math.min(200, settings.getSubScale())) / 100.0));
            StringBuilder style = new StringBuilder();
            style.append("FontName=").append(safeFont)
                 .append(",FontSize=").append(Math.max(12, scaledPx / 2))
                 .append(",PrimaryColour=").append(primaryAss)
                 .append(",OutlineColour=").append(outlineAss)
                 .append(",Outline=").append(outlineW)
                 .append(",MarginV=").append(marginV);
            if (settings.isSubGlowEnabled()) {
                style.append(",Shadow=").append(Math.max(1, Math.min(6, settings.getSubGlowRadius() / 12)));
            }
            if (settings.isSubBgBox()) {
                String bgHex = normalizeCssHex(settings.getSubBgColor(), "#000000").substring(1);
                int alphaByte = (int) Math.round(255 * (1.0 - Math.max(10, Math.min(100, settings.getSubBgOpacity())) / 100.0));
                String assBg = String.format(Locale.ROOT, "&H%02X%s%s%s&",
                        alphaByte, bgHex.substring(4, 6), bgHex.substring(2, 4), bgHex.substring(0, 2));
                style.append(",BorderStyle=3,BackColour=").append(assBg);
            }
            vPost.add("subtitles='" + escapedSrt + "':force_style='" + style + "'");
        }

        if (!vPost.isEmpty()) {
            String baseIn = curV.startsWith("[") ? curV : "[" + curV + "]";
            filterComplex.append(baseIn).append(String.join(",", vPost)).append("[vout];");
            curV = "[vout]";
        }
        String vOutMap = curV;

        // Audio filter graph: vocal separation + BGM mixing + ducking + Layer 4 audio mod
        boolean muteOrig = settings.isMuteOriginal();
        boolean hasOrigBed = inputHasAudio && !muteOrig;
        boolean hasBgm = bgmIdx >= 0;
        String origBedLabel = null;
        if (hasOrigBed) {
            List<String> origChain = new ArrayList<>();
            if (settings.isVocalRemoveEnabled()) {
                boolean aiDeep = "ai_deep".equalsIgnoreCase(settings.getVocalRemoveMode());
                if (aiDeep) {
                    origChain.add("aformat=channel_layouts=stereo,stereotools=mlev=0.05:slev=1.35,highpass=f=45,equalizer=f=1000:t=q:w=1.0:g=-9,equalizer=f=2600:t=q:w=1.2:g=-8");
                } else {
                    origChain.add("aformat=channel_layouts=stereo,stereotools=mlev=0.15:slev=1.25,highpass=f=45,equalizer=f=1200:t=q:w=1.2:g=-7,equalizer=f=2800:t=q:w=1.5:g=-6");
                }
                double sepVol = Math.max(0.0, settings.getBgAfterSepVolume() / 100.0);
                origChain.add(String.format(Locale.ROOT, "volume=%.3f", sepVol));
            } else {
                double origVol = Math.max(0.0, settings.getOriginalVolume() / 100.0);
                origChain.add(String.format(Locale.ROOT, "volume=%.3f", origVol));
            }
            filterComplex.append("[0:a]").append(String.join(",", origChain)).append("[origbed];");
            origBedLabel = "[origbed]";
        }

        String bgmBedLabel = null;
        if (hasBgm) {
            double bVol = Math.max(0.0, settings.getBgmVolume() / 100.0);
            List<String> bgmChain = new ArrayList<>();
            bgmChain.add(String.format(Locale.ROOT, "volume=%.3f", bVol));
            if (videoDur > 0.1) {
                bgmChain.add(String.format(Locale.ROOT, "atrim=0:%.3f,asetpts=PTS-STARTPTS", videoDur));
            }
            filterComplex.append("[").append(bgmIdx).append(":a]").append(String.join(",", bgmChain)).append("[bgmbed];");
            bgmBedLabel = "[bgmbed]";
        }

        String bgBedLabel = null;
        if (origBedLabel != null && bgmBedLabel != null) {
            filterComplex.append(origBedLabel).append(bgmBedLabel).append("amix=inputs=2:duration=first:normalize=0[bgbed];");
            bgBedLabel = "[bgbed]";
        } else if (origBedLabel != null) {
            bgBedLabel = origBedLabel;
        } else if (bgmBedLabel != null) {
            bgBedLabel = bgmBedLabel;
        }

        String aOutMap = null;
        if (hasVoice) {
            String vA = "[" + voiceIdx + ":a]";
            if (bgBedLabel != null) {
                if (settings.isDuckingEnabled()) {
                    double ratio = Math.max(2.0, Math.min(12.0, 1.0 + settings.getDuckingPercent() / 10.0));
                    filterComplex.append(vA).append("asplit=2[vo1][vo2];")
                            .append(bgBedLabel).append("[vo1]sidechaincompress=threshold=0.02:ratio=")
                            .append(String.format(Locale.ROOT, "%.1f", ratio))
                            .append(":attack=50:release=300[ducked];")
                            .append("[ducked][vo2]amix=inputs=2:duration=longest:normalize=0[amixout];");
                } else {
                    filterComplex.append(bgBedLabel).append(vA).append("amix=inputs=2:duration=longest:normalize=0[amixout];");
                }
                aOutMap = "[amixout]";
            } else {
                aOutMap = voiceIdx + ":a";
            }
        } else if (bgBedLabel != null) {
            aOutMap = bgBedLabel;
        }

        if (antiAudio && aOutMap != null) {
            String srcA = aOutMap.startsWith("[") ? aOutMap : "[" + aOutMap + "]";
            filterComplex.append(srcA).append("asetrate=44100*1.012,aresample=44100,atempo=0.9881[aout];");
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
        if (aOutMap != null) {
            cmd.add("-map");
            cmd.add(aOutMap);
            if ((hasVoice || hasBgm) && !hasOrigBed) {
                cmd.add("-shortest");
            }
        } else {
            cmd.add("-an");
        }

        boolean useNvenc = settings.isGpuEnabled() && hasNvenc();
        cmd.add("-c:v");
        if (useNvenc) {
            cmd.add("h264_nvenc");
            cmd.add("-preset");
            cmd.add("p4");
        } else {
            cmd.add("libx264");
            cmd.add("-pix_fmt");
            cmd.add("yuv420p");
            cmd.add("-preset");
            cmd.add("fast");
        }
        if (antiGop) {
            cmd.add("-g");
            cmd.add("48");
            cmd.add("-keyint_min");
            cmd.add("24");
            cmd.add("-sc_threshold");
            cmd.add("40");
        }
        if (aOutMap != null) {
            cmd.add("-c:a");
            cmd.add("aac");
        }
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(outputMp4.toString());

        String msg = "Đang xuất video hậu kỳ bằng FFmpeg (" + (useNvenc ? "GPU NVENC" : "CPU x264") + ") -> " + outputMp4.getFileName();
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

    private Path existingRegularPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        try {
            Path p = Paths.get(rawPath.trim());
            return Files.isRegularFile(p) ? p : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeCssHex(String hex, String fallback) {
        if (hex == null) return fallback;
        String clean = hex.trim();
        if (!clean.startsWith("#")) clean = "#" + clean;
        return clean.matches("^#[0-9a-fA-F]{6}$") ? clean.toUpperCase(Locale.ROOT) : fallback;
    }

    private static String escapeDrawtext(String text) {
        return text.replace("\\", "\\\\")
                .replace(":", "\\:")
                .replace("'", "\\'")
                .replace("%", "\\%");
    }

    private double probeVideoDurationSec(Path videoPath) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    props.getFfprobePath(), "-v", "error",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1",
                    videoPath.toString()
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.waitFor() == 0 && !out.isBlank()) {
                return Double.parseDouble(out.lines().findFirst().orElse("0").trim());
            }
        } catch (Exception ignored) {}
        try {
            ProcessBuilder pb = new ProcessBuilder(props.getFfmpegPath(), "-i", videoPath.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(out);
            if (m.find()) {
                return Integer.parseInt(m.group(1)) * 3600.0
                        + Integer.parseInt(m.group(2)) * 60.0
                        + Double.parseDouble(m.group(3));
            }
        } catch (Exception ignored) {}
        return 0.0;
    }

    private boolean hasNvenc() {
        Boolean cached = nvencSupported;
        if (cached != null) return cached;
        boolean ok = false;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    props.getFfmpegPath(), "-v", "quiet",
                    "-f", "lavfi", "-i", "color=c=black:s=64x64:d=0.1",
                    "-c:v", "h264_nvenc", "-f", "null", "-"
            );
            ok = pb.start().waitFor() == 0;
        } catch (Exception ignored) {}
        nvencSupported = ok;
        return ok;
    }

    private static String hexToAssColor(String hex, String fallback) {
        if (hex == null) return fallback;
        String clean = hex.trim().replace("#", "");
        if (clean.length() != 6) return fallback;
        try {
            String rr = clean.substring(0, 2).toUpperCase(Locale.ROOT);
            String gg = clean.substring(2, 4).toUpperCase(Locale.ROOT);
            String bb = clean.substring(4, 6).toUpperCase(Locale.ROOT);
            Integer.parseInt(clean, 16);
            return "&H00" + bb + gg + rr + "&";
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int[] probeVideoDimensions(Path videoPath) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    props.getFfprobePath(), "-v", "quiet",
                    "-print_format", "json", "-show_streams", "-select_streams", "v:0",
                    videoPath.toString()
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) return null;
            JsonNode root = mapper.readTree(out);
            JsonNode streams = root.path("streams");
            if (!streams.isArray() || streams.isEmpty()) return null;
            JsonNode v0 = streams.get(0);
            int w = v0.path("width").asInt(0);
            int h = v0.path("height").asInt(0);
            if (w <= 0 || h <= 0) return null;

            int rot = Math.abs(v0.path("tags").path("rotate").asInt(0));
            if (rot == 0 && v0.path("side_data_list").isArray()) {
                for (JsonNode sd : v0.path("side_data_list")) {
                    if (sd.has("rotation")) {
                        rot = Math.abs(sd.path("rotation").asInt(0));
                        break;
                    }
                }
            }
            if (rot == 90 || rot == 270) {
                return new int[]{h, w};
            }
            return new int[]{w, h};
        } catch (Exception e) {
            try {
                ProcessBuilder pb = new ProcessBuilder(props.getFfmpegPath(), "-i", videoPath.toString());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("Video:.*?(\\d{3,5})x(\\d{3,5})").matcher(out);
                if (m.find()) {
                    return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
                }
            } catch (Exception ignored) {}
            return null;
        }
    }

    private boolean hasAudioStream(Path videoPath) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    props.getFfprobePath(), "-v", "quiet",
                    "-print_format", "json", "-show_streams", "-select_streams", "a",
                    videoPath.toString()
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IllegalStateException("ffprobe failed");
            JsonNode root = mapper.readTree(out);
            return root.path("streams").isArray() && root.path("streams").size() > 0;
        } catch (Exception e) {
            try {
                ProcessBuilder pb = new ProcessBuilder(props.getFfmpegPath(), "-i", videoPath.toString());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor();
                return out.contains("Audio:");
            } catch (Exception ignored) {
                return false;
            }
        }
    }
}
