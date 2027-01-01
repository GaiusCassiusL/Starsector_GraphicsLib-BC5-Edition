package org.dark.shaders.util;

import com.fs.starfarer.api.graphics.SpriteAPI;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.opengl.GL11;

/**
 * Entry format for texture data.
 * <p>
 * @author DarkRevenant
 * <p>
 * @since Alpha 1.5
 */
public class TextureEntry {

    public SpriteAPI sprite;
    public String spriteName;
    public String sourceName;
    String generationKey;
    TextureData.ObjectType generationType;
    int generationFrame;
    public final float magnitude;
    public final boolean autoGen;
    public boolean validToLoad;
    public boolean loaded;
    public final boolean alwaysPreload;
    public int textureId;
    public TextureStorage storage;
    public boolean ownedTexture;
    public int width;
    public int height;
    public int mipCount;
    public long vramSize;

    // Only distinct rendering policies need separate entries. Their texture is
    // loaded, accounted for and released once, through the original entry.
    private TextureEntry owner;
    private List<TextureEntry> aliases;

    public TextureEntry(SpriteAPI sprite, String spriteName, float magnitude, boolean autoGen, boolean validToLoad, boolean loaded, boolean alwaysPreload) {
        this(sprite, spriteName, magnitude, autoGen, validToLoad, loaded, alwaysPreload,
                sprite == null ? 0 : sprite.getTextureId(), TextureStorage.PNG, false, 0, 0, 0, 0);
        refreshSpriteMetadata();
    }

    public TextureEntry(SpriteAPI sprite, String spriteName, float magnitude, boolean autoGen, boolean validToLoad,
            boolean loaded, boolean alwaysPreload, int textureId, TextureStorage storage, boolean ownedTexture,
            int width, int height, int mipCount, long vramSize) {
        this.sprite = sprite;
        this.spriteName = spriteName;
        this.sourceName = null;
        this.magnitude = magnitude;
        this.autoGen = autoGen;
        this.validToLoad = validToLoad;
        this.loaded = loaded;
        this.alwaysPreload = alwaysPreload;
        this.textureId = textureId;
        this.storage = storage;
        this.ownedTexture = ownedTexture;
        this.width = width;
        this.height = height;
        this.mipCount = mipCount;
        if (ownedTexture && storage != TextureStorage.BC5) {
            throw new IllegalArgumentException("Only raw BC5 textures may be owned by GraphicsLib");
        }
        this.vramSize = storage == TextureStorage.BC5
                ? calculateBC5VramBytes(width, height, mipCount) : vramSize;
    }

    public TextureEntry(SpriteAPI sprite, float magnitude) {
        this(sprite, null, magnitude, false, false, true, false);
    }

    public TextureEntry(TextureEntry entry) {
        this(entry, entry.magnitude, entry.autoGen, entry.alwaysPreload);
    }

    private TextureEntry(TextureEntry entry, float magnitude, boolean autoGen, boolean alwaysPreload) {
        this(entry.sprite, entry.spriteName, magnitude, autoGen, entry.validToLoad, entry.loaded,
                alwaysPreload, entry.textureId, entry.storage, false, entry.width, entry.height,
                entry.mipCount, entry.vramSize);
        sourceName = entry.sourceName;
        generationKey = entry.generationKey;
        generationType = entry.generationType;
        generationFrame = entry.generationFrame;
    }

    public TextureEntry() {
        this(null, null, 0f, false, false, false, false);
    }

    TextureEntry textureOwner() {
        return owner == null ? this : owner;
    }

    TextureEntry forMapping(float magnitude, boolean autoGen, boolean alwaysPreload) {
        if (owner != null) {
            return owner.forMapping(magnitude, autoGen, alwaysPreload);
        }
        if (this.magnitude == magnitude && this.autoGen == autoGen && this.alwaysPreload == alwaysPreload) {
            return this;
        }
        if (aliases == null) {
            aliases = new ArrayList<>();
        }
        for (TextureEntry alias : aliases) {
            if (alias.magnitude == magnitude && alias.autoGen == autoGen && alias.alwaysPreload == alwaysPreload) {
                return alias;
            }
        }
        TextureEntry alias = new TextureEntry(this, magnitude, autoGen, alwaysPreload);
        alias.owner = this;
        aliases.add(alias);
        return alias;
    }

