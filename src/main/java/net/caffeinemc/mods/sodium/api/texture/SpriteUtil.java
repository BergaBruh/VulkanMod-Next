package net.caffeinemc.mods.sodium.api.texture;

import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.jetbrains.annotations.Nullable;

/**
 * Compatibility facade for Sodium's sprite activity and animation query API.
 */
public interface SpriteUtil {
    SpriteUtil INSTANCE = new SpriteUtil() {
        @Override
        public void markSpriteActive(@Nullable TextureAtlasSprite sprite) {
            // VulkanMod uploads sprite atlas animations via its own tick schedule.
        }

        @Override
        public boolean hasAnimation(@Nullable TextureAtlasSprite sprite) {
            if (sprite == null) {
                return false;
            }
            SpriteContents contents = sprite.contents();
            return contents != null && contents.getUniqueFrames().limit(2).count() > 1;
        }
    };

    void markSpriteActive(@Nullable TextureAtlasSprite sprite);

    boolean hasAnimation(@Nullable TextureAtlasSprite sprite);
}
