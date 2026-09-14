package org.dark.shaders.util;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;
import org.lwjgl.opengl.ARBTextureCompressionRGTC;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;

/**
 * Private GLB5 cache container and per-entry validation index.
 */
public final class BC5Cache {

    public static final int SCHEMA_VERSION = 1;
    public static final int NORMAL_GENERATION_VERSION = 1;
    public static final int HEADER_SIZE = 128;
    public static final int MAX_DIMENSION = 16384;
    private static final byte[] MAGIC = new byte[]{'G', 'L', 'B', '5'};
    private static final int FINGERPRINT_SIZE = 32;

    private BC5Cache() {
    }

    public static byte[] fingerprint(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    public static void write(File target, BC5Encoder.EncodedData encoded,
            byte[] sourceFingerprint, byte[] generationFingerprint) throws IOException {
        requireFingerprint(sourceFingerprint);
        requireFingerprint(generationFingerprint);
        final long expectedSize = validateLayout(encoded.width, encoded.height, encoded.mipCount);
        if (encoded.data == null || !encoded.data.isDirect() || encoded.data.remaining() != expectedSize) {
            throw new IOException("BC5 encoder returned an invalid payload");
        }

        final Path finalPath = target.toPath();
        final Path parent = finalPath.getParent();
        if (parent == null) {
            throw new IOException("Cache entry has no parent directory");
        }
        Files.createDirectories(parent);
        final Path partPath = finalPath.resolveSibling(finalPath.getFileName() + ".part");
        final ByteBuffer payload = encoded.data.slice();
        final byte[] payloadHash = digest(payload.duplicate());
        final ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        header.put(MAGIC);
        header.putInt(SCHEMA_VERSION);
        header.putInt(BC5Encoder.ABI_VERSION);
        header.putInt(encoded.width);
        header.putInt(encoded.height);
        header.putInt(encoded.mipCount);
        header.put(sourceFingerprint);
        header.put(generationFingerprint);
        header.putLong(expectedSize);
        header.put(payloadHash);
        header.flip();

        try {
            try (FileChannel output = FileChannel.open(partPath, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                writeFully(output, header);
                writeFully(output, payload);
                output.force(true);
            }
            load(partPath.toFile(), sourceFingerprint, generationFingerprint);
            atomicReplace(partPath, finalPath);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(partPath);
            throw e;
        }
    }

    public static Entry load(File file, byte[] expectedSourceFingerprint,
            byte[] expectedGenerationFingerprint) throws IOException {
        requireFingerprint(expectedSourceFingerprint);
        requireFingerprint(expectedGenerationFingerprint);
        final Path path = file.toPath();
        final long fileSize = Files.size(path);
        if (fileSize < HEADER_SIZE) {
            throw new EOFException("Truncated GLB5 header");
        }

        final ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        try (FileChannel input = FileChannel.open(path, StandardOpenOption.READ)) {
            readFully(input, header);
            header.flip();
            final byte[] magic = new byte[MAGIC.length];
            header.get(magic);
            if (!Arrays.equals(MAGIC, magic)) {
                throw new IOException("Invalid GLB5 magic");
            }
            final int schema = header.getInt();
            final int abi = header.getInt();
            final int width = header.getInt();
            final int height = header.getInt();
            final int mipCount = header.getInt();
            final byte[] sourceFingerprint = new byte[FINGERPRINT_SIZE];
            final byte[] generationFingerprint = new byte[FINGERPRINT_SIZE];
            header.get(sourceFingerprint);
            header.get(generationFingerprint);
            final long payloadLength = header.getLong();
            final byte[] payloadHash = new byte[FINGERPRINT_SIZE];
            header.get(payloadHash);

            if (schema != SCHEMA_VERSION || abi != BC5Encoder.ABI_VERSION) {
                throw new IOException("Unsupported GLB5 schema or encoder ABI");
            }
            final long calculatedLength = validateLayout(width, height, mipCount);
            if (payloadLength != calculatedLength
                    || fileSize != Math.addExact((long) HEADER_SIZE, payloadLength)
                    || payloadLength > Integer.MAX_VALUE) {
                throw new IOException("Invalid GLB5 payload length");
            }
            if (!MessageDigest.isEqual(sourceFingerprint, expectedSourceFingerprint)
                    || !MessageDigest.isEqual(generationFingerprint, expectedGenerationFingerprint)) {
                throw new IOException("Stale GLB5 fingerprints");
            }

            final ByteBuffer payload;
            try {
                payload = ByteBuffer.allocateDirect(Math.toIntExact(payloadLength));
            } catch (ArithmeticException | OutOfMemoryError e) {
                throw new IOException("GLB5 payload is too large", e);
            }
            readFully(input, payload);
            payload.flip();
            if (!MessageDigest.isEqual(payloadHash, digest(payload.duplicate()))) {
                throw new IOException("GLB5 payload checksum mismatch");
            }
            return new Entry(width, height, mipCount, payload);
        } catch (ArithmeticException e) {
            throw new IOException("GLB5 size arithmetic overflow", e);
        }
    }

    public static UploadedTexture loadAndUpload(File file, byte[] sourceFingerprint,
            byte[] generationFingerprint) throws IOException {
        int texture = 0;
        int previousTexture = 0;
        boolean restoreBinding = false;
        try {
            final Entry entry = load(file, sourceFingerprint, generationFingerprint);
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
            quarantine(file);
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
            throw new IOException("Invalid GLB5 dimensions");
        }
        final int maximumMips = 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
        if (mipCount < 1 || mipCount > maximumMips) {
            throw new IOException("Invalid GLB5 mip count");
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
            throw new IOException("GLB5 size arithmetic overflow", e);
        }
        if (total > Integer.MAX_VALUE) {
            throw new IOException("GLB5 payload exceeds direct-buffer limit");
        }
        return total;
    }

    public static void cleanupParts(File directory) throws IOException {
        final Path path = directory.toPath();
        if (!Files.isDirectory(path)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(path, "*.part")) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        }
    }

    public static void quarantine(File file) {
        final Path source = file.toPath();
        if (!Files.exists(source)) {
            return;
        }
        final Path invalid = source.resolveSibling(source.getFileName() + ".invalid");
        try {
            Files.move(source, invalid, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // A bad cache entry will simply fail validation again if it cannot be renamed.
        }
    }

    private static long mipSize(int width, int height) {
        return Math.multiplyExact(Math.multiplyExact((width + 3L) / 4L,
                (height + 3L) / 4L), 16L);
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

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void readFully(FileChannel channel, ByteBuffer target) throws IOException {
        while (target.hasRemaining()) {
            if (channel.read(target) < 0) {
                throw new EOFException("Truncated GLB5 file");
            }
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer source) throws IOException {
        while (source.hasRemaining()) {
            channel.write(source);
        }
    }

    private static void atomicReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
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
        public final File file;
        public final long size;
        public final long modified;

        public Source(String modId, String modVersion, String path, File file) {
            this.modId = modId == null ? "" : modId;
            this.modVersion = modVersion == null ? "" : modVersion;
            this.path = path;
            this.file = file;
            this.size = file != null && file.isFile() ? file.length() : -1L;
            this.modified = file != null && file.isFile() ? file.lastModified() : -1L;
        }

        public byte[] sha256() throws IOException {
            if (file == null || !file.isFile()) {
                return fingerprint(modId + "\n" + modVersion + "\n" + path);
            }
            final MessageDigest digest = BC5Cache.sha256();
            try (FileChannel input = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
                final ByteBuffer buffer = ByteBuffer.allocate(8192);
                while (input.read(buffer) >= 0) {
                    buffer.flip();
                    digest.update(buffer);
                    buffer.clear();
                }
            }
            return digest.digest();
        }
    }

    /**
     * Persistent selective-invalidation metadata. Index writes use the same
     * sibling-part/atomic-replace discipline as cache entries.
     */
    public static final class Index {
        private final File file;
        private final Map<String, Record> records = new LinkedHashMap<>();

        public Index(File cacheDirectory) throws IOException {
            Files.createDirectories(cacheDirectory.toPath());
            cleanupParts(cacheDirectory);
            file = new File(cacheDirectory, "index.json");
            read();
        }

        public byte[] validFingerprint(File cacheFile, Source source,
                byte[] generationFingerprint, int mipPolicy) throws IOException {
            requireFingerprint(generationFingerprint);
            final Record record = records.get(cacheFile.getName());
            if (record == null || !cacheFile.isFile()
                    || record.schema != SCHEMA_VERSION
                    || record.abi != BC5Encoder.ABI_VERSION
                    || record.generationVersion != NORMAL_GENERATION_VERSION
                    || record.mipPolicy != mipPolicy
                    || !source.modId.equals(record.modId)
                    || !source.modVersion.equals(record.modVersion)
                    || !source.path.equals(record.sourcePath)
                    || !hex(generationFingerprint).equals(record.generationFingerprint)) {
                return null;
            }
            validateLayout(record.width, record.height,
                    record.mipPolicy == BC5Encoder.MIP_FULL_CHAIN
                            ? 32 - Integer.numberOfLeadingZeros(
                                    Math.max(record.width, record.height)) : 1);
            if (record.sourceSize == source.size && record.sourceModified == source.modified) {
                return unhex(record.sourceSha256);
            }
            final byte[] current = source.sha256();
            if (!MessageDigest.isEqual(current, unhex(record.sourceSha256))) {
                return null;
            }
            record.sourceSize = source.size;
            record.sourceModified = source.modified;
            write();
            return current;
        }

        public void put(File cacheFile, Source source, byte[] sourceFingerprint,
                byte[] generationFingerprint, int width, int height, int mipPolicy)
                throws IOException {
            requireFingerprint(sourceFingerprint);
            requireFingerprint(generationFingerprint);
            validateLayout(width, height, mipPolicy == BC5Encoder.MIP_FULL_CHAIN
                    ? 32 - Integer.numberOfLeadingZeros(Math.max(width, height)) : 1);
            final Record record = new Record();
            record.modId = source.modId;
            record.modVersion = source.modVersion;
            record.sourcePath = source.path;
            record.sourceSize = source.size;
            record.sourceModified = source.modified;
            record.sourceSha256 = hex(sourceFingerprint);
            record.schema = SCHEMA_VERSION;
            record.abi = BC5Encoder.ABI_VERSION;
            record.generationVersion = NORMAL_GENERATION_VERSION;
            record.width = width;
            record.height = height;
            record.mipPolicy = mipPolicy;
            record.generationFingerprint = hex(generationFingerprint);
            records.put(cacheFile.getName(), record);
            write();
        }

        public void remove(File cacheFile) throws IOException {
            if (records.remove(cacheFile.getName()) != null) {
                write();
            }
        }

        private void read() throws IOException {
            if (!file.isFile()) {
                return;
            }
            try {
                final JSONObject root = new JSONObject(Files.readString(file.toPath(),
                        StandardCharsets.UTF_8));
                if (root.optInt("schemaVersion", -1) != SCHEMA_VERSION) {
                    throw new JSONException("Unsupported BC5 index schema");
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
                records.clear();
            }
        }

        private void write() throws IOException {
            try {
                final JSONObject root = new JSONObject();
                root.put("schemaVersion", SCHEMA_VERSION);
                final JSONObject entries = new JSONObject();
                for (Map.Entry<String, Record> entry : records.entrySet()) {
                    entries.put(entry.getKey(), entry.getValue().toJson());
                }
                root.put("entries", entries);
                final Path target = file.toPath();
                final Path part = target.resolveSibling(target.getFileName() + ".part");
                try (FileChannel output = FileChannel.open(part, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    final ByteBuffer data = StandardCharsets.UTF_8.encode(root.toString(2));
                    writeFully(output, data);
                    output.force(true);
                }
                atomicReplace(part, target);
            } catch (JSONException e) {
                throw new IOException("Could not serialize BC5 index", e);
            }
        }
    }

    private static final class Record {
        private String modId;
        private String modVersion;
        private String sourcePath;
        private long sourceSize;
        private long sourceModified;
        private String sourceSha256;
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
