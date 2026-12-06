package io.github.openhongguo.web.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.config.OpenHongguoProperties;
import io.github.openhongguo.web.model.DeviceProfile;
import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;
import io.github.openhongguo.web.signer.BuiltinSigner;
import io.github.openhongguo.web.signer.RemoteSignerClient;
import io.github.openhongguo.web.signer.RequestSigner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

@Component
public class HongguoHttpTransport {
    private static final Logger log = LoggerFactory.getLogger(HongguoHttpTransport.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long MAX_AUTO_WAIT_MS = 10_000L;
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade"
    );

    public record RawResponse(byte[] body, Map<String, String> cookies) {}

    private final OpenHongguoProperties properties;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final RequestSigner signer;

    public HongguoHttpTransport(OpenHongguoProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        if (properties.getSignerUrl() != null && !properties.getSignerUrl().isBlank()) {
            this.signer = new RemoteSignerClient(properties, httpClient, objectMapper);
        } else {
            this.signer = new BuiltinSigner();
        }
    }

    public String signerMode() {
        return signer.mode();
    }

    public JsonNode executeSigned(
            String method,
            String origin,
            String path,
            List<Map.Entry<String, String>> orderedQueryPairs,
            byte[] rawBody,
            Map<String, String> extraHeaders,
            DeviceProfile device,
            RequestSigner.SignProfile profile
    ) {
        String baseUrl = origin.replaceAll("/+$", "") + (path.startsWith("/") ? path : "/" + path);
        long nowMillis = System.currentTimeMillis();
        RequestSigner.SignedRequest signed = signer.signPairs(
                method,
                baseUrl,
                orderedQueryPairs,
                extraHeaders == null ? Map.of() : extraHeaders,
                rawBody,
                nowMillis,
                profile
        );

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Accept-Encoding", "gzip");
        signed.headers().forEach((k, v) -> {
            if (k != null && v != null && !RESTRICTED_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                headers.put(k, v);
            }
        });
        headers.put("User-Agent", buildUserAgent(device, properties.getDevice().getVersionCode()));
        headers.put("x-ss-dp", "8662");
        headers.put("lc", "101");
        headers.put("x-reading-request", signed.ticketMillis() + "-" + (RANDOM.nextInt() & 0x7fffffff));
        if (device != null && device.ttreq() != null && !device.ttreq().isBlank()) {
            headers.put("Cookie", device.guestCookie());
        }
        if (extraHeaders != null) {
            extraHeaders.forEach((k, v) -> {
                if (k != null && v != null && !RESTRICTED_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                    headers.put(k, v);
                }
            });
        }

        RawResponse resp = executeWithRetry(method, signed.url(), headers, rawBody);
        return parseAndValidateJson(resp.body());
    }

