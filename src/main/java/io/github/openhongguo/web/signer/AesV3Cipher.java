package io.github.openhongguo.web.signer;

import java.util.Arrays;
import java.util.HexFormat;

import static io.github.openhongguo.web.signer.SigningPrimitives.putLe32;

/**
 * Custom white-box-style AES-V3 block cipher and Playback V5 constants
 * matching internal/protocol/sign/aes.go, playback_v5_aes.go, and playback_v5_constants.go.
 */
final class AesV3Cipher {
    private static final HexFormat HEX = HexFormat.of();

    static final String APP_ID = "8662";
    static final String PLAYBACK_V5_LICENSE = "646637794";
    static final byte[] PLAYBACK_V5_MAGIC = HEX.parseHex("2d4b4fca49750d433fb5ae2c226dcc56");
    static final byte[] PLAYBACK_V5_SIGN_KEY = HEX.parseHex("b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d");

    private static final byte[] PLAYBACK_V5_SBOX = HEX.parseHex(
            "53290fe9e51f316f90f74a7e034d367784ab49237cd0135cdc632c322fd3be0e2624a417ecd9151a7ff64f60730a87f9445ec6ada2f865d22b696c4188f24c0d"
                    + "f37b75510b939f6bc2fe6883e68bc8c722181ba0bdb08c9871b50c9a16b46eea8eed20ba4b8a14e0fcf1468dbbef05a93e5a9d7dcf06898635c1fd99f5de287a"
                    + "80c594daaab19b6279fbd75070cb52eb2555c456e39e7839853874e2f0013ac0b64742d8ca10e4b79c955de8b843ce4ed464a6a72ed508091c92e7b3eedd1e1d"
                    + "d12afac321618fa3d65f9167c982f43d66a53c6a1997585b346dbf9672ff37cdbc073b2dae11453304df00815476b2a13fccdb30b957a8acafe1274002485912"
                    + "38922563e36406d37a24100b7902a028044e218453c2a399199c9d13dc40c55ba67e502273850ebdc1a2e2188b8f2d9e3cb909b8c46a2a9f4a6dd93007eafa65"
                    + "b7b3a881aa908cc74f0ad76bbbb58617c37012ca05a469fd44e62eecf1e4272ce860c0ae5eadf99b20d8f0234174006f3f110d7657d01645d4eff8f71471cbfe"
                    + "1cb2f52648727bf3c9de55153e031b4d61757db63dbf7782eeafe9018a8891362fb14759ac32bab03b349aeb5a377c5156be4c8dfbe13a684bda39cf836697c8"
                    + "94545fe0f2491acea9fc6252f4ff1e0fe72bd2df6e67a7f635e5bcc6d1a5dd951d89960887a18eb40c785cdb1f80ed42299333ab98cdd67f316cd54346585dcc"
                    + "d759fb722789b08807cc0fda293f7e5e1819bb0353517020b31d3d00374952bea2c421e862040a9ec892a05b266b7a0d0cc316f483b81af39715657ffe32ad8d"
                    + "e0c13077646035236ee5363e5f900e9a7cf850a81cd9960b6df73317226f99eaa6fff15cec34acb98246639b918ab2851466a7cdfc4ad1b52c2ae95a58d3734e"
                    + "47ddd5b7560193f644ef9c408b7dee39b4d6aabf4de761e3252d4c7ba3843187745d55e6a5db05d42b45caed43c0c5d0b64bfa9d94a4a9d8f2f0e1a108dcfd28"
                    + "8fd2bc1fc7bd675412138169cb09249875ba3b68cfb11180afae104fc9789571c6dfce02413886796ae21e3c488cc21b9f423a066c2eabf98e2fdeeb5776e4f5"
                    + "d09a515ba58cbbab3e37b09fd4f6d9244df80512e84cd7956be301cf64f1429d58577cc241f3a2c655144f81aaf95a4e108da894b38970561ae9002619fbbac9"
                    + "1fa922ed202bfc62cb08e0de2a7f3631435f8b47c8a3c563b4db4071ce74c46da6fa696a9e282d1e825d663b93bfd56c48dce1884bb10fccea063929f746443f"
                    + "d830a4232e53da21a1f2d1bdfebc3a02c10a1b8ad31d04fd616590d272ac737e98eb33af60528716bee78ec0ee8699031177277d9cff32542c67caf5f4459168"
                    + "1335ae0e178f3409a7803db83892dde5b9b7f0c750e24aef077badd678a09b850b84ec1597e4963cb5e675df1c0d6fb618496ecd76c35c798325590c2fb27a5e"
    );

