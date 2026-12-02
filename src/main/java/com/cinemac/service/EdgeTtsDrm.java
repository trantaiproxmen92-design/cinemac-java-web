package com.cinemac.service;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java 17 port of Microsoft Edge Read-Aloud v2 DRM handshake (Sec-MS-GEC + MUID).
 * Generates "<16-hex-CS64>-<64-hex-SHA256>" compatible with Sec-MS-GEC-Version=2-143.0.3650.75.
 */
public final class EdgeTtsDrm {

    public static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    public static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
    public static final String CHROMIUM_MAJOR_VERSION = "143";
    public static final String SEC_MS_GEC_VERSION = "2-" + CHROMIUM_FULL_VERSION;
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/" + CHROMIUM_MAJOR_VERSION + ".0.0.0 Safari/537.36 Edg/" + CHROMIUM_MAJOR_VERSION + ".0.0.0";

    private static final long WIN_EPOCH_SEC = 11644473600L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final int[] SHA256_INITIAL = {
            0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
            0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19
    };

    private static final int[] SHA256_STATE = {
            0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A,
            0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2
    };

    private static final int[] SHA256_SCHEDULE = {
            0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA,
            0xA622EE8C, 0xD1DD9491, 0xC0DD25A0, 0xF9E70AB6,
            0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33,
            0xD258B060, 0x72766564
    };

    private static final int[] SHA256_ROUND_CONSTANTS = {
            0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5,
            0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174,
            0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
            0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7, 0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967,
            0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85,
            0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070,
            0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
            0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2
    };

    private static final int SHA256_ADJUSTMENT = 0xC9DC06A7;
    private static final int[] SHA256_BLOCK_CONSTANTS;

    static {
        SHA256_BLOCK_CONSTANTS = Arrays.copyOf(SHA256_ROUND_CONSTANTS, SHA256_ROUND_CONSTANTS.length);
        SHA256_BLOCK_CONSTANTS[14] = SHA256_ADJUSTMENT;
    }

    private static final int SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80;
    private static final int SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0;

    private static final int[][] CS64_COEFFICIENTS = {
            {0xE82E91B1, 0xB32700D0},
            {0x44DE24C6, 0x88DFF51D},
            {0x3BEB65BC, 0x29514038},
            {0xC89C5933, 0xB328CBDF},
            {0x8D1EC211, 0xD405B4D5},
            {0x314EF5D5, 0x26E55F3C},
            {0xE92491B1, 0x607801C6},
            {0xF0A5B9D5, 0x82B2C1FB},
            {0x06064CF3, 0xFA51A3DA},
            {0xDA79FA60, 0x207CC464},
            {0xBED20560, 0x3C3C74F3},
            {0x89F9C9F8, 0xD2D14B61},
            {0x35FA38C6, 0xBB04A2C1},
            {0xCB49E3C6, 0xC5626167}
    };

    private static final int CS64_FACTOR = 0x82893933;
    private static final int CS64_ADJUSTMENT0 = 0xF2F90B1A;
    private static final int CS64_ADJUSTMENT1 = 0x0B1A0000;

    private EdgeTtsDrm() {}

    public static String generateSecMsGecV2() {
        return generateSecMsGecV2(Instant.now().getEpochSecond());
    }

