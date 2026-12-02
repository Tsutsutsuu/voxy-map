package com.voxymap;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Minimal streaming PNG encoder (8-bit RGBA, no interlace).
 *
 * <p>The map exporter needs to write images far larger than one {@code BufferedImage} can hold
 * (an explored world routinely covers 13000x13000 pixels = 700 MiB of raw RGBA), and it should not
 * depend on {@code java.awt} / {@code ImageIO} inside a game client. Rows are produced on demand
 * and deflated straight into the IDAT stream, so peak memory stays at the compressed output.</p>
 */
final class PngWriter {
    /** Largest side and area we accept: the file and the deflate pass grow with the area. */
    static final int MAX_SIDE = 32_768;
    static final long MAX_PIXELS = 400_000_000L;

    private static final byte[] SIGNATURE = {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    /** Supplies one row of pixels as RGBA bytes; {@code rgba.length == width * 4}. */
    interface RowSource {
        void row(int y, byte[] rgba);
    }

    private PngWriter() {
    }

    static void write(Path out, int width, int height, RowSource source) throws IOException {
        if (width <= 0 || height <= 0) throw new IOException("bad image size " + width + "x" + height);
        ByteArrayOutputStream idat = new ByteArrayOutputStream(1 << 20);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (DeflaterOutputStream stream = new DeflaterOutputStream(idat, deflater, 1 << 16)) {
            byte[] row = new byte[width * 4];
            for (int y = 0; y < height; y++) {
                stream.write(0);                    // per-scanline filter: none
                java.util.Arrays.fill(row, (byte) 0);
                source.row(y, row);
                stream.write(row, 0, row.length);
            }
        } finally {
            deflater.end();
        }
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(out), 1 << 16)) {
            os.write(SIGNATURE);
            byte[] ihdr = new byte[13];
            putInt(ihdr, 0, width);
            putInt(ihdr, 4, height);
            ihdr[8] = 8;        // bit depth
            ihdr[9] = 6;        // colour type: truecolour with alpha
            ihdr[10] = 0;       // deflate
            ihdr[11] = 0;       // adaptive filtering
            ihdr[12] = 0;       // no interlace
            writeChunk(os, "IHDR", ihdr, 0, ihdr.length);
            byte[] data = idat.toByteArray();
            writeChunk(os, "IDAT", data, 0, data.length);
            writeChunk(os, "IEND", data, 0, 0);
        }
    }

    private static void writeChunk(OutputStream os, String type, byte[] data, int off, int len)
            throws IOException {
        byte[] head = new byte[8];
        putInt(head, 0, len);
        head[4] = (byte) type.charAt(0);
        head[5] = (byte) type.charAt(1);
        head[6] = (byte) type.charAt(2);
        head[7] = (byte) type.charAt(3);
        os.write(head);
        os.write(data, off, len);
        CRC32 crc = new CRC32();
        crc.update(head, 4, 4);
        crc.update(data, off, len);
        byte[] tail = new byte[4];
        putInt(tail, 0, (int) crc.getValue());
        os.write(tail);
    }

    private static void putInt(byte[] out, int off, int value) {
        out[off] = (byte) (value >>> 24);
        out[off + 1] = (byte) (value >>> 16);
        out[off + 2] = (byte) (value >>> 8);
        out[off + 3] = (byte) value;
    }

    /** Packs one ARGB pixel into RGBA bytes at {@code off}. */
    static void putArgb(byte[] rgba, int off, int argb) {
        rgba[off] = (byte) (argb >>> 16);
        rgba[off + 1] = (byte) (argb >>> 8);
        rgba[off + 2] = (byte) argb;
        rgba[off + 3] = (byte) (argb >>> 24);
    }
}
