package org.dark.shaders.util;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;
import org.lwjgl.opengl.ARBTextureCompressionRGTC;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;

/**
 * Standards-compliant BC5 DDS cache and per-entry validation index.
 */
public final class BC5Cache {

    public static final int SCHEMA_VERSION = 2;
    public static final int NORMAL_GENERATION_VERSION = 7;
    public static final int HEADER_SIZE = 148;
    public static final int MAX_DIMENSION = 16384;
    private static final int FINGERPRINT_SIZE = 32;
    private static final int MAX_REUSABLE_SOURCE_BYTES = 64 * 1024 * 1024;
    private static final int DDS_MAGIC = fourCC("DDS ");
    private static final int DDS_HEADER_SIZE = 124;
    private static final int DDS_PIXEL_FORMAT_SIZE = 32;
    private static final int DDSD_CAPS = 0x1;
    private static final int DDSD_HEIGHT = 0x2;
    private static final int DDSD_WIDTH = 0x4;
    private static final int DDSD_PIXELFORMAT = 0x1000;
    private static final int DDSD_MIPMAPCOUNT = 0x20000;
    private static final int DDSD_LINEARSIZE = 0x80000;
    private static final int DDPF_FOURCC = 0x4;
    private static final int DDSCAPS_COMPLEX = 0x8;
    private static final int DDSCAPS_TEXTURE = 0x1000;
    private static final int DDSCAPS_MIPMAP = 0x400000;
    private static final int FOURCC_DX10 = fourCC("DX10");
    private static final int DXGI_FORMAT_BC5_UNORM = 83;
    private static final int D3D10_RESOURCE_DIMENSION_TEXTURE2D = 3;

    private BC5Cache() {
    }

    public static byte[] fingerprint(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] write(String target, BC5Encoder.EncodedData encoded,
            byte[] sourceFingerprint, byte[] generationFingerprint) throws IOException {
        requireFingerprint(sourceFingerprint);
        requireFingerprint(generationFingerprint);
        final long expectedSize = validateLayout(encoded.width, encoded.height, encoded.mipCount);
        if (encoded.data == null || !encoded.data.isDirect() || encoded.data.remaining() != expectedSize) {
            throw new IOException("BC5 encoder returned an invalid payload");
        }

        final String parent = SandboxFileIO.parent(target);
        if (parent == null) {
            throw new IOException("Cache entry has no parent directory");
        }
        final ByteBuffer payload = encoded.data.slice();
        final ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(DDS_MAGIC);
        header.putInt(DDS_HEADER_SIZE);
        header.putInt(DDSD_CAPS | DDSD_HEIGHT | DDSD_WIDTH | DDSD_PIXELFORMAT
                | DDSD_LINEARSIZE | (encoded.mipCount > 1 ? DDSD_MIPMAPCOUNT : 0));
        header.putInt(encoded.height);
        header.putInt(encoded.width);
        header.putInt(Math.toIntExact(mipSize(encoded.width, encoded.height)));
        header.putInt(0);
        header.putInt(encoded.mipCount);
        for (int i = 0; i < 11; i++) {
            header.putInt(0);
        }
        header.putInt(DDS_PIXEL_FORMAT_SIZE);
        header.putInt(DDPF_FOURCC);
        header.putInt(FOURCC_DX10);
        header.putInt(0);
        header.putInt(0);
        header.putInt(0);
        header.putInt(0);
        header.putInt(0);
        header.putInt(DDSCAPS_TEXTURE | (encoded.mipCount > 1
                ? DDSCAPS_COMPLEX | DDSCAPS_MIPMAP : 0));
        header.putInt(0);
        header.putInt(0);
        header.putInt(0);
        header.putInt(0);
        header.putInt(DXGI_FORMAT_BC5_UNORM);
        header.putInt(D3D10_RESOURCE_DIMENSION_TEXTURE2D);
        header.putInt(0);
        header.putInt(1);
        header.putInt(0);
        header.flip();
        return SandboxFileIO.writeAtomic(target,
                new ByteBuffer[]{header, payload}, sha256());
    }

