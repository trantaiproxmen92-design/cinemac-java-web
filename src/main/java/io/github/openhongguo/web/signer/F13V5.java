package io.github.openhongguo.web.signer;

import java.util.Arrays;

import static io.github.openhongguo.web.signer.SigningPrimitives.*;

/**
 * x-medusa field 13 digest (variants 5 and 12) matching internal/protocol/sign/f13.go and f13_v5.go.
 */
final class F13V5 {
    private static final int[] BRANCH0_TT = {
            0xebb64faf, 0x07aadcc2, 0xcf3187bf, 0xe01138ff, 0x6d0bfcff, 0x5a30a3be, 0xb41ad638, 0x34180eb8,
            0xf233eb6f, 0xb1a584cc, 0xccc30dc7, 0x47d1db51, 0xd55653de, 0x70a84fa1, 0x57473c12, 0xf76f0288,
            0x2c077f0a, 0xda0dcad0, 0xfbb86f6c, 0xfdc4cf00, 0x688a020d, 0xe676c6a6, 0x8cd6338b, 0x1a3c8d0e,
            0xcce8b06b, 0x6ad0ed0b, 0xa0522717, 0xdc71ac83, 0x2285db71, 0xd5b4dda6, 0x736f8650, 0x6560306c,
            0x617ce2a6, 0xe423417e, 0x0a40e143, 0x544e4032, 0x88dffb2a, 0x716c1ae0, 0x4c467a88, 0x05b23bb3,
            0xe1d0b866, 0xbaa3dcb8, 0xae3374d3, 0xc3381a50, 0x1702f75b, 0xfe6da368, 0xf0b4cf48, 0x4e0ffbb8,
            0x72aad10d, 0x26c53a3d, 0xf2bce0f6, 0xb4557581, 0x4a257fdd, 0x8c3182a2, 0xab0b3b86, 0x3d5dfb14,
            0x4f103634, 0xd37b52d7, 0x444eff16, 0xeb0a33d1, 0x6ca86f6e, 0x00284ba7, 0x08387cfa, 0x5fb37586
    };

    private static final int[] BRANCH0_INIT = {
            0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
            984304912, (int) 3005047866L, (int) 2874125293L, (int) 2152413264L
    };

    private static final int[] F13_V5_IV = { 0x79e0f2fb, 0xc8b52570, 0xebc2f8cd, 0x7c104d93 };
    private static final int[] F13_V5_FINAL = { 0x19be4866, 0xe85986b4, 0xe19b326e, 0x71d1d7d4 };
    private static final byte[] F13_V5_PAD = { (byte) 0x84, (byte) 0x96, 0x77, (byte) 0x9d, (byte) 0xd4, 0x15, 0x0b, (byte) 0xf8 };
    private static final int[] F13_V5_K = {
            0xa7aefe20, 0x7149f1d6, 0x47e4ca07, 0xe9b58f67, 0x93b924de, 0xc614d0f5, 0x38afe0ef, 0xb2bbad73,
            0xe24444c3, 0x9d3aec9b, 0xdf7b37e4, 0xd8b16d40, 0xf8ac31b8, 0x76b9a90b, 0x31d833ee, 0x953fce64,
            0x6a6b2b48, 0x8c138276, 0x6d24a010, 0x18da124b, 0xbbeb82ee, 0x39f7ea56, 0x149f4fe1, 0x229946bc,
            0x0327f309, 0xf4f50e66, 0x62d569aa, 0x78419f92, 0x4db088a7, 0x7430a018, 0xf31d88f4, 0x2f4ed651,
            0x9b13fe59, 0x45c5910d, 0x374bf0ec, 0xd5a5b69e, 0xefaceb16, 0x714f4811, 0x4c98233b, 0xc9e6e7b1,
            0xd0623b3f, 0xdf5e4f6f, 0xccb31244, 0xaddab856, 0x6faf9c9e, 0x62804e10, 0x6fa7e29d, 0x7e429d51,
            0xcdb31e01, 0xb339e419, 0xe497a8a3, 0xebeca6bc, 0x1746cd57, 0xfbf4f54a, 0xd5ea2a8b, 0xb4f02ed2,
            0x0512b192, 0xefad4d29, 0xd59bec05, 0x2a1436e2, 0xfaea73c1, 0x1ebdbae8, 0x8ff257bd, 0x2d59351d
    };
    private static final int[] F13_V5_ORDER = {
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            0, 10, 5, 14, 3, 4, 15, 13, 6, 1, 12, 8, 9, 7, 11, 2,
            8, 10, 3, 1, 14, 3, 7, 2, 5, 0, 13, 9, 11, 4, 15, 12,
            8, 9, 15, 10, 2, 6, 5, 13, 13, 1, 7, 3, 11, 14, 4, 12
    };
    private static final int[] F13_V5_SHIFT = {
            7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
            5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
            4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
            6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
    };

