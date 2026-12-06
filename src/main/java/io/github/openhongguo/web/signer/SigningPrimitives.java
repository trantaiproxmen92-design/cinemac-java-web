package io.github.openhongguo.web.signer;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;

/**
 * Low-level hashing, bit-twiddling, protobuf wire helpers, and RFC-style query encoding
 * matching internal/protocol/sign/prim.go, proto.go, sm3.go, and request.go.
 */
final class SigningPrimitives {
    private static final String UNRESERVED = "-_.!~*'()";

    private SigningPrimitives() {}

    static int rol32(int value, int count) {
        return Integer.rotateLeft(value, count & 31);
    }

    static int ror32(int value, int count) {
        return Integer.rotateRight(value, count & 31);
    }

    static long ror64(long value, int count) {
        return Long.rotateRight(value, count & 63);
    }

    static byte reverseBits(byte value) {
        int v = value & 0xFF;
        int result = 0;
        for (int i = 0; i < 8; i++) {
            result = (result << 1) | ((v >>> i) & 1);
        }
        return (byte) result;
    }

    static long zigzag(long value) {
        return (value << 1) ^ (value >> 63);
    }

    static byte[] le32(int value) {
        return new byte[] {
                (byte) value,
                (byte) (value >>> 8),
                (byte) (value >>> 16),
                (byte) (value >>> 24)
        };
    }

    static byte[] be32(int value) {
        return new byte[] {
                (byte) (value >>> 24),
                (byte) (value >>> 16),
                (byte) (value >>> 8),
                (byte) value
        };
    }

    static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    static int getBe32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    static long getLe64(byte[] b, int off) {
        return ((long) b[off] & 0xFFL)
                | (((long) b[off + 1] & 0xFFL) << 8)
                | (((long) b[off + 2] & 0xFFL) << 16)
                | (((long) b[off + 3] & 0xFFL) << 24)
                | (((long) b[off + 4] & 0xFFL) << 32)
                | (((long) b[off + 5] & 0xFFL) << 40)
                | (((long) b[off + 6] & 0xFFL) << 48)
                | (((long) b[off + 7] & 0xFFL) << 56);
    }

    static void putLe32(byte[] b, int off, int val) {
        b[off] = (byte) val;
        b[off + 1] = (byte) (val >>> 8);
        b[off + 2] = (byte) (val >>> 16);
        b[off + 3] = (byte) (val >>> 24);
    }

    static void putBe32(byte[] b, int off, int val) {
        b[off] = (byte) (val >>> 24);
        b[off + 1] = (byte) (val >>> 16);
        b[off + 2] = (byte) (val >>> 8);
        b[off + 3] = (byte) val;
    }

    static void putLe64(byte[] b, int off, long val) {
        for (int i = 0; i < 8; i++) {
            b[off + i] = (byte) (val >>> (i * 8));
        }
    }