    public static Entry load(String file, byte[] expectedFileFingerprint) throws IOException {
        requireFingerprint(expectedFileFingerprint);
        final MessageDigest digest = BC5Cache.sha256();
        final ByteBuffer fileData = SandboxFileIO.readDirect(file, digest);
        final long fileSize = fileData.remaining();
        if (fileSize < HEADER_SIZE) {
            throw new IOException("Truncated DDS header");
        }
        if (!MessageDigest.isEqual(expectedFileFingerprint, digest.digest())) {
            throw new IOException("DDS file checksum mismatch");
        }

        final ByteBuffer header = fileData.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        header.limit(HEADER_SIZE);
        try {
            if (header.getInt() != DDS_MAGIC || header.getInt() != DDS_HEADER_SIZE) {
                throw new IOException("Invalid DDS header");
            }
            final int flags = header.getInt();
            final int height = header.getInt();
            final int width = header.getInt();
            final int linearSize = header.getInt();
            header.getInt();
            final int mipCount = header.getInt();
            header.position(header.position() + 11 * Integer.BYTES);
            final int pixelFormatSize = header.getInt();
            final int pixelFormatFlags = header.getInt();
            final int fourCC = header.getInt();
            header.position(header.position() + 5 * Integer.BYTES);
            final int caps = header.getInt();
            final int caps2 = header.getInt();
            final int caps3 = header.getInt();
            final int caps4 = header.getInt();
            final int reserved2 = header.getInt();
            final int dxgiFormat = header.getInt();
            final int resourceDimension = header.getInt();
            final int miscFlag = header.getInt();
            final int arraySize = header.getInt();
            final int miscFlags2 = header.getInt();

            final int requiredFlags = DDSD_CAPS | DDSD_HEIGHT | DDSD_WIDTH
                    | DDSD_PIXELFORMAT | DDSD_LINEARSIZE;
            if ((flags & requiredFlags) != requiredFlags
                    || (mipCount > 1 && (flags & DDSD_MIPMAPCOUNT) == 0)
                    || pixelFormatSize != DDS_PIXEL_FORMAT_SIZE
                    || pixelFormatFlags != DDPF_FOURCC
                    || fourCC != FOURCC_DX10
                    || (caps & DDSCAPS_TEXTURE) == 0
                    || (mipCount > 1
                    && (caps & (DDSCAPS_COMPLEX | DDSCAPS_MIPMAP))
                    != (DDSCAPS_COMPLEX | DDSCAPS_MIPMAP))
                    || caps2 != 0 || caps3 != 0 || caps4 != 0 || reserved2 != 0
                    || dxgiFormat != DXGI_FORMAT_BC5_UNORM
                    || resourceDimension != D3D10_RESOURCE_DIMENSION_TEXTURE2D
                    || miscFlag != 0 || arraySize != 1 || miscFlags2 != 0) {
                throw new IOException("DDS is not a BC5 UNORM 2D texture");
            }
            final long calculatedLength = validateLayout(width, height, mipCount);
            if (linearSize != Math.toIntExact(mipSize(width, height))
                    || fileSize != Math.addExact((long) HEADER_SIZE, calculatedLength)) {
                throw new IOException("Invalid DDS payload length");
            }

            final ByteBuffer payload = fileData.duplicate();
            payload.position(HEADER_SIZE);
            payload.limit(Math.toIntExact(fileSize));
            final ByteBuffer directPayload = payload.slice();
            return new Entry(width, height, mipCount, directPayload);
        } catch (ArithmeticException e) {
            throw new IOException("DDS size arithmetic overflow", e);
        }
    }

    public static UploadedTexture loadAndUpload(String file, byte[] fileFingerprint)
            throws IOException {
        try {
            return upload(load(file, fileFingerprint));
        } catch (IOException | RuntimeException e) {
            quarantine(file);
            throw e;
        }
    }

    public static UploadedTexture upload(BC5Encoder.EncodedData encoded) throws IOException {
        final long expectedSize = validateLayout(encoded.width, encoded.height, encoded.mipCount);
        if (encoded.data == null || !encoded.data.isDirect()
                || encoded.data.remaining() != expectedSize) {
            throw new IOException("BC5 encoder returned an invalid payload");
        }
        return upload(new Entry(encoded.width, encoded.height, encoded.mipCount,
                encoded.data.duplicate()));
    }

