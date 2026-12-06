package io.github.openhongguo.web.signer;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;

import static io.github.openhongguo.web.signer.AesV3Cipher.APP_ID;
import static io.github.openhongguo.web.signer.AesV3Cipher.PLAYBACK_V5_LICENSE;
import static io.github.openhongguo.web.signer.AesV3Cipher.PLAYBACK_V5_MAGIC;
import static io.github.openhongguo.web.signer.AesV3Cipher.PLAYBACK_V5_SIGN_KEY;
import static io.github.openhongguo.web.signer.SigningPrimitives.*;

/**
 * Pure-Java implementation of x-gorgon, x-helios, and x-medusa v5
 * matching internal/protocol/sign/{gorgon,helios,medusa,medusa_device,medusa_v5}.go.
 */
final class MedusaSigner {
    private static final HexFormat HEX_LOWER = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final int MEDUSA_V5_VERSION = 5;
    private static final String MEDUSA_V5_SDK_VERSION = "v04.10.03-ml-android";
    private static final int MEDUSA_V5_SDK_CODE = 0x040a0300;
    private static final String MEDUSA_V5_ENV_VERSION = "v04.10.03.04-bugfix";
    private static final byte MEDUSA_V5_PACKED_HEAD = (byte) 0xca;
    private static final String NOT_SET = "!notset!";
    private static final int UNSET_INT = -999999;
    private static final String NO_PERM = "!noperm!";
    private static final int NO_PERM_INT = -888888;
    private static final long MEDUSA_INSTALL_ANCHOR = 1795440816000L;
    private static final long MEDUSA_DEVICE_STATUS = 369L;

    private static final byte[] MEDUSA_EMULATOR_FLAGS = { 0x08, 0, 0, 0, 0, 0, 0, 0 };
    private static final byte[] MEDUSA_DEVICE_FLAGS = { 0x04, 0x05, 0, 0, 0, 0, 0, 0 };

    private static final long PROCESS_LAUNCH_MILLIS = System.currentTimeMillis();
    private static final long PROCESS_PID = 3000L + (Math.abs(System.nanoTime()) % 25000L);
    private static final long PROCESS_PPID = 500L + ((Math.abs(System.nanoTime()) / 25000L) % 700L);
    private static final AtomicLong MEDUSA_COUNTER = new AtomicLong(20L + (Math.abs(System.nanoTime()) % 100L));

    private MedusaSigner() {}

    record Entropy(
            int messageRandom,
            int keyRandom,
            int packedRandom,
            int gorgonRandom,
            int heliosRandom
    ) {
        static Entropy draw() {
            byte[] buf = new byte[16];
            RANDOM.nextBytes(buf);
            return new Entropy(
                    getLe32(buf, 0) & 0x7fffffff,
                    getLe32(buf, 4) & 0x7fffffff,
                    getLe32(buf, 8) & 0x7fffffff,
                    ((buf[12] & 0xFF) | ((buf[13] & 0xFF) << 8)),
                    getLe32(buf, 12)
            );
        }
    }

    record MedusaDevice(
            String appVersion,
            String model,
            String brand,
            String osVersion,
            long installMillis,
            float storageGB,
            float storageFreeGB,
            float memoryGB,
            float memoryFreeGB
    ) {
        static MedusaDevice fromQuery(String query, String deviceId) {
            String model = queryValue(query, "device_type");
            if (model.isEmpty()) {
                return null;
            }
            byte[] h = sha256Raw(("medusa-device\0" + deviceId).getBytes(StandardCharsets.UTF_8));
            float[] storages = { 106.83f, 108.57f, 229.36f, 233.91f, 487.62f };
            float[] memories = { 5.37f, 7.42f, 11.18f, 15.07f };
            long p0 = Integer.toUnsignedLong(getLe32(h, 0)) % 5;
            long p1 = Integer.toUnsignedLong(getLe32(h, 4)) % 400;
            long p2 = Integer.toUnsignedLong(getLe32(h, 8)) % 4;
            long p3 = Integer.toUnsignedLong(getLe32(h, 12)) % 90;
            long day = 24L * 60L * 60L * 1000L;
            long p4 = Integer.toUnsignedLong(getLe32(h, 16)) % (20L * day);
            long p5 = Integer.toUnsignedLong(getLe32(h, 20)) % 500;
            long p6 = Integer.toUnsignedLong(getLe32(h, 24)) % 900;

            float storage = storages[(int) p0] + p1 / 1000.0f;
            float memory = memories[(int) p2] + p3 / 1000.0f;
            return new MedusaDevice(
                    queryValue(query, "version_name"),
                    model,
                    queryValue(query, "device_brand"),
                    queryValue(query, "os_version"),
                    MEDUSA_INSTALL_ANCHOR - day - p4,
                    storage,
                    storage * (0.25f + p5 / 1000.0f),
                    memory,
                    0.35f + p6 / 1000.0f
            );
        }
    }

