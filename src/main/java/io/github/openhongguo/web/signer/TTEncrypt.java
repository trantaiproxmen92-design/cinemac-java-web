package io.github.openhongguo.web.signer;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Portable tt-data envelope matching internal/protocol/tt_encrypt.go.
 */
public final class TTEncrypt {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] CONSTANT = HEX.parseHex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524"
                    + "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    );
    private static final byte[] PREFIX = HEX.parseHex(
            "3176c9b6d71579d7e82179c9e7cbde787b54d541bad3b15f2e8fed92293fa25a"
    );

    private TTEncrypt() {}

    public static byte[] encrypt(byte[] input) {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] prefixHash = sha512.digest(PREFIX);

            sha512.reset();
            sha512.update(prefixHash);
            sha512.update(CONSTANT);
            byte[] keyIv = sha512.digest();

            sha512.reset();
            byte[] digest = sha512.digest(input);

            byte[] plain = new byte[digest.length + input.length];
            System.arraycopy(digest, 0, plain, 0, digest.length);
            System.arraycopy(input, 0, plain, digest.length, input.length);

            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(Arrays.copyOfRange(keyIv, 0, 16), "AES"),
                    new IvParameterSpec(Arrays.copyOfRange(keyIv, 16, 32))
            );
            byte[] encrypted = cipher.doFinal(plain);

            byte[] out = new byte[6 + PREFIX.length + encrypted.length];
            out[0] = 0x74;
            out[1] = 0x63;
            out[2] = 0x05;
            out[3] = 0x10;
            out[4] = 0x00;
            out[5] = 0x00;
            System.arraycopy(PREFIX, 0, out, 6, PREFIX.length);
            System.arraycopy(encrypted, 0, out, 6 + PREFIX.length, encrypted.length);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("TTEncrypt failed", e);
        }
    }
}
