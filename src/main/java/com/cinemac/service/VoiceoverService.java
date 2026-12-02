package com.cinemac.service;

import com.cinemac.config.CineMacProperties;
import com.cinemac.model.StudioSettings;
import com.cinemac.model.SubtitleSegment;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * TTS Voiceover service supporting:
 * 1. Edge Neural TTS (pure Java 17 WebSocket client - works with zero external API key)
 * 2. Piper local TTS (via ProcessBuilder invoking piper CLI + .onnx model)
 */
@Service
public class VoiceoverService {

    private static final String EDGE_TTS_WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken="
                    + EdgeTtsDrm.TRUSTED_CLIENT_TOKEN;

    private final CineMacProperties props;
    private final AppLogService appLog;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public VoiceoverService(CineMacProperties props, AppLogService appLog) {
        this.props = props;
        this.appLog = appLog;
    }

    public byte[] synthesizePreview(String text, StudioSettings settings) throws Exception {
        appLog.info("TTS", "Nghe thử giọng (" + settings.getVoiceEngine() + " / " + settings.getVoiceId() + ")");
        if ("piper".equals(settings.getVoiceEngine())) {
            Path tmp = Files.createTempFile("piper_preview_", ".wav");
            synthesizeWithPiper(text, settings.getVoiceId(), tmp);
            byte[] bytes = Files.readAllBytes(tmp);
            Files.deleteIfExists(tmp);
            return bytes;
        }
        return synthesizeWithEdgeNeural(text, settings.getVoiceId(), settings.getVoiceSpeed());
    }

    public Path buildFullVoiceoverTrack(String jobId, List<SubtitleSegment> segments, StudioSettings settings,
                                        java.util.function.Consumer<String> log) throws Exception {
        Path segDir = Paths.get(props.getDataDir(), "tam", jobId, "tts");
        Files.createDirectories(segDir);

        List<Path> validClips = new ArrayList<>();
        List<Long> delaysMs = new ArrayList<>();

        for (int i = 0; i < segments.size(); i++) {
            SubtitleSegment seg = segments.get(i);
            String text = seg.getTranslated() != null && !seg.getTranslated().isBlank() ? seg.getTranslated() : seg.getChu();
            if (text == null || text.isBlank() || "...".equals(text.trim())) continue;

            String voice = seg.getVoiceId() != null && !seg.getVoiceId().isBlank() ? seg.getVoiceId() : settings.getVoiceId();
            Path rawClip = segDir.resolve(String.format("seg_%04d.mp3", seg.getIndex()));
            byte[] audio = synthesizeWithEdgeNeural(text, voice, settings.getVoiceSpeed());
            Files.write(rawClip, audio);

            validClips.add(rawClip);
            delaysMs.add(Math.max(0L, Math.round(seg.getBd() * 1000.0)));

            if ((i + 1) % 20 == 0 || i == segments.size() - 1) {
                String msg = "Đã tạo giọng đọc TTS: " + (i + 1) + "/" + segments.size() + " câu";
                log.accept(msg);
                appLog.info("TTS", msg);
            }
        }

        if (validClips.isEmpty()) {
            throw new IllegalStateException("Không có câu thoại nào để tạo lồng tiếng.");
        }

        // Merge all delayed clips into one voiceover track via FFmpeg
        Path mergedVoice = segDir.resolve("voiceover_merged.wav");
        List<String> cmd = new ArrayList<>();
        cmd.add(props.getFfmpegPath());
        cmd.add("-y");
        for (Path clip : validClips) {
            cmd.add("-i");
            cmd.add(clip.toString());
        }

        StringBuilder filter = new StringBuilder();
        for (int i = 0; i < validClips.size(); i++) {
            long d = delaysMs.get(i);
            filter.append("[").append(i).append(":a]adelay=").append(d).append("|").append(d).append("[a").append(i).append("];");
        }
        for (int i = 0; i < validClips.size(); i++) {
            filter.append("[a").append(i).append("]");
        }
        filter.append("amix=inputs=").append(validClips.size()).append(":normalize=0[outa]");

        cmd.add("-filter_complex");
        cmd.add(filter.toString());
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

    private void synthesizeWithPiper(String text, String modelPath, Path outWav) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                props.getPiperCmd(), "--model", modelPath, "--output_file", outWav.toString()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        if (p.waitFor() != 0) {
            throw new IllegalStateException("Piper TTS lỗi");
        }
    }

    /**
     * Pure Java 17 WebSocket client for Microsoft Edge Neural TTS.
     */
    private byte[] synthesizeWithEdgeNeural(String text, String voice, double speed) throws Exception {
        String reqId = UUID.randomUUID().toString().replace("-", "");
        String ratePct = String.format(Locale.ROOT, "%+d%%", Math.round((speed - 1.0) * 100));
        String safeText = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");

        String wssUrl = EDGE_TTS_WSS_BASE
                + "&Sec-MS-GEC=" + EdgeTtsDrm.generateSecMsGecV2()
                + "&Sec-MS-GEC-Version=" + EdgeTtsDrm.SEC_MS_GEC_VERSION
                + "&ConnectionId=" + reqId;

        CompletableFuture<byte[]> done = new CompletableFuture<>();
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream();

        WebSocket ws;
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
                            if (data.toString().contains("Path:turn.end")) {
                                done.complete(audioOut.toByteArray());
                            }
                            return WebSocket.Listener.super.onText(webSocket, data, last);
                        }

                        @Override
                        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                            byte[] arr = new byte[data.remaining()];
                            data.get(arr);
                            // Edge TTS binary frame: 2-byte header length + header + MP3 payload
                            if (arr.length > 2) {
                                int headerLen = ((arr[0] & 0xFF) << 8) | (arr[1] & 0xFF);
                                int offset = 2 + headerLen;
                                if (offset < arr.length) {
                                    audioOut.write(arr, offset, arr.length - offset);
                                }
                            }
                            return WebSocket.Listener.super.onBinary(webSocket, data, last);
                        }

                        @Override
                        public void onError(WebSocket webSocket, Throwable error) {
                            done.completeExceptionally(error);
                        }
                    }).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            appLog.error("TTS", "Lỗi kết nối WebSocket Edge Neural TTS", e);
            throw e;
        }

        String configMsg = "Content-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},"
                + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}";
        ws.sendText(configMsg, true).get(5, TimeUnit.SECONDS);

        String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='vi-VN'>"
                + "<voice name='" + voice + "'><prosody rate='" + ratePct + "'>" + safeText + "</prosody></voice></speak>";
        String ssmlMsg = "X-RequestId:" + reqId + "\r\nContent-Type:application/ssml+xml\r\nPath:ssml\r\n\r\n" + ssml;
        ws.sendText(ssmlMsg, true).get(5, TimeUnit.SECONDS);

        byte[] result = done.get(30, TimeUnit.SECONDS);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "ok");
        appLog.info("TTS", "Edge Neural TTS tạo xong " + result.length + " bytes MP3 (" + voice + ")");
        return result;
    }
}