    private static UploadedTexture upload(Entry entry) throws IOException {
        int texture = 0;
        int previousTexture = 0;
        boolean restoreBinding = false;
        try {
            previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            restoreBinding = true;
            for (int i = 0; i < 16 && GL11.glGetError() != GL11.GL_NO_ERROR; i++) {
                // Drain a bounded number of earlier errors.
            }
            texture = GL11.glGenTextures();
            if (texture == 0) {
                throw new IOException("OpenGL did not allocate a texture");
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, entry.mipCount - 1);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                    entry.mipCount > 1 ? GL11.GL_LINEAR_MIPMAP_LINEAR : GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            int width = entry.width;
            int height = entry.height;
            int offset = 0;
            for (int mip = 0; mip < entry.mipCount; mip++) {
                final int mipSize = Math.toIntExact(mipSize(width, height));
                final ByteBuffer level = entry.payload.duplicate();
                level.position(offset);
                level.limit(Math.addExact(offset, mipSize));
                GL13.glCompressedTexImage2D(GL11.GL_TEXTURE_2D, mip,
                        ARBTextureCompressionRGTC.GL_COMPRESSED_RG_RGTC2,
                        width, height, 0, level.slice());
                offset = Math.addExact(offset, mipSize);
                width = Math.max(1, width / 2);
                height = Math.max(1, height / 2);
            }
            final int glError = GL11.glGetError();
            if (glError != GL11.GL_NO_ERROR) {
                throw new IOException("OpenGL BC5 upload failed: 0x"
                        + Integer.toHexString(glError));
            }
            return new UploadedTexture(texture, entry.width, entry.height, entry.mipCount,
                    entry.payload.remaining());
        } catch (IOException | RuntimeException e) {
            if (texture != 0) {
                try {
                    GL11.glDeleteTextures(texture);
                } catch (RuntimeException ignored) {
                }
            }
            throw e;
        } finally {
            if (restoreBinding) {
                try {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousTexture);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    public static long validateLayout(int width, int height, int mipCount) throws IOException {
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IOException("Invalid DDS dimensions");
        }
        final int maximumMips = 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
        if (mipCount < 1 || mipCount > maximumMips) {
            throw new IOException("Invalid DDS mip count");
        }
        long total = 0;
        int mipWidth = width;
        int mipHeight = height;
        try {
            for (int mip = 0; mip < mipCount; mip++) {
                total = Math.addExact(total, mipSize(mipWidth, mipHeight));
                mipWidth = Math.max(1, mipWidth / 2);
                mipHeight = Math.max(1, mipHeight / 2);
            }
        } catch (ArithmeticException e) {
            throw new IOException("DDS size arithmetic overflow", e);
        }
        if (total > Integer.MAX_VALUE) {
            throw new IOException("DDS payload exceeds direct-buffer limit");
        }
        return total;
    }

    public static void cleanupParts(String directory) throws IOException {
        for (String path : SandboxFileIO.list(directory)) {
            if (path.endsWith(".part") && SandboxFileIO.isFile(path)) {
                SandboxFileIO.deleteIfExists(path);
            }
        }
    }

    public static void clear(String directory) throws IOException {
        for (String path : SandboxFileIO.list(directory)) {
            String name = SandboxFileIO.name(path);
            if (("index.json".equals(name) || name.endsWith(".dds")
                    || name.endsWith(".invalid") || name.endsWith(".part")) && SandboxFileIO.isFile(path)) {
                SandboxFileIO.deleteIfExists(path);
            }
        }
    }

    public static void quarantine(String file) {
        try {
            if (SandboxFileIO.exists(file)) {
                SandboxFileIO.move(file, file + ".invalid", true);
            }
        } catch (IOException ignored) {
            // A bad cache entry will simply fail validation again if it cannot be renamed.
        }
    }

    private static long mipSize(int width, int height) {
        return Math.multiplyExact(Math.multiplyExact((width + 3L) / 4L,
                (height + 3L) / 4L), 16L);
    }

    private static int fourCC(String value) {
        if (value.length() != 4) {
            throw new IllegalArgumentException("FourCC must contain four characters");
        }
        return value.charAt(0) | value.charAt(1) << 8
                | value.charAt(2) << 16 | value.charAt(3) << 24;
    }

    private static void requireFingerprint(byte[] fingerprint) {
        if (fingerprint == null || fingerprint.length != FINGERPRINT_SIZE) {
            throw new IllegalArgumentException("SHA-256 fingerprint must contain 32 bytes");
        }
    }

    private static byte[] digest(ByteBuffer data) {
        final MessageDigest digest = sha256();
        digest.update(data);
        return digest.digest();
    }

    private static byte[] digest(byte[] data) {
        return sha256().digest(data);
    }

    private static byte[] digest(InputStream data) throws IOException {
        final MessageDigest digest = sha256();
        final byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = data.read(buffer)) >= 0) {
            if (read > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return digest.digest();
    }

    private static byte[] digest(BufferedImage image) {
        final MessageDigest digest = sha256();
        updateInt(digest, image.getWidth());
        updateInt(digest, image.getHeight());
        final int[] row = new int[image.getWidth()];
        for (int y = 0; y < image.getHeight(); y++) {
            image.getRGB(0, y, image.getWidth(), 1, row, 0, image.getWidth());
            for (int pixel : row) {
                updateInt(digest, pixel);
            }
        }
        return digest.digest();
    }

    private static void updateInt(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        final StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }

    private static byte[] unhex(String value) throws IOException {
        if (value == null || !value.matches("[0-9a-fA-F]{64}")) {
            throw new IOException("Invalid SHA-256 value");
        }
        final byte[] result = new byte[FINGERPRINT_SIZE];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }

    public static final class Entry {
        public final int width;
        public final int height;
        public final int mipCount;
        public final ByteBuffer payload;

        private Entry(int width, int height, int mipCount, ByteBuffer payload) {
            this.width = width;
            this.height = height;
            this.mipCount = mipCount;
            this.payload = payload;
        }
    }

    public static final class UploadedTexture {
        public final int textureId;
        public final int width;
        public final int height;
        public final int mipCount;
        public final long vramBytes;

        private UploadedTexture(int textureId, int width, int height, int mipCount,
                long vramBytes) {
            this.textureId = textureId;
            this.width = width;
            this.height = height;
            this.mipCount = mipCount;
            this.vramBytes = vramBytes;
        }
    }

    public static final class Source {
        public final String modId;
        public final String modVersion;
        public final String path;
        public final String file;
        public final long size;
        public final long modified;
        private final byte[] knownSha256;
        private byte[] resolvedBytes;
        private BufferedImage resolvedImage;

        public Source(String modId, String modVersion, String path, String file) {
            this(modId, modVersion, path, file, null);
        }

        private Source(String modId, String modVersion, String path, String file,
                byte[] knownSha256) {
            this(modId, modVersion, path, file, knownSha256, null);
        }

        private Source(String modId, String modVersion, String path, String file,
                byte[] knownSha256, byte[] resolvedBytes) {
            this.modId = modId == null ? "" : modId;
            this.modVersion = modVersion == null ? "" : modVersion;
            this.path = path;
            this.file = file;
            this.knownSha256 = knownSha256 == null ? null : knownSha256.clone();
            this.resolvedBytes = resolvedBytes;
            long fileSize = -1L;
            long fileModified = -1L;
            try {
                if (file != null && SandboxFileIO.isFile(file)) {
                    fileSize = SandboxFileIO.length(file);
                    fileModified = SandboxFileIO.lastModified(file);
                }
            } catch (IOException ignored) {
            }
            this.size = fileSize;
            this.modified = fileModified;
        }

        static Source fromResolvedResource(String path, InputStream input) throws IOException {
            ByteBuffer output = ByteBuffer.allocate(64 * 1024);
            final MessageDigest digest = BC5Cache.sha256();
            final byte[] chunk = new byte[64 * 1024];
            int read;
            while ((read = input.read(chunk)) >= 0) {
                if (read > 0) {
                    digest.update(chunk, 0, read);
                    if (output != null) {
                        if (output.position() <= MAX_REUSABLE_SOURCE_BYTES - read) {
                            if (output.remaining() < read) {
                                final int capacity = Math.min(MAX_REUSABLE_SOURCE_BYTES,
                                        Math.max(output.capacity() * 2, output.position() + read));
                                final ByteBuffer expanded = ByteBuffer.allocate(capacity);
                                output.flip();
                                expanded.put(output);
                                output = expanded;
                            }
                            output.put(chunk, 0, read);
                        } else {
                            output = null;
                        }
                    }
                }
            }
            byte[] bytes = null;
            if (output != null) {
                bytes = new byte[output.position()];
                output.flip();
                output.get(bytes);
            }
            return new Source("", "", path, null, digest.digest(), bytes);
        }

        static Source fromResolvedImage(String path, BufferedImage image) {
            final Source source = new Source("", "", path, null,
                    BC5Cache.digest(image), null);
            source.resolvedImage = image;
            return source;
        }

        synchronized byte[] takeResolvedBytes() {
            final byte[] bytes = resolvedBytes;
            resolvedBytes = null;
            return bytes;
        }

        synchronized void discardResolvedBytes() {
            resolvedBytes = null;
            resolvedImage = null;
        }

        synchronized BufferedImage takeResolvedImage() {
            final BufferedImage image = resolvedImage;
            resolvedImage = null;
            return image;
        }

        synchronized BufferedImage peekResolvedImage() {
            return resolvedImage;
        }

        public byte[] sha256() throws IOException {
            if (knownSha256 != null) {
                return knownSha256.clone();
            }
            if (file == null || !SandboxFileIO.isFile(file)) {
                return fingerprint(modId + "\n" + modVersion + "\n" + path);
            }
            return digest(SandboxFileIO.readAllBytes(file));
        }
    }

    /**
     * Persistent selective-invalidation metadata. Index writes use the same
     * sibling-part/atomic-replace discipline as cache entries.
     */
    public static final class Index {
        private final String file;
        private final Map<String, Record> records = new LinkedHashMap<>();
        private final Set<String> seen = new HashSet<>();
        private final Map<String, Long> reservations = new LinkedHashMap<>();
        private long maximumBytes;
        private long selectedBytes;
        private boolean deferWrites;
        private boolean dirty;
        private String environmentFingerprint;
        private String providers;

        String providerSnapshot() {
            return providers;
        }

        void providerSnapshot(String snapshot) throws IOException {
            if (!java.util.Objects.equals(providers, snapshot)) {
                providers = snapshot;
                changed();
            }
        }

        public Index(String cacheDirectory) throws IOException {
            SandboxFileIO.createDirectories(cacheDirectory);
            file = SandboxFileIO.child(cacheDirectory, "index.json");
            read();
            cleanupParts(cacheDirectory);
        }

        public byte[] validFileFingerprint(String cacheFile, Source source,
                byte[] generationFingerprint, int mipPolicy) throws IOException {
            requireFingerprint(generationFingerprint);
            final String cacheName = SandboxFileIO.name(cacheFile);
            final Record record = records.get(cacheName);
            if (record == null || !SandboxFileIO.isFile(cacheFile)
                    || record.schema != SCHEMA_VERSION
                    || record.abi != BC5Encoder.ABI_VERSION
                    || record.generationVersion != NORMAL_GENERATION_VERSION
                    || record.mipPolicy != mipPolicy
                    || !source.modId.equals(record.modId)
                    || !source.modVersion.equals(record.modVersion)
                    || !source.path.equals(record.sourcePath)
                    || !hex(generationFingerprint).equals(record.generationFingerprint)) {
                invalidate(cacheFile, cacheName);
                return null;
            }
            validateLayout(record.width, record.height,
                    record.mipPolicy == BC5Encoder.MIP_FULL_CHAIN
                            ? 32 - Integer.numberOfLeadingZeros(
                                    Math.max(record.width, record.height)) : 1);
            if (source.size >= 0L && source.modified >= 0L
                    && record.sourceSize == source.size
                    && record.sourceModified == source.modified) {
                return admitExisting(cacheFile, cacheName, record);
            }
            final byte[] current = source.sha256();
            if (!MessageDigest.isEqual(current, unhex(record.sourceSha256))) {
                invalidate(cacheFile, cacheName);
                return null;
            }
            record.sourceSize = source.size;
            record.sourceModified = source.modified;
            changed();
            return admitExisting(cacheFile, cacheName, record);
        }

        public boolean matchesEnvironment(byte[] fingerprint) {
            requireFingerprint(fingerprint);
            return hex(fingerprint).equals(environmentFingerprint);
        }

        public void setEnvironment(byte[] fingerprint) throws IOException {
            requireFingerprint(fingerprint);
            final String value = hex(fingerprint);
            if (!value.equals(environmentFingerprint)) {
                environmentFingerprint = value;
                changed();
            }
        }

        public void clearEnvironment() throws IOException {
            if (environmentFingerprint != null && !environmentFingerprint.isEmpty()) {
                environmentFingerprint = null;
                changed();
            }
        }

        private Record matchingRecord(String cacheFile, String sourcePath,
                byte[] generationFingerprint, int mipPolicy) throws IOException {
            requireFingerprint(generationFingerprint);
            final Record record = records.get(SandboxFileIO.name(cacheFile));
            if (record == null || !SandboxFileIO.isFile(cacheFile)
                    || record.schema != SCHEMA_VERSION || record.abi != BC5Encoder.ABI_VERSION
                    || record.generationVersion != NORMAL_GENERATION_VERSION
                    || record.mipPolicy != mipPolicy || !sourcePath.equals(record.sourcePath)
                    || !hex(generationFingerprint).equals(record.generationFingerprint)) {
                return null;
            }
            return record;
        }

        public CachedEntry cachedEntry(String cacheFile, String sourcePath,
                byte[] generationFingerprint, int mipPolicy) throws IOException {
            final Record record = matchingRecord(cacheFile, sourcePath, generationFingerprint, mipPolicy);
            if (record == null) {
                return null;
            }
            final String cacheName = SandboxFileIO.name(cacheFile);
            final int mips = mipPolicy == BC5Encoder.MIP_FULL_CHAIN
                    ? 32 - Integer.numberOfLeadingZeros(Math.max(record.width, record.height)) : 1;
            validateLayout(record.width, record.height, mips);
            final byte[] fingerprint = admitExisting(cacheFile, cacheName, record);
            return fingerprint == null ? null
                    : new CachedEntry(record.width, record.height, mips, fingerprint);
        }

        boolean hasSizeLimit() {
            return maximumBytes > 0;
        }

        // Overflow PNGs have their own index keys. They live next to the BC5 directory
        // and consume no DDS budget. The caller has already checked sprite providers.
        boolean reuseOverflow(String pngFile, String sourcePath, byte[] generation) throws IOException {
            if (!hasSizeLimit()) {
                return false;
            }
            final Record record = matchingRecord(pngFile, sourcePath, generation, BC5Encoder.MIP_FULL_CHAIN);
            if (record == null) {
                return false;
            }
            final int mips = 32 - Integer.numberOfLeadingZeros(Math.max(record.width, record.height));
            final long ddsBytes = HEADER_SIZE + validateLayout(record.width, record.height, mips);
            if (ddsBytes <= maximumBytes - selectedBytes
                    || !MessageDigest.isEqual(unhex(record.fileSha256), digest(SandboxFileIO.readAllBytes(pngFile)))) {
                return false;
            }
            seen.add(SandboxFileIO.name(pngFile));
            return true;
        }

        void putOverflow(String pngFile, Source source, byte[] generation, int width, int height)
                throws IOException {
            put(pngFile, source, source.sha256(), generation, digest(SandboxFileIO.readAllBytes(pngFile)),
                    width, height, BC5Encoder.MIP_FULL_CHAIN);
        }

        private byte[] admitExisting(String cacheFile, String cacheName, Record record)
                throws IOException {
            if (reservations.containsKey(cacheName)) {
                return unhex(record.fileSha256);
            }
            if (maximumBytes == 0L) {
                seen.add(cacheName);
                return unhex(record.fileSha256);
            }
            final long fileBytes = SandboxFileIO.length(cacheFile);
            if (fileBytes > maximumBytes - selectedBytes) {
                invalidate(cacheFile, cacheName);
                return null;
            }
            reservations.put(cacheName, fileBytes);
            selectedBytes += fileBytes;
            seen.add(cacheName);
            return unhex(record.fileSha256);
        }

        private void invalidate(String cacheFile, String cacheName) throws IOException {
            release(cacheFile);
            // Most first-run misses have no file. Resolve containment only for actual deletions.
            if (SandboxFileIO.exists(cacheFile)
                    && SandboxFileIO.isWithin(cacheFile, SandboxFileIO.parent(file))) {
                SandboxFileIO.deleteIfExists(cacheFile);
            }
            if (records.remove(cacheName) != null) {
                changed();
            }
        }

        public boolean reserve(String cacheFile, long bytes) throws IOException {
            if (bytes < HEADER_SIZE) {
                throw new IllegalArgumentException("Invalid cache entry size");
            }
            final String name = SandboxFileIO.name(cacheFile);
            if (reservations.containsKey(name)) {
                return true;
            }
            if (maximumBytes > 0L && bytes > maximumBytes - selectedBytes) {
                return false;
            }
            reservations.put(name, bytes);
            selectedBytes += bytes;
            seen.add(name);
            return true;
        }

        public void release(String cacheFile) throws IOException {
            final Long bytes = reservations.remove(SandboxFileIO.name(cacheFile));
            if (bytes != null) {
                selectedBytes -= bytes;
            }
        }

        public void put(String cacheFile, Source source, byte[] sourceFingerprint,
                byte[] generationFingerprint, byte[] fileFingerprint, int width, int height,
                int mipPolicy) throws IOException {
            requireFingerprint(sourceFingerprint);
            requireFingerprint(generationFingerprint);
            requireFingerprint(fileFingerprint);
            validateLayout(width, height, mipPolicy == BC5Encoder.MIP_FULL_CHAIN
                    ? 32 - Integer.numberOfLeadingZeros(Math.max(width, height)) : 1);
            final Record record = new Record();
            record.modId = source.modId;
            record.modVersion = source.modVersion;
            record.sourcePath = source.path;
            record.sourceSize = source.size;
            record.sourceModified = source.modified;
            record.sourceSha256 = hex(sourceFingerprint);
            record.fileSha256 = hex(fileFingerprint);
            record.schema = SCHEMA_VERSION;
            record.abi = BC5Encoder.ABI_VERSION;
            record.generationVersion = NORMAL_GENERATION_VERSION;
            record.width = width;
            record.height = height;
            record.mipPolicy = mipPolicy;
            record.generationFingerprint = hex(generationFingerprint);
            records.put(SandboxFileIO.name(cacheFile), record);
            seen.add(SandboxFileIO.name(cacheFile));
            changed();
        }

        public void remove(String cacheFile) throws IOException {
            release(cacheFile);
            if (records.remove(SandboxFileIO.name(cacheFile)) != null) {
                changed();
            }
        }

        public void beginBatch() {
            beginBatch(0L);
        }

        public void beginBatch(long maximumBytes) {
            seen.clear();
            reservations.clear();
            selectedBytes = 0L;
            this.maximumBytes = Math.max(0L, maximumBytes);
            deferWrites = true;
        }

        public void endBatch() throws IOException {
            deferWrites = false;
            flush();
        }

        public void endBatchAndPrune() throws IOException {
            try {
                prune();
            } finally {
                endBatch();
            }
        }

        private void prune() throws IOException {
            // Only act on direct children returned by the filesystem. Index keys
            // are metadata, never paths to resolve or delete.
            String directory = SandboxFileIO.parent(file);
            Set<String> retained = new HashSet<>();
            for (String path : SandboxFileIO.list(directory)) {
                String name = SandboxFileIO.name(path);
                if (name.endsWith(".dds") && seen.contains(name) && records.containsKey(name)) {
                    retained.add(name);
                } else if ((name.endsWith(".dds") || name.endsWith(".invalid") || name.endsWith(".part"))
                        && SandboxFileIO.isFile(path)) {
                    SandboxFileIO.deleteIfExists(path);
                }
            }
            // Only retain validated PNG metadata. Never delete files from the parent PNG cache.
            if (hasSizeLimit()) {
                for (String name : seen) {
                    if (name.endsWith(".png")) {
                        retained.add(name);
                    }
                }
            }
            if (records.keySet().retainAll(retained)) {
                dirty = true;
            }
        }

        public void flush() throws IOException {
            if (dirty) {
                write();
                dirty = false;
            }
        }

        private void changed() throws IOException {
            dirty = true;
            if (!deferWrites) {
                flush();
            }
        }

        private void read() throws IOException {
            if (!SandboxFileIO.isFile(file)) {
                return;
            }
            try {
                final JSONObject root = new JSONObject(new String(
                        SandboxFileIO.readAllBytes(file), StandardCharsets.UTF_8));
                if (root.optInt("schemaVersion", -1) != SCHEMA_VERSION) {
                    throw new JSONException("Unsupported BC5 index schema");
                }
                environmentFingerprint = root.optString("environmentFingerprint", "");
                String snapshot = root.optString("providerData", "");
                if (!environmentFingerprint.isEmpty() && !snapshot.isEmpty()
                        && hex(fingerprint(environmentFingerprint + snapshot)).equals(root.optString("providerDigest", ""))) {
                    providers = snapshot;
                } else if (root.has("providerData") || root.has("providerDigest")) {
                    // Only genuine legacy indexes can migrate without checking source sprites.
                    environmentFingerprint = null;
                }
                final JSONObject entries = root.optJSONObject("entries");
                if (entries == null) {
                    return;
                }
                for (Iterator keys = entries.keys(); keys.hasNext();) {
                    final String key = String.valueOf(keys.next());
                    final JSONObject json = entries.optJSONObject(key);
                    if (json != null) {
                        records.put(key, Record.fromJson(json));
                    }
                }
            } catch (JSONException | RuntimeException e) {
                quarantine(file);
                providers = null;
                environmentFingerprint = null;
                records.clear();
            }
        }

        private void write() throws IOException {
            try {
                final JSONObject root = new JSONObject();
                root.put("schemaVersion", SCHEMA_VERSION);
                if (environmentFingerprint != null) {
                    root.put("environmentFingerprint", environmentFingerprint);
                    if (providers != null) {
                        root.put("providerData", providers);
                        root.put("providerDigest", hex(fingerprint(environmentFingerprint + providers)));
                    }
                }
                final JSONObject entries = new JSONObject();
                for (Map.Entry<String, Record> entry : records.entrySet()) {
                    entries.put(entry.getKey(), entry.getValue().toJson());
                }
                root.put("entries", entries);
                SandboxFileIO.writeAtomic(file,
                        root.toString(2).getBytes(StandardCharsets.UTF_8));
            } catch (JSONException e) {
                throw new IOException("Could not serialize BC5 index", e);
            }
        }
    }

    public static final class CachedEntry {
        public final int width;
        public final int height;
        public final int mipCount;
        public final byte[] fileFingerprint;

        private CachedEntry(int width, int height, int mipCount, byte[] fileFingerprint) {
            this.width = width;
            this.height = height;
            this.mipCount = mipCount;
            this.fileFingerprint = fileFingerprint;
        }
    }

    private static final class Record {
        private String modId;
        private String modVersion;
        private String sourcePath;
        private long sourceSize;
        private long sourceModified;
        private String sourceSha256;
        private String fileSha256;
        private int schema;
        private int abi;
        private int generationVersion;
        private int width;
        private int height;
        private int mipPolicy;
        private String generationFingerprint;

        private static Record fromJson(JSONObject json) throws JSONException {
            final Record record = new Record();
            record.modId = json.getString("sourceModId");
            record.modVersion = json.getString("sourceModVersion");
            record.sourcePath = json.getString("sourcePath");
            record.sourceSize = json.getLong("sourceSize");
            record.sourceModified = json.getLong("sourceModified");
            record.sourceSha256 = json.getString("sourceSha256");
            record.fileSha256 = json.getString("fileSha256");
            record.schema = json.getInt("schemaVersion");
            record.abi = json.getInt("encoderAbiVersion");
            record.generationVersion = json.getInt("normalGenerationVersion");
            record.width = json.getInt("width");
            record.height = json.getInt("height");
            record.mipPolicy = json.getInt("mipPolicy");
            record.generationFingerprint = json.getString("generationSettingsFingerprint");
            return record;
        }

        private JSONObject toJson() throws JSONException {
            final JSONObject json = new JSONObject();
            json.put("sourceModId", modId);
            json.put("sourceModVersion", modVersion);
            json.put("sourcePath", sourcePath);
            json.put("sourceSize", sourceSize);
            json.put("sourceModified", sourceModified);
            json.put("sourceSha256", sourceSha256);
            json.put("fileSha256", fileSha256);
            json.put("schemaVersion", schema);
            json.put("encoderAbiVersion", abi);
            json.put("normalGenerationVersion", generationVersion);
            json.put("width", width);
            json.put("height", height);
            json.put("mipPolicy", mipPolicy);
            json.put("generationSettingsFingerprint", generationFingerprint);
            return json;
        }
    }
}
