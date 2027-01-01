package org.dark.shaders.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModManagerAPI;
import com.fs.starfarer.api.ModSpecAPI;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import javax.imageio.ImageIO;
import org.dark.shaders.util.TextureData.ObjectType;
import static org.dark.shaders.util.TextureData.ObjectType.SHIP;
import static org.dark.shaders.util.TextureData.TextureDataType.MATERIAL_MAP;
import static org.dark.shaders.util.TextureData.TextureDataType.NORMAL_MAP;
import static org.dark.shaders.util.TextureData.TextureDataType.SURFACE_MAP;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.Pbuffer;
import org.lwjgl.opengl.PixelFormat;

/** Runs in an isolated JVM with real OpenGL textures and a disposable mod directory. */
public final class TextureLifecycleTest {
    private final Map<String, SpriteAPI> sprites = new HashMap<>();
    private final List<ShipHullSpecAPI> ships = new ArrayList<>();
    private final Path root;
    private final SpriteAPI diffuse;
    private JSONArray csv;
    private int loads;
    private int unloads;
    private int sourceReads;

    public static void main(String[] args) throws Exception {
        Pbuffer context = new Pbuffer(16, 16, new PixelFormat(8, 0, 0), null, null);
        Path root = Files.createTempDirectory("graphicslib-textures");
        try {
            context.makeCurrent();
            check(BC5Encoder.loadNativeLibrary(args[0]) && BC5Encoder.selfTest(), "native encoder");
            TextureLifecycleTest test = new TextureLifecycleTest(root);
            int count = Integer.parseInt(args[1]);
            if (count > 0) {
                test.benchmark(count);
            } else {
                test.testResetAndOverwrite();
                test.testSharedMaps();
                test.testGeneratedPolicies();
                test.testMissingSource();
                test.testRecovery();
                test.testInvalidSourcesAndCacheNames();
                test.testAnimationFrames();
                test.testWeaponPreload(false);
                test.testWeaponPreload(true);
                test.testOverflowCache();
                check(GL11.glGetError() == GL11.GL_NO_ERROR, "OpenGL errors");
                System.out.println("TextureLifecycleTest: PASS");
            }
        } finally {
            context.destroy();
            try (var paths = Files.walk(root)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    private TextureLifecycleTest(Path root) throws Exception {
        this.root = root;
        diffuse = texture();
        ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", root.resolve("sprite.png").toFile());
        String defaults = Files.readString(Path.of("src/GRAPHICS_OPTIONS.ini"));
        check(defaults.equals(Files.readString(Path.of("src/Preset Options/Default/GRAPHICS_OPTIONS.ini"))),
                "default preset matches shipped settings");
        JSONObject settings = new JSONObject(defaults.replaceAll("(?m)#.*", ""));
        check(!settings.getBoolean("use64BitBuffer") && "AUTO".equals(settings.getString("normalCacheFormat")),
                "default buffer and cache format");
        String luna = Files.readString(Path.of("src/data/config/LunaSettings.csv"));
        check(luna.contains("shaderLib,use64BitBuffer,Use 64-Bit Auxiliary Buffer,Boolean,FALSE,")
                && luna.contains("shaderLib,normalCacheFormat,Generated Normal Cache Format,Radio,AUTO,"),
                "LunaLib defaults");
        settings.remove("normalCacheFormat");
        settings.remove("normalCacheMaxSizeMB");
        ModSpecAPI mod = mock(ModSpecAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getId" -> "shaderLib";
            case "getPath" -> root.toString();
            case "getVersion" -> "1";
            default -> null;
        });
        ModManagerAPI manager = mock(ModManagerAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getModSpec" -> mod;
            case "getEnabledModsCopy" -> List.of(mod);
            case "isModEnabled" -> false;
            default -> null;
        });
        Global.setSettings(mock(SettingsAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getModManager" -> manager;
            case "getGameVersion" -> "0.98.5a";
            case "getSprite" -> sprites.get(args[0]);
            case "getAllShipHullSpecs" -> ships;
            case "getSpriteKeys", "getActuallyAllWeaponSpecs", "getAllFighterWingSpecs" -> List.of();
            case "loadCSV" -> csv;
            case "loadJSON" -> "GRAPHICS_OPTIONS.ini".equals(args[0]) ? settings : new JSONObject();
            case "fileExistsInCommon" -> false;
            case "openStream" -> {
                sourceReads++;
                if ("unreadable.png".equals(args[0])) {
                    yield new ByteArrayInputStream(new byte[]{1, 2, 3, 4});
                }
                yield Files.newInputStream(root.resolve("sprite.png"));
            }
            case "loadTexture" -> {
                loads++;
                sprites.put((String) args[0], texture());
                yield null;
            }
            case "unloadTexture" -> {
                check(!args[0].toString().endsWith(".dds"), "game loader received a DDS");
                unloads++;
                sprites.remove(args[0]);
                yield null;
            }
            default -> null;
        }));
        ShaderLib.initialized = ShaderLib.enabled = true;
        set(ShaderLib.class, "shadersAllowed", true);
        set(ShaderLib.class, "buffersAllowed", true);
        // The native library is supplied by the build, outside the mock mod directory.
        set(BC5Capabilities.class, "available", true);
        set(BC5Capabilities.class, "checked", true);
        GraphicsLibSettings.load();
        check(GraphicsLibSettings.normalCacheFormat() == NormalCacheFormat.AUTO
                && GraphicsLibSettings.normalCacheMaxSizeMB() == 0, "legacy settings");
    }