    record MedusaV5Input(byte[] querySm3, byte[] bodyMd5, byte[] digest, int ts) {
        static MedusaV5Input tryBuild(String query, byte[] body, int ts) {
            byte[] querySm3 = sm3Sum(query.getBytes(StandardCharsets.UTF_8));
            byte[] bodyMd5 = (body != null) ? md5Raw(body) : new byte[16];
            byte[] digest = F13V5.compute(querySm3, bodyMd5, ts);
            if (digest == null) {
                return null;
            }
            return new MedusaV5Input(querySm3, bodyMd5, digest, ts);
        }
    }

    static byte[] flagsFor(MedusaDevice device) {
        return device != null ? MEDUSA_DEVICE_FLAGS : MEDUSA_EMULATOR_FLAGS;
    }

    static String xGorgonFlags(String query, byte[] body, boolean hasBody, int khronos, int random, byte[] flags) {
        byte[] queryMd5 = md5Raw(query.getBytes(StandardCharsets.UTF_8));
        byte[] bodyMd5 = hasBody ? md5Raw(body) : new byte[16];
        byte[] input = new byte[20];
        System.arraycopy(queryMd5, 0, input, 0, 4);
        System.arraycopy(bodyMd5, 0, input, 4, 4);
        // bytes 8..11 remain 0
        putLe32(input, 12, MEDUSA_V5_SDK_CODE);
        putBe32(input, 16, khronos);

        byte[] key = {
                0x4a, flags[0], 0x16, (byte) ((random >>> 8) & 0xFF),
                0x47, 0x6c, flags[1], (byte) (random & 0xFF)
        };
        byte[] out = rc4Gorgon(input, key);
        for (int i = 0; i < out.length; i++) {
            int val = out[i] & 0xFF;
            int swapped = ((val >>> 4) | (val << 4)) & 0xFF;
            int next = (i + 1 < out.length) ? (out[i + 1] & 0xFF) : (out[0] & 0xFF);
            int rev = reverseBits((byte) (next ^ swapped)) & 0xFF;
            out[i] = (byte) (~(rev ^ 20));
        }
        byte[] result = concat(
                new byte[] { (byte) 0x84, 0x04, (byte) (random & 0xFF), (byte) ((random >>> 8) & 0xFF), flags[0], flags[1] },
                out
        );
        return HEX_LOWER.formatHex(result);
    }

