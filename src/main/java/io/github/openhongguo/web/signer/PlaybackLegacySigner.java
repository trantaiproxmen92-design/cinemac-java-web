package io.github.openhongguo.web.signer;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

import static io.github.openhongguo.web.signer.SigningPrimitives.*;

/**
 * Legacy /novel/player/video_model/v1/ Argus 551 + Ladon signer
 * matching internal/protocol/sign/playback.go.
 */
final class PlaybackLegacySigner {
    private static final HexFormat HEX_LOWER = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PLAYBACK_LICENSE_ID = "1611921764";

    private static final byte[] ARGUS_SIGN_KEY = HEX_LOWER.parseHex("fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304");
    private static final byte[] ARGUS_AES_KEY = HEX_LOWER.parseHex("d31e3718288a1027baab59f146a09a9c");
    private static final byte[] ARGUS_AES_IV = HEX_LOWER.parseHex("ea180a0336ed352fcd24e4d50018ae54");
    private static final byte[] ARGUS_MASK = { (byte) 0xf2, (byte) 0xf7, (byte) 0xfc, (byte) 0xff, (byte) 0xf2, (byte) 0xf7, (byte) 0xfc, (byte) 0xff };
    private static final byte[] ARGUS_TAIL = { (byte) 0xea, (byte) 0xfb, 0x2c, (byte) 0xfe, (byte) 0x85, 0x68, 0x51, (byte) 0x91, 0x54 };

    private PlaybackLegacySigner() {}

    static int randomInt() {
        return RANDOM.nextInt();
    }

    static String argusHeader(String query, byte[] bodyMd5, int ts, int nonce, String aid, String deviceId, String installId) {
        byte[] bodyHash = sm3Sum(bodyMd5);
        byte[] queryBytes = (query == null || query.isEmpty()) ? new byte[16] : query.getBytes(StandardCharsets.UTF_8);
        byte[] queryHash = sm3Sum(queryBytes);

        byte[] counters = concat(
                pbVarint(1, 1), pbVarint(2, 1), pbVarint(3, 1), pbVarint(7, 0xc792ecccL)
        );
        byte[] device = concat(
                pbString(1, "NX551J"), pbVarint(2, 8196), pbVarint(4, 0x80e0d800L)
        );
        byte[] bean = concat(
                pbVarint(1, 1077940818L),
                pbVarint(2, 2),
                pbVarint(3, Integer.toUnsignedLong(nonce)),
                pbString(4, aid),
                pbString(5, deviceId),
                pbString(6, PLAYBACK_LICENSE_ID),
                pbString(7, queryValue(query, "version_name")),
                pbString(8, "v04.04.05-ov-android"),
                pbVarint(9, 134744640L),
                pbBytes(10, new byte[8]),
                pbVarint(11, 0),
                pbVarint(12, Integer.toUnsignedLong(ts) << 1),
                pbBytes(13, Arrays.copyOfRange(bodyHash, 0, 6)),
                pbBytes(14, Arrays.copyOfRange(queryHash, 0, 6)),
                pbBytes(15, counters),
                pbString(16, installId),
                pbString(20, "none"),
                pbVarint(21, 738),
                pbBytes(23, device),
                pbVarint(25, 2)
        );

        byte[] plain = pkcs7(bean);
        simonEncrypt(plain);

        byte[] frame = concat(ARGUS_MASK, plain, ARGUS_TAIL);
        for (int i = ARGUS_MASK.length; i < frame.length; i++) {
            frame[i] ^= ARGUS_MASK[i % ARGUS_MASK.length];
        }
        for (int i = 0, j = frame.length - 1; i < j; i++, j--) {
            byte tmp = frame[i];
            frame[i] = frame[j];
            frame[j] = tmp;
        }
        byte[] withAo = pkcs7(concat(frame, new byte[] { 0x61, 0x6f }));
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(ARGUS_AES_KEY, "AES"), new IvParameterSpec(ARGUS_AES_IV));
            byte[] enc = cipher.doFinal(withAo);
            return Base64.getEncoder().encodeToString(concat(new byte[] { (byte) 0xf2, (byte) 0x81 }, enc));
        } catch (Exception e) {
            throw new IllegalStateException("Argus AES encryption failed", e);
        }
    }

    static String ladonHeader(int ts, int nonce, String aid) {
        byte[] seed = le32(nonce);
        byte[] digest = md5Raw(concat(seed, aid.getBytes(StandardCharsets.UTF_8)));
        byte[] hexKey = HEX_LOWER.formatHex(digest).getBytes(StandardCharsets.UTF_8);

        long[] keys = new long[34];
        long k = getLe64(hexKey, 0);
        long p0 = getLe64(hexKey, 8);
        long p1 = getLe64(hexKey, 16);
        long p2 = getLe64(hexKey, 24);
        for (int i = 0; i < 34; i++) {
            keys[i] = k;
            long x = (Long.rotateRight(p0, 8) + k) ^ i;
            p0 = p1;
            p1 = p2;
            p2 = x;
            k = x ^ Long.rotateLeft(k, 3);
        }

        byte[] plain = pkcs7((Integer.toUnsignedString(ts) + "-" + PLAYBACK_LICENSE_ID + "-" + aid).getBytes(StandardCharsets.UTF_8));
        for (int at = 0; at < plain.length; at += 16) {
            long a = getLe64(plain, at);
            long b = getLe64(plain, at + 8);
            for (long rk : keys) {
                b = rk ^ (a + Long.rotateRight(b, 8));
                a = b ^ Long.rotateLeft(a, 3);
            }
            putLe64(plain, at, a);
            putLe64(plain, at + 8, b);
        }
        return Base64.getEncoder().encodeToString(concat(seed, plain));
    }

    private static void simonEncrypt(byte[] plain) {
        long[] keys = simonKeySchedule();
        for (int at = 0; at < plain.length; at += 16) {
            long a = getLe64(plain, at);
            long b = getLe64(plain, at + 8);
            for (long rk : keys) {
                long nextB = a ^ (Long.rotateLeft(b, 1) & Long.rotateLeft(b, 8)) ^ Long.rotateLeft(b, 2) ^ rk;
                a = b;
                b = nextB;
            }
            putLe64(plain, at, a);
            putLe64(plain, at + 8, b);
        }
    }

    private static long[] simonKeySchedule() {
        long[] k = new long[72];
        for (int i = 0; i < 4; i++) {
            k[i] = getLe64(ARGUS_SIGN_KEY, i * 8);
        }
        final long z = 0x3dc94c3a046d678bL;
        for (int i = 4; i < k.length; i++) {
            long x = Long.rotateRight(k[i - 1], 3) ^ k[i - 3];
            x ^= Long.rotateRight(x, 1);
            k[i] = (~k[i - 4]) ^ x ^ ((z >>> ((i - 4) % 62)) & 1L) ^ 3L;
        }
        return k;
    }

    private static byte[] pkcs7(byte[] data) {
        int pad = 16 - (data.length % 16);
        byte[] out = Arrays.copyOf(data, data.length + pad);
        Arrays.fill(out, data.length, out.length, (byte) pad);
        return out;
    }
}