    static byte[] md5Raw(byte[] input) {
        try {
            return MessageDigest.getInstance("MD5").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    static byte[] sha256Raw(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static int getIV(int iv, byte[] data) {
        int value = iv;
        for (int i = 0; i < data.length; i++) {
            int b = data[i] & 0xFF;
            if ((i & 1) == 0) {
                value = (value >>> 4) ^ value ^ (value << 6) ^ b;
            } else {
                int inner = (value >>> 7) ^ value ^ (b | (value << 12));
                value = ~inner;
            }
        }
        return value;
    }

    static byte[] sm3Sum(byte[] msg) {
        int[] h = {
                0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600,
                0xa96f30bc, 0x163138aa, 0xe38dee4d, 0xb0fb0e4e
        };
        byte[] padded = sm3Pad(msg);
        int[] w = new int[68];
        int[] wp = new int[64];
        for (int off = 0; off < padded.length; off += 64) {
            for (int i = 0; i < 16; i++) {
                w[i] = getBe32(padded, off + i * 4);
            }
            for (int j = 16; j < 68; j++) {
                int x = w[j - 16] ^ w[j - 9] ^ rol32(w[j - 3], 15);
                w[j] = sm3P1(x) ^ rol32(w[j - 13], 7) ^ w[j - 6];
            }
            for (int j = 0; j < 64; j++) {
                wp[j] = w[j] ^ w[j + 4];
            }
            int a = h[0], b = h[1], c = h[2], d = h[3];
            int e = h[4], f = h[5], g = h[6], hh = h[7];
            for (int j = 0; j < 64; j++) {
                int tj = j < 16 ? 0x79cc4519 : 0x7a879d8a;
                int ss1 = rol32(rol32(a, 12) + e + rol32(tj, j), 7);
                int ss2 = ss1 ^ rol32(a, 12);
                int tt1 = sm3FF(j, a, b, c) + d + ss2 + wp[j];
                int tt2 = sm3GG(j, e, f, g) + hh + ss1 + w[j];
                d = c;
                c = rol32(b, 9);
                b = a;
                a = tt1;
                hh = g;
                g = rol32(f, 19);
                f = e;
                e = sm3P0(tt2);
            }
            h[0] ^= a;
            h[1] ^= b;
            h[2] ^= c;
            h[3] ^= d;
            h[4] ^= e;
            h[5] ^= f;
            h[6] ^= g;
            h[7] ^= hh;
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            putBe32(out, i * 4, h[i]);
        }
        return out;
    }

    private static byte[] sm3Pad(byte[] msg) {
        long bitLen = ((long) msg.length) * 8L;
        int rem = (msg.length + 1) % 64;
        int zeros = (rem <= 56) ? (56 - rem) : (64 - rem + 56);
        byte[] out = new byte[msg.length + 1 + zeros + 8];
        System.arraycopy(msg, 0, out, 0, msg.length);
        out[msg.length] = (byte) 0x80;
        for (int i = 0; i < 8; i++) {
            out[out.length - 8 + i] = (byte) (bitLen >>> ((7 - i) * 8));
        }
        return out;
    }

    private static int sm3FF(int j, int x, int y, int z) {
        return j < 16 ? (x ^ y ^ z) : ((x & y) | (x & z) | (y & z));
    }

    private static int sm3GG(int j, int x, int y, int z) {
        return j < 16 ? (x ^ y ^ z) : ((x & y) | (~x & z));
    }

    private static int sm3P0(int x) {
        return x ^ rol32(x, 9) ^ rol32(x, 17);
    }

    private static int sm3P1(int x) {
        return x ^ rol32(x, 15) ^ rol32(x, 23);
    }

    static byte[] varint(long value) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(10);
        long v = value;
        while ((v & ~0x7FL) != 0) {
            baos.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        baos.write((int) v);
        return baos.toByteArray();
    }

    static byte[] protoKey(int tag, int wire) {
        return varint((Integer.toUnsignedLong(tag) << 3) | (wire & 7L));
    }

    static byte[] protoBytes(int tag, byte[] body) {
        if (body == null || body.length == 0) {
            return new byte[0];
        }
        return concat(protoKey(tag, 2), varint(body.length), body);
    }

    static byte[] protoString(int tag, String s) {
        return protoBytes(tag, s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] protoSInt(int tag, long value) {
        return concat(protoKey(tag, 0), varint(zigzag(value)));
    }

    static byte[] protoFloat(int tag, float value) {
        return concat(protoKey(tag, 5), le32(Float.floatToRawIntBits(value)));
    }

    static byte[] protoEmpty(int tag) {
        return concat(protoKey(tag, 2), new byte[] { 0 });
    }

    static byte[] pbVarint(int tag, long value) {
        return concat(protoKey(tag, 0), varint(value));
    }

    static byte[] pbBytes(int tag, byte[] body) {
        byte[] b = body == null ? new byte[0] : body;
        return concat(protoKey(tag, 2), varint(b.length), b);
    }

    static byte[] pbString(int tag, String s) {
        return pbBytes(tag, s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) {
            if (p != null) {
                total += p.length;
            }
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            if (p != null && p.length > 0) {
                System.arraycopy(p, 0, out, pos, p.length);
                pos += p.length;
            }
        }
        return out;
    }

    static String encodeQuery(List<Map.Entry<String, String>> pairs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                sb.append('&');
            }
            Map.Entry<String, String> p = pairs.get(i);
            sb.append(encodeComponent(p.getKey())).append('=').append(encodeComponent(p.getValue()));
        }
        return sb.toString();
    }

    static String encodeComponent(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder b = new StringBuilder(bytes.length);
        for (byte raw : bytes) {
            int c = raw & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || UNRESERVED.indexOf(c) >= 0) {
                b.append((char) c);
            } else {
                b.append('%');
                b.append(Character.toUpperCase(Character.forDigit((c >>> 4) & 0xF, 16)));
                b.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return b.toString();
    }

    static String queryValue(String query, String name) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            String k = eq >= 0 ? part.substring(0, eq) : part;
            if (urlDecode(k).equals(name)) {
                return eq >= 0 ? urlDecode(part.substring(eq + 1)) : "";
            }
        }
        return "";
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
