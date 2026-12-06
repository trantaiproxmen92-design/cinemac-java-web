package io.github.openhongguo.web.drm;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class Mp4CencDecryptorTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void decryptsCencSampleAndRestoresOriginalSampleEntry() throws Exception {
        byte[] key = HEX.parseHex("1d1e0097547e3b8dab8206bf1e921307");
        byte[] iv8 = HEX.parseHex("0102030405060708");
        byte[] iv16 = new byte[16];
        System.arraycopy(iv8, 0, iv16, 0, 8);

        byte[] clearSample = "HELLO_CLEAR_HEVC_SAMPLE_DATA_0123456789".getBytes(StandardCharsets.UTF_8);
        Cipher enc = Cipher.getInstance("AES/CTR/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv16));
        byte[] cipherSample = enc.doFinal(clearSample);

        byte[] frma = box("frma", "hvc1".getBytes(StandardCharsets.US_ASCII));
        byte[] tencBody = new byte[24];
        tencBody[6] = 1; // isEncrypted
        tencBody[7] = 8; // ivSize
        byte[] tenc = box("tenc", tencBody);
        byte[] schi = box("schi", tenc);
        byte[] sinf = box("sinf", concat(frma, schi));

        byte[] encvHeader = new byte[78];
        byte[] encv = box("encv", concat(encvHeader, sinf));
        byte[] stsd = box("stsd", concat(new byte[] { 0, 0, 0, 0, 0, 0, 0, 1 }, encv));

        byte[] stsz = box("stsz", concat(
                new byte[4], // version+flags
                intBytes(0), // uniform size
                intBytes(1), // sample count
                intBytes(clearSample.length)
        ));
        byte[] stsc = box("stsc", concat(
                new byte[4],
                intBytes(1), // 1 entry
                intBytes(1), intBytes(1), intBytes(1)
        ));

        ByteArrayOutputStream sencBuf = new ByteArrayOutputStream();
        sencBuf.write(new byte[4]); // version + flags=0
        sencBuf.write(intBytes(1)); // sample count
        sencBuf.write(iv8);
        byte[] senc = box("senc", sencBuf.toByteArray());

        // Compute mdat payload offset after ftyp + moov + 8-byte mdat header
        byte[] ftyp = box("ftyp", "isom\0\0\2\0isom".getBytes(StandardCharsets.ISO_8859_1));
        byte[] stcoPlaceholder = box("stco", concat(new byte[4], intBytes(1), intBytes(0)));
        byte[] stblPlaceholder = box("stbl", concat(stsd, stsz, stsc, stcoPlaceholder, senc));
        byte[] moovPlaceholder = box("moov", box("trak", box("mdia", box("minf", stblPlaceholder))));
        int mdatPayloadOffset = ftyp.length + moovPlaceholder.length + 8;

        byte[] stco = box("stco", concat(new byte[4], intBytes(1), intBytes(mdatPayloadOffset)));
        byte[] stbl = box("stbl", concat(stsd, stsz, stsc, stco, senc));
        byte[] moov = box("moov", box("trak", box("mdia", box("minf", stbl))));
        byte[] mdat = box("mdat", cipherSample);
        byte[] mp4 = concat(ftyp, moov, mdat);

        byte[] decrypted = Mp4CencDecryptor.decryptInPlace(mp4, HEX.formatHex(key));
        assertEquals(mp4.length, decrypted.length);

        byte[] outSample = new byte[clearSample.length];
        System.arraycopy(decrypted, mdatPayloadOffset, outSample, 0, clearSample.length);
        assertArrayEquals(clearSample, outSample);

        String fullAscii = new String(decrypted, 0, mdatPayloadOffset, StandardCharsets.US_ASCII);
        assertTrue(fullAscii.contains("hvc1"));
        assertFalse(fullAscii.contains("encv"));
        assertFalse(fullAscii.contains("sinf"));
        assertFalse(fullAscii.contains("senc"));
    }

    private static byte[] box(String type, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(8 + body.length);
        b.putInt(8 + body.length);
        b.put(type.getBytes(StandardCharsets.US_ASCII));
        b.put(body);
        return b.array();
    }

    private static byte[] intBytes(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
