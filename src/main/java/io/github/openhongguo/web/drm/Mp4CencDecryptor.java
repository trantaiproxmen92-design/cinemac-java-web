package io.github.openhongguo.web.drm;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * Pure-Java ISO-BMFF CENC (cenc-aes-ctr) MP4 decryptor.
 * Decrypts encrypted samples in-place inside mdat, restores original sample-entry 4CC from frma,
 * and neutralizes sinf/senc/saio/saiz boxes as "free" so chunk offsets remain intact.
 */
public final class Mp4CencDecryptor {
    private static final HexFormat HEX = HexFormat.of();

    private Mp4CencDecryptor() {}

    public static byte[] decryptInPlace(byte[] mp4Data, String keyHex) {
        if (mp4Data == null || mp4Data.length < 16) {
            throw new IllegalArgumentException("Invalid MP4 data");
        }
        byte[] keyBytes = HEX.parseHex(keyHex.trim());
        if (keyBytes.length != 16) {
            throw new IllegalArgumentException("Expected 16-byte AES-128 key, got " + keyBytes.length + " bytes");
        }
        byte[] buf = Arrays.copyOf(mp4Data, mp4Data.length);
        SecretKeySpec keySpec = new SecretKeySpec(keyBytes, "AES");

        List<Box> topBoxes = readBoxes(buf, 0, buf.length);
        for (Box box : topBoxes) {
            if ("moov".equals(box.type)) {
                for (Box child : readBoxes(buf, box.payloadStart, box.end)) {
                    if ("trak".equals(child.type)) {
                        decryptTrack(buf, child, keySpec);
                    }
                }
            }
        }
        return buf;
    }

    private static void decryptTrack(byte[] buf, Box trak, SecretKeySpec keySpec) {
        Box stbl = findPath(buf, trak, "mdia", "minf", "stbl");
        if (stbl == null) {
            return;
        }

        List<Box> stblChildren = readBoxes(buf, stbl.payloadStart, stbl.end);
        TrackCryptoInfo cryptoInfo = inspectAndPatchStsd(buf, findBox(stblChildren, "stsd"));
        if (cryptoInfo == null) {
            return;
        }

        Box senc = findBox(stblChildren, "senc");
        Box stsz = findBox(stblChildren, "stsz");
        Box stsc = findBox(stblChildren, "stsc");
        Box stco = findBox(stblChildren, "stco");
        Box co64 = findBox(stblChildren, "co64");

        if (senc != null && stsz != null && stsc != null && (stco != null || co64 != null)) {
            int[] sampleSizes = readStsz(buf, stsz);
            long[] chunkOffsets = stco != null ? readStco(buf, stco) : readCo64(buf, co64);
            long[] sampleOffsets = computeSampleOffsets(buf, stsc, chunkOffsets, sampleSizes);
            decryptSencSamples(buf, senc, cryptoInfo, sampleOffsets, sampleSizes, keySpec);
        }

        // Neutralize CENC metadata boxes in stbl as "free" to preserve exact moov size and chunk offsets.
        for (Box child : stblChildren) {
            if ("senc".equals(child.type) || "saio".equals(child.type) || "saiz".equals(child.type)) {
                overwriteType(buf, child.start, "free");
            }
        }
    }

    private static TrackCryptoInfo inspectAndPatchStsd(byte[] buf, Box stsd) {
        if (stsd == null || stsd.payloadStart + 8 > stsd.end) {
            return null;
        }
        int entryCount = getInt(buf, stsd.payloadStart + 4);
        int pos = stsd.payloadStart + 8;
        TrackCryptoInfo found = null;

        for (int i = 0; i < entryCount && pos + 8 <= stsd.end; i++) {
            Box entry = readBox(buf, pos, stsd.end);
            if (entry == null) break;
            pos = entry.end;

            int subOffset;
            if ("encv".equals(entry.type)) {
                subOffset = 78;
            } else if ("enca".equals(entry.type)) {
                subOffset = 28;
            } else {
                continue;
            }
            if (entry.payloadStart + subOffset > entry.end) {
                continue;
            }

            List<Box> entryChildren = readBoxes(buf, entry.payloadStart + subOffset, entry.end);
            Box sinf = findBox(entryChildren, "sinf");
            if (sinf == null) {
                continue;
            }
            List<Box> sinfChildren = readBoxes(buf, sinf.payloadStart, sinf.end);
            Box frma = findBox(sinfChildren, "frma");
            Box schi = findBox(sinfChildren, "schi");
            Box tenc = schi != null ? findBox(readBoxes(buf, schi.payloadStart, schi.end), "tenc") : null;

            String originalFormat = null;
            if (frma != null && frma.payloadStart + 4 <= frma.end) {
                originalFormat = new String(buf, frma.payloadStart, 4, StandardCharsets.US_ASCII);
            }

            int ivSize = 8;
            byte[] constantIv = null;
            if (tenc != null && tenc.payloadStart + 24 <= tenc.end) {
                int version = buf[tenc.payloadStart] & 0xFF;
                ivSize = buf[tenc.payloadStart + 7] & 0xFF;
                if (version >= 1 && ivSize == 0 && tenc.payloadStart + 25 <= tenc.end) {
                    int constLen = buf[tenc.payloadStart + 24] & 0xFF;
                    if (tenc.payloadStart + 25 + constLen <= tenc.end) {
                        constantIv = Arrays.copyOfRange(buf, tenc.payloadStart + 25, tenc.payloadStart + 25 + constLen);
                    }
                }
            }

            if (originalFormat != null && originalFormat.length() == 4) {
                overwriteType(buf, entry.start, originalFormat);
            }
            overwriteType(buf, sinf.start, "free");
            found = new TrackCryptoInfo(ivSize, constantIv);
        }
        return found;
    }

