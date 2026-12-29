package com.foosball.service;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * Detects the image type from the bytes and removes embedded metadata (EXIF,
 * GPS, XMP, comments) and any data after the end of the image. Pixels are not
 * re-encoded. The EXIF orientation of a JPEG is kept.
 */
public final class PhotoSanitizer {

    public record Photo(byte[] bytes, String mime) {}

    private static final byte[] PNG_SIGNATURE =
            {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
    private static final Set<String> PNG_METADATA =
            Set.of("eXIf", "tEXt", "zTXt", "iTXt", "tIME");
    private static final Set<String> WEBP_CHUNKS =
            Set.of("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP");
    private static final int WEBP_METADATA_FLAGS = 0x08 | 0x04;

    private PhotoSanitizer() {}

    /** Empty when the bytes are not a well-formed JPEG, PNG or WebP. */
    public static Optional<Photo> sanitize(byte[] in) {
        try {
            if (in.length > 3 && u8(in, 0) == 0xFF && u8(in, 1) == 0xD8) {
                return Optional.ofNullable(jpeg(in)).map(b -> new Photo(b, "image/jpeg"));
            }
            if (startsWith(in, PNG_SIGNATURE)) {
                return Optional.ofNullable(png(in)).map(b -> new Photo(b, "image/png"));
            }
            if (in.length > 12 && "RIFF".equals(tag(in, 0)) && "WEBP".equals(tag(in, 8))) {
                return Optional.ofNullable(webp(in)).map(b -> new Photo(b, "image/webp"));
            }
            return Optional.empty();
        } catch (IndexOutOfBoundsException e) {
            return Optional.empty();
        }
    }

    private static byte[] jpeg(byte[] in) {
        ByteArrayOutputStream body = new ByteArrayOutputStream(in.length);
        int orientation = 1;
        boolean hasScan = false;
        int pos = 2;
        while (true) {
            if (u8(in, pos) != 0xFF) return null;
            while (u8(in, pos + 1) == 0xFF) pos++;
            int marker = u8(in, pos + 1);
            if (marker == 0xD9) {
                if (!hasScan) return null;
                body.write(0xFF);
                body.write(0xD9);
                break;
            }
            int length = u16(in, pos + 2);
            int end = pos + 2 + length;
            if (length < 2 || end > in.length) return null;
            if (marker == 0xE1) {
                orientation = Math.max(orientation, orientation(in, pos + 4, end));
            }
            if (keepJpegSegment(in, marker, pos + 4, end)) {
                body.write(in, pos, end - pos);
            }
            pos = end;
            if (marker == 0xDA) {
                hasScan = true;
                while (u8(in, pos) != 0xFF || isScanData(u8(in, pos + 1))) pos++;
                body.write(in, end, pos - end);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.size() + 40);
        out.write(0xFF);
        out.write(0xD8);
        if (orientation > 1) {
            out.writeBytes(orientationSegment(orientation));
        }
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }

    /** JFIF, the ICC colour profile and the Adobe colour transform affect rendering. */
    private static boolean keepJpegSegment(byte[] in, int marker, int start, int end) {
        if (marker == 0xFE) return false;
        if (marker < 0xE0 || marker > 0xEF) return true;
        return marker == 0xE0 && hasText(in, start, end, "JFIF\0")
                || marker == 0xE2 && hasText(in, start, end, "ICC_PROFILE\0")
                || marker == 0xEE && hasText(in, start, end, "Adobe");
    }

    /** Stuffed zero bytes and restart markers belong to the scan. */
    private static boolean isScanData(int next) {
        return next == 0x00 || next >= 0xD0 && next <= 0xD7;
    }

    private static int orientation(byte[] in, int start, int end) {
        if (!hasText(in, start, end, "Exif\0\0")) return 1;
        try {
            ByteBuffer tiff = ByteBuffer.wrap(in, start + 6, end - start - 6).slice();
            tiff.order(tiff.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            int ifd = tiff.getInt(4);
            int count = tiff.getShort(ifd) & 0xFFFF;
            for (int i = 0; i < count; i++) {
                int entry = ifd + 2 + i * 12;
                if ((tiff.getShort(entry) & 0xFFFF) == 0x0112) {
                    int value = tiff.getShort(entry + 8);
                    return value >= 1 && value <= 8 ? value : 1;
                }
            }
        } catch (IndexOutOfBoundsException e) {
            return 1;
        }
        return 1;
    }

    private static byte[] orientationSegment(int orientation) {
        return ByteBuffer.allocate(36)
                .putShort((short) 0xFFE1).putShort((short) 34)
                .put("Exif\0\0".getBytes(StandardCharsets.ISO_8859_1))
                .put((byte) 'M').put((byte) 'M').putShort((short) 42).putInt(8)
                .putShort((short) 1)
                .putShort((short) 0x0112).putShort((short) 3).putInt(1)
                .putShort((short) orientation).putShort((short) 0)
                .putInt(0)
                .array();
    }

    private static byte[] png(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        out.writeBytes(PNG_SIGNATURE);
        int pos = PNG_SIGNATURE.length;
        while (true) {
            long end = pos + 12L + u32(in, pos, ByteOrder.BIG_ENDIAN);
            if (end > in.length) return null;
            String type = tag(in, pos + 4);
            if (pos == PNG_SIGNATURE.length && !"IHDR".equals(type)) return null;
            if (!PNG_METADATA.contains(type)) {
                out.write(in, pos, (int) end - pos);
            }
            if ("IEND".equals(type)) return out.toByteArray();
            pos = (int) end;
        }
    }

    private static byte[] webp(byte[] in) {
        long riffEnd = 8 + u32(in, 4, ByteOrder.LITTLE_ENDIAN);
        if (riffEnd > in.length) return null;
        ByteArrayOutputStream chunks = new ByteArrayOutputStream(in.length);
        boolean hasImage = false;
        int pos = 12;
        while (pos + 8 <= riffEnd) {
            String type = tag(in, pos);
            long size = u32(in, pos + 4, ByteOrder.LITTLE_ENDIAN);
            long end = pos + 8 + size;
            if (end > riffEnd) return null;
            if (WEBP_CHUNKS.contains(type)) {
                hasImage |= !"VP8X".equals(type) && !"ICCP".equals(type);
                byte[] chunk = Arrays.copyOfRange(in, pos, (int) end);
                if ("VP8X".equals(type)) {
                    chunk[8] &= ~WEBP_METADATA_FLAGS;
                }
                chunks.writeBytes(chunk);
                if (size % 2 == 1) chunks.write(0);
            }
            pos = (int) (end + size % 2);
        }
        if (!hasImage) return null;
        return ByteBuffer.allocate(12 + chunks.size()).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.ISO_8859_1))
                .putInt(4 + chunks.size())
                .put("WEBP".getBytes(StandardCharsets.ISO_8859_1))
                .put(chunks.toByteArray())
                .array();
    }

    private static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    private static int u16(byte[] b, int i) {
        return u8(b, i) << 8 | u8(b, i + 1);
    }

    private static long u32(byte[] b, int i, ByteOrder order) {
        return ByteBuffer.wrap(b).order(order).getInt(i) & 0xFFFFFFFFL;
    }

    private static String tag(byte[] b, int i) {
        if (i + 4 > b.length) throw new IndexOutOfBoundsException(i);
        return new String(b, i, 4, StandardCharsets.ISO_8859_1);
    }

    private static boolean hasText(byte[] b, int start, int end, String text) {
        return end - start >= text.length()
                && new String(b, start, text.length(), StandardCharsets.ISO_8859_1).equals(text);
    }

    private static boolean startsWith(byte[] b, byte[] prefix) {
        return b.length > prefix.length
                && Arrays.equals(b, 0, prefix.length, prefix, 0, prefix.length);
    }
}
