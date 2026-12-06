package io.github.openhongguo.web.drm;

import io.github.openhongguo.web.model.OpenHongguoErrorCode;
import io.github.openhongguo.web.model.OpenHongguoException;
import io.github.openhongguo.web.model.SeriesModels.ContentKey;
import io.github.openhongguo.web.model.SeriesModels.PlaybackModel;
import io.github.openhongguo.web.model.SeriesModels.VideoStream;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/**
 * Local cenc-aes-ctr content key derivation matching internal/drm/spade.go.
 */
public final class CencKeyDeriver {
    private CencKeyDeriver() {}

    public static ContentKey derive(PlaybackModel model) {
        if (model == null || !model.isProtected()) {
            throw new OpenHongguoException(OpenHongguoErrorCode.NOT_PROTECTED, "Playback model is not DRM protected");
        }
        String kid = model.streams().stream()
                .map(VideoStream::kid)
                .filter(k -> k != null && !k.isBlank())
                .findFirst()
                .orElse("");
        return deriveFromSpadeA(model.keySeed(), kid);
    }

    public static ContentKey deriveFromSpadeA(String spadeA, String kid) {
        if (spadeA == null || spadeA.isBlank()) {
            throw new OpenHongguoException(
                    OpenHongguoErrorCode.DRM_PROTECTED,
                    "Missing spade_a key material in playback model"
            );
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(spadeA.trim());
        } catch (IllegalArgumentException e) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material", e);
        }
        if (raw.length < 4) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }

        int marker = (raw[0] & 0xFF) ^ (raw[1] & 0xFF) ^ (raw[2] & 0xFF);
        int prefixLen = marker - 0x30;
        if (prefixLen < 1 || prefixLen > raw.length) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        int outLen = raw.length - marker + 0x2f;
        if (outLen < 2 || 1 + outLen > raw.length) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        byte[] buf = Arrays.copyOfRange(raw, 1, 1 + outLen);

        int tail = raw.length - prefixLen;
        if (tail - 2 < 0 || tail > raw.length) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        int b16 = raw[tail - 2] & 0xFF;
        int b14 = raw[tail - 1] & 0xFF;
        byte[] tag = new byte[prefixLen];
        for (int i = 0; i < prefixLen; i++) {
            if (i + tail >= raw.length) {
                throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
            }
            tag[i] = (byte) (b14 ^ b16 ^ (raw[i + tail] & 0xFF));
        }
        String tagText = new String(tag, StandardCharsets.US_ASCII);
        boolean v2 = tagText.startsWith("app_v2") || tagText.startsWith("web_v2");
        scramble(buf, v2);

        int versionLen = hexDigit(buf[0] & 0xFF);
        if (versionLen < 1 || versionLen >= outLen) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        int keyLen = outLen - versionLen;
        if (keyLen <= 1) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        String hexKey = new String(buf, 1, keyLen - 1, StandardCharsets.US_ASCII);
        if (hexKey.isEmpty() || (hexKey.length() % 2) != 0) {
            throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
        }
        for (int i = 0; i < hexKey.length(); i++) {
            if (hexDigit(hexKey.charAt(i)) < 0) {
                throw new OpenHongguoException(OpenHongguoErrorCode.DRM_PROTECTED, "Unrecognized key material");
            }
        }
        String version = new String(buf, keyLen, outLen - keyLen, StandardCharsets.US_ASCII);
        return new ContentKey(kid == null ? "" : kid, hexKey.toLowerCase(Locale.ROOT), version.isEmpty() ? "cenc-aes-ctr" : version);
    }

    private static void scramble(byte[] buf, boolean v2) {
        if (v2) {
            int last = buf.length - 1;
            for (int i = 0; i + 1 < buf.length; i += 2) {
                byte tmp = buf[i];
                buf[i] = buf[i + 1];
                buf[i + 1] = tmp;
                if (i == last - 2) {
                    break;
                }
            }
        }
        int prev = 0x55;
        int cur = 0xfa;
        for (int i = 0; i < buf.length; i++) {
            int b = buf[i] & 0xFF;
            int term = (-(0x15 + Integer.bitCount(i))) & 0xFF;
            if ((i & 1) == 0) {
                buf[i] = (byte) ((v2 ? ((cur ^ b) - prev + term) : (term + (cur ^ b))) & 0xFF);
                cur = b;
            } else {
                buf[i] = (byte) ((v2 ? ((prev ^ b) - prev + term) : (term + (prev ^ b))) & 0xFF);
                prev = b;
            }
        }
    }

    private static int hexDigit(int c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }
}