    private void addShip(String id, String sprite, boolean override) {
        sprites.put(sprite, diffuse);
        ships.add(mock(ShipHullSpecAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getHullId", "getBaseHullId" -> id;
            case "getSpriteName" -> sprite;
            case "hasTag" -> override && TextureData.AUTOGEN_OVERRIDE_TAG.equals(args[0]);
            case "isDefaultDHull" -> false;
            default -> null;
        }));
    }

    private void testResetAndOverwrite() throws Exception {
        addShip("override", "sprite.png", true);
        set(GraphicsLibSettings.class, "preloadAllMaps", true);
        // A default ImageIO.read(InputStream) would try to create a temporary file here.
        final boolean useCache = ImageIO.getUseCache();
        final File cacheDirectory = ImageIO.getCacheDirectory();
        final Path unavailable = Files.createDirectory(root.resolve("imageio-temp"));
        try {
            ImageIO.setUseCache(true);
            ImageIO.setCacheDirectory(unavailable.toFile());
            Files.delete(unavailable);
            TextureData.autoGenMissingNormalMaps();
            check(ImageIO.getUseCache() && unavailable.toFile().equals(ImageIO.getCacheDirectory()),
                    "leave other mods' ImageIO settings intact");
        } finally {
            ImageIO.setCacheDirectory(cacheDirectory);
            ImageIO.setUseCache(useCache);
        }
        TextureEntry first = entry("override", false);
        check(first != null && first.storage == TextureStorage.BC5 && sourceReads == 1,
                "cold BC5 generation reads once without an ImageIO temp directory");
        check(!first.autoGen && first.ownedTexture, "override rendering policy");
        int owned = first.textureId;
        Path file = root.resolve(first.spriteName);
        byte[] initialDDS = Files.readAllBytes(file);
        TextureData.resetGeneratedNormalTextures();
        check(!GL11.glIsTexture(owned), "reset releases generated override");
        TextureData.autoGenMissingNormalMaps();
        check(entry("override", false) != first && Files.isRegularFile(file), "reset keeps active DDS");
        checkUnchangedCache();
        TextureEntry beforeClear = entry("override", false);
        set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", 1); // force sequential generation
        TextureData.clearGeneratedBC5Cache();
        set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", 0);
        check(entry("override", false) != beforeClear && Files.isRegularFile(file), "cache clear rebuilds overrides");
        check(Arrays.equals(initialDDS, Files.readAllBytes(file)), "sequential and batched DDS bytes agree");
        set(GraphicsLibSettings.class, "normalCacheFormat", NormalCacheFormat.PNG);
        TextureData.resetGeneratedNormalTextures();
        TextureData.autoGenMissingNormalMaps();
        check(entry("override", false).storage == TextureStorage.PNG, "override switches to PNG");
        set(GraphicsLibSettings.class, "normalCacheFormat", NormalCacheFormat.AUTO);
        TextureData.resetGeneratedNormalTextures();
        TextureData.autoGenMissingNormalMaps();
        TextureEntry shared = entry("override", false);
        owned = shared.textureId;
        check(shared.ownedTexture && GL11.glIsTexture(owned), "override switches back to BC5");
        TextureData.mapSpriteToMNSWithAutoGen("alias", "sprite.png", SHIP, 0, true, true);
        check(shared == entry("alias", false), "sprite sharing");
        sprites.put("custom.png", texture());
        replace("override", "normal", "custom.png");
        check(GL11.glIsTexture(owned) && entry("alias", false) == shared, "preserve active alias");
        replace("alias", "normal", "custom.png");
        check(!GL11.glIsTexture(owned) && GL11.glIsTexture(diffuse.getTextureId()), "release only the BC5 texture");
        TextureData.resetGeneratedNormalTextures();
        check(entry("override", false).spriteName.equals("custom.png"), "keep manual CSV maps");
    }

    private static JSONObject row(String id, String map, String path) throws Exception {
        return new JSONObject().put("id", id).put("type", "ship").put("map", map).put("path", path);
    }

    private void replace(String id, String map, String path) throws Exception {
        csv = new JSONArray().put(row(id, map, path));
        TextureData.readTextureDataCSV("test.csv");
    }

    private void testSharedMaps() throws Exception {
        set(GraphicsLibSettings.class, "preloadAllMaps", true);
        int before = loads;
        csv = new JSONArray().put(row("hull", "normal", "shared.png").put("magnitude", 0.5))
                .put(row("hull", "material", "shared.png"));
        TextureData.readTextureDataCSV("test.csv");
        TextureEntry material = TextureData.getTextureData("hull", MATERIAL_MAP, SHIP, 0);
        int id = material.textureId;
        check(loads == before + 1 && entry("hull", false).textureId == id
                && material.magnitude == 1f && entry("hull", false).magnitude == 0.5f, "one PNG, independent magnitudes");
        sprites.put("external.png", texture());
        replace("hull", "normal", "external.png");
        check(GL11.glIsTexture(id) && material.loaded, "material survives normal replacement");
        replace("hull", "material", "external.png");
        check(!GL11.glIsTexture(id) && !material.loaded, "last mapping releases shared PNG");
        int external = sprites.get("external.png").getTextureId();
        set(GraphicsLibSettings.class, "preloadAllMaps", false);
        replace("deferred", "normal", "game.png");
        sprites.put("game.png", texture());
        int game = sprites.get("game.png").getTextureId();
        check(entry("deferred", false).textureId == game, "reuse a game texture loaded after registration");
        TextureData.unloadAndPreloadTextures(null);
        check(GL11.glIsTexture(external) && GL11.glIsTexture(game), "leave game-owned textures loaded");

        // These three mappings share the same file in the shipped core CSV.
        String blank = "graphics/shaders/blank.png";
        csv = new JSONArray().put(row("attack_swarm", "material", blank))
                .put(row("attack_swarm", "normal", blank)).put(row("attack_swarm", "surface", blank));
        TextureData.readTextureDataCSV("data/lights/core_texture_data.csv");
        before = loads;
        set(GraphicsLibSettings.class, "preloadAllMaps", true);
        TextureData.unloadAndPreloadTextures(null);
        TextureEntry normal = entry("attack_swarm", false);
        TextureEntry surface = TextureData.getTextureData("attack_swarm", SURFACE_MAP, SHIP, 0);
        id = normal.textureId;
        check(loads == before + 1 && surface.textureId == id, "single deferred PNG load");
        set(GraphicsLibSettings.class, "loadMaterial", false);
        TextureData.unloadAndPreloadTextures(null);
        check(GL11.glIsTexture(id) && surface.loaded && normal.loaded, "enabled maps retain shared PNG");
        int previousUnloads = unloads;
        set(GraphicsLibSettings.class, "preloadAllMaps", false);
        TextureData.unloadAndPreloadTextures(null);
        check(!GL11.glIsTexture(id) && !normal.loaded && !surface.loaded && unloads == previousUnloads + 1,
                "unload shared PNG once");
        set(GraphicsLibSettings.class, "loadMaterial", true);
        material = TextureData.getTextureData("attack_swarm", MATERIAL_MAP, SHIP, 0);
        check(GL11.glIsTexture(material.textureId) && normal.textureId == material.textureId
                && surface.textureId == material.textureId, "on-demand reload updates all mappings");
    }

    private void testGeneratedPolicies() throws Exception {
        addShip("plain", "a.png", false);
        addShip("tagged", "a.png", true);
        addShip("tagged2", "b.png", true);
        addShip("plain2", "b.png", false);
        TextureData.resetGeneratedNormalTextures();
        TextureData.autoGenMissingNormalMaps();
        TextureData.mapSpriteToMNSWithAutoGen("excluded", "a.png", SHIP, 0, false, false);
        check(entry("excluded", true) == null, "do not link generated maps when generation is disabled");
        TextureData.mapSpriteToMNSWithAutoGen("shuttlepod", "a.png", SHIP, 0, true, false);
        TextureData.unloadAndPreloadTextures(null);
        check(entry("shuttlepod", true).alwaysPreload && !entry("plain", true).alwaysPreload
                && entry("plain", true).loaded, "a forced alias keeps the shared texture loaded");
        replace("shuttlepod", "normal", "custom.png");
        TextureData.unloadAndPreloadTextures(null);
        check(!entry("plain", true).loaded, "replacing the forced alias allows normal unloading");
        for (String suffix : List.of("", "2")) {
            String plain = "plain" + suffix;
            String tagged = "tagged" + suffix;
            check(TextureData.getTextureData(plain, NORMAL_MAP, SHIP, 0) == null, "ordinary map hidden " + plain);
            TextureEntry override = TextureData.getTextureData(tagged, NORMAL_MAP, SHIP, 0);
            TextureEntry ordinary = entry(plain, false);
            check(override != null && !override.autoGen && ordinary.autoGen, "independent override policy " + tagged);
            check(ordinary.textureId == override.textureId && GL11.glIsTexture(ordinary.textureId)
                    && (ordinary.ownedTexture != override.ownedTexture), "single BC5 owner " + tagged);
            TextureData.unloadOwnedTextures();
            check(!ordinary.loaded && !override.loaded && ordinary.textureId == 0 && override.textureId == 0,
                    "unload both policies");
            int id = entry(plain, false).textureId;
            check(override.textureId == id && GL11.glIsTexture(id), "reload both policies");
            replace(suffix.isEmpty() ? plain : tagged, "normal", "custom.png");
            check(GL11.glIsTexture(id), "replacing the original key retains the other policy");
            replace(suffix.isEmpty() ? tagged : plain, "normal", "custom.png");
            check(!GL11.glIsTexture(id), "release after both policies are replaced");
        }
    }

    private void testMissingSource() throws Exception {
        addShip("first", "missing.png", false);
        ShipHullSpecAPI spec = ships.get(ships.size() - 1);
        addShip("second", "missing.png", false);
        sprites.remove("missing.png");
        TextureData.resetGeneratedNormalTextures();
        TextureData.autoGenMissingNormalMaps();
        ShipAPI ship = mock(ShipAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getHullSpec" -> spec;
            case "hasTag", "isFighter" -> false;
            default -> null;
        });
        check(TextureData.getTextureDataWithAutoGen("first", NORMAL_MAP, SHIP, 0, ship, false) == null,
                "unavailable source");
        check(entry("first", true) == null, "misses must never masquerade as unloaded textures");
        sprites.put("missing.png", diffuse);
        TextureData.clearGeneratedBC5Cache();
        TextureEntry first = entry("first", false);
        check(first != null && first == entry("second", false) && GL11.glIsTexture(first.textureId),
                "reset retries missing sprites without spreading a blank entry");
        TextureData.resetGeneratedNormalTextures();
        check(TextureData.getTextureDataWithAutoGen("first", NORMAL_MAP, SHIP, 0, ship, false) != null,
                "reset clears failed on-demand lookup history");
    }

    private void testRecovery() throws Exception {
        set(GraphicsLibSettings.class, "preloadAllMaps", false);
        sprites.put("another.png", diffuse);
        TextureData.mapSpriteToMNSWithAutoGen("late", "another.png", SHIP, 0, true, false);
        TextureData.mapSpriteToMNSWithAutoGen("shared", "another.png", SHIP, 0, true, false);
        TextureData.mapSpriteToMNSWithAutoGen("taggedLate", "another.png", SHIP, 0, true, true);
        TextureEntry tagged = entry("taggedLate", true);
        TextureEntry late = entry("late", true);
        check(!late.loaded && late.storage == TextureStorage.BC5, "deferred upload");
        Path dds = root.resolve(late.spriteName);
        Files.writeString(dds, "broken");
        check(entry("late", false) == late && late.ownedTexture, "regenerate corrupted DDS");
        TextureData.unloadOwnedTextures();
        Files.delete(dds);
        Files.createDirectory(Path.of(dds + ".part")); // block DDS writes only
        check(entry("late", false) == late && late.storage == TextureStorage.PNG, "immediate PNG fallback");
        check(entry("shared", false) == late && late.loaded && late.validToLoad && !late.ownedTexture
                && GL11.glIsTexture(late.textureId) && Files.isRegularFile(root.resolve(late.spriteName)),
                "fallback visible to aliases");
        check(!tagged.autoGen && tagged.loaded && tagged.textureId == late.textureId
                && tagged.storage == TextureStorage.PNG && tagged.spriteName.equals(late.spriteName),
                "fallback visible across override policies");
    }

    private void restartPass() throws Exception {
        TextureData.resetGeneratedNormalTextures();
        set(TextureData.class, "bc5CacheIndex", null);
        TextureData.autoGenMissingNormalMaps();
    }

    private void testInvalidSourcesAndCacheNames() throws Exception {
        ships.clear();
        addShip("test:hull", "first-good.png", false);
        addShip("bad", "unreadable.png", false);
        addShip("absent", "absent.png", false);
        sprites.remove("absent.png");
        addShip("test__hull", "second-good.png", false);
        addShip("Test__Hull", "third-good.png", false);

        for (int budget : List.of(0, 1)) {
            set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", budget);
            int before = sourceReads;
            TextureData.clearGeneratedBC5Cache();
            check(BC5Capabilities.isAvailable() && entry("bad", true) == null && entry("absent", true) == null,
                    "missing and unreadable sprites do not disable BC5");
            check(sourceReads == before + 4, "skip unavailable sprite before decoding, read bad input only once");
            TreeSet<String> files = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (String id : List.of("test:hull", "test__hull", "Test__Hull")) {
                TextureEntry entry = entry(id, false);
                check(entry.storage == TextureStorage.BC5 && files.add(entry.spriteName)
                        && Files.isRegularFile(root.resolve(entry.spriteName)), "distinct cache file for " + id);
            }
            check(sourceReads == before + 4, "distinct maps stay cached on deferred upload");
            restartPass();
            check(sourceReads == before + 5, "retry only the unreadable image on the next pass");
        }
        set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", 0);
    }

    private void testAnimationFrames() throws Exception {
        for (String base : List.of("graphics/weapons/", "a.b/", "graphics/v1.2/", "graphics/fx.2/barrel.v2.")) {
            check(TextureData.getAnimNameForFrame(base + "gun00.png", 1).equals(base + "gun01.png"),
                    "frame suffix after dotted path");
            check(TextureData.getAnimNameForFrame(base + "gun00.png", 12).equals(base + "gun12.png"),
                    "two digit animation frame");
            check(TextureData.getAnimNameForFrame(base + "gun.png", 1).equals(base + "gun.png"),
                    "leave unnumbered sprites alone");
        }
        csv = new JSONArray()
                .put(row("barrel", "normal", "frame0.png").put("type", "turretbarrel").put("frame", 0))
                .put(row("barrel", "normal", "frame1.png").put("type", "turretbarrel").put("frame", 1))
                .put(row("body", "normal", "frame1.png").put("type", "turret").put("frame", 1));
        TextureData.readTextureDataCSV("frames.csv");
        check(TextureData.getTextureDataWithAutoGen("barrel", NORMAL_MAP, ObjectType.TURRET_BARREL,
                0, null, true).spriteName.equals("frame0.png"), "unsupported frames cannot replace frame zero");
        check(TextureData.getTextureDataWithAutoGen("body", NORMAL_MAP, ObjectType.TURRET,
                1, null, true).spriteName.equals("frame1.png"), "supported turret frame");
    }

    private void testWeaponPreload(boolean hardpoint) {
        String id = hardpoint ? "testhp" : "testturret";
        WeaponSlotAPI slot = mock(WeaponSlotAPI.class, (o, method, args) ->
                "isHardpoint".equals(method.getName()) ? hardpoint : null);
        WeaponSpecAPI spec = mock(WeaponSpecAPI.class, (o, method, args) ->
                "getWeaponId".equals(method.getName()) ? id : null);
        ShipHullSpecAPI hull = mock(ShipHullSpecAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getHullId", "getBaseHullId" -> "carrier";
            case "getAllWeaponSlotsCopy" -> List.of();
            default -> null;
        });
        ShipVariantAPI variant = mock(ShipVariantAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getFittedWeaponSlots" -> List.of("gun");
            case "getSlot" -> slot;
            case "getWeaponSpec" -> spec;
            default -> null;
        });
        FleetMemberAPI member = mock(FleetMemberAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getHullSpec" -> hull;
            case "getVariant" -> variant;
            default -> null;
        });
        List<ObjectType> layers = hardpoint
                ? List.of(ObjectType.HARDPOINT, ObjectType.HARDPOINT_BARREL, ObjectType.HARDPOINT_UNDER)
                : List.of(ObjectType.TURRET, ObjectType.TURRET_BARREL, ObjectType.TURRET_UNDER);
        for (ObjectType layer : layers) {
            String path = layer.name() + "-test.png";
            sprites.put(path, diffuse);
            TextureData.mapSpriteToMNSWithAutoGen(id, path, layer, 0, true, false);
        }
        TextureData.unloadAndPreloadTextures(List.of(member));
        for (ObjectType layer : layers) {
            TextureEntry entry = TextureData.getTextureDataWithAutoGen(id, NORMAL_MAP, layer, 0, new Object(), true);
            check(entry != null && entry.autoGen && entry.loaded, "preloaded generated layer " + layer);
        }
    }

    private void testOverflowCache() throws Exception {
        ships.clear();
        addShip("cap", "large-ship.png", false);
        ImageIO.write(new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_ARGB),
                "png", root.resolve("sprite.png").toFile());
        set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", 1);
        TextureData.clearGeneratedBC5Cache();
        check(entry("cap", true).storage == TextureStorage.PNG, "overflow goes to PNG");
        Path file = root.resolve(entry("cap", true).spriteName);
        FileTime timestamp = FileTime.fromMillis(1234567890000L);
        Files.setLastModifiedTime(file, timestamp);
        int before = sourceReads;
        restartPass();
        check(sourceReads == before && Files.getLastModifiedTime(file).equals(timestamp),
                "unchanged overflow PNG reused without source decode or rewrite");
        check(entry("cap", false).storage == TextureStorage.PNG, "deferred PNG loads on demand");
        Files.writeString(file, "broken");
        restartPass();
        check(sourceReads == before + 1 && ImageIO.read(file.toFile()) != null, "corrupt overflow PNG repaired");
        set(GraphicsLibSettings.class, "normalCacheMaxSizeMB", 2);
        restartPass();
        check(entry("cap", false).storage == TextureStorage.BC5, "larger budget admits a former fallback");
    }

    private void benchmark(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            addShip("benchmark_" + i, "graphics/ships/benchmark_" + i + ".png", false);
        }
        long start = System.nanoTime();
        TextureData.autoGenMissingNormalMaps();
        System.out.printf("Cold BC5 pass (%d mappings): %.1f ms%n", count, (System.nanoTime() - start) / 1e6);
        check(sourceReads == count, "cold pass should read each source once");
        checkUnchangedCache();
    }

    private void checkUnchangedCache() throws Exception {
        int count = ships.size();
        int reads = sourceReads;
        Path index = root.resolve("cache/bc5/index.json");
        FileTime timestamp = FileTime.fromMillis(1234567890000L);
        Files.setLastModifiedTime(index, timestamp);
        for (int i = 0; i < 3; i++) {
            TextureData.resetGeneratedNormalTextures();
            set(TextureData.class, "bc5CacheIndex", null);
            long start = System.nanoTime();
            TextureData.autoGenMissingNormalMaps();
            System.out.printf("Warm BC5 pass (%d mappings): %.1f ms%n", count, (System.nanoTime() - start) / 1e6);
            check(sourceReads == reads && entry(ships.get(0).getHullId(), true).storage == TextureStorage.BC5,
                    "warm pass should not decode sprites");
            check(Files.getLastModifiedTime(index).equals(timestamp), "unchanged index should not be rewritten");
        }
    }

    private static TextureEntry entry(String key, boolean unloadedOk) {
        return TextureData.getTextureDataWithAutoGen(key, NORMAL_MAP, SHIP, 0, new Object(), unloadedOk);
    }

    private static SpriteAPI texture() {
        int id = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, 4, 4, 0, GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(64));
        return mock(SpriteAPI.class, (o, method, args) -> switch (method.getName()) {
            case "getHeight", "getWidth" -> 4f;
            case "getTextureId" -> id;
            case "getTexX", "getTexY" -> 0f;
            case "getTexWidth", "getTexHeight", "getTextureWidth", "getTextureHeight" -> 1f;
            case "bindTexture" -> {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                yield null;
            }
            default -> null;
        });
    }

    private static <T> T mock(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void set(Class<?> type, String name, Object value) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
