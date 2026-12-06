package io.github.openhongguo.web.client;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Decodes plaintext, Base64, and 0xa8 key_seed-protected stream URLs
 * matching internal/protocol/playback_url.go.
 */
public final class PlaybackUrlDecoder {
    private static final byte[] CONSTANTS = HexFormat.of().parseHex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524"
                    + "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    );

    private PlaybackUrlDecoder() {}

    public static String decode(String value, String seed) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return trimmed;
        }
        byte[] raw = decodeBase64Flexible(trimmed);
        if (raw == null || raw.length == 0) {
            return "";
        }
        if ((raw[0] & 0xFF) == 0xa8) {
            if (raw.length < 20 || raw[2] != 1 || raw[3] != 0 || ((raw.length - 4) % 16) != 0) {
                return "";
            }
            byte[] seedBytes = decodeBase64Flexible(seed);
            if (seedBytes == null || seedBytes.length == 0) {
                return "";
            }
            try {
                MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
                byte[] first = sha512.digest(seedBytes);
                sha512.reset();
                sha512.update(first);
                sha512.update(CONSTANTS);
                byte[] keyIv = sha512.digest();

                Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                cipher.init(
                        Cipher.DECRYPT_MODE,
                        new SecretKeySpec(Arrays.copyOfRange(keyIv, 0, 16), "AES"),
                        new IvParameterSpec(Arrays.copyOfRange(keyIv, 16, 32))
                );
                byte[] plaintext = cipher.doFinal(raw, 4, raw.length - 4);
                int pad = plaintext[plaintext.length - 1] & 0xFF;
                if (pad > 0 && pad <= 16 && pad <= plaintext.length) {
                    plaintext = Arrays.copyOfRange(plaintext, 0, plaintext.length - pad);
                }
                raw = plaintext;
            } catch (Exception e) {
                return "";
            }
        }
        int end = raw.length;
        while (end > 0 && raw[end - 1] == 0) {
            end--;
        }
        String decoded = new String(raw, 0, end, StandardCharsets.UTF_8).trim();
        if (!decoded.startsWith("https://") && !decoded.startsWith("http://")) {
            return "";
        }
        return decoded;
    }

    private static byte[] decodeBase64Flexible(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim()
                .replace('+', '-')
                .replace('/', '_')
                .replaceAll("=+$", "");
        try {
            return Base64.getUrlDecoder().decode(normalized);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