    private static void decryptSencSamples(
            byte[] buf,
            Box senc,
            TrackCryptoInfo info,
            long[] sampleOffsets,
            int[] sampleSizes,
            SecretKeySpec keySpec
    ) {
        if (senc.payloadStart + 8 > senc.end) {
            return;
        }
        int flags = ((buf[senc.payloadStart + 1] & 0xFF) << 16)
                | ((buf[senc.payloadStart + 2] & 0xFF) << 8)
                | (buf[senc.payloadStart + 3] & 0xFF);
        boolean hasSubsamples = (flags & 0x02) != 0;
        int sampleCount = getInt(buf, senc.payloadStart + 4);
        int count = Math.min(sampleCount, Math.min(sampleOffsets.length, sampleSizes.length));

        int pos = senc.payloadStart + 8;
        int ivLen = info.ivSize();
        Cipher cipher;
        try {
            cipher = Cipher.getInstance("AES/CTR/NoPadding");
        } catch (Exception e) {
            throw new IllegalStateException("AES/CTR unavailable", e);
        }

        for (int i = 0; i < count; i++) {
            byte[] iv16 = new byte[16];
            if (ivLen > 0) {
                if (pos + ivLen > senc.end) break;
                System.arraycopy(buf, pos, iv16, 0, Math.min(ivLen, 16));
                pos += ivLen;
            } else if (info.constantIv() != null) {
                System.arraycopy(info.constantIv(), 0, iv16, 0, Math.min(info.constantIv().length, 16));
            }

            try {
                cipher.init(Cipher.DECRYPT_MODE, keySpec, new IvParameterSpec(iv16));
            } catch (Exception e) {
                throw new IllegalStateException("Failed to initialize AES/CTR cipher", e);
            }

            int sampleOff = (int) sampleOffsets[i];
            int sampleSize = sampleSizes[i];
            if (sampleOff < 0 || sampleOff + sampleSize > buf.length) {
                throw new IllegalStateException("Sample out of bounds at index " + i);
            }

            if (!hasSubsamples) {
                if (sampleSize > 0) {
                    decryptInPlace(cipher, buf, sampleOff, sampleSize);
                }
            } else {
                if (pos + 2 > senc.end) break;
                int subCount = getUnsignedShort(buf, pos);
                pos += 2;
                int cursor = sampleOff;
                int sampleEnd = sampleOff + sampleSize;
                for (int s = 0; s < subCount; s++) {
                    if (pos + 6 > senc.end) break;
                    int clearBytes = getUnsignedShort(buf, pos);
                    int encBytes = getInt(buf, pos + 2);
                    pos += 6;
                    cursor += clearBytes;
                    if (encBytes > 0 && cursor + encBytes <= sampleEnd) {
                        decryptInPlace(cipher, buf, cursor, encBytes);
                    }
                    cursor += encBytes;
                }
            }
        }
    }

