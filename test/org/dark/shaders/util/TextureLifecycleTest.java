package org.dark.shaders.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModManagerAPI;
import com.fs.starfarer.api.ModSpecAPI;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import static org.dark.shaders.util.TextureData.ObjectType.SHIP;
import static org.dark.shaders.util.TextureData.TextureDataType.NORMAL_MAP;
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
    private String csvId;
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
                test.testRecovery();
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
            case "loadCSV" -> new JSONArray().put(new JSONObject().put("id", csvId).put("type", "ship")
                    .put("map", "normal").put("path", "custom.png"));
            case "loadJSON" -> "GRAPHICS_OPTIONS.ini".equals(args[0]) ? settings : new JSONObject();
            case "fileExistsInCommon" -> false;
            case "openStream" -> {
                sourceReads++;
                yield Files.newInputStream(root.resolve("sprite.png"));
            }
            case "loadTexture" -> {
                sprites.put((String) args[0], texture());
                yield null;
            }
            case "unloadTexture" -> {
                check(!args[0].toString().endsWith(".dds"), "game loader received a DDS");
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
        TextureData.autoGenMissingNormalMaps();
        TextureEntry first = entry("override", false);
        check(!first.autoGen && first.ownedTexture, "override rendering policy");
        int owned = first.textureId;
        Path file = root.resolve(first.spriteName);
        TextureData.resetGeneratedNormalTextures();
        check(!GL11.glIsTexture(owned), "reset releases generated override");
        TextureData.autoGenMissingNormalMaps();
        check(entry("override", false) != first && Files.isRegularFile(file), "reset keeps active DDS");
        checkUnchangedCache();
        TextureEntry beforeClear = entry("override", false);
        TextureData.clearGeneratedBC5Cache();
        check(entry("override", false) != beforeClear && Files.isRegularFile(file), "cache clear rebuilds overrides");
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
        csvId = "override";
        TextureData.readTextureDataCSV("test.csv");
        check(GL11.glIsTexture(owned) && entry("alias", false) == shared, "preserve active alias");
        csvId = "alias";
        TextureData.readTextureDataCSV("test.csv");
        check(!GL11.glIsTexture(owned) && GL11.glIsTexture(diffuse.getTextureId()), "release only the BC5 texture");
        TextureData.resetGeneratedNormalTextures();
        check(entry("override", false).spriteName.equals("custom.png"), "keep manual CSV maps");
    }

    private void testRecovery() throws Exception {
        set(GraphicsLibSettings.class, "preloadAllMaps", false);
        sprites.put("another.png", diffuse);
        TextureData.mapSpriteToMNSWithAutoGen("late", "another.png", SHIP, 0, true, false);
        TextureData.mapSpriteToMNSWithAutoGen("shared", "another.png", SHIP, 0, true, false);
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
    }

    private void benchmark(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            addShip("benchmark_" + i, "graphics/ships/benchmark_" + i + ".png", false);
        }
        TextureData.autoGenMissingNormalMaps();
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