    private static final int[] PLAYBACK_V5_INIT = { 0xbbb5de72, 0xd4638d5b, 0x92a5f73b, 0x89f8a1c9 };
    private static final int[][] PLAYBACK_V5_CON2 = {
            { 2, 0, 3, 1 }, { 1, 3, 2, 0 }, { 3, 2, 1, 0 }, { 2, 3, 1, 0 }
    };
    private static final int[][] PLAYBACK_V5_ORDER = {
            { 0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11 },
            { 0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7 },
            { 0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7 },
            { 0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7 }
    };

    private final byte[] box;
    private final int[] con2;
    private final int[] order;
    private final byte[][] keys;

    private AesV3Cipher(byte[] box, int[] con2, int[] order, byte[][] keys) {
        this.box = box;
        this.con2 = con2;
        this.order = order;
        this.keys = keys;
    }

    static byte[] encryptPlaybackV5(byte[] data, byte[] key, byte[] iv, int timestamp) {
        int word = timestamp & 3;
        byte[] box = Arrays.copyOfRange(PLAYBACK_V5_SBOX, word * 256, (word + 1) * 256);
        AesV3Cipher cipher = new AesV3Cipher(
                box,
                PLAYBACK_V5_CON2[word],
                PLAYBACK_V5_ORDER[word],
                expandAesWith(key, PLAYBACK_V5_INIT[word], box)
        );
        int[] wire = { 6, 5, 3, 4, 2, 7, 1, 0 };
        int[] compact = { 1, 7, 3, 6, 2, 0, 4, 5 };
        byte[] plain = new byte[32];
        for (int i = 0; i < 31; i++) {
            int acc = 0;
            for (int j = 0; j < wire.length; j++) {
                int at = i * 8 + j;
                if (at < data.length) {
                    int bit = ((data[at] & 0xFF) >>> wire[j]) & 1;
                    acc |= bit << compact[j];
                }
            }
            plain[i] = (byte) acc;
        }
        plain[31] = 1;
        byte[] first = cipher.block(xorBytes(Arrays.copyOfRange(plain, 0, 16), iv));
        byte[] second = cipher.block(xorBytes(Arrays.copyOfRange(plain, 16, 32), first));
        byte[] bits = SigningPrimitives.concat(first, second);

        byte[] out = Arrays.copyOf(data, data.length);
        for (int i = 0; i < 31; i++) {
            int bi = bits[i] & 0xFF;
            for (int j = 0; j < wire.length; j++) {
                int at = i * 8 + j;
                if (at < out.length) {
                    int mask = ~(1 << wire[j]);
                    int val = ((bi >>> compact[j]) & 1) << wire[j];
                    out[at] = (byte) ((out[at] & mask) | val);
                }
            }
        }
        byte[] result = new byte[1 + out.length];
        result[0] = bits[31];
        System.arraycopy(out, 0, result, 1, out.length);
        return result;
    }