    private static void decryptInPlace(Cipher cipher, byte[] buf, int offset, int length) {
        try {
            byte[] decrypted = cipher.update(buf, offset, length);
            if (decrypted != null && decrypted.length > 0) {
                System.arraycopy(decrypted, 0, buf, offset, decrypted.length);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Sample decryption failed", e);
        }
    }

    private static int[] readStsz(byte[] buf, Box stsz) {
        int uniformSize = getInt(buf, stsz.payloadStart + 4);
        int count = getInt(buf, stsz.payloadStart + 8);
        int[] sizes = new int[count];
        if (uniformSize != 0) {
            Arrays.fill(sizes, uniformSize);
            return sizes;
        }
        int pos = stsz.payloadStart + 12;
        for (int i = 0; i < count && pos + 4 <= stsz.end; i++) {
            sizes[i] = getInt(buf, pos);
            pos += 4;
        }
        return sizes;
    }

    private static long[] readStco(byte[] buf, Box stco) {
        int count = getInt(buf, stco.payloadStart + 4);
        long[] offsets = new long[count];
        int pos = stco.payloadStart + 8;
        for (int i = 0; i < count && pos + 4 <= stco.end; i++) {
            offsets[i] = Integer.toUnsignedLong(getInt(buf, pos));
            pos += 4;
        }
        return offsets;
    }

    private static long[] readCo64(byte[] buf, Box co64) {
        int count = getInt(buf, co64.payloadStart + 4);
        long[] offsets = new long[count];
        int pos = co64.payloadStart + 8;
        for (int i = 0; i < count && pos + 8 <= co64.end; i++) {
            offsets[i] = ByteBuffer.wrap(buf, pos, 8).getLong();
            pos += 8;
        }
        return offsets;
    }

    private static long[] computeSampleOffsets(byte[] buf, Box stsc, long[] chunkOffsets, int[] sampleSizes) {
        int entryCount = getInt(buf, stsc.payloadStart + 4);
        int[] firstChunk = new int[entryCount];
        int[] samplesPerChunk = new int[entryCount];
        int pos = stsc.payloadStart + 8;
        for (int i = 0; i < entryCount && pos + 12 <= stsc.end; i++) {
            firstChunk[i] = getInt(buf, pos);
            samplesPerChunk[i] = getInt(buf, pos + 4);
            pos += 12;
        }

        long[] offsets = new long[sampleSizes.length];
        int sampleIdx = 0;
        int stscIdx = 0;
        for (int chunkIdx = 0; chunkIdx < chunkOffsets.length && sampleIdx < sampleSizes.length; chunkIdx++) {
            int chunkNum = chunkIdx + 1;
            while (stscIdx + 1 < entryCount && firstChunk[stscIdx + 1] <= chunkNum) {
                stscIdx++;
            }
            int spc = entryCount > 0 ? samplesPerChunk[stscIdx] : 1;
            long offset = chunkOffsets[chunkIdx];
            for (int s = 0; s < spc && sampleIdx < sampleSizes.length; s++) {
                offsets[sampleIdx] = offset;
                offset += sampleSizes[sampleIdx];
                sampleIdx++;
            }
        }
        return offsets;
    }

    private static Box findPath(byte[] buf, Box parent, String... types) {
        Box current = parent;
        for (String t : types) {
            if (current == null) return null;
            current = findBox(readBoxes(buf, current.payloadStart, current.end), t);
        }
        return current;
    }

    private static Box findBox(List<Box> boxes, String type) {
        for (Box b : boxes) {
            if (type.equals(b.type)) return b;
        }
        return null;
    }

    private static List<Box> readBoxes(byte[] buf, int start, int end) {
        List<Box> out = new ArrayList<>();
        int pos = start;
        while (pos + 8 <= end) {
            Box b = readBox(buf, pos, end);
            if (b == null || b.end <= pos) break;
            out.add(b);
            pos = b.end;
        }
        return out;
    }

    private static Box readBox(byte[] buf, int pos, int limit) {
        if (pos + 8 > limit) return null;
        long size = Integer.toUnsignedLong(getInt(buf, pos));
        String type = new String(buf, pos + 4, 4, StandardCharsets.US_ASCII);
        int hdr = 8;
        if (size == 1) {
            if (pos + 16 > limit) return null;
            size = ByteBuffer.wrap(buf, pos + 8, 8).getLong();
            hdr = 16;
        } else if (size == 0) {
            size = limit - pos;
        }
        if (size < hdr || pos + size > limit) {
            return null;
        }
        return new Box(type, pos, pos + hdr, (int) (pos + size));
    }

    private static void overwriteType(byte[] buf, int boxStart, String type4cc) {
        byte[] bytes = type4cc.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, buf, boxStart + 4, 4);
    }

    private static int getInt(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    private static int getUnsignedShort(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private record Box(String type, int start, int payloadStart, int end) {}

    private record TrackCryptoInfo(int ivSize, byte[] constantIv) {}
}