    // Keep public fields on previously returned mappings current across reloads.
    void refreshAliases() {
        if (aliases != null) {
            for (TextureEntry alias : aliases) {
                alias.copyTextureState(this);
            }
        }
    }

    // A failed DDS rewrite may have produced a PNG instead. Transfer the backing
    // texture while retaining this mapping's generation key, tags and magnitude.
    void adoptGeneratedTexture(TextureEntry replacement) {
        copyTextureState(replacement);
        ownedTexture = replacement.ownedTexture;
        replacement.ownedTexture = false;
    }

    private void copyTextureState(TextureEntry replacement) {
        sprite = replacement.sprite;
        spriteName = replacement.spriteName;
        storage = replacement.storage;
        textureId = replacement.textureId;
        width = replacement.width;
        height = replacement.height;
        mipCount = replacement.mipCount;
        vramSize = replacement.vramSize;
        loaded = replacement.loaded;
        validToLoad = replacement.validToLoad;
    }

    public final void refreshSpriteMetadata() {
        if ((sprite == null) || (sprite.getHeight() < 1) || (storage != TextureStorage.PNG)) {
            return;
        }
        textureId = sprite.getTextureId();
        final float textureWidth = sprite.getTextureWidth();
        final float textureHeight = sprite.getTextureHeight();
        if ((textureWidth <= 0f) || (textureHeight <= 0f)) {
            return;
        }
        width = Math.max(1, Math.round(sprite.getWidth() / textureWidth));
        height = Math.max(1, Math.round(sprite.getHeight() / textureHeight));
        mipCount = fullMipCount(width, height);
        vramSize = calculateRgba8VramBytes(width, height, mipCount);
    }

    public synchronized void deleteOwnedTexture() {
        if (!ownedTexture || (textureId == 0)) {
            return;
        }
        final int ownedTextureId = textureId;
        textureId = 0;
        ownedTexture = false;
        loaded = false;
        GL11.glDeleteTextures(ownedTextureId);
        refreshAliases();
    }

    public void markSpriteUnloaded() {
        if (storage != TextureStorage.PNG) {
            return;
        }
        sprite = null;
        textureId = 0;
        loaded = false;
        refreshAliases();
    }

    public static long calculateBC5VramBytes(int width, int height, int mipCount) {
        validateDimensions(width, height, mipCount);
        long bytes = 0;
        int mipWidth = width;
        int mipHeight = height;
        for (int mip = 0; mip < mipCount; mip++) {
            bytes = Math.addExact(bytes, Math.multiplyExact(
                    Math.multiplyExact((mipWidth + 3L) / 4L, (mipHeight + 3L) / 4L), 16L));
            mipWidth = Math.max(1, mipWidth / 2);
            mipHeight = Math.max(1, mipHeight / 2);
        }
        return bytes;
    }

    private static long calculateRgba8VramBytes(int width, int height, int mipCount) {
        validateDimensions(width, height, mipCount);
        long bytes = 0;
        int mipWidth = width;
        int mipHeight = height;
        for (int mip = 0; mip < mipCount; mip++) {
            bytes = Math.addExact(bytes, Math.multiplyExact(Math.multiplyExact((long) mipWidth, mipHeight), 4L));
            mipWidth = Math.max(1, mipWidth / 2);
            mipHeight = Math.max(1, mipHeight / 2);
        }
        return bytes;
    }

    private static int fullMipCount(int width, int height) {
        return 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
    }

    private static void validateDimensions(int width, int height, int mipCount) {
        if ((width < 1) || (height < 1) || width > BC5Cache.MAX_DIMENSION
                || height > BC5Cache.MAX_DIMENSION || (mipCount < 1)
                || (mipCount > fullMipCount(width, height))) {
            throw new IllegalArgumentException("Invalid texture dimensions or mip count");
        }
    }
}
