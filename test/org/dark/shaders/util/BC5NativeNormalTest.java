package org.dark.shaders.util;

import java.nio.ByteBuffer;

public final class BC5NativeNormalTest {

    private BC5NativeNormalTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !BC5Encoder.loadNativeLibrary(args[0])) {
            throw new AssertionError("Could not load native library: "
                    + BC5Encoder.getLastError());
        }
        final int width = 1024;
        final int height = 1024;
        final int[] source = new int[width * height];
        for (int y = 0; y < height; ++y) {
            for (int x = 0; x < width; ++x) {
                final int alpha = (x + y) % 11 == 0 ? 64 : 255;
                source[x + y * width] = alpha << 24 | (x & 255) << 16
                        | (y & 255) << 8 | (x + y) & 255;
            }
        }
        final long javaStart = System.nanoTime();
        final ByteBuffer expected = TextureData.generateNormalMapJava(
                source, width, height, width * height * 4);
        final long javaNanos = System.nanoTime() - javaStart;
        final long nativeStart = System.nanoTime();
        final ByteBuffer actual = BC5Encoder.generateNormalMap(source, width, height);
        final long nativeNanos = System.nanoTime() - nativeStart;
        int maximumChannelError = 0;
        for (int pixel = 0; pixel < source.length; ++pixel) {
            final int offset = pixel * 4;
            for (int channel = 0; channel < 3; ++channel) {
                maximumChannelError = Math.max(maximumChannelError,
                        Math.abs((expected.get(offset + channel) & 0xff)
                                - (actual.get(offset + channel) & 0xff)));
            }
            if (expected.get(offset + 3) != actual.get(offset + 3)) {
                throw new AssertionError("Native generation changed alpha");
            }
        }
        if (maximumChannelError > 1) {
            throw new AssertionError(
                    "Native/Java normal channel error was " + maximumChannelError);
        }
        System.out.printf(java.util.Locale.ROOT,
                "BC5NativeNormalTest: PASS (maximum channel error %d; "
                + "Java %.3f ms; native %.3f ms)%n",
                maximumChannelError, javaNanos / 1_000_000.0, nativeNanos / 1_000_000.0);
    }
}