    private static byte[] rc4Gorgon(byte[] data, byte[] key) {
        byte[] s = new byte[256];
        for (int i = 0; i < 256; i++) {
            s[i] = (byte) i;
        }
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + (s[i] & 0xFF) + (key[i % key.length] & 0xFF)) & 255;
            s[i] = s[j];
        }
        byte[] out = new byte[data.length];
        int i = 0;
        j = 0;
        for (int k = 0; k < data.length; k++) {
            i++;
            int x = s[i & 255] & 0xFF;
            j += x;
            byte y = s[j & 255];
            s[i & 255] = y;
            int yi = y & 0xFF;
            out[k] = (byte) ((data[k] & 0xFF) ^ (s[(yi + yi) & 255] & 0xFF));
        }
        return out;
    }

    static String heliosV5(int ts, int random) {
        byte[] seed = md5Raw(concat(le32(random), APP_ID.getBytes(StandardCharsets.UTF_8)));
        byte[] ascii = HEX_LOWER.formatHex(seed).getBytes(StandardCharsets.UTF_8);
        long[] words = new long[4];
        for (int i = 0; i < 4; i++) {
            words[i] = getLe64(ascii, i * 8);
        }
        long[] table = diffuse(words);
        String rawText = Integer.toUnsignedString(ts) + "-" + PLAYBACK_V5_LICENSE + "-" + APP_ID;
        byte[] textBytes = rawText.getBytes(StandardCharsets.UTF_8);
        int pad = 16 - (textBytes.length % 16);
        byte[] text = Arrays.copyOf(textBytes, textBytes.length + pad);
        Arrays.fill(text, textBytes.length, text.length, (byte) pad);

        byte[] out = new byte[4 + text.length];
        System.arraycopy(le32(random), 0, out, 0, 4);
        int pos = 4;
        for (int at = 0; at < text.length; at += 16) {
            long a = getLe64(text, at);
            long b = getLe64(text, at + 8);
            for (int r = 0; r < 34; r++) {
                b = table[r] ^ (a + ror64(b, 8));
                a = b ^ ror64(a, 61);
            }
            putLe64(out, pos, a);
            putLe64(out, pos + 8, b);
            pos += 16;
        }
        return Base64.getEncoder().encodeToString(out);
    }

    private static long[] diffuse(long[] words) {
        long[] table = new long[35];
        table[0] = words[0];
        long b0 = words[0];
        long b8 = words[1];
        long q0 = words[2];
        long q1 = words[3];
        for (long i = 0; i < 34; i++) {
            long x8 = ror64(b8, 8) + b0;
            x8 ^= i;
            long nextQ = x8;
            x8 ^= ror64(b0, 61);
            table[(int) i + 1] = x8;
            b0 = x8;
            b8 = q0;
            q0 = q1;
            q1 = nextQ;
        }
        return table;
    }

    static String assembleMedusaV5(MedusaV5Input in, String deviceId, MedusaDevice device, Entropy rnd) {
        byte[] flags = flagsFor(device);
        byte[] msg = medusaV5Message(in, deviceId, device, rnd, flags);
        return sealMedusaV5(msg, in, rnd, flags);
    }

    private static byte[] medusaV5Message(
            MedusaV5Input in,
            String deviceId,
            MedusaDevice device,
            Entropy rnd,
            byte[] flags
    ) {
        long ts = Integer.toUnsignedLong(in.ts());
        final long unset = 694367L;
        byte[] counters;
        byte[] appVersion;
        if (device != null) {
            counters = concat(
                    protoSInt(1, MEDUSA_COUNTER.incrementAndGet()),
                    protoSInt(2, 5),
                    protoSInt(3, unset),
                    protoSInt(5, unset)
            );
            appVersion = protoString(7, device.appVersion());
        } else {
            counters = concat(
                    protoSInt(1, unset),
                    protoSInt(2, unset),
                    protoSInt(3, unset),
                    protoSInt(5, unset)
            );
            appVersion = new byte[0];
        }
        return concat(
                protoBytes(1, PLAYBACK_V5_MAGIC),
                protoSInt(2, MEDUSA_V5_VERSION),
                protoSInt(3, Integer.toUnsignedLong(rnd.messageRandom())),
                protoString(4, APP_ID),
                protoString(5, deviceId),
                protoString(6, PLAYBACK_V5_LICENSE),
                appVersion,
                protoString(8, MEDUSA_V5_SDK_VERSION),
                protoSInt(9, MEDUSA_V5_SDK_CODE),
                protoBytes(10, flags),
                protoSInt(12, ts),
                protoBytes(13, in.digest()),
                protoBytes(14, Arrays.copyOfRange(in.querySm3(), 0, 6)),
                protoBytes(15, counters),
                protoSInt(17, ts),
                protoString(20, "none"),
                protoSInt(21, MEDUSA_DEVICE_STATUS),
                protoBytes(23, medusaV5Env(ts, deviceId, device, rnd)),
                protoString(24, medusaV5JSON())
        );
    }

    private static byte[] medusaV5Env(long ts, String deviceId, MedusaDevice device, Entropy rnd) {
        long clock18 = 766353820L;
        long clock19 = 16L;
        long clock20 = -1072050540L;
        String channel = "xiaomi_8662_64";
        if (device != null) {
            long uptime = Math.max(1L, ts - PROCESS_LAUNCH_MILLIS / 1000L);
            String version = (device.appVersion() == null || device.appVersion().isEmpty()) ? NOT_SET : device.appVersion();
            long nowMillis = ts * 1000L + (Integer.toUnsignedLong(rnd.messageRandom()) % 1000L);
            return concat(
                    protoSInt(1, uptime),
                    protoString(6, MEDUSA_V5_ENV_VERSION),
                    protoSInt(7, PROCESS_PID),
                    protoString(8, channel),
                    protoBytes(12, medusaV5DeviceBlock(deviceId, device, nowMillis)),
                    protoEmpty(13),
                    protoString(14, version),
                    protoSInt(15, PROCESS_PPID),
                    protoSInt(18, ts + clock18),
                    protoSInt(19, ts + clock19),
                    protoSInt(20, ts + clock20)
            );
        }
        return concat(
                protoString(6, MEDUSA_V5_ENV_VERSION),
                protoSInt(7, PROCESS_PID),
                protoString(8, channel),
                protoBytes(12, medusaV5EmulatorDevice(deviceId)),
                protoEmpty(13),
                protoString(14, NOT_SET),
                protoSInt(15, PROCESS_PPID),
                protoSInt(18, ts + clock18),
                protoSInt(19, ts + clock19),
                protoSInt(20, ts + clock20)
        );
    }

    private static byte[] medusaV5EmulatorDevice(String deviceId) {
        byte[] out = concat(protoSInt(1, 1), protoString(3, APP_ID), protoString(4, deviceId));
        for (int tag = 5; tag <= 40; tag++) {
            if (tag == 5 || tag == 6 || (tag >= 11 && tag <= 13) || tag == 15 || tag == 22 || (tag >= 30 && tag <= 37)) {
                out = concat(out, protoString(tag, NOT_SET));
            } else if ((tag >= 7 && tag <= 10) || tag == 14 || (tag >= 23 && tag <= 25) || tag == 27 || tag == 29 || tag == 38) {
                out = concat(out, protoSInt(tag, UNSET_INT));
            } else if (tag >= 16 && tag <= 21) {
                out = concat(out, protoFloat(tag, UNSET_INT));
            } else if (tag == 26 || tag == 28 || tag == 40) {
                out = concat(out, protoSInt(tag, PROCESS_LAUNCH_MILLIS));
            }
        }
        return out;
    }

    private static byte[] medusaV5DeviceBlock(String deviceId, MedusaDevice d, long nowMillis) {
        return concat(
                protoSInt(1, 1),
                protoString(3, APP_ID),
                protoString(4, deviceId),
                protoString(5, NOT_SET),
                protoString(6, NO_PERM),
                protoSInt(7, NO_PERM_INT),
                protoSInt(8, NO_PERM_INT),
                protoSInt(9, 2),
                protoSInt(10, NO_PERM_INT),
                protoString(11, NOT_SET),
                protoString(12, "Asia/Shanghai,8"),
                protoString(13, "zh_CN"),
                protoSInt(14, 8),
                protoFloat(16, d.storageGB()),
                protoFloat(17, d.storageFreeGB()),
                protoFloat(18, d.memoryGB()),
                protoFloat(19, d.memoryFreeGB()),
                protoFloat(20, d.storageGB() * 2.0f),
                protoFloat(21, d.storageFreeGB() * 2.0f),
                protoString(22, nonEmpty(d.osVersion())),
                protoSInt(23, 60),
                protoSInt(24, 10),
                protoSInt(25, d.installMillis()),
                protoSInt(26, PROCESS_LAUNCH_MILLIS + 540),
                protoSInt(27, d.installMillis()),
                protoSInt(28, nowMillis),
                protoSInt(29, 1),
                protoString(30, nonEmpty(d.model())),
                protoString(31, nonEmpty(d.brand())),
                protoString(32, NOT_SET),
                protoString(33, NOT_SET),
                protoString(34, NOT_SET),
                protoString(35, nonEmpty(d.brand())),
                protoString(36, NOT_SET),
                protoSInt(38, 3),
                protoSInt(40, PROCESS_LAUNCH_MILLIS)
        );
    }

    private static String nonEmpty(String s) {
        return (s == null || s.isEmpty()) ? NOT_SET : s;
    }

    private static String medusaV5JSON() {
        return "{\"cmr\":16777216,\"cmr2\":16777216,\"un_h\":2398682137,\"vpn\":0,\"sts\":27,\"kd\":0,"
                + "\"fkd\":1963693275,\"pd\":1442983616,"
                + "\"lp\":\"2|520830913092|521433182354|2078052786776|1081701896\","
                + "\"fl\":\"0|0|2523408538|2586339478|997724116|0|0|0|0|606600138\","
                + "\"dyn\":\"\",\"do\":0,\"tk\":true}";
    }

    private static String sealMedusaV5(byte[] message, MedusaV5Input in, Entropy rnd, byte[] flags) {
        int ts = in.ts();
        int keyRnd = rnd.keyRandom();
        byte[] khBuf = concat(PLAYBACK_V5_SIGN_KEY, le32(keyRnd), PLAYBACK_V5_SIGN_KEY);
        byte[] hash = sm3Sum(khBuf);
        int d1 = (keyRnd >>> 16) & 0xFF;
        int d2 = ((d1 << 11) | (keyRnd >>> 24)) ^ (d1 >>> 5) ^ d1;
        byte[] seed = le32(~d2);

        byte[] xored = xmxor(message, hash);
        byte[] transformed = concat(flags, xored);
        for (int i = 0, j = transformed.length - 1; i < j; i++, j--) {
            byte tmp = transformed[i];
            transformed[i] = transformed[j];
            transformed[j] = tmp;
        }
        for (int i = 0; i < transformed.length; i++) {
            transformed[i] ^= seed[(~i) & 3];
        }

        int check = 0x18000001 | ((in.querySm3()[0] & 63) << 14) | ((in.digest()[0] & 63) << 8);
        byte[] packed = concat(
                new byte[] { MEDUSA_V5_PACKED_HEAD },
                le32(rnd.packedRandom()),
                le32(check),
                transformed,
                new byte[] { (byte) (keyRnd >>> 16), (byte) (keyRnd >>> 24) }
        );
        byte[] key = md5Raw(Arrays.copyOfRange(PLAYBACK_V5_SIGN_KEY, 0, 16));
        byte[] iv = md5Raw(Arrays.copyOfRange(PLAYBACK_V5_SIGN_KEY, 16, 32));
        byte[] encrypted = AesV3Cipher.encryptPlaybackV5(packed, key, iv, ts);
        byte[] prefix = concat(le32(MEDUSA_V5_VERSION), PLAYBACK_V5_MAGIC);
        for (int i = 0; i < prefix.length; i++) {
            prefix[i] ^= (byte) (ts >>> ((i & 3) * 8));
        }
        return Base64.getEncoder().encodeToString(concat(
                prefix,
                new byte[] { (byte) keyRnd, (byte) (keyRnd >>> 8), 0, 1 },
                encrypted
        ));
    }

    private static byte[] xmxor(byte[] data, byte[] key) {
        int n = data.length;
        int[] encoded = new int[n];
        for (int i = 0; i < n; i++) {
            int at = (i * 4) & 28;
            int d0 = key[at] & 0xFF;
            int d1 = key[at + 1] & 0xFF;
            int v = data[i] & 0xFF;
            int rot4 = ((v << 4) | (v >>> 4)) & 0xFF;
            int d2 = (rot4 + d0) & 0xFF;
            d2 = ((~d2) ^ d1) & 0xFF;
            d2 = ((d2 << 3) | (d2 >>> 5)) & 0xFF;
            d2 = (d2 + d1) & 0xFF;
            d2 = (d2 ^ d0) & 0xFF;
            encoded[n - i - 1] = (~d2) & 0xFF;
        }
        int last = encoded[n - 1] ^ encoded[n - 2];
        int first = encoded[0];
        encoded[0] = ((~last) + first) & 0xFF;
        encoded[1] = ((encoded[0] ^ encoded[n - 1] ^ 254) + encoded[1]) & 0xFF;
        int shifted = ((encoded[1] << 3) | (encoded[1] >>> 5)) & 0xFF;
        int fix2 = ((last - first) & 0xFF) ^ (shifted ^ 2);
        encoded[2] = (encoded[2] + fix2) & 0xFF;
        for (int i = 0; i < n - 4; i++) {
            int sh = ((encoded[i + 2] << 3) | (encoded[i + 2] >>> 5)) & 0xFF;
            int temp = sh ^ encoded[i + 1] ^ ((i + 3) & 0xFF);
            encoded[i + 3] = ((~temp) + encoded[i + 3]) & 0xFF;
        }
        encoded[n - 1] = (encoded[n - 1] ^ encoded[n - 2]) & 0xFF;
        int sum = 0;
        for (int i = 1; i < n; i++) {
            sum = (sum + encoded[i]) & 0xFF;
        }
        encoded[0] = ((encoded[0] ^ encoded[1]) + sum) & 0xFF;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) encoded[i];
        }
        return out;
    }
}
