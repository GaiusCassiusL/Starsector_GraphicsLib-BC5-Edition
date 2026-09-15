package org.dark.shaders.util;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/**
 * Repeatable JVM-side cache benchmark. Native encode, upload, resident-memory,
 * VRAM, and gameplay frame-time measurements are reported by the native and
 * Starsector integration harnesses rather than inferred here.
 */
public final class BC5Benchmark {

    private static final int SIZE = 1024;
    private static final int ITERATIONS = 10;

    private BC5Benchmark() {
    }

    public static void main(String[] args) throws Exception {
        final Path output = Path.of("build", "benchmark");
        Files.createDirectories(output);
        final BufferedImage image = createImage();
        final long heapBefore = usedHeap();
        final long pngFirstStart = System.nanoTime();
        final byte[] png = encodePng(image);
        final long pngFirstNanos = System.nanoTime() - pngFirstStart;
        long pngSteadyNanos = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            final long start = System.nanoTime();
            encodePng(image);
            pngSteadyNanos += System.nanoTime() - start;
        }

        final int mips = 32 - Integer.numberOfLeadingZeros(SIZE);
        final int bc5Bytes = Math.toIntExact(BC5Encoder.encodedSize(SIZE, SIZE, mips));
        final ByteBuffer payload = ByteBuffer.allocateDirect(bc5Bytes);
        while (payload.hasRemaining()) payload.put((byte) 0);
        payload.flip();
        final Path cache = output.resolve("benchmark.bc5");
        final long bc5WriteStart = System.nanoTime();
        BC5Cache.write(cache.toString(),
                new BC5Encoder.EncodedData(payload, SIZE, SIZE, mips),
                BC5Cache.fingerprint("benchmark-source"),
                BC5Cache.fingerprint("benchmark-settings"));
        final long bc5WriteNanos = System.nanoTime() - bc5WriteStart;
        long bc5ReadNanos = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            final long start = System.nanoTime();
            BC5Cache.load(cache.toString(), BC5Cache.fingerprint("benchmark-source"),
                    BC5Cache.fingerprint("benchmark-settings"));
            bc5ReadNanos += System.nanoTime() - start;
        }
        final long peakHeapDelta = Math.max(0, usedHeap() - heapBefore);
        final String json = "{\n"
                + "  \"image\": \"" + SIZE + "x" + SIZE + "\",\n"
                + "  \"iterations\": " + ITERATIONS + ",\n"
                + "  \"png_first_run_ms\": " + millis(pngFirstNanos) + ",\n"
                + "  \"png_steady_state_mean_ms\": " + millis(pngSteadyNanos / ITERATIONS) + ",\n"
                + "  \"png_disk_bytes\": " + png.length + ",\n"
                + "  \"bc5_container_write_ms\": " + millis(bc5WriteNanos) + ",\n"
                + "  \"bc5_steady_state_read_mean_ms\": " + millis(bc5ReadNanos / ITERATIONS) + ",\n"
                + "  \"bc5_disk_bytes\": " + Files.size(cache) + ",\n"
                + "  \"java_heap_delta_bytes\": " + peakHeapDelta + ",\n"
                + "  \"native_encode_ms\": null,\n"
                + "  \"native_resident_bytes\": null,\n"
                + "  \"texture_upload_ms\": null,\n"
                + "  \"gameplay_frame_ms\": null,\n"
                + "  \"vram_bytes\": " + bc5Bytes + ",\n"
                + "  \"acceptance\": \"INCOMPLETE: native and in-game metrics required\"\n"
                + "}\n";
        Files.writeString(output.resolve("java-cache-results.json"), json);
        Files.deleteIfExists(cache);
        System.out.print(json);
    }

    private static BufferedImage createImage() {
        final BufferedImage image = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                final int alpha = ((x ^ y) & 31) == 0 ? 0x40 : 0xff;
                image.setRGB(x, y, alpha << 24 | (x & 0xff) << 16
                        | (y & 0xff) << 8 | ((x + y) & 0xff));
            }
        }
        return image;
    }

    private static byte[] encodePng(BufferedImage image) throws IOException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "PNG", output)) {
            throw new IOException("PNG writer unavailable");
        }
        return output.toByteArray();
    }

    private static long usedHeap() {
        final Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static String millis(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.3f", nanos / 1_000_000.0);
    }
}
