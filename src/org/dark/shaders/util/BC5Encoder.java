package org.dark.shaders.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModSpecAPI;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

public final class BC5Encoder {

    public static final int ABI_VERSION = 1;
    public static final int MIP_BASE_ONLY = 0;
    public static final int MIP_FULL_CHAIN = 1;

    private static final int MAX_DIMENSION = 16384;
    private static final String MOD_ID = "shaderLib";
    private static final String CHECKSUM_MANIFEST = "native/checksums.sha256";
    private static boolean loaded;
    private static String loadedLibrary;
    private static String lastError = "native library has not been loaded";

    private BC5Encoder() {
    }

    public static synchronized boolean loadNativeLibrary(String requestedLibrary) {
        if (loaded) {
            try {
                return loadedLibrary.equals(SandboxFileIO.canonical(requestedLibrary));
            } catch (IOException | RuntimeException e) {
                lastError = "invalid native library path";
                return false;
            }
        }
        try {
            final ModSpecAPI mod = Global.getSettings().getModManager().getModSpec(MOD_ID);
            if (mod == null) {
                lastError = "GraphicsLib mod specification is unavailable";
                return false;
            }
            final String modDirectory = SandboxFileIO.canonical(mod.getPath());
            final String expectedLibrary = expectedLibrary(modDirectory);
            final String canonicalLibrary = SandboxFileIO.canonical(requestedLibrary);
            if (!canonicalLibrary.equals(expectedLibrary)
                    || !SandboxFileIO.isWithin(canonicalLibrary, modDirectory)) {
                lastError = "native library is outside the GraphicsLib mod directory";
                return false;
            }
            if (!SandboxFileIO.isFile(canonicalLibrary)) {
                lastError = "native library is not installed";
                return false;
            }
            if (!verifyChecksum(modDirectory, canonicalLibrary)) {
                return false;
            }
            System.load(canonicalLibrary);
            loaded = true;
            loadedLibrary = canonicalLibrary;
            lastError = null;
            return true;
        } catch (IOException | LinkageError | RuntimeException e) {
            lastError = "native library load failed: " + safeMessage(e);
            return false;
        }
    }

    public static boolean selfTest() {
        if (!loaded) {
            return false;
        }
        try {
            final int status = selfTestNative();
            if (status != Status.OK.code) {
                lastError = "native self-test failed: " + Status.fromCode(status).description;
                return false;
            }
            return true;
        } catch (LinkageError | RuntimeException e) {
            lastError = "native self-test failed: " + safeMessage(e);
            return false;
        }
    }

    public static EncodedData encode(ByteBuffer rgba, int width, int height, int stride,
            int mipPolicy) throws EncodingException {
        if (!loaded) {
            throw new EncodingException(Status.NOT_LOADED);
        }
        if (rgba == null || !rgba.isDirect()) {
            throw new EncodingException(Status.NOT_DIRECT);
        }
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new EncodingException(Status.INVALID_DIMENSIONS);
        }
        final long minimumStride = (long) width * 4L;
        if (stride < minimumStride) {
            throw new EncodingException(Status.INVALID_STRIDE);
        }
        final long requiredSource = ((long) height - 1L) * stride + minimumStride;
        if (requiredSource > rgba.remaining()) {
            throw new EncodingException(Status.SOURCE_TOO_SMALL);
        }
        final int mipCount;
        if (mipPolicy == MIP_BASE_ONLY) {
            mipCount = 1;
        } else if (mipPolicy == MIP_FULL_CHAIN) {
            mipCount = fullMipCount(width, height);
        } else {
            throw new EncodingException(Status.UNSUPPORTED_MIP_POLICY);
        }
        final int encodedSize;
        try {
            encodedSize = Math.toIntExact(encodedSize(width, height, mipCount));
        } catch (ArithmeticException e) {
            throw new EncodingException(Status.ARITHMETIC_OVERFLOW);
        }