    public RawResponse executeRaw(String method, String fullUrl, Map<String, String> extraHeaders, byte[] rawBody) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Accept-Encoding", "gzip");
        if (extraHeaders != null) {
            extraHeaders.forEach((k, v) -> {
                if (k != null && v != null && !RESTRICTED_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                    headers.put(k, v);
                }
            });
        }
        return executeWithRetry(method, fullUrl, headers, rawBody);
    }

    public JsonNode parseAndValidateJson(byte[] bodyBytes) {
        JsonNode root;
        try {
            root = objectMapper.readTree(bodyBytes);
        } catch (IOException ioe) {
            throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Invalid JSON from upstream", ioe);
        }

        JsonNode codeNode = root.get("code");
        if (codeNode != null && !codeNode.isNull()) {
            String codeStr = codeNode.asText("").trim();
            if (!codeStr.isEmpty() && !"0".equals(codeStr)) {
                String msg = root.path("message").asText("Upstream error code " + codeStr);
                try {
                    int code = Integer.parseInt(codeStr);
                    throw mapBusinessCode(code, msg);
                } catch (NumberFormatException nfe) {
                    String lower = msg.toLowerCase(Locale.ROOT);
                    if (lower.contains("login") || lower.contains("登录")) {
                        throw new OpenHongguoException(OpenHongguoErrorCode.AUTHENTICATION_REQUIRED, msg);
                    }
                    throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, msg);
                }
            }
        }

        int baseStatus = root.path("BaseResp").path("StatusCode").asInt(0);
        if (baseStatus == 263175 || baseStatus == 263176) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DEVICE_REJECTED, "Device rejected (" + baseStatus + ")");
        }
        return root;
    }

    public String buildUserAgent(DeviceProfile device, int versionCode) {
        String osVer = device != null && device.osVersion() != null && !device.osVersion().isBlank()
                ? device.osVersion() : properties.getDevice().getOsVersion();
        String model = device != null && device.deviceModel() != null && !device.deviceModel().isBlank()
                ? device.deviceModel() : properties.getDevice().getModel();
        String build = device != null && device.build() != null && !device.build().isBlank()
                ? device.build() : properties.getDevice().getBuild();
        return "com.phoenix.read/" + versionCode
                + " (Linux; U; Android " + osVer
                + "; zh_CN; " + model
                + "; Build/" + build
                + "; Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)";
    }

    private RawResponse executeWithRetry(String method, String fullUrl, Map<String, String> headers, byte[] rawBody) {
        int maxAttempts = Math.max(1, properties.getRetryAttempts());
        OpenHongguoException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return doSingleCall(method, fullUrl, headers, rawBody);
            } catch (OpenHongguoException e) {
                lastError = e;
                if (!e.isRetryable() || attempt >= maxAttempts) {
                    throw e;
                }
                long waitMs = e.getRetryAfterMs() > 0 ? e.getRetryAfterMs() : (350L * (1L << Math.min(4, attempt - 1)));
                if (waitMs > MAX_AUTO_WAIT_MS) {
                    throw e;
                }
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Interrupted during retry backoff", ie);
                }
            }
        }
        throw lastError != null ? lastError
                : new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Request failed after retries");
    }

    private RawResponse doSingleCall(String method, String fullUrl, Map<String, String> headers, byte[] rawBody) {
        byte[] wireBody = rawBody == null ? new byte[0] : rawBody;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(fullUrl))
                .timeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())));
        headers.forEach(builder::header);

        if ("POST".equalsIgnoreCase(method)) {
            builder.POST(HttpRequest.BodyPublishers.ofByteArray(wireBody));
        } else {
            builder.GET();
        }

        try {
            HttpResponse<byte[]> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            log.debug("{} {} -> {}", method, maskUrl(fullUrl), resp.statusCode());

            int status = resp.statusCode();
            if (status == 429) {
                long retryMs = parseRetryAfterMs(resp.headers().firstValue("Retry-After").orElse("2"));
                throw new OpenHongguoException(OpenHongguoErrorCode.RATE_LIMITED, "Upstream rate limited (429)", retryMs);
            }
            if (status == 401 || status == 403) {
                throw new OpenHongguoException(OpenHongguoErrorCode.AUTHENTICATION_REQUIRED, "Authentication required (" + status + ")");
            }
            if (status == 404) {
                throw new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE, "Upstream resource not found (404)");
            }
            if (status == 400) {
                throw new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, "Upstream rejected request parameters (400)");
            }
            if (status >= 500) {
                throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Upstream server error: HTTP " + status, 800L);
            }
            if (status < 200 || status >= 300) {
                throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "HTTP request failed: " + status);
            }

            byte[] decoded = decodeBody(resp);
            if (new String(decoded, StandardCharsets.UTF_8).trim().isEmpty()) {
                throw new OpenHongguoException(OpenHongguoErrorCode.ANONYMOUS_LIMITED, "Upstream returned empty response body");
            }

            Map<String, String> cookies = extractCookies(resp.headers().allValues("Set-Cookie"));
            return new RawResponse(decoded, cookies);
        } catch (OpenHongguoException e) {
            throw e;
        } catch (IOException e) {
            throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Network/IO error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OpenHongguoException(OpenHongguoErrorCode.TRANSPORT, "Request interrupted", e);
        }
    }

    private static OpenHongguoException mapBusinessCode(int code, String message) {
        if (code == 101) {
            return new OpenHongguoException(OpenHongguoErrorCode.END_OF_LIST, message);
        }
        if (code == 100 || code == 101143 || code == 101144 || code == 1000003) {
            return new OpenHongguoException(OpenHongguoErrorCode.RATE_LIMITED, message, 2000L);
        }
        if (code == 101108 || code == 101123 || code == 4001 || code == 101009) {
            return new OpenHongguoException(OpenHongguoErrorCode.AUTHENTICATION_REQUIRED, message);
        }
        if (code == 111) {
            return new OpenHongguoException(OpenHongguoErrorCode.CHALLENGE_REQUIRED, message);
        }
        if (code == 112) {
            return new OpenHongguoException(OpenHongguoErrorCode.DEVICE_REJECTED, message);
        }
        if (code == 100103 || code == 4000 || code == 101142 || code == 110) {
            return new OpenHongguoException(OpenHongguoErrorCode.PARAM_INVALID, message);
        }
        String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (lower.contains("login") || lower.contains("sign in") || lower.contains("登录")) {
            return new OpenHongguoException(OpenHongguoErrorCode.AUTHENTICATION_REQUIRED, message);
        }
        if (lower.contains("rate limit") || lower.contains("too many") || lower.contains("频繁") || lower.contains("限流")) {
            return new OpenHongguoException(OpenHongguoErrorCode.RATE_LIMITED, message, 2000L);
        }
        return new OpenHongguoException(OpenHongguoErrorCode.CONTENT_UNAVAILABLE,
                "Upstream business error (" + code + "): " + message);
    }

    private static Map<String, String> extractCookies(List<String> setCookies) {
        Map<String, String> out = new LinkedHashMap<>();
        if (setCookies == null) {
            return out;
        }
        for (String header : setCookies) {
            if (header == null || header.isBlank()) continue;
            String firstPart = header.split(";", 2)[0].trim();
            int eq = firstPart.indexOf('=');
            if (eq > 0) {
                out.put(firstPart.substring(0, eq).trim(), firstPart.substring(eq + 1).trim());
            }
        }
        return out;
    }

    private static byte[] decodeBody(HttpResponse<byte[]> resp) throws IOException {
        byte[] raw = resp.body();
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        String encoding = resp.headers().firstValue("Content-Encoding").orElse("");
        if ("gzip".equalsIgnoreCase(encoding)) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                return gis.readAllBytes();
            }
        }
        return raw;
    }

    private static long parseRetryAfterMs(String val) {
        try {
            return Long.parseLong(val.trim()) * 1000L;
        } catch (NumberFormatException e) {
            return 2000L;
        }
    }

    private static String maskUrl(String url) {
        return url.replaceAll("(device_id|iid|cdid|openudid)=[^&]+", "$1=***");
    }
}