    public static String generateSecMsGecV2(long unixTimestampSec) {
        long winSec = unixTimestampSec + WIN_EPOCH_SEC;
        winSec -= Math.floorMod(winSec, 300L);
        long ticks = winSec * 10_000_000L;
        byte[] data = (ticks + TRUSTED_CLIENT_TOKEN).getBytes(StandardCharsets.US_ASCII);

        byte[] digest = sha256Digest(data);
        int[] cs = cs64Digest(data, digest);
        byte[] csBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cs[0]).putInt(cs[1]).array();
        return toUpperHex(csBytes) + "-" + toUpperHex(digest);
    }

    public static String generateMuid() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return toUpperHex(bytes);
    }

    private static int rol16(int value) {
        return Integer.rotateLeft(value, 16);
    }

    private static int sigma0(int value) {
        return (value >>> 7) ^ (value << 25) ^ (value >>> 18) ^ (value << 14) ^ (value >>> 3);
    }

    private static int sigma1(int value) {
        return (value >>> 17) ^ (value << 15) ^ (value >>> 19) ^ (value << 13) ^ (value >>> 10);
    }

    private static void expandSha256Schedule(int[] words, int firstWord) {
        for (int i = firstWord; i < 64; i++) {
            int x = words[i - 2];
            int y = words[i - 15];
            words[i] = sigma1(x) + words[i - 7] + sigma0(y) + words[i - 16];
        }
    }

    private static int[] sha256Rounds(int[] state, int[] words, int firstRound) {
        int a = state[0], b = state[1], c = state[2], d = state[3];
        int e = state[4], f = state[5], g = state[6], h = state[7];
        int[] constants = (firstRound == 14) ? SHA256_BLOCK_CONSTANTS : SHA256_ROUND_CONSTANTS;

        for (int i = firstRound; i < 64; i++) {
            int s1 = Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25);
            int ch = g ^ (e & (f ^ g));
            int t1 = h + s1 + ch + constants[i] + words[i];
            int s0 = Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22);
            int maj = (a & b) | (c & (a | b));
            int t2 = s0 + maj;

            h = g;
            g = f;
            f = e;
            e = d + t1;
            d = c;
            c = b;
            b = a;
            a = t1 + t2;
        }
        return new int[]{a, b, c, d, e, f, g, h};
    }

    private static int[] sha256Init(byte[] firstSeven) {
        int[] words = new int[64];
        words[14] = ((firstSeven[0] & 0xFF) << 16)
                | ((firstSeven[1] & 0xFF) << 8)
                | (firstSeven[2] & 0xFF);
        words[15] = ((firstSeven[3] & 0xFF) << 24)
                | ((firstSeven[4] & 0xFF) << 16)
                | ((firstSeven[5] & 0xFF) << 8)
                | (firstSeven[6] & 0xFF);

        for (int i = 16; i < 30; i++) {
            int val = SHA256_SCHEDULE[i - 16];
            val += (i == 16) ? (sigma1(words[i - 2]) ^ SHA256_SIGMA1_ADJUSTMENT) : sigma1(words[i - 2]);
            val += words[i - 7];
            val += (i == 29) ? (sigma0(words[i - 15]) ^ SHA256_SIGMA0_ADJUSTMENT) : sigma0(words[i - 15]);
            words[i] = val;
        }
        words[30] = sigma1(words[28])
                + words[23]
                + sigma0(words[15])
                + words[14]
                + SHA256_ADJUSTMENT
                - SHA256_ROUND_CONSTANTS[14];

        expandSha256Schedule(words, 31);
        int[] working = sha256Rounds(SHA256_STATE, words, 14);
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) {
            out[i] = SHA256_INITIAL[i] + working[i];
        }
        return out;
    }

    private static byte[] sha256Digest(byte[] data) {
        if (data.length < 7) {
            throw new IllegalArgumentException("Token data must be at least 7 bytes");
        }
        int length = 57 + data.length;
        int zeroPad = ((55 - length) % 64 + 64) % 64;

        ByteArrayOutputStream baos = new ByteArrayOutputStream(data.length - 7 + 1 + zeroPad + 8);
        baos.write(data, 7, data.length - 7);
        baos.write(0x80);
        for (int i = 0; i < zeroPad; i++) {
            baos.write(0x00);
        }
        byte[] lenBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(length * 8L).array();
        baos.writeBytes(lenBytes);

        byte[] padded = baos.toByteArray();
        int[] state = sha256Init(Arrays.copyOf(data, 7));
        int[] words = new int[64];

        for (int offset = 0; offset < padded.length; offset += 64) {
            ByteBuffer bb = ByteBuffer.wrap(padded, offset, 64).order(ByteOrder.BIG_ENDIAN);
            for (int i = 0; i < 16; i++) {
                words[i] = bb.getInt();
            }
            expandSha256Schedule(words, 16);
            int[] working = sha256Rounds(state, words, 0);
            for (int i = 0; i < 8; i++) {
                state[i] += working[i];
            }
        }

        ByteBuffer out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        for (int s : state) {
            out.putInt(s);
        }
        return out.array();
    }

    private static List<Integer> wordsLe4Even(byte[] input) {
        int rem = input.length % 4;
        int pad = rem == 0 ? 0 : (4 - rem);
        byte[] padded = Arrays.copyOf(input, input.length + pad);
        List<Integer> words = new ArrayList<>((padded.length / 4) + 1);
        ByteBuffer bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN);
        while (bb.hasRemaining()) {
            words.add(bb.getInt());
        }
        if ((words.size() & 1) == 1) {
            words.add(0);
        }
        return words;
    }

    private static int[] cs64Digest(byte[] data, byte[] digest) {
        ByteBuffer keyBuf = ByteBuffer.wrap(digest, 0, 8).order(ByteOrder.LITTLE_ENDIAN);
        int keyA = keyBuf.getInt() | 1;
        int keyB = keyBuf.getInt() | 1;

        int factor0 = keyA * CS64_FACTOR;
        int factor1 = keyB * CS64_FACTOR;

        List<Integer> terms = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < CS64_COEFFICIENTS.length; i++) {
            int f = (i % 2 == 0) ? factor0 : factor1;
            terms.add(CS64_COEFFICIENTS[i][0] * f);
            offsets.add(CS64_COEFFICIENTS[i][1]);
        }

        byte[] prefixed = new byte[1 + data.length];
        prefixed[0] = 0x00;
        System.arraycopy(data, 0, prefixed, 1, data.length);

        List<Integer> words = wordsLe4Even(prefixed);
        for (int i = 0; i < words.size(); i++) {
            int w = words.get(i);
            int term = w * ((i % 2 == 0) ? keyA : keyB);
            int offset = rol16(w) * ((i % 2 == 0) ? 0xEF0569FB : 0xC31713DB);
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factor0;
                offset += CS64_ADJUSTMENT1;
            }
            terms.add(term);
            offsets.add(offset);
        }

        int swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int i = 0; i < terms.size(); i += 2) {
            int x = terms.get(i);
            int y = terms.get(i + 1);

            int t = rol16(offsets.get(i) + x);
            int q = t * 0x76F50F34;
            swapAcc += rol16(q) * 0xC3EFEA97 + q;

            t = rol16(offsets.get(i + 1) + y);
            q = t * 0x1881CE3C;
            swapLast = rol16(q) * 0x35BD1EC9 + q;
            swapAcc += swapLast;

            state = state * keyA + x;
            state = rol16(state) * 0xCF98B111;
            state = rol16(state) * 0x87085B9F;
            state = rol16(state) * 0x12CEB96D;
            state = rol16(state) * 0x257E1D83;
            acc += state;

            t = state * keyB + y;
            t = rol16(t) * 0xA27416F5;
            t = rol16(t) * 0xD38396FF;
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69;
            acc += state;
        }
        return new int[]{swapLast ^ state, swapAcc ^ acc};
    }

    private static String toUpperHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02X", b));
        }
        return sb.toString();
    }
}