    private F13V5() {}

    static int variant(byte[] querySm3, byte[] bodyMd5, int ts) {
        return getIV(getIV(getIV(0x20230928, querySm3), bodyMd5), le32(ts)) & 15;
    }

    static byte[] compute(byte[] querySm3, byte[] bodyMd5, int ts) {
        int v = variant(querySm3, bodyMd5, ts);
        byte[] head;
        if (v == 5) {
            head = headMD5(querySm3, bodyMd5, ts);
        } else if (v == 12) {
            head = headSHA(querySm3, bodyMd5, ts);
        } else {
            return null;
        }
        return concat(head, tail(head));
    }

    private static byte[] tail(byte[] head) {
        int h = 0x20220420;
        for (int i = 0; i < 8; i++) {
            int cb = head[i] & 0xFF;
            if ((i & 1) == 0) {
                h = (h << 7) ^ cb ^ (h >>> 3) ^ h;
            } else {
                h = ~(((h << 11) | cb) ^ (h >>> 5) ^ h);
            }
        }
        byte[] out = le32(h);
        out[0] &= (byte) 0xdb;
        out[3] ^= 1;
        return out;
    }

    private static byte[] headMD5(byte[] querySm3, byte[] bodyMd5, int ts) {
        byte[] in = new byte[52];
        System.arraycopy(querySm3, 0, in, 0, 32);
        System.arraycopy(bodyMd5, 0, in, 32, 16);
        putLe32(in, 48, ts);

        byte[] pad = new byte[8];
        for (int i = 0; i < 8; i++) {
            pad[i] = ror8(F13_V5_PAD[i], (ts - 1) & 7);
        }
        int[] m = {
                getLe32(in, 36), getLe32(in, 32), getLe32(pad, 0), getLe32(in, 24),
                getLe32(in, 40), getLe32(in, 28), getLe32(pad, 4), getLe32(in, 44),
                getLe32(in, 0), getLe32(in, 4), getLe32(in, 8), 0x1a0,
                getLe32(in, 48), getLe32(in, 16), getLe32(in, 20), getLe32(in, 12)
        };

        int[] iv = new int[4];
        for (int i = 0; i < 4; i++) {
            iv[i] = ror32(F13_V5_IV[i], (ts + 2) & 31);
        }
        int a = iv[0], b = iv[1], c = iv[2], d = iv[3];
        for (int i = 0; i < 64; i++) {
            int f;
            int quarter = i / 16;
            if (quarter == 0) {
                f = d ^ (b & (c ^ d));
            } else if (quarter == 1) {
                f = c ^ (d & (b ^ c));
            } else if (quarter == 2) {
                f = b ^ c ^ d;
            } else {
                f = c ^ (b | ~d);
            }
            int k = ror32(F13_V5_K[i], (ts + 3 + quarter) & 31);
            int x = a + f + m[F13_V5_ORDER[i]] + k;
            int nextB = b + rol32(x, F13_V5_SHIFT[i]);
            a = d;
            d = c;
            c = b;
            b = nextB;
        }
        int[] state = { a, b, c, d };
        byte[] out = new byte[16];
        for (int i = 0; i < 4; i++) {
            putLe32(out, i * 4, (iv[i] + state[i]) ^ ror32(F13_V5_FINAL[i], (ts + 8) & 31));
        }
        return out;
    }

