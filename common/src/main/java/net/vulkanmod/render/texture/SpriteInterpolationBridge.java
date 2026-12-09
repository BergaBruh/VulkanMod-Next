package net.vulkanmod.render.texture;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.vulkanmod.mixin.texture.SpriteAnimatedTextureAccessor;
import net.vulkanmod.mixin.texture.SpriteContentsAccessor;
import net.vulkanmod.mixin.texture.SpriteFrameInfoAccessor;
import net.vulkanmod.mixin.texture.SpriteTickerAccessor;

public final class SpriteInterpolationBridge {
    private SpriteInterpolationBridge() {
    }

    public static boolean handleUploadInterpolatedFrame(SpriteContents owner, NativeImage[] activeFrame, int x, int y,
                                                        SpriteContents.Ticker ticker) {
        if (!SpriteUtil.shouldUpload()) {
            return true;
        }
        var state = (SpriteTickerAccessor) ticker;
        SpriteContents.AnimatedTexture animation = state.vulkanmod$getAnimationInfo();
        var frames = animation.frames;
        int frame = state.vulkanmod$getFrame();
        SpriteContents.FrameInfo current = frames.get(frame);
        double delta = 1.0 - (double) state.vulkanmod$getSubFrame() / (double) current.time;
        int first = ((SpriteFrameInfoAccessor) current).vulkanmod$getIndex();
        int next = ((SpriteFrameInfoAccessor) frames.get((frame + 1) % frames.size())).vulkanmod$getIndex();
        if (first == next) {
            return true;
        }
        var layout = (SpriteAnimatedTextureAccessor) animation;
        if (SpriteInterpolation.interpolate(owner.byMipLevel, activeFrame, owner.width(), owner.height(),
                layout.vulkanmod$getFrameX(first), layout.vulkanmod$getFrameY(first),
                layout.vulkanmod$getFrameX(next), layout.vulkanmod$getFrameY(next), delta)) {
            ((SpriteContentsAccessor) owner).vulkanmod$upload(x, y, 0, 0, activeFrame);
            return true;
        }
        return false;
    }
}