    private static byte[][] expandAesWith(byte[] key, int init, byte[] box) {
        byte[] le = new byte[4];
        putLe32(le, 0, init);
        byte[] initial = new byte[16];
        for (int i = 0; i < 4; i++) {
            System.arraycopy(le, 0, initial, i * 4, 4);
        }
        byte[] expanded = new byte[48];
        byte[] xored = xorBytes(initial, key);
        System.arraycopy(xored, 0, expanded, 0, 16);

        int rounds = 8;
        for (int i = 4; i < 12; i++) {
            int at = 4 * (i - 1);
            int a = expanded[at] & 0xFF;
            int b = expanded[at + 1] & 0xFF;
            int c = expanded[at + 2] & 0xFF;
            int d = expanded[at + 3] & 0xFF;
            if ((i & 3) == 0) {
                int t = ((init >>> (rounds & 24)) ^ (box[b] & 0xFF)) & 0xFF;
                b = box[c] & 0xFF;
                c = box[d] & 0xFF;
                d = box[a] & 0xFF;
                a = t;
            }
            rounds += 2;
            expanded[at + 4] = (byte) (a ^ (expanded[at - 12] & 0xFF));
            expanded[at + 5] = (byte) (b ^ (expanded[at - 11] & 0xFF));
            expanded[at + 6] = (byte) (c ^ (expanded[at - 10] & 0xFF));
            expanded[at + 7] = (byte) (d ^ (expanded[at - 9] & 0xFF));
        }
        byte[][] keys = new byte[12][4];
        for (int i = 0; i < 12; i++) {
            System.arraycopy(expanded, i * 4, keys[i], 0, 4);
        }
        return keys;
    }

    private static byte[] xorBytes(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length);
        for (int i = 0; i < out.length; i++) {
            out[i] ^= b[i % b.length];
        }
        return out;
    }

    private byte[] block(byte[] value) {
        byte[][] state = new byte[4][4];
        for (int i = 0; i < 4; i++) {
            System.arraycopy(value, i * 4, state[i], 0, 4);
        }
        addCon(state, 0);
        for (int i = 1; i < 3; i++) {
            sub(state);
            shift(state);
            if (i == 1) {
                shiftCon(state);
                mixColumns(state);
            }
            addCon(state, i * 4);
        }
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                state[i][j] ^= keys[4 + i][j];
            }
        }
        byte[] out = new byte[16];
        for (int i = 0; i < 4; i++) {
            System.arraycopy(state[i], 0, out, i * 4, 4);
        }
        return out;
    }

    private void addCon(byte[][] state, int keyOffset) {
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                state[i][j] ^= keys[keyOffset + i][con2[j]];
            }
        }
    }

    private void sub(byte[][] state) {
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                state[i][j] = box[state[i][j] & 0xFF];
            }
        }
        byte[][] old = { state[0].clone(), state[1].clone(), state[2].clone(), state[3].clone() };
        for (int i = 0; i < 4; i++) {
            state[i] = old[con2[i]];
        }
    }

    private void shift(byte[][] state) {
        byte[] flat = new byte[16];
        for (int i = 0; i < 4; i++) {
            System.arraycopy(state[i], 0, flat, i * 4, 4);
        }
        for (int i = 0; i < 16; i++) {
            state[i / 4][i % 4] = flat[order[i]];
        }
    }

    private void shiftCon(byte[][] state) {
        byte[][] old = { state[0].clone(), state[1].clone(), state[2].clone(), state[3].clone() };
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                state[i][j] = old[i][con2[j]];
            }
        }
    }

    private static int xt(int x) {
        int ux = x & 0xFF;
        int v = (ux << 1) & 0xFF;
        if ((ux & 128) != 0) {
            v ^= 0x1b;
        }
        return v;
    }

    private static void mixColumns(byte[][] state) {
        for (int i = 0; i < 4; i++) {
            int s0 = state[0][i] & 0xFF;
            int s1 = state[1][i] & 0xFF;
            int s2 = state[2][i] & 0xFF;
            int s3 = state[3][i] & 0xFF;
            int t = s0 ^ s1 ^ s2 ^ s3;
            state[0][i] = (byte) (s0 ^ t ^ xt(s0 ^ s1));
            state[1][i] = (byte) (s1 ^ t ^ xt(s1 ^ s2));
            state[2][i] = (byte) (s2 ^ t ^ xt(s2 ^ s3));
            state[3][i] = (byte) (s3 ^ t ^ xt(s3 ^ s0));
        }
    }
}
