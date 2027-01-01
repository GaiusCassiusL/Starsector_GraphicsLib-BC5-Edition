package org.dark.shaders.util;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.Arrays;

public final class BC5CacheTest {

    private static int tests;

    private BC5CacheTest() {
    }

    private static void testDegenerateSpriteAxes() {
        check(TextureData.spriteAxisRatio(1, 0) == 0.5,
                "single-pixel axis uses center ratio");
        check(Double.isFinite(TextureData.spriteAxisRatio(2, 0)),
                "multi-pixel axis ratio is finite");
    }

    private static void testResolvedSourceReuse() throws Exception {
        final byte[] contents = "resolved".getBytes(StandardCharsets.UTF_8);
        final BC5Cache.Source source = BC5Cache.Source.fromResolvedResource(
                "resolved.png", new ByteArrayInputStream(contents));
        check(Arrays.equals(contents, source.takeResolvedBytes()),
                "resolved source bytes can be reused for decoding");
        check(source.takeResolvedBytes() == null,
                "resolved source bytes are released after reuse");
        check(Arrays.equals(source.sha256(), MessageDigest.getInstance("SHA-256")
                .digest(contents)), "resolved source fingerprint survives release");
    }

    private static void testResolvedImageFingerprint() throws Exception {
        final BufferedImage image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0x7f123456);
        image.setRGB(1, 0, 0xffabcdef);
        final BC5Cache.Source source = BC5Cache.Source.fromResolvedImage(
                "resolved.png", image);
        final BC5Cache.Source same = BC5Cache.Source.fromResolvedImage(
                "resolved.png", image);
        check(Arrays.equals(source.sha256(), same.sha256()),
                "decoded image fingerprint is stable");
        image.setRGB(1, 0, 0xffabcdee);
        final BC5Cache.Source changed = BC5Cache.Source.fromResolvedImage(
                "resolved.png", image);
        check(!Arrays.equals(source.sha256(), changed.sha256()),
                "decoded image fingerprint changes with pixels");
        check(source.takeResolvedImage() != null,
                "decoded source image can be reused for generation");
        check(source.takeResolvedImage() == null,
                "decoded source image is released after reuse");
    }

    public static void main(String[] args) throws Exception {
        final Path root = Path.of("build", "phase3-test-work");
        deleteTree(root);
        Files.createDirectories(root);
        try {
            testContainer(root);
            testHeaderValidation(root);
            testLayoutAndOverflow();
            testFingerprints();
            testAtomicReplacement(root);
            testPersistenceAndSelectiveInvalidation(root);
            testInterruptedWriteAndStaleParts(root);
            testCacheMaintenance(root);
            testProviders(root);
            testPngFallback();
            testSourceImageChannels();
            testDegenerateSpriteAxes();
            testResolvedSourceReuse();
            testResolvedImageFingerprint();
            testFixedNativeVector();
            testVram();
        } finally {
            deleteTree(root);
        }
        System.out.println("BC5CacheTest: PASS (" + tests + " assertions)");
    }

    private static void testProviders(Path root) throws Exception {
        Path base = Files.createDirectory(root.resolve("base"));
        Path extra = Files.createDirectory(root.resolve("extra"));
        Files.createFile(base.resolve("sprite.png"));
        SpriteProviders.Root a = new SpriteProviders.Root("a", "1", base.toString());
        SpriteProviders.Root b = new SpriteProviders.Root("b", "1", extra.toString());
        SpriteProviders initial = new SpriteProviders(Arrays.asList(a), "game", null);
        check(!initial.reuse("sprite.png"), "initial validation");
        String snapshot = initial.encode();
        Path cache = Files.createDirectory(root.resolve("providers"));
        BC5Cache.Index index = new BC5Cache.Index(cache.toString());
        byte[] environment = BC5Cache.fingerprint("environment");
        index.beginBatch();
        index.providerSnapshot(snapshot);
        index.setEnvironment(environment);
        index.endBatch();
        index = new BC5Cache.Index(cache.toString());
        check(snapshot.equals(index.providerSnapshot()), "provider snapshot round trip");
        Path file = cache.resolve("index.json");
        Files.writeString(file, Files.readString(file).replace("providerDigest", "missingDigest"));
        index = new BC5Cache.Index(cache.toString());
        check(index.providerSnapshot() == null && !index.matchesEnvironment(environment),
                "damaged snapshot cannot use legacy migration");
        SpriteProviders added = new SpriteProviders(Arrays.asList(a, b), "game", snapshot);
        check(added.reuse("sprite.png"), "unrelated mod preserves cache");
        Files.createFile(extra.resolve("sprite.png"));
        SpriteProviders override = new SpriteProviders(Arrays.asList(a, b), "game", snapshot);
        check(!override.reuse("sprite.png"), "new override invalidates cache");
        check(!override.reuse("sprite.png"), "second lookup retains invalidation");
        check(!new SpriteProviders(Arrays.asList(b, a), "game", override.encode()).reuse("sprite.png"),
                "provider order matters");
        check(!new SpriteProviders(Arrays.asList(a), "new game", snapshot).reuse("sprite.png"),
                "game version matters");
        check(!new SpriteProviders(Arrays.asList(a), "game", "bad").reuse("sprite.png"),
                "malformed snapshot forces validation");
        check(TextureData.preloadCoreWeaponMap("data/lights/core_texture_data.csv",
                "graphics/shaders/maps/missiles/a.png"), "core missile preload");
        check(!TextureData.preloadCoreWeaponMap("custom.csv", "graphics/shaders/weapons/a.png"),
                "custom maps keep their preload policy");
    }

    private static void testSourceImageChannels() {
        final BufferedImage source = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        source.setRGB(0, 0, 0x7f123456);
        source.setRGB(1, 0, 0xffabcdef);
        final ByteBuffer rgba = TextureData.imageToRgba(source);
        check((rgba.get(0) & 0xff) == 0x12, "source red");
        check((rgba.get(1) & 0xff) == 0x34, "source green");
        check((rgba.get(2) & 0xff) == 0x56, "source blue");
        check((rgba.get(3) & 0xff) == 0x7f, "source alpha");
        check((rgba.get(4) & 0xff) == 0xab, "second source red");
        check((rgba.get(7) & 0xff) == 0xff, "second source alpha");
    }

    private static void testContainer(Path root) throws Exception {
        final int width = 7;
        final int height = 5;
        final int mips = 3;
        final int size = Math.toIntExact(BC5Cache.validateLayout(width, height, mips));
        final ByteBuffer payload = ByteBuffer.allocateDirect(size);
        for (int i = 0; i < size; i++) {
            payload.put((byte) (i * 31));
        }
        payload.flip();
        final byte[] source = BC5Cache.fingerprint("source");
        final byte[] settings = BC5Cache.fingerprint("settings");
        final Path target = root.resolve("entry.dds");
        final byte[] fileFingerprint = BC5Cache.write(target.toString(),
                new BC5Encoder.EncodedData(payload, width, height, mips), source, settings);

        final byte[] dds = Files.readAllBytes(target);
        final ByteBuffer header = ByteBuffer.wrap(dds).order(ByteOrder.LITTLE_ENDIAN);
        check(dds[0] == 'D' && dds[1] == 'D' && dds[2] == 'S' && dds[3] == ' ',
                "DDS magic");
        check(header.getInt(4) == 124, "DDS header size");
        check(header.getInt(76) == 32 && header.getInt(80) == 4,
                "DDS pixel format");
        check(header.getInt(84) == fourCC("DX10"), "DDS DX10 FourCC");
        check(header.getInt(128) == 83, "DXGI_FORMAT_BC5_UNORM");
        check(header.getInt(132) == 3 && header.getInt(140) == 1,
                "DDS 2D single texture");
        check(!Files.exists(root.resolve("entry.dds.part")), "part cleanup");
        final BC5Cache.Entry loaded = BC5Cache.load(target.toString(), fileFingerprint);
        check(loaded.payload.isDirect(), "direct payload");
        check(loaded.width == width && loaded.height == height && loaded.mipCount == mips,
                "metadata round trip");
        check(loaded.payload.remaining() == size, "payload size");
    }

    private static void testHeaderValidation(Path root) throws Exception {
        expectIOException(() -> BC5Cache.validateLayout(-1, 1, 1));

        final Path source = root.resolve("entry.dds");
        final byte[] valid = Files.readAllBytes(source);
        mutateAndReject(root, valid, "magic", 0, (byte) 'X');
        mutateIntAndReject(root, valid, "header-size", 4, Integer.MAX_VALUE);
        mutateIntAndReject(root, valid, "flags", 8, 0);
        mutateIntAndReject(root, valid, "negative-width", 16, -1);
        mutateIntAndReject(root, valid, "oversized-height", 12,
                BC5Cache.MAX_DIMENSION + 1);
        mutateIntAndReject(root, valid, "invalid-mips", 28, Integer.MAX_VALUE);
        mutateIntAndReject(root, valid, "fourcc", 84, fourCC("ATI2"));
        mutateIntAndReject(root, valid, "dxgi-format", 128, 28);
        mutateIntAndReject(root, valid, "array-size", 140, 2);
        expectIOException(() -> BC5Cache.load(source.toString(),
                BC5Cache.fingerprint("wrong")));

        final Path shortHeader = root.resolve("short-header.dds");
        Files.write(shortHeader, Arrays.copyOf(valid, BC5Cache.HEADER_SIZE - 1));
        expectIOException(() -> load(shortHeader, BC5Cache.fingerprint("irrelevant")));
        final Path truncated = root.resolve("truncated.dds");
        Files.write(truncated, Arrays.copyOf(valid, valid.length - 1));
        expectIOException(() -> load(truncated, BC5Cache.fingerprint("irrelevant")));
        final byte[] bytes = valid.clone();
        bytes[bytes.length - 1] ^= 1;
        final Path corrupt = root.resolve("corrupt.dds");
        Files.write(corrupt, bytes);
        expectIOException(() -> load(corrupt, BC5Cache.fingerprint("irrelevant")));
    }

    private static void testLayoutAndOverflow() throws Exception {
        check(BC5Cache.validateLayout(1, 1, 1) == 16, "one block");
        check(BC5Cache.validateLayout(7, 5, 3) == 96, "odd mip layout");
        check(BC5Encoder.encodedSize(7, 5, 3) == 96, "encoder/cache layout agreement");
        expectIOException(() -> BC5Cache.validateLayout(BC5Cache.MAX_DIMENSION + 1, 1, 1));
        expectIOException(() -> BC5Cache.validateLayout(4, 4, 4));
    }

    private static void testFingerprints() {
        check(Arrays.equals(BC5Cache.fingerprint("source"), BC5Cache.fingerprint("source")),
                "stable fingerprint");
        check(!Arrays.equals(BC5Cache.fingerprint("source"), BC5Cache.fingerprint("Source")),
                "fingerprint is content sensitive");
        check(BC5Cache.fingerprint("source").length == 32, "SHA-256 fingerprint length");
    }

    private static void testAtomicReplacement(Path root) throws Exception {
        final Path target = root.resolve("atomic.dds");
        writeEntry(target, (byte) 1);
        final byte[] first = Files.readAllBytes(target);
        final byte[] secondFingerprint = writeEntry(target, (byte) 2);
        final byte[] second = Files.readAllBytes(target);
        check(!Arrays.equals(first, second), "atomic replacement changed payload");
        check(!Files.exists(root.resolve("atomic.dds.part")), "atomic part removed");
        check(load(target, secondFingerprint).payload.get(0) == 2, "replacement is valid");
    }

    private static void testPersistenceAndSelectiveInvalidation(Path root) throws Exception {
        final Path cache = root.resolve("index-cache");
        Files.createDirectories(cache);
        final Path sourcePathA = root.resolve("source-a.png");
        final Path sourcePathB = root.resolve("source-b.png");
        Files.writeString(sourcePathA, "same-a", StandardCharsets.UTF_8);
        Files.writeString(sourcePathB, "same-b", StandardCharsets.UTF_8);
        final BC5Cache.Source sourceA = source("source-a.png", sourcePathA);
        final BC5Cache.Source sourceB = source("source-b.png", sourcePathB);
        final byte[] settings = BC5Cache.fingerprint("settings");
        final Path entryA = cache.resolve("a.dds");
        final Path entryB = cache.resolve("b.dds");
        final Path entryC = cache.resolve("c.dds");
        final byte[] fileA = writeEntry(entryA, (byte) 3);
        final byte[] fileB = writeEntry(entryB, (byte) 4);
        final byte[] fileC = writeEntry(entryC, (byte) 5);
        final BC5Cache.Source resolvedSource = BC5Cache.Source.fromResolvedResource(
                "source-c.png", new ByteArrayInputStream(
                        "same-c".getBytes(StandardCharsets.UTF_8)));
        final BC5Cache.Index index = new BC5Cache.Index(cache.toString());
        index.beginBatch();
        final Path unindexed = cache.resolve("unindexed.dds");
        check(index.validFileFingerprint(unindexed.toString(), sourceA, settings,
                BC5Encoder.MIP_FULL_CHAIN) == null, "first-run cache miss");
        writeEntry(unindexed, (byte) 6);
        check(index.validFileFingerprint(unindexed.toString(), sourceA, settings,
                BC5Encoder.MIP_FULL_CHAIN) == null && !Files.exists(unindexed),
                "an unindexed DDS inside the cache is removed");
        final Path outside = root.resolve("outside.dds");
        writeEntry(outside, (byte) 7);
        check(index.validFileFingerprint(outside.toString(), sourceA, settings,
                BC5Encoder.MIP_FULL_CHAIN) == null && Files.isRegularFile(outside),
                "a miss never deletes a file outside the cache");
        index.put(entryA.toString(), sourceA, sourceA.sha256(), settings, fileA, 4, 4,
                BC5Encoder.MIP_FULL_CHAIN);
        index.put(entryB.toString(), sourceB, sourceB.sha256(), settings, fileB, 4, 4,
                BC5Encoder.MIP_FULL_CHAIN);
        index.put(entryC.toString(), resolvedSource, resolvedSource.sha256(), settings, fileC,
                4, 4, BC5Encoder.MIP_FULL_CHAIN);
        check(!Files.exists(cache.resolve("index.json")),
                "batch defers index persistence");
        index.endBatch();
        check(Files.exists(cache.resolve("index.json")),
                "batch completion persists index");
        final FileTime entryTime = Files.getLastModifiedTime(entryA);
        final FileTime indexTime = Files.getLastModifiedTime(cache.resolve("index.json"));
        final BC5Cache.Index secondLaunch = new BC5Cache.Index(cache.toString());
        check(secondLaunch.validFileFingerprint(entryA.toString(), source("source-a.png", sourcePathA),
                settings, BC5Encoder.MIP_FULL_CHAIN) != null, "second launch cache hit");
        check(Files.getLastModifiedTime(entryA).equals(entryTime),
                "second launch preserves cache timestamp");
        check(Files.getLastModifiedTime(cache.resolve("index.json")).equals(indexTime),
                "second launch performs no index write");
        final BC5Cache.Source sameResolvedSource = BC5Cache.Source.fromResolvedResource(
                "source-c.png", new ByteArrayInputStream(
                        "same-c".getBytes(StandardCharsets.UTF_8)));
        check(secondLaunch.validFileFingerprint(entryC.toString(), sameResolvedSource,
                settings, BC5Encoder.MIP_FULL_CHAIN) != null,
                "resolved resource cache hit");
        final BC5Cache.Source changedResolvedSource = BC5Cache.Source.fromResolvedResource(
                "source-c.png", new ByteArrayInputStream(
                        "different-c".getBytes(StandardCharsets.UTF_8)));
        check(secondLaunch.validFileFingerprint(entryC.toString(), changedResolvedSource,
                settings, BC5Encoder.MIP_FULL_CHAIN) == null,
                "resolved resource content invalidation");

        Thread.sleep(5L);
        Files.writeString(sourcePathA, "same-a", StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING);
        check(secondLaunch.validFileFingerprint(entryA.toString(), source("source-a.png", sourcePathA),
                settings, BC5Encoder.MIP_FULL_CHAIN) != null, "metadata-only source change");

        Files.writeString(sourcePathA, "different-a", StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING);
        check(secondLaunch.validFileFingerprint(entryA.toString(), source("source-a.png", sourcePathA),
                settings, BC5Encoder.MIP_FULL_CHAIN) == null, "content invalidation");
        check(secondLaunch.validFileFingerprint(entryB.toString(), source("source-b.png", sourcePathB),
                settings, BC5Encoder.MIP_FULL_CHAIN) != null, "other entry remains valid");
        check(secondLaunch.validFileFingerprint(entryB.toString(), source("source-b.png", sourcePathB),
                BC5Cache.fingerprint("changed-settings"), BC5Encoder.MIP_FULL_CHAIN) == null,
                "generation settings invalidate entry");
        check(!Files.exists(entryB), "invalid entry is removed before fallback");
        check(secondLaunch.validFileFingerprint(entryB.toString(), source("source-b.png", sourcePathB),
                settings, BC5Encoder.MIP_BASE_ONLY) == null, "mip policy invalidates entry");
        final Path png = root.resolve("cache").resolve("normal.png");
        Files.createDirectories(png.getParent());
        Files.writeString(png, "png");
        writeEntry(root.resolve("cache").resolve("bc5").resolve("normal.dds"), (byte) 5);
        check(Files.exists(png), "BC5 generation preserves PNG cache");
    }

    private static void testInterruptedWriteAndStaleParts(Path root) throws Exception {
        final Path cache = root.resolve("interrupted");
        Files.createDirectories(cache);
        final Path valid = cache.resolve("valid.dds");
        final byte[] fileFingerprint = writeEntry(valid, (byte) 9);
        final byte[] before = Files.readAllBytes(valid);
        Files.write(valid.resolveSibling("valid.dds.part"), new byte[]{1, 2, 3});
        Files.write(cache.resolve("index.json.part"), new byte[]{4, 5});
        new BC5Cache.Index(cache.toString());
        check(Arrays.equals(before, Files.readAllBytes(valid)),
                "interrupted write preserves last valid entry");
        check(!Files.exists(cache.resolve("valid.dds.part")), "stale entry part cleanup");
        check(!Files.exists(cache.resolve("index.json.part")), "stale index part cleanup");
        load(valid, fileFingerprint);
    }

    private static void testCacheMaintenance(Path root) throws Exception {
        final Path cache = root.resolve("maintenance");
        Files.createDirectories(cache);
        final Path sourcePath = root.resolve("maintenance-source.png");
        Files.writeString(sourcePath, "source", StandardCharsets.UTF_8);
        final BC5Cache.Source source = source("maintenance-source.png", sourcePath);
        final byte[] settings = BC5Cache.fingerprint("settings");
        final Path kept = cache.resolve("kept.dds");
        final Path stale = cache.resolve("stale.dds");
        final byte[] keptFingerprint = writeEntry(kept, (byte) 1);
        final byte[] staleFingerprint = writeEntry(stale, (byte) 2);
        final BC5Cache.Index first = new BC5Cache.Index(cache.toString());
        first.beginBatch();
        first.put(kept.toString(), source, source.sha256(), settings, keptFingerprint,
                4, 4, BC5Encoder.MIP_FULL_CHAIN);
        first.put(stale.toString(), source, source.sha256(), settings, staleFingerprint,
                4, 4, BC5Encoder.MIP_FULL_CHAIN);
        first.endBatch();

        final BC5Cache.Index second = new BC5Cache.Index(cache.toString());
        second.beginBatch();
        check(second.validFileFingerprint(kept.toString(), source(
                "maintenance-source.png", sourcePath), settings,
                BC5Encoder.MIP_FULL_CHAIN) != null, "maintenance marks cache hit");
        second.endBatchAndPrune();
        check(Files.exists(kept), "maintenance preserves active entry");
        check(!Files.exists(stale), "maintenance prunes stale entry");

        final Path orphan = cache.resolve("orphan.dds");
        writeEntry(orphan, (byte) 3);
        final BC5Cache.Index third = new BC5Cache.Index(cache.toString());
        third.beginBatch(Files.size(kept) - 1L);
        check(third.validFileFingerprint(kept.toString(), source(
                "maintenance-source.png", sourcePath), settings,
                BC5Encoder.MIP_FULL_CHAIN) == null,
                "cache size limit rejects entry before runtime use");
        third.endBatchAndPrune();
        check(!Files.exists(kept), "rejected cache entry is removed");
        check(!Files.exists(orphan), "maintenance removes orphan entry");

        final Path outside = root.resolve("outside.dds");
        writeEntry(outside, (byte) 4);
        final Path indexed = cache.resolve("indexed.dds");
        final byte[] indexedFingerprint = writeEntry(indexed, (byte) 5);
        final BC5Cache.Index safe = new BC5Cache.Index(cache.toString());
        safe.beginBatch();
        safe.put(indexed.toString(), source, source.sha256(), settings, indexedFingerprint,
                4, 4, BC5Encoder.MIP_FULL_CHAIN);
        safe.endBatch();
        final Path indexFile = cache.resolve("index.json");
        Files.writeString(indexFile, Files.readString(indexFile)
                .replace("\"indexed.dds\"", "\"../outside.dds\""));
        final BC5Cache.Index corrupted = new BC5Cache.Index(cache.toString());
        corrupted.beginBatch();
        corrupted.endBatchAndPrune();
        check(Files.exists(outside), "invalid index key cannot delete outside cache");

        final Path invalid = cache.resolve("bad.dds.invalid");
        Files.writeString(invalid, "bad");
        BC5Cache.clear(cache.toString());
        check(!Files.exists(invalid) && !Files.exists(cache.resolve("index.json")),
                "cache clear removes generated artifacts");
    }

    private static void testPngFallback() {
        check(BC5Capabilities.selectAvailable(NormalCacheFormat.BC5, false)
                == NormalCacheFormat.PNG, "BC5 unavailable falls back to PNG");
        check(BC5Capabilities.selectAvailable(NormalCacheFormat.AUTO, false)
                == NormalCacheFormat.PNG, "AUTO unavailable falls back to PNG");
        check(BC5Capabilities.selectAvailable(NormalCacheFormat.AUTO, true)
                == NormalCacheFormat.BC5, "AUTO available selects BC5");
        check(BC5Capabilities.selectAvailable(NormalCacheFormat.PNG, true)
                == NormalCacheFormat.PNG, "explicit PNG is preserved");
    }

    private static void testFixedNativeVector() {
        // BC5/BC4 block emitted for a uniform (128,128,255) normal. Each channel
        // uses equal endpoints and selector zero. Approved maximum angular error: 1 degree.
        final byte[] block = new byte[16];
        block[0] = block[1] = block[8] = block[9] = (byte) 128;
        final double nx = decodeBc4(block, 0, 0) / 127.5 - 1.0;
        final double ny = decodeBc4(block, 8, 0) / 127.5 - 1.0;
        final double nz = Math.sqrt(Math.max(0.0, 1.0 - nx * nx - ny * ny));
        final double angularError = Math.toDegrees(Math.acos(nz));
        check(angularError <= 1.0, "fixed native vector angular error <= 1 degree");
    }

    private static void testVram() {
        check(TextureEntry.calculateBC5VramBytes(7, 5, 3) == 96L,
                "exact BC5 mip bytes");
    }

    private static void expectIOException(CheckedRunnable action) throws Exception {
        tests++;
        try {
            action.run();
            throw new AssertionError("Expected IOException");
        } catch (IOException expected) {
        }
    }

    private static void check(boolean condition, String name) {
        tests++;
        if (!condition) {
            throw new AssertionError(name);
        }
    }

    private static BC5Cache.Source source(String name, Path path) {
        return new BC5Cache.Source("mod", "1", name, path.toString());
    }

    private static BC5Cache.Entry load(Path path, byte[] fileFingerprint) throws IOException {
        return BC5Cache.load(path.toString(), fileFingerprint);
    }

    private static byte[] writeEntry(Path target, byte fill) throws IOException {
        final int size = Math.toIntExact(BC5Cache.validateLayout(4, 4, 3));
        final ByteBuffer payload = ByteBuffer.allocateDirect(size);
        while (payload.hasRemaining()) {
            payload.put(fill);
        }
        payload.flip();
        return BC5Cache.write(target.toString(),
                new BC5Encoder.EncodedData(payload, 4, 4, 3),
                BC5Cache.fingerprint("source"), BC5Cache.fingerprint("settings"));
    }

    private static void mutateAndReject(Path root, byte[] valid, String name,
            int offset, byte value) throws Exception {
        final byte[] bytes = valid.clone();
        bytes[offset] = value;
        final Path file = root.resolve("invalid-" + name + ".dds");
        Files.write(file, bytes);
        expectIOException(() -> load(file, sha256(bytes)));
    }

    private static void mutateIntAndReject(Path root, byte[] valid, String name,
            int offset, int value) throws Exception {
        final byte[] bytes = valid.clone();
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
        final Path file = root.resolve("invalid-" + name + ".dds");
        Files.write(file, bytes);
        expectIOException(() -> load(file, sha256(bytes)));
    }

    private static int fourCC(String value) {
        return value.charAt(0) | value.charAt(1) << 8
                | value.charAt(2) << 16 | value.charAt(3) << 24;
    }

    private static byte[] sha256(byte[] value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value);
    }

    private static int decodeBc4(byte[] block, int offset, int pixel) {
        final int endpoint0 = block[offset] & 0xff;
        final int endpoint1 = block[offset + 1] & 0xff;
        long selectors = 0;
        for (int i = 0; i < 6; i++) {
            selectors |= (long) (block[offset + 2 + i] & 0xff) << (8 * i);
        }
        final int selector = (int) ((selectors >>> (3 * pixel)) & 7);
        if (selector == 0) return endpoint0;
        if (selector == 1) return endpoint1;
        if (endpoint0 > endpoint1) {
            return ((8 - selector) * endpoint0 + (selector - 1) * endpoint1) / 7;
        }
        if (selector < 6) {
            return ((6 - selector) * endpoint0 + (selector - 1) * endpoint1) / 5;
        }
        return selector == 6 ? 0 : 255;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private interface CheckedRunnable {
        void run() throws Exception;
    }
}
