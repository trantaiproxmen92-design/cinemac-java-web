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
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * TTS Voiceover service supporting:
 * 1. Edge Neural TTS (pure Java 17 WebSocket client - works with zero external API key)
 * 2. Piper local TTS (via ProcessBuilder invoking piper CLI + .onnx model)
 */
@Service
public class VoiceoverService {

    private static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    private static final String SEC_MS_GEC_VERSION = "1-130.0.2849.68";
    private static final long WIN_EPOCH_SEC = 11644473600L;
    private static final String EDGE_TTS_WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken="
                    + TRUSTED_CLIENT_TOKEN;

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
                + "&Sec-MS-GEC=" + generateSecMsGec()
                + "&Sec-MS-GEC-Version=" + SEC_MS_GEC_VERSION
                + "&ConnectionId=" + reqId;

        CompletableFuture<byte[]> done = new CompletableFuture<>();
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream();

        WebSocket ws = httpClient.newWebSocketBuilder()
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0")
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
        return result;
    }

    /**
     * Generates Microsoft Edge Read-Aloud anti-abuse token (Sec-MS-GEC) required to prevent HTTP 403.
     */
    public static String generateSecMsGec() throws Exception {
        long unixSec = Instant.now().getEpochSecond();
        long winSec = unixSec + WIN_EPOCH_SEC;
        winSec -= winSec % 300L;
        long ticks = winSec * 10_000_000L;
        String payload = ticks + TRUSTED_CLIENT_TOKEN;

        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] digest = sha256.digest(payload.getBytes(StandardCharsets.US_ASCII));
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(String.format(Locale.ROOT, "%02X", b));
        }
        return hex.toString();
    }
}
