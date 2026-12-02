package com.voxymap;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/**
 * Round-trip test for {@link PngWriter}: write an image, read it back with ImageIO and compare
 * every pixel. Covers the small case and a large one (multi-chunk IDAT) plus the row callback
 * contract (a row that is only partially written must stay transparent).
 *
 * <pre>
 * javac -d out stonecutter/src/main/java/com/voxymap/PngWriter.java tools/png-writer-test/PngWriterTest.java
 * java -cp out com.voxymap.PngWriterTest
 * </pre>
 */
public final class PngWriterTest {
    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("voxymap-png");
        try {
            small(dir);
            partialRows(dir);
            large(dir);
        } finally {
            try (var s = Files.list(dir)) {
                s.forEach(p -> p.toFile().delete());
            }
            Files.deleteIfExists(dir);
        }
        System.out.println("checks=" + checks + " failures=" + failures);
        if (failures != 0) System.exit(1);
        System.out.println("OK");
    }

    private static void small(Path dir) throws Exception {
        int w = 7, h = 5;
        int[] argb = new int[w * h];
        for (int i = 0; i < argb.length; i++) {
            argb[i] = 0xFF000000 | (i * 0x010203);
        }
        Path file = dir.resolve("small.png");
        PngWriter.write(file, w, h, (y, rgba) -> {
            for (int x = 0; x < w; x++) PngWriter.putArgb(rgba, x * 4, argb[y * w + x]);
        });
        BufferedImage img = ImageIO.read(file.toFile());
        check("small size", img != null && img.getWidth() == w && img.getHeight() == h);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                check("small px " + x + "," + y, img.getRGB(x, y) == argb[y * w + x]);
            }
        }
    }

    private static void partialRows(Path dir) throws Exception {
        int w = 4, h = 3;
        Path file = dir.resolve("partial.png");
        // only the first two columns are written: the rest must stay transparent (0)
        PngWriter.write(file, w, h, (y, rgba) -> {
            PngWriter.putArgb(rgba, 0, 0xFFFF0000);
            PngWriter.putArgb(rgba, 4, 0xFF00FF00);
        });
        BufferedImage img = ImageIO.read(file.toFile());
        check("partial size", img != null && img.getWidth() == w && img.getHeight() == h);
        check("partial red", img != null && img.getRGB(0, 0) == 0xFFFF0000);
        check("partial green", img != null && img.getRGB(1, 0) == 0xFF00FF00);
        check("partial transparent", img != null && (img.getRGB(2, 0) >>> 24) == 0);
        check("partial last row", img != null && img.getRGB(1, 2) == 0xFF00FF00);
    }

    private static void large(Path dir) throws Exception {
        int w = 2600, h = 1400;   // ~14.5 MB of RGBA, several deflate chunks
        long start = System.nanoTime();
        Path file = dir.resolve("large.png");
        PngWriter.write(file, w, h, (y, rgba) -> {
            for (int x = 0; x < w; x++) {
                // deterministic gradient with a hard band, so a wrong stride shows up
                int c = ((x / 7 + y / 5) & 1) == 0 ? 0xFF204060 : 0xFFC08040;
                PngWriter.putArgb(rgba, x * 4, c);
            }
        });
        long writeMs = (System.nanoTime() - start) / 1_000_000;
        BufferedImage img = ImageIO.read(file.toFile());
        check("large size", img != null && img.getWidth() == w && img.getHeight() == h);
        boolean same = true;
        for (int y = 0; y < h && same; y += 97) {
            for (int x = 0; x < w; x += 89) {
                int want = ((x / 7 + y / 5) & 1) == 0 ? 0xFF204060 : 0xFFC08040;
                if (img.getRGB(x, y) != want) {
                    same = false;
                    break;
                }
            }
        }
        check("large pixels", same);
        System.out.printf("large %dx%d written in %d ms, %d KB%n",
                w, h, writeMs, Files.size(file) / 1024);
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            if (failures <= 10) System.out.println("FAIL " + what);
        }
    }
}