    private static byte[] headSHA(byte[] querySm3, byte[] bodyMd5, int ts) {
        final int seed = 0x9d4a97c2;
        int count = seed + ts;
        int[] table = new int[BRANCH0_TT.length];
        for (int i = 0; i < BRANCH0_TT.length; i++) {
            table[i] = ror32(BRANCH0_TT[i], count + 1);
        }
        byte[] pad = { (byte) 0xfa, 0x45, 0x61, (byte) 0xd7 };
        int shift = (count + 2) & 7;
        for (int i = 0; i < pad.length; i++) {
            int v = pad[i] & 0xFF;
            pad[i] = (byte) (((v | (v << 8)) >>> shift) & 0xFF);
        }
        byte[] block = concat(
                querySm3, bodyMd5, le32(ts), pad,
                new byte[] { 0, 0, 0, 0, 0, 0, 1, (byte) 0xa0 }
        );
        int[] words = expandWords(block);
        int[] initial = new int[BRANCH0_INIT.length];
        for (int i = 0; i < BRANCH0_INIT.length; i++) {
            initial[i] = ror32(BRANCH0_INIT[i], count);
        }
        int[] rounds = { 96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7 };
        int[] state = mixRounds(Arrays.copyOf(initial, initial.length), rounds, words, table, seed);
        byte[] result = new byte[32];
        for (int i = 0; i < state.length; i++) {
            putBe32(result, i * 4, state[i] + initial[i]);
        }
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (byte) (result[i] ^ result[i + 16]);
        }
        return out;
    }

    private static int[] expandWords(byte[] data) {
        int[] di = new int[16 + 112];
        int len = 0;
        for (int off = 0; off + 4 <= data.length; off += 4) {
            di[len++] = getBe32(data, off);
        }
        int di0 = di[0];
        for (int i = 0; i < 112; i++) {
            int di1 = di[i + 1];
            int di14 = di[i + 14];
            int r1 = rol32(di1, 14) ^ rol32(di1, 25) ^ (di1 >>> 3);
            int r2 = rol32(di14, 13) ^ rol32(di14, 15) ^ (di14 >>> 10);
            di[len++] = di0 + di[i + 9] + r1 + r2;
            di0 = di1;
        }
        return di;
    }

    private static int[] mixRounds(int[] state, int[] rounds, int[] di, int[] tt, int ivV1) {
        int total = rounds[0];
        for (int i = 0; i < total; i++) {
            int base = ivV1 + i;
            int w = di[base & 127];
            int n1 = ((state[rounds[3]] ^ state[rounds[4]]) & state[rounds[1]]) ^ state[rounds[3]];
            int n2 = rol32(state[rounds[1]], 26) ^ rol32(state[rounds[1]], 21) ^ rol32(state[rounds[1]], 7);
            int n4 = w + n1 + n2 + tt[base & 63] + state[rounds[5]];
            int n5 = rol32(state[rounds[2]], 30) ^ rol32(state[rounds[2]], 19) ^ rol32(state[rounds[2]], 10);
            int n6 = (state[rounds[2]] & state[rounds[6]]) | ((state[rounds[2]] | state[rounds[6]]) & state[rounds[7]]);
            int n7 = n5 + n6;
            int old = state[rounds[9]];
            int last = state[state.length - 1];
            System.arraycopy(state, 0, state, 1, state.length - 1);
            state[0] = last;
            state[rounds[10]] = n7 + n4;
            state[rounds[8]] = old + n4;
        }
        return state;
    }

    private static byte ror8(byte value, int count) {
        int v = value & 0xFF;
        int c = count & 7;
        return (byte) (((v >>> c) | (v << (8 - c))) & 0xFF);
    }
}