        final ByteBuffer source = rgba.slice();
        final ByteBuffer destination;
        try {
            destination = ByteBuffer.allocateDirect(encodedSize);
        } catch (OutOfMemoryError e) {
            throw new EncodingException(Status.OUT_OF_MEMORY, e);
        }
        final int statusCode;
        try {
            statusCode = encodeNative(source, width, height, stride, mipPolicy, destination);
        } catch (LinkageError | RuntimeException e) {
            throw new EncodingException(Status.INTERNAL_ERROR, e);
        }
        final Status status = Status.fromCode(statusCode);
        if (status != Status.OK) {
            throw new EncodingException(status);
        }
        destination.position(0);
        destination.limit(encodedSize);
        return new EncodedData(destination, width, height, mipCount);
    }

    public static long encodedSize(int width, int height, int mipCount) {
        if (width < 1 || height < 1 || mipCount < 1
                || mipCount > fullMipCount(width, height)) {
            throw new IllegalArgumentException("Invalid dimensions or mip count");
        }
        long size = 0;
        int mipWidth = width;
        int mipHeight = height;
        for (int mip = 0; mip < mipCount; ++mip) {
            final long blocksWide = (mipWidth + 3L) / 4L;
            final long blocksHigh = (mipHeight + 3L) / 4L;
            size = Math.addExact(size, Math.multiplyExact(
                    Math.multiplyExact(blocksWide, blocksHigh), 16L));
            mipWidth = Math.max(1, mipWidth / 2);
            mipHeight = Math.max(1, mipHeight / 2);
        }
        return size;
    }

    public static String getLastError() {
        return lastError;
    }

    private static int fullMipCount(int width, int height) {
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("Invalid dimensions");
        }
        return 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
    }

    private static String expectedLibrary(String modDirectory) throws IOException {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!arch.equals("amd64") && !arch.equals("x86_64")) {
            throw new IOException("unsupported architecture");
        }
        if (os.startsWith("windows")) {
            return SandboxFileIO.child(modDirectory,
                    "native/windows-x86_64/graphicslib_bc5.dll");
        }
        if (os.startsWith("linux")) {
            return SandboxFileIO.child(modDirectory,
                    "native/linux-x86_64/libgraphicslib_bc5.so");
        }
        throw new IOException("unsupported operating system");
    }

    private static boolean verifyChecksum(String modDirectory, String library) throws IOException {
        final String manifest = SandboxFileIO.child(modDirectory, CHECKSUM_MANIFEST);
        if (!SandboxFileIO.isWithin(manifest, modDirectory) || !SandboxFileIO.isFile(manifest)) {
            lastError = "native checksum manifest is missing";
            return false;
        }
        final String relativePath = library.substring(modDirectory.length() + 1)
                .replace('\\', '/');
        String expected = null;
        final String contents = new String(SandboxFileIO.readAllBytes(manifest),
                StandardCharsets.US_ASCII);
        for (String line : contents.split("\\R")) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            final String[] fields = trimmed.split("\\s+", 2);
            if (fields.length == 2 && fields[1].replaceFirst("^\\*", "")
                    .replace('\\', '/').equals(relativePath)) {
                expected = fields[0];
                break;
            }
        }
        if (expected == null || !expected.matches("(?i)[0-9a-f]{64}")) {
            lastError = "native library is not listed in the checksum manifest";
            return false;
        }
        final String actual = sha256(library);
        if (!MessageDigest.isEqual(expected.toLowerCase(Locale.ROOT)
                .getBytes(StandardCharsets.US_ASCII),
                actual.getBytes(StandardCharsets.US_ASCII))) {
            lastError = "native library checksum mismatch";
            return false;
        }
        return true;
    }

    private static String sha256(String file) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
        digest.update(SandboxFileIO.readAllBytes(file));
        final StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }

    private static String safeMessage(Throwable error) {
        final String message = error.getMessage();
        return message == null || message.isEmpty()
                ? error.getClass().getSimpleName() : message;
    }

    private static native int encodeNative(ByteBuffer source, int width, int height,
            int stride, int mipPolicy, ByteBuffer destination);

    private static native int selfTestNative();

    public static final class EncodedData {

        public final ByteBuffer data;
        public final int width;
        public final int height;
        public final int mipCount;

        EncodedData(ByteBuffer data, int width, int height, int mipCount) {
            this.data = data;
            this.width = width;
            this.height = height;
            this.mipCount = mipCount;
        }
    }

    public static final class EncodingException extends Exception {

        public final Status status;

        private EncodingException(Status status) {
            super(status.description);
            this.status = status;
        }

        private EncodingException(Status status, Throwable cause) {
            super(status.description, cause);
            this.status = status;
        }
    }

    public enum Status {
        OK(0, "success"),
        NULL_BUFFER(1, "a buffer was null"),
        NOT_DIRECT(2, "a buffer was not direct"),
        INVALID_DIMENSIONS(3, "dimensions are invalid or exceed 16384"),
        INVALID_STRIDE(4, "RGBA stride is invalid"),
        SOURCE_TOO_SMALL(5, "source buffer is too small"),
        DESTINATION_TOO_SMALL(6, "destination buffer is too small"),
        UNSUPPORTED_MIP_POLICY(7, "mip policy is unsupported"),
        ARITHMETIC_OVERFLOW(8, "size arithmetic overflowed"),
        OUT_OF_MEMORY(9, "native allocation failed"),
        INTERNAL_ERROR(10, "native encoder failed"),
        NOT_LOADED(-1, "native encoder is not loaded"),
        UNKNOWN(-2, "native encoder returned an unknown status");

        public final int code;
        public final String description;

        Status(int code, String description) {
            this.code = code;
            this.description = description;
        }

        private static Status fromCode(int code) {
            for (Status status : values()) {
                if (status.code == code) {
                    return status;
                }
            }
            return UNKNOWN;
        }
    }
}
