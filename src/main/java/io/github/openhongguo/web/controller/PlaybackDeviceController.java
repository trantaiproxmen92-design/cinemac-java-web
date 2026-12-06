package io.github.openhongguo.web.controller;

import io.github.openhongguo.web.client.HongguoClient;
import io.github.openhongguo.web.drm.Mp4CencDecryptor;
import io.github.openhongguo.web.model.DeviceProfile;
import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;
import io.github.openhongguo.web.model.SeriesModels.PlaybackResult;
import io.github.openhongguo.web.model.SeriesModels.VideoStream;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/hongguo")
public class PlaybackDeviceController {
    private static final int MAX_DECRYPT_CACHE_ENTRIES = 8;

    private final HongguoClient client;
    private final HttpClient mediaHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final Map<String, byte[]> decryptedCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_DECRYPT_CACHE_ENTRIES + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > MAX_DECRYPT_CACHE_ENTRIES;
                }
            }
    );

    public PlaybackDeviceController(HongguoClient client) {
        this.client = client;
    }

    @GetMapping("/playback/{episodeId}")
    public PlaybackResult resolvePlayback(@PathVariable String episodeId) {
        return client.resolvePlayback(episodeId);
    }

    @GetMapping("/stream/{episodeId}")
    public ResponseEntity<StreamingResponseBody> streamOrDownload(
            @PathVariable String episodeId,
            @RequestParam(required = false) String definition,
            @RequestParam(defaultValue = "false") boolean download,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader
    ) {
        PlaybackResult result = client.resolvePlayback(episodeId);
        VideoStream stream = pickStream(result.playback().streams(), definition);
        String mediaUrl = (stream.url() != null && !stream.url().isBlank()) ? stream.url() : stream.backupUrl();
        if (mediaUrl == null || mediaUrl.isBlank()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "No playable stream URL found");
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.valueOf("video/mp4"));
        String safeFile = episodeId.replaceAll("[^a-zA-Z0-9_-]", "_") + ".mp4";
        headers.setContentDisposition(
                (download ? ContentDisposition.attachment() : ContentDisposition.inline())
                        .filename(safeFile)
                        .build()
        );

        if (!result.playback().isProtected()) {
            StreamingResponseBody body = outputStream -> {
                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                        .uri(URI.create(mediaUrl))
                        .timeout(Duration.ofMinutes(5))
                        .GET();
                if (rangeHeader != null && !rangeHeader.isBlank()) {
                    reqBuilder.header(HttpHeaders.RANGE, rangeHeader);
                }
                try {
                    HttpResponse<InputStream> resp = mediaHttpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                    if (resp.statusCode() >= 400) {
                        throw new IOException("CDN returned HTTP " + resp.statusCode());
                    }
                    try (InputStream in = resp.body()) {
                        in.transferTo(outputStream);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Media proxy interrupted", e);
                }
            };
            return ResponseEntity.ok().headers(headers).body(body);
        }

        if (result.contentKey() == null || result.contentKey().hex() == null || result.contentKey().hex().isBlank()) {
            throw new OpenHongguoException(
                    OpenHongguoErrorCode.DRM_PROTECTED,
                    result.contentKeyError() != null ? result.contentKeyError() : "Missing content key for DRM stream"
            );
        }

        String keyHex = result.contentKey().hex();
        if (!mediaUrl.contains(".m3u8")) {
            byte[] clearMp4 = getOrDecryptMp4(episodeId, stream.definition(), mediaUrl, keyHex);
            return serveByteRange(clearMp4, headers, rangeHeader);
        }

        // Fallback to ffmpeg for HLS/m3u8 encrypted streams if installed
        StreamingResponseBody body = outputStream -> {
            List<String> cmd = List.of(
                    "ffmpeg",
                    "-loglevel", "error",
                    "-decryption_key", keyHex,
                    "-i", mediaUrl,
                    "-c", "copy",
                    "-movflags", "frag_keyframe+empty_moov",
                    "-f", "mp4",
                    "pipe:1"
            );
            Process process = new ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try (InputStream in = process.getInputStream()) {
                in.transferTo(outputStream);
                process.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("ffmpeg stream interrupted", e);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        };
        return ResponseEntity.ok().headers(headers).body(body);
    }

    private byte[] getOrDecryptMp4(String episodeId, String definition, String mediaUrl, String keyHex) {
        String cacheKey = episodeId + ":" + (definition == null ? "" : definition);
        byte[] cached = decryptedCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(mediaUrl))
                    .timeout(Duration.ofMinutes(3))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = mediaHttpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 400) {
                throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "CDN returned HTTP " + resp.statusCode());
            }
            byte[] decrypted = Mp4CencDecryptor.decryptInPlace(resp.body(), keyHex);
            decryptedCache.put(cacheKey, decrypted);
            return decrypted;
        } catch (OpenHongguoException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Media download interrupted", e);
        } catch (Exception e) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Failed to decrypt MP4 stream: " + e.getMessage(), e);
        }
    }

    private ResponseEntity<StreamingResponseBody> serveByteRange(byte[] data, HttpHeaders baseHeaders, String rangeHeader) {
        long total = data.length;
        baseHeaders.set(HttpHeaders.ACCEPT_RANGES, "bytes");

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(rangeHeader);
                if (!ranges.isEmpty()) {
                    HttpRange range = ranges.get(0);
                    long start = range.getRangeStart(total);
                    long end = range.getRangeEnd(total);
                    long len = end - start + 1;
                    baseHeaders.setContentLength(len);
                    baseHeaders.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total);
                    int s = (int) start;
                    int l = (int) len;
                    return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                            .headers(baseHeaders)
                            .body(out -> out.write(data, s, l));
                }
            } catch (IllegalArgumentException ignored) {
                // Fall back to full response if Range header is malformed
            }
        }

        baseHeaders.setContentLength(total);
        return ResponseEntity.ok()
                .headers(baseHeaders)
                .body(out -> out.write(data));
    }

    private static VideoStream pickStream(List<VideoStream> streams, String definition) {
        if (streams == null || streams.isEmpty()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "No video streams returned");
        }
        if (definition != null && !definition.isBlank()) {
            for (VideoStream s : streams) {
                if (definition.equalsIgnoreCase(s.definition())) {
                    return s;
                }
            }
        }
        return streams.stream()
                .max(Comparator.comparingLong(VideoStream::bitrate))
                .orElse(streams.get(0));
    }

    @GetMapping("/device")
    public Map<String, Object> deviceStatus() {
        DeviceProfile d = client.getActiveDevice();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("maskedDeviceId", d.maskedDeviceId());
        out.put("deviceBrand", d.deviceBrand());
        out.put("deviceModel", d.deviceModel());
        out.put("osVersion", d.osVersion());
        out.put("appVersion", d.appVersion());
        out.put("createdAt", d.createdAt() != null ? d.createdAt().toString() : null);
        out.put("signerMode", client.getSignerMode());
        return out;
    }

    @PostMapping("/device/reset")
    public Map<String, Object> resetDevice() {
        DeviceProfile d = client.resetDevice();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "reset");
        out.put("maskedDeviceId", d.maskedDeviceId());
        out.put("signerMode", client.getSignerMode());
        return out;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "signerMode", client.getSignerMode()
        );
    }
}
