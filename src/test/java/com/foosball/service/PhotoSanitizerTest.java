package com.foosball.service;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhotoSanitizerTest {

    private static final String SECRET = "SECRET-LOCATION";

    @Test
    void jpeg_dropsMetadataAndTrailingDataButKeepsOrientation() throws IOException {
        byte[] plain = image("jpg");
        byte[] exif = concat(ascii("Exif\0\0"), exifWithOrientation(6), ascii(SECRET));
        byte[] dirty = concat(
                Arrays.copyOf(plain, 2), segment(0xE1, exif), segment(0xFE, ascii(SECRET)),
                Arrays.copyOfRange(plain, 2, plain.length), ascii(SECRET));

        PhotoSanitizer.Photo clean = PhotoSanitizer.sanitize(dirty).orElseThrow();

        assertEquals("image/jpeg", clean.mime());
        assertFalse(contains(clean.bytes(), SECRET));
        assertTrue(contains(clean.bytes(), "Exif"), "orientation must survive");
        assertSamePixels(plain, clean.bytes());
        assertArrayEquals(clean.bytes(), PhotoSanitizer.sanitize(clean.bytes()).orElseThrow().bytes());
    }

    @Test
    void jpeg_withoutMetadataIsUnchanged() throws IOException {
        byte[] plain = image("jpg");
        assertArrayEquals(plain, PhotoSanitizer.sanitize(plain).orElseThrow().bytes());
    }

    @Test
    void png_dropsTextChunksAndTrailingData() throws IOException {
        byte[] plain = image("png");
        int afterHeader = 8 + 25;
        byte[] dirty = concat(Arrays.copyOf(plain, afterHeader),
                pngChunk("tEXt", ascii(SECRET)), pngChunk("eXIf", ascii(SECRET)),
                Arrays.copyOfRange(plain, afterHeader, plain.length), ascii(SECRET));

        PhotoSanitizer.Photo clean = PhotoSanitizer.sanitize(dirty).orElseThrow();

        assertEquals("image/png", clean.mime());
        assertArrayEquals(plain, clean.bytes());
    }

    @Test
    void webp_dropsMetadataChunksAndFlags() {
        byte[] vp8x = {0x0C | 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        byte[] pixels = {1, 2, 3};
        byte[] dirty = webp(riffChunk("VP8X", vp8x), riffChunk("VP8L", pixels),
                riffChunk("EXIF", ascii(SECRET)), riffChunk("XMP ", ascii(SECRET)));
        byte[] expected = webp(riffChunk("VP8X", new byte[] {0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0}),
                riffChunk("VP8L", pixels));

        PhotoSanitizer.Photo clean = PhotoSanitizer.sanitize(dirty).orElseThrow();

        assertEquals("image/webp", clean.mime());
        assertArrayEquals(expected, clean.bytes());
    }

    @Test
    void rejectsOtherAndTruncatedInput() throws IOException {
        assertTrue(PhotoSanitizer.sanitize(ascii("<html>not an image</html>")).isEmpty());
        assertTrue(PhotoSanitizer.sanitize(new byte[0]).isEmpty());
        for (String format : new String[] {"jpg", "png"}) {
            byte[] full = image(format);
            for (int length = 0; length < full.length; length++) {
                assertTrue(PhotoSanitizer.sanitize(Arrays.copyOf(full, length)).isEmpty(),
                        format + " truncated to " + length);
            }
        }
    }

    private static byte[] image(String format) throws IOException {
        BufferedImage img = new BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 24; x++) {
            for (int y = 0; y < 16; y++) {
                img.setRGB(x, y, x * 10 << 16 | y * 15 << 8 | 90);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, format, out));
        return out.toByteArray();
    }

    private static void assertSamePixels(byte[] expected, byte[] actual) throws IOException {
        BufferedImage a = ImageIO.read(new ByteArrayInputStream(expected));
        BufferedImage b = ImageIO.read(new ByteArrayInputStream(actual));
        assertNotNull(b);
        assertArrayEquals(a.getRGB(0, 0, 24, 16, null, 0, 24), b.getRGB(0, 0, 24, 16, null, 0, 24));
    }

    private static byte[] exifWithOrientation(int value) {
        return ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8)
                .putShort((short) 1).putShort((short) 0x0112).putShort((short) 3).putInt(1)
                .putShort((short) value).putShort((short) 0).putInt(0).array();
    }

    private static byte[] segment(int marker, byte[] data) {
        return concat(new byte[] {(byte) 0xFF, (byte) marker,
                (byte) (data.length + 2 >> 8), (byte) (data.length + 2)}, data);
    }

    private static byte[] pngChunk(String type, byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(ascii(type));
        crc.update(data);
        return ByteBuffer.allocate(12 + data.length).putInt(data.length)
                .put(ascii(type)).put(data).putInt((int) crc.getValue()).array();
    }

    private static byte[] riffChunk(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length + data.length % 2).order(ByteOrder.LITTLE_ENDIAN)
                .put(ascii(type)).putInt(data.length).put(data).array();
    }

    private static byte[] webp(byte[]... chunks) {
        byte[] body = concat(chunks);
        return ByteBuffer.allocate(12 + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .put(ascii("RIFF")).putInt(4 + body.length).put(ascii("WEBP")).put(body).array();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static boolean contains(byte[] bytes, String text) {
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(text);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }
}
