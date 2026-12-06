package io.github.openhongguo.web.signer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.openhongguo.web.config.OpenHongguoProperties;
import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Delegates signing to openhongguo-signer (Docker: beilunyang/openhongguo-signer:v0.4.1, port 19830).
 * Matches openhongguo v0.4.x contract: fails with SIGNER_UNAVAILABLE without falling back to builtin signer.
 */
public class RemoteSignerClient implements RequestSigner {
    private final String signerUrl;
    private final String signerToken;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Duration timeout;

    public RemoteSignerClient(OpenHongguoProperties properties, HttpClient httpClient, ObjectMapper objectMapper) {
        this.signerUrl = properties.getSignerUrl().replaceAll("/+$", "");
        this.signerToken = properties.getSignerToken();
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.timeout = Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds()));
    }

    @Override
    public Map<String, String> sign(String method, String url, Map<String, String> headers, byte[] body) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("method", method);
            payload.put("url", url);
            payload.put("headers", headers);
            if (body != null && body.length > 0) {
                payload.put("bodyBase64", Base64.getEncoder().encodeToString(body));
            }
            String json = objectMapper.writeValueAsString(payload);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(signerUrl + "/sign"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));

            if (signerToken != null && !signerToken.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + signerToken);
            }

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new OpenHongguoException(
                        OpenHongguoErrorCode.SIGNER_UNAVAILABLE,
                        "Remote signer returned HTTP " + resp.statusCode() + ": " + resp.body()
                );
            }

            Map<String, Object> parsed = objectMapper.readValue(resp.body(), new TypeReference<>() {});
            Object headersObj = parsed.containsKey("headers") ? parsed.get("headers") : parsed;
            if (headersObj instanceof Map<?, ?> map) {
                Map<String, String> signed = new LinkedHashMap<>();
                map.forEach((k, v) -> {
                    if (k != null && v != null) {
                        signed.put(String.valueOf(k), String.valueOf(v));
                    }
                });
                return signed;
            }
            throw new OpenHongguoException(OpenHongguoErrorCode.SIGNER_UNAVAILABLE, "Invalid signer response payload");
        } catch (OpenHongguoException e) {
            throw e;
        } catch (Exception e) {
            throw new OpenHongguoException(
                    OpenHongguoErrorCode.SIGNER_UNAVAILABLE,
                    "Failed to reach openhongguo-signer at " + signerUrl + ": " + e.getMessage(),
                    e
            );
        }
    }

    @Override
    public String mode() {
        return "remote (" + signerUrl + ")";
    }
}
