package net.vulkanmod.render.texture;

import com.mojang.blaze3d.platform.NativeImage;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.queue.GraphicsQueue;
import net.vulkanmod.vulkan.shader.DescriptorSetCache;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.UniformUploadBatch;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.shader.layout.AlignedStruct;
import net.vulkanmod.vulkan.shader.layout.Uniform;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import static org.lwjgl.vulkan.VK10.VK_FORMAT_D24_UNORM_S8_UINT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;

/**
 * Standalone JDK 21 smoke test for texture upload & sprite interpolation optimizations.
 * Verifies:
 * 1. Bit-exact pixel equivalence between legacy double interpolation and optimized
 *    SpriteInterpolationScalar / SpriteInterpolationTight / SpriteInterpolation across
 *    all edge alpha, color, stride, mip-level, and weight combinations (dyadic, non-dyadic,
 *    0.0, 0.5, 1.0, out-of-range, NaN).
 * 2. Full bounds and cross-mip overlap validation parity (including non-monotonic allocations).
 * 3. GraphicsQueue batch capacity (1024) and RegionOverlapIndex exact parity against brute-force.
 * 4. VulkanImage standalone read-only layout transition policy (zero multi-mip layout thrash).
 * 5. SpriteUtil upload-flag lifecycle.
 */
public final class TextureUploadPerfSmokeTest {
    private static int checks;

    private record Region(long ptr, long size, ByteBuffer buffer) {}

    private static final class MapMemory implements SpriteInterpolation.Memory {
        private final Map<NativeImage, Region> regions = new IdentityHashMap<>();

        Region bind(NativeImage image, ByteBuffer buffer) {
            Region region = new Region(MemoryUtil.memAddress(buffer), buffer.capacity(), buffer);
            regions.put(image, region);
            return region;
        }

        void bindRaw(NativeImage image, long ptr, long size) {
            regions.put(image, new Region(ptr, size, null));
        }

        @Override
        public long pixels(NativeImage image) {
            Region r = regions.get(image);
            return r == null ? 0L : r.ptr();
        }

        @Override
        public long size(NativeImage image) {
            Region r = regions.get(image);
            return r == null ? 0L : r.size();
        }

        void freeBuffers() {
            for (Region r : regions.values()) {
                if (r.buffer() != null) {
                    MemoryUtil.memFree(r.buffer());
                }
            }
            regions.clear();
        }
    }

    public static void main(String[] args) {
        testExhaustiveEdgeColorsAlphasAndWeights();
        testFull256x256ChannelsAcrossRepresentativeWeights();
        testMultiMip16x16And32x32ParityAndStrides();
        testOddAndSmallDimensions();
        testValidationAndOverlapSafety();
        testGraphicsQueueBatchCapacityAndOverlapIndex();
        testVulkanImageReadOnlyTransitionPolicy();
        testVulkanImageUnchangedUploadCacheAndByteMatching();
        testSpriteUtilLifecycle();
        testDescriptorSetCacheReuseGrowthAndRandomParity();
        testUniformUploadBatchSingleAndPowerOfTwoAlignment();
        testAlignedStructAndPrimitiveUniforms();
        testPipelineStateHashCodeAndDisabledCanonicalization();
        System.out.println("TextureUploadPerfSmokeTest passed (" + checks + " checks)");
    }

    private static int legacyMixPixel(int first, int next, double delta) {
        double inverse = 1.0 - delta;
        int c16 = (int) (delta * (double) (first >> 16 & 255) + inverse * (double) (next >> 16 & 255));
        int c8 = (int) (delta * (double) (first >> 8 & 255) + inverse * (double) (next >> 8 & 255));
        int c0 = (int) (delta * (double) (first & 255) + inverse * (double) (next & 255));
        return first & 0xFF000000 | c16 << 16 | c8 << 8 | c0;
    }

    private static void testExhaustiveEdgeColorsAlphasAndWeights() {
        int[] edgeChannels = { 0, 1, 2, 3, 7, 15, 16, 63, 64, 127, 128, 129, 191, 192, 240, 252, 253, 254, 255 };
        int[] edgeAlphas = { 0x00, 0x01, 0x7F, 0x80, 0xFE, 0xFF };
        int totalPairs = edgeChannels.length * edgeChannels.length; // 361
        int width = 19, height = 19; // 361 pixels; tests >= BULK_THRESHOLD and non-power-of-2 chunk tail

        NativeImage src = new NativeImage(NativeImage.Format.RGBA, width, height * 2, false);
        NativeImage dstScalar = new NativeImage(NativeImage.Format.RGBA, width, height, false);
        NativeImage dstTight = new NativeImage(NativeImage.Format.RGBA, width, height, false);
        MapMemory mem = new MapMemory();
        try {
            ByteBuffer srcBuf = MemoryUtil.memAlloc(width * height * 2 * 4);
            ByteBuffer dstScalarBuf = MemoryUtil.memAlloc(width * height * 4);
            ByteBuffer dstTightBuf = MemoryUtil.memAlloc(width * height * 4);
            mem.bind(src, srcBuf);
            mem.bind(dstScalar, dstScalarBuf);
            mem.bind(dstTight, dstTightBuf);

            int idx = 0;
            for (int aIdx = 0; aIdx < edgeChannels.length; aIdx++) {
                for (int bIdx = 0; bIdx < edgeChannels.length; bIdx++) {
                    int a = edgeChannels[aIdx];
                    int b = edgeChannels[bIdx];
                    int alphaFirst = edgeAlphas[(aIdx + bIdx) % edgeAlphas.length];
                    int alphaNext = edgeAlphas[(aIdx * 3 + bIdx + 1) % edgeAlphas.length];
                    int a2 = edgeChannels[(aIdx * 5 + 3) % edgeChannels.length];
                    int b2 = edgeChannels[(bIdx * 7 + 5) % edgeChannels.length];
                    int a3 = edgeChannels[(aIdx + bIdx * 2) % edgeChannels.length];
                    int b3 = edgeChannels[(aIdx * 2 + bIdx) % edgeChannels.length];

                    int pFirst = (alphaFirst << 24) | (a << 16) | (a2 << 8) | a3;
                    int pNext = (alphaNext << 24) | (b << 16) | (b2 << 8) | b3;
                    srcBuf.putInt(idx * 4, pFirst);
                    srcBuf.putInt((totalPairs + idx) * 4, pNext);
                    idx++;
                }
            }

            // Test all 257 8-bit dyadic weights (0/256 .. 256/256), plus -0.0, 16-bit dyadics,
            // common Minecraft non-dyadic frame ratios, and out-of-range/NaN weights.
            double[] extraWeights = {
                    -0.0,
                    1.0 / 512.0, 255.0 / 512.0, 511.0 / 512.0,
                    1.0 / 65536.0, 32769.0 / 65536.0, 65535.0 / 65536.0,
                    1.0 - 1.0 / 3.0, 1.0 - 2.0 / 3.0,
                    1.0 - 1.0 / 5.0, 1.0 - 2.0 / 5.0, 1.0 - 3.0 / 5.0, 1.0 - 4.0 / 5.0,
                    1.0 - 1.0 / 6.0, 1.0 - 5.0 / 6.0,
                    1.0 - 1.0 / 7.0, 1.0 - 3.0 / 7.0, 1.0 - 6.0 / 7.0,
                    1.0 - 1.0 / 9.0, 1.0 - 1.0 / 10.0, 1.0 - 3.0 / 10.0, 1.0 - 7.0 / 10.0,
                    1.0 - 1.0 / 12.0, 1.0 - 5.0 / 12.0, 1.0 - 11.0 / 12.0,
                    1.0 - 1.0 / 20.0, 1.0 - 7.0 / 20.0, 1.0 - 19.0 / 20.0,
                    1.0 - 1.0 / 49.0, 1.0 - 17.0 / 49.0,
                    -0.25, 1.25, Double.NaN
            };

            NativeImage[] srcArr = { src };
            NativeImage[] dstScalarArr = { dstScalar };
            NativeImage[] dstTightArr = { dstTight };

            for (int w = 0; w <= 256; w++) {
                verifyWeight(srcArr, dstScalarArr, dstTightArr, srcBuf, dstScalarBuf, dstTightBuf,
                        width, height, totalPairs, w / 256.0, mem);
            }
            for (double delta : extraWeights) {
                verifyWeight(srcArr, dstScalarArr, dstTightArr, srcBuf, dstScalarBuf, dstTightBuf,
                        width, height, totalPairs, delta, mem);
            }
            check(true, "all 257 dyadic + 33 edge/non-dyadic/special weights match legacy double bit-for-bit");
        } finally {
            mem.freeBuffers();
            src.close();
            dstScalar.close();
            dstTight.close();
        }
    }

    private static void verifyWeight(NativeImage[] srcArr, NativeImage[] dstScalarArr, NativeImage[] dstTightArr,
                                     ByteBuffer srcBuf, ByteBuffer dstScalarBuf, ByteBuffer dstTightBuf,
                                     int width, int height, int totalPixels, double delta, MapMemory mem) {
        check(SpriteInterpolationScalar.interpolate(srcArr, dstScalarArr, width, height, 0, 0, 0, 1, delta, mem),
                "scalar interpolate succeeds for delta=" + delta);
        check(SpriteInterpolationTight.interpolate(srcArr, dstTightArr, width, height, 0, 0, 0, 1, delta, mem),
                "tight interpolate succeeds for delta=" + delta);
        for (int i = 0; i < totalPixels; i++) {
            int first = srcBuf.getInt(i * 4);
            int next = srcBuf.getInt((totalPixels + i) * 4);
            int expected = legacyMixPixel(first, next, delta);
            int gotScalar = dstScalarBuf.getInt(i * 4);
            int gotTight = dstTightBuf.getInt(i * 4);
            if (gotScalar != expected || gotTight != expected) {
                throw new AssertionError(String.format(
                        "Pixel mismatch at idx=%d delta=%s first=0x%08X next=0x%08X expected=0x%08X scalar=0x%08X tight=0x%08X",
                        i, delta, first, next, expected, gotScalar, gotTight));
            }
        }
    }

    private static void testFull256x256ChannelsAcrossRepresentativeWeights() {
        // Exhaustively covers ALL 256 x 256 = 65,536 (a, b) channel pairs in all 3 RGB channels!
        int width = 256, height = 256;
        int totalPixels = width * height;
        NativeImage src = new NativeImage(NativeImage.Format.RGBA, width, height * 2, false);
        NativeImage dst = new NativeImage(NativeImage.Format.RGBA, width, height, false);
        MapMemory mem = new MapMemory();
        try {
            ByteBuffer srcBuf = MemoryUtil.memAlloc(totalPixels * 2 * 4);
            ByteBuffer dstBuf = MemoryUtil.memAlloc(totalPixels * 4);
            mem.bind(src, srcBuf);
            mem.bind(dst, dstBuf);

            for (int a = 0; a < 256; a++) {
                for (int b = 0; b < 256; b++) {
                    int idx = (a << 8) | b;
                    int alphaF = (a ^ b) & 0xFF;
                    int alphaN = ((a + b) * 17) & 0xFF;
                    int first = (alphaF << 24) | (a << 16) | (((a + 85) & 255) << 8) | (255 - a);
                    int next = (alphaN << 24) | (b << 16) | (((b + 170) & 255) << 8) | (255 - b);
                    srcBuf.putInt(idx * 4, first);
                    srcBuf.putInt((totalPixels + idx) * 4, next);
                }
            }

            double[] weights = {
                    0.0, 1.0, 0.5, 0.25, 0.75, 1.0 / 8.0, 1.0 / 256.0, 255.0 / 256.0,
                    1.0 / 65536.0, 32767.0 / 65536.0, 65535.0 / 65536.0,
                    1.0 - 1.0 / 3.0, 1.0 - 2.0 / 3.0, 1.0 - 1.0 / 7.0, 1.0 - 3.0 / 10.0, 1.0 - 13.0 / 20.0
            };
            NativeImage[] srcArr = { src };
            NativeImage[] dstArr = { dst };
            for (double delta : weights) {
                check(SpriteInterpolationScalar.interpolate(srcArr, dstArr, width, height, 0, 0, 0, 1, delta, mem),
                        "256x256 exhaustive scalar succeeds for delta=" + delta);
                for (int i = 0; i < totalPixels; i++) {
                    int expected = legacyMixPixel(srcBuf.getInt(i * 4), srcBuf.getInt((totalPixels + i) * 4), delta);
                    int got = dstBuf.getInt(i * 4);
                    if (got != expected) {
                        throw new AssertionError(String.format(
                                "256x256 mismatch at i=%d delta=%s expected=0x%08X got=0x%08X", i, delta, expected, got));
                    }
                }
            }
            check(true, "exhaustive 256x256 channel matrix exact across 16 representative weights");
        } finally {
            mem.freeBuffers();
            src.close();
            dst.close();
        }
    }

    private static void testMultiMip16x16And32x32ParityAndStrides() {
        // Test 16x16 tight (5 mips), 16x16 strided (2x3 frame grid), 32x32 tight (6 mips), 32x32 strided.
        testSpriteGrid(16, 16, 5, 1, 4, 0, 1, 0, 3);
        testSpriteGrid(16, 16, 5, 3, 2, 2, 1, 1, 0);
        testSpriteGrid(32, 32, 6, 1, 3, 0, 0, 0, 2);
        testSpriteGrid(32, 32, 6, 2, 2, 1, 0, 0, 1);
    }

    private static void testSpriteGrid(int width, int height, int mips, int cols, int rows,
                                       int fx, int fy, int nx, int ny) {
        NativeImage[] src = new NativeImage[mips];
        NativeImage[] dstScalar = new NativeImage[mips];
        NativeImage[] dstDispatch = new NativeImage[mips];
        ByteBuffer[] srcBufs = new ByteBuffer[mips];
        ByteBuffer[] dstScalarBufs = new ByteBuffer[mips];
        ByteBuffer[] dstDispatchBufs = new ByteBuffer[mips];
        MapMemory mem = new MapMemory();
        Random rng = new Random(width * 31L + height * 17L + cols * 7L + rows);
        try {
            for (int m = 0; m < mips; m++) {
                int w = Math.max(1, width >> m);
                int h = Math.max(1, height >> m);
                int sw = w * cols, sh = h * rows;
                src[m] = new NativeImage(NativeImage.Format.RGBA, sw, sh, false);
                dstScalar[m] = new NativeImage(NativeImage.Format.RGBA, w, h, false);
                dstDispatch[m] = new NativeImage(NativeImage.Format.RGBA, w, h, false);
                srcBufs[m] = MemoryUtil.memAlloc(sw * sh * 4);
                dstScalarBufs[m] = MemoryUtil.memAlloc(w * h * 4);
                dstDispatchBufs[m] = MemoryUtil.memAlloc(w * h * 4);
                for (int p = 0; p < sw * sh; p++) {
                    srcBufs[m].putInt(p * 4, rng.nextInt());
                }
                mem.bind(src[m], srcBufs[m]);
                mem.bind(dstScalar[m], dstScalarBufs[m]);
                mem.bind(dstDispatch[m], dstDispatchBufs[m]);
            }

            double[] weights = { 0.0, 0.5, 1.0, 0.25, 0.75, 1.0 / 16.0, 1.0 / 512.0, 1.0 - 1.0 / 3.0, 1.0 - 3.0 / 7.0 };
            for (double delta : weights) {
                check(SpriteInterpolationScalar.interpolate(src, dstScalar, width, height, fx, fy, nx, ny, delta, mem),
                        "multi-mip scalar " + width + "x" + height + " grid " + cols + "x" + rows + " delta=" + delta);
                check(SpriteInterpolation.interpolate(src, dstDispatch, width, height, fx, fy, nx, ny, delta, mem),
                        "multi-mip dispatch " + width + "x" + height + " grid " + cols + "x" + rows + " delta=" + delta);

                for (int m = 0; m < mips; m++) {
                    int w = width >> m, h = height >> m;
                    if (w < 1 || h < 1) continue;
                    int sw = w * cols;
                    int fxm = fx * width >> m, fym = fy * height >> m;
                    int nxm = nx * width >> m, nym = ny * height >> m;
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int first = srcBufs[m].getInt(((fym + y) * sw + (fxm + x)) * 4);
                            int next = srcBufs[m].getInt(((nym + y) * sw + (nxm + x)) * 4);
                            int expected = legacyMixPixel(first, next, delta);
                            int gotS = dstScalarBufs[m].getInt((y * w + x) * 4);
                            int gotD = dstDispatchBufs[m].getInt((y * w + x) * 4);
                            if (gotS != expected || gotD != expected) {
                                throw new AssertionError("Multi-mip mismatch mip=" + m + " (" + x + "," + y + ") delta=" + delta);
                            }
                        }
                    }
                }
            }
        } finally {
            mem.freeBuffers();
            for (int m = 0; m < mips; m++) {
                if (src[m] != null) src[m].close();
                if (dstScalar[m] != null) dstScalar[m].close();
                if (dstDispatch[m] != null) dstDispatch[m].close();
            }
        }
    }

    private static void testOddAndSmallDimensions() {
        // Tests spans < BULK_THRESHOLD (1x1, 3x2, 7x1) and spans crossing chunk boundaries.
        testSpriteGrid(1, 1, 1, 1, 2, 0, 0, 0, 1);
        testSpriteGrid(3, 2, 2, 2, 2, 0, 1, 1, 0);
        testSpriteGrid(7, 5, 3, 1, 2, 0, 0, 0, 1);
        testSpriteGrid(8, 8, 5, 1, 2, 0, 0, 0, 1); // 5 mips on 8x8 -> mip 4 has w=0,h=0 and is skipped
    }

    private static void testValidationAndOverlapSafety() {
        NativeImage[] empty = new NativeImage[0];
        MapMemory mem = new MapMemory();
        check(SpriteInterpolationScalar.interpolate(empty, empty, 16, 16, 0, 0, 0, 1, 0.5, mem),
                "empty mip arrays return true");
        check(!SpriteInterpolationScalar.interpolate(null, empty, 16, 16, 0, 0, 0, 1, 0.5, mem),
                "null source rejected");
        check(!SpriteInterpolationScalar.interpolate(empty, null, 16, 16, 0, 0, 0, 1, 0.5, mem),
                "null output rejected");
        check(!SpriteInterpolationScalar.interpolate(empty, empty, 16, 16, 0, 0, 0, 1, 0.5, null),
                "null memory rejected");
        check(!SpriteInterpolationScalar.interpolate(new NativeImage[32], new NativeImage[32], 16, 16, 0, 0, 0, 1, 0.5, mem),
                "mipCount > 31 rejected");
        check(!SpriteInterpolationScalar.interpolate(empty, empty, 0, 16, 0, 0, 0, 1, 0.5, mem),
                "zero width rejected");
        check(!SpriteInterpolationScalar.interpolate(empty, empty, 16, 16, -1, 0, 0, 1, 0.5, mem),
                "negative frame origin rejected");
        check(!SpriteInterpolationScalar.interpolate(empty, empty, 16, 16, Integer.MAX_VALUE, 0, 0, 1, 0.5, mem),
                "overflowing frame origin rejected");

        // Allocate 3-mip sprite and test bad formats, unaligned pointers, cross-mip overlaps,
        // and non-monotonic disjoint output pointers.
        NativeImage[] src = new NativeImage[3];
        NativeImage[] dst = new NativeImage[3];
        NativeImage rgbImg = new NativeImage(NativeImage.Format.RGB, 16, 32, false);
        ByteBuffer slab = MemoryUtil.memAlloc(65536);
        try {
            long base = MemoryUtil.memAddress(slab);
            // Ensure base is 8-byte aligned
            base = (base + 7L) & ~7L;
            for (int m = 0; m < 3; m++) {
                int w = 16 >> m, h = 16 >> m;
                src[m] = new NativeImage(NativeImage.Format.RGBA, w, h * 2, false);
                dst[m] = new NativeImage(NativeImage.Format.RGBA, w, h, false);
            }

            // 1. Non-RGBA rejected
            mem.bindRaw(rgbImg, base, 16L * 32L * 4L);
            mem.bindRaw(dst[0], base + 4096, 16L * 16L * 4L);
            check(!SpriteInterpolationScalar.interpolate(new NativeImage[]{ rgbImg }, new NativeImage[]{ dst[0] },
                    16, 16, 0, 0, 0, 1, 0.5, mem), "non-RGBA format rejected");

            // 2. Unaligned pointer rejected
            mem.bindRaw(src[0], base + 2, 16L * 32L * 4L);
            mem.bindRaw(dst[0], base + 4096, 16L * 16L * 4L);
            check(!SpriteInterpolationScalar.interpolate(new NativeImage[]{ src[0] }, new NativeImage[]{ dst[0] },
                    16, 16, 0, 0, 0, 1, 0.5, mem), "unaligned pointer rejected");

            // 3. Insufficient size rejected
            mem.bindRaw(src[0], base, 16L * 32L * 4L - 4L);
            check(!SpriteInterpolationScalar.interpolate(new NativeImage[]{ src[0] }, new NativeImage[]{ dst[0] },
                    16, 16, 0, 0, 0, 1, 0.5, mem), "undersized source rejected");

            // 4. Overflowing ptr + size rejected
            mem.bindRaw(src[0], Long.MAX_VALUE - 1024L, 2048L);
            check(!SpriteInterpolationScalar.interpolate(new NativeImage[]{ src[0] }, new NativeImage[]{ dst[0] },
                    16, 16, 0, 0, 0, 1, 0.5, mem), "ptr+size overflow rejected");

            // 5. Cross-mip overlap: output[2] overlaps source[0]
            mem.bindRaw(src[0], base, 2048);
            mem.bindRaw(src[1], base + 2048, 512);
            mem.bindRaw(src[2], base + 2560, 128);
            mem.bindRaw(dst[0], base + 8192, 1024);
            mem.bindRaw(dst[1], base + 9216, 256);
            mem.bindRaw(dst[2], base + 1024, 64); // overlaps src[0] [base, base+2048)
            check(!SpriteInterpolationScalar.interpolate(src, dst, 16, 16, 0, 0, 0, 1, 0.5, mem),
                    "cross-mip output[2]/source[0] overlap rejected");

            // 6. Cross-mip output-output overlap: output[2] overlaps output[0]
            mem.bindRaw(dst[2], base + 8200, 64); // overlaps dst[0] [base+8192, base+9216)
            check(!SpriteInterpolationScalar.interpolate(src, dst, 16, 16, 0, 0, 0, 1, 0.5, mem),
                    "cross-mip output[2]/output[0] overlap rejected");

            // 7. Interleaved non-monotonic disjoint outputs (out[0] middle, out[1] high, out[2] low) accepted!
            mem.bindRaw(dst[0], base + 12000, 1024);
            mem.bindRaw(dst[1], base + 16000, 256);
            mem.bindRaw(dst[2], base + 8000, 64);
            check(SpriteInterpolationScalar.interpolate(src, dst, 16, 16, 0, 0, 0, 1, 0.5, mem),
                    "interleaved disjoint outputs accepted");

            // 8. Descending disjoint outputs accepted!
            mem.bindRaw(dst[0], base + 16000, 1024);
            mem.bindRaw(dst[1], base + 12000, 256);
            mem.bindRaw(dst[2], base + 8000, 64);
            check(SpriteInterpolationScalar.interpolate(src, dst, 16, 16, 0, 0, 0, 1, 0.5, mem),
                    "descending disjoint outputs accepted");

            // 9. Frame origin out of bounds rejected
            check(!SpriteInterpolationScalar.interpolate(src, dst, 16, 16, 0, 0, 0, 2, 0.5, mem),
                    "out-of-bounds nextY rejected");
        } finally {
            MemoryUtil.memFree(slab);
            rgbImg.close();
            for (int m = 0; m < 3; m++) {
                if (src[m] != null) src[m].close();
                if (dst[m] != null) dst[m].close();
            }
        }
    }

    private static void testGraphicsQueueBatchCapacityAndOverlapIndex() {
        check(GraphicsQueue.IMAGE_COPY_BATCH_CAPACITY == 1024, "IMAGE_COPY_BATCH_CAPACITY is 1024");

        int cap = GraphicsQueue.IMAGE_COPY_BATCH_CAPACITY;
        GraphicsQueue.RegionOverlapIndex index = new GraphicsQueue.RegionOverlapIndex(cap);
        int[] pMip = new int[cap];
        int[] pX = new int[cap];
        int[] pY = new int[cap];
        int[] pW = new int[cap];
        int[] pH = new int[cap];

        // 1. Simulate 200 disjoint 16x16 5-mip animated sprites = 1000 copies in a 2048x2048 atlas:
        //    must fit in a single 1024-capacity batch with zero overlaps.
        int count = 0;
        for (int s = 0; s < 200; s++) {
            int sx = (s % 128) * 16;
            int sy = (s / 128) * 16;
            for (int mip = 0; mip < 5; mip++) {
                int x = sx >> mip, y = sy >> mip, w = 16 >> mip, h = 16 >> mip;
                check(!index.overlaps(mip, x, y, w, h, pMip, pX, pY, pW, pH),
                        "disjoint sprite " + s + " mip " + mip + " does not overlap");
                pMip[count] = mip;
                pX[count] = x;
                pY[count] = y;
                pW[count] = w;
                pH[count] = h;
                index.record(count, mip, x, y, w, h);
                count++;
            }
        }
        check(count == 1000, "queued 1000 regions without flushing");

        // Re-uploading sprite 0 mip 2 at the same coordinates MUST detect overlap.
        check(index.overlaps(2, 0, 0, 4, 4, pMip, pX, pY, pW, pH), "duplicate region overlap detected");
        // Adjacent non-overlapping region at mip 0 must NOT overlap.
        check(!index.overlaps(0, 0, 32, 16, 16, pMip, pX, pY, pW, pH), "adjacent non-overlapping region clear");

        // 2. Randomized equivalence test against brute-force across 50 batches (including large regions & high mips).
        Random rng = new Random(1234567L);
        int queries = 0;
        for (int batch = 0; batch < 50; batch++) {
            index.clear();
            int n = 0;
            for (int step = 0; step < 200 && n < cap; step++) {
                int mip = rng.nextInt(10) == 0 ? (16 + rng.nextInt(4)) : rng.nextInt(6);
                int x = rng.nextInt(512);
                int y = rng.nextInt(512);
                int w = rng.nextInt(15) == 0 ? (64 + rng.nextInt(256)) : (1 + rng.nextInt(32));
                int h = rng.nextInt(15) == 0 ? (64 + rng.nextInt(256)) : (1 + rng.nextInt(32));

                boolean expected = bruteForceOverlaps(n, mip, x, y, w, h, pMip, pX, pY, pW, pH);
                boolean actual = index.overlaps(mip, x, y, w, h, pMip, pX, pY, pW, pH);
                if (actual != expected) {
                    throw new AssertionError(String.format(
                            "RegionOverlapIndex mismatch batch=%d step=%d mip=%d (%d,%d,%d,%d) expected=%b actual=%b",
                            batch, step, mip, x, y, w, h, expected, actual));
                }
                queries++;
                if (!actual) {
                    pMip[n] = mip;
                    pX[n] = x;
                    pY[n] = y;
                    pW[n] = w;
                    pH[n] = h;
                    index.record(n, mip, x, y, w, h);
                    n++;
                }
            }
        }
        check(queries == 10_000, "10,000 randomized RegionOverlapIndex queries match brute-force 100%");
    }

    private static boolean bruteForceOverlaps(int count, int mip, int x, int y, int w, int h,
                                              int[] pMip, int[] pX, int[] pY, int[] pW, int[] pH) {
        long x1 = (long) x + w;
        long y1 = (long) y + h;
        for (int i = 0; i < count; i++) {
            if (pMip[i] != mip) continue;
            long px0 = pX[i], py0 = pY[i];
            if (x < px0 + pW[i] && px0 < x1 && y < py0 + pH[i] && py0 < y1) {
                return true;
            }
        }
        return false;
    }

    private static void testVulkanImageReadOnlyTransitionPolicy() {
        int sampledUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        int nonSampledUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;

        // Single-mip sampled dynamic textures (lightmap, DynamicTexture, fonts, GlTexture default, Xaero tiles)
        check(VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 1, 0, 16, 16),
                "single-mip sampled 16x16 transitions inline");
        check(VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 1, 0, 512, 512),
                "single-mip sampled 512x512 transitions inline");

        // Multi-mip 16x16 upload loop: mips 0..3 stay TRANSFER_DST (no thrash), mip 4 transitions inline.
        for (int mip = 0; mip < 4; mip++) {
            int dim = 16 >> mip;
            check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, mip, dim, dim),
                    "5-mip 16x16 mip " + mip + " stays TRANSFER_DST to avoid layout thrash");
        }
        check(VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, 4, 1, 1),
                "5-mip 16x16 final mip 4 transitions inline to SHADER_READ_ONLY");

        // Multi-mip 8x8 on 5-mip atlas stops at mip 3 (1x1): transitions inline on mip 3.
        for (int mip = 0; mip < 3; mip++) {
            int dim = 8 >> mip;
            check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, mip, dim, dim),
                    "5-mip 8x8 mip " + mip + " stays TRANSFER_DST");
        }
        check(VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, 3, 1, 1),
                "5-mip 8x8 terminal 1x1 mip 3 transitions inline");

        // Multi-mip 32x32 on 5-mip atlas: mips 0..3 stay TRANSFER_DST, final mip 4 (2x2) transitions inline.
        check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, 3, 4, 4),
                "5-mip 32x32 mip 3 stays TRANSFER_DST");
        check(VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, 4, 2, 2),
                "5-mip 32x32 final mip 4 transitions inline");

        // Multi-mip GlTexture level 0 before glGenerateMipmap stays TRANSFER_DST.
        check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(sampledUsage, 5, 0, 512, 512),
                "multi-mip GlTexture mip 0 stays TRANSFER_DST before generateMipmaps");

        // Non-sampled image must NEVER transition to SHADER_READ_ONLY_OPTIMAL.
        check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(nonSampledUsage, 1, 0, 16, 16),
                "non-sampled single-mip never transitions to SHADER_READ_ONLY");
        check(!VulkanImage.shouldTransitionToReadOnlyAfterUpload(nonSampledUsage, 5, 4, 1, 1),
                "non-sampled final mip never transitions to SHADER_READ_ONLY");
    }

    private static void testVulkanImageUnchangedUploadCacheAndByteMatching() {
        int sampled = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        check(VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_R8G8B8A8_UNORM, 1, 16, 16, 4),
                "16x16 1-mip sampled RGBA lightmap is eligible");
        check(VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_R8G8B8A8_UNORM, 1, 32, 32, 4),
                "32x32 1-mip sampled RGBA (4096B) is eligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_R8G8B8A8_UNORM, 1, 64, 64, 4),
                "64x64 exceeds UNCHANGED_UPLOAD_CACHE_MAX_BYTES");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_R8G8B8A8_UNORM, 2, 16, 16, 4),
                "multi-mip image is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_FORMAT_R8G8B8A8_UNORM, 1, 16, 16, 4),
                "color attachment is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled | VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT, VK_FORMAT_R8G8B8A8_UNORM, 1, 16, 16, 4),
                "depth-stencil attachment is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled | VK_IMAGE_USAGE_STORAGE_BIT, VK_FORMAT_R8G8B8A8_UNORM, 1, 16, 16, 4),
                "storage image is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(VK_IMAGE_USAGE_TRANSFER_DST_BIT, VK_FORMAT_R8G8B8A8_UNORM, 1, 16, 16, 4),
                "non-sampled image is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_D32_SFLOAT, 1, 16, 16, 4),
                "depth format D32 is ineligible");
        check(!VulkanImage.isEligibleForUnchangedUploadCache(sampled, VK_FORMAT_D24_UNORM_S8_UINT, 1, 16, 16, 4),
                "depth-stencil format D24S8 is ineligible");

        // Contiguous 16x16 = 1024 bytes exact copy & match + single-byte flip detection
        ByteBuffer buf = MemoryUtil.memAlloc(1024);
        try {
            long addr = MemoryUtil.memAddress(buf);
            for (int i = 0; i < 1024; i++) {
                buf.put(i, (byte) ((i * 31 + 7) & 0xFF));
            }
            byte[] cache = new byte[1024];
            VulkanImage.copyStridedBytes(addr, 64, 64, 16, cache);
            check(VulkanImage.matchesStridedBytes(addr, 64, 64, 16, cache), "contiguous 1024B matches");
            check(!VulkanImage.matchesStridedBytes(addr, 64, 64, 16, null), "null cache mismatches");
            check(!VulkanImage.matchesStridedBytes(addr, 64, 64, 16, new byte[512]), "wrong-length cache mismatches");

            for (int pos : new int[]{0, 1, 7, 8, 511, 512, 1016, 1023}) {
                buf.put(pos, (byte) (buf.get(pos) ^ 1));
                check(!VulkanImage.matchesStridedBytes(addr, 64, 64, 16, cache), "single-bit flip detected at byte " + pos);
                buf.put(pos, (byte) (buf.get(pos) ^ 1));
                check(VulkanImage.matchesStridedBytes(addr, 64, 64, 16, cache), "restored byte matches at " + pos);
            }
        } finally {
            MemoryUtil.memFree(buf);
        }

        // Strided odd width (13 bytes per row, 19-byte stride, 7 rows = 91 bytes)
        ByteBuffer strided = MemoryUtil.memAlloc(19 * 7);
        try {
            long addr = MemoryUtil.memAddress(strided);
            for (int i = 0; i < 19 * 7; i++) {
                strided.put(i, (byte) ((i * 17 + 3) & 0xFF));
            }
            byte[] cache = new byte[13 * 7];
            VulkanImage.copyStridedBytes(addr, 13, 19, 7, cache);
            check(VulkanImage.matchesStridedBytes(addr, 13, 19, 7, cache), "strided odd width matches");

            // Mutating padding bytes outside rowBytes must NOT break match
            strided.put(15, (byte) (strided.get(15) ^ 0xFF));
            check(VulkanImage.matchesStridedBytes(addr, 13, 19, 7, cache), "padding byte change ignored");

            // Mutating last active byte of last row MUST break match
            int lastActive = 6 * 19 + 12;
            strided.put(lastActive, (byte) (strided.get(lastActive) ^ 1));
            check(!VulkanImage.matchesStridedBytes(addr, 13, 19, 7, cache), "strided active tail flip detected");
        } finally {
            MemoryUtil.memFree(strided);
        }
    }

    private static void testSpriteUtilLifecycle() {
        boolean prev = SpriteUtil.shouldUpload();
        try {
            SpriteUtil.setDoUpload(false);
            check(!SpriteUtil.shouldUpload(), "SpriteUtil.setDoUpload(false) disables upload during catch-up ticks");
            SpriteUtil.setDoUpload(true);
            check(SpriteUtil.shouldUpload(), "SpriteUtil.setDoUpload(true) restores upload after tick");

            // Empty transitionLayouts must be a safe no-op even with null commandBuffer
            SpriteUtil.transitionLayouts(null);
            SpriteUtil.addTransitionedLayout(null);
            SpriteUtil.removeTransitionedLayout(null);

            // Deduplication, capacity growth (>8), and swap-remove safety without touching Vulkan
            VulkanImage[] imgs = new VulkanImage[12];
            for (int i = 0; i < imgs.length; i++) {
                imgs[i] = (VulkanImage) VUtil.UNSAFE.allocateInstance(VulkanImage.class);
            }
            for (int rep = 0; rep < 3; rep++) {
                for (VulkanImage img : imgs) {
                    SpriteUtil.addTransitionedLayout(img);
                    SpriteUtil.addTransitionedLayout(img); // consecutive duplicate fast-path
                }
            }
            // Remove head, middle, tail, and remaining
            SpriteUtil.removeTransitionedLayout(imgs[0]);
            SpriteUtil.removeTransitionedLayout(imgs[5]);
            SpriteUtil.removeTransitionedLayout(imgs[11]);
            SpriteUtil.removeTransitionedLayout(imgs[5]); // removing already-removed is no-op
            for (VulkanImage img : imgs) {
                SpriteUtil.removeTransitionedLayout(img);
            }
            // After all removed, transitionLayouts must be a no-op (would NPE on null cmdBuf if non-empty)
            SpriteUtil.transitionLayouts(null);
            check(true, "SpriteUtil dedup, growth (>8), removal, and empty transitionLayouts verified");
        } catch (InstantiationException e) {
            throw new AssertionError(e);
        } finally {
            SpriteUtil.setDoUpload(prev);
        }
    }

    private static void testDescriptorSetCacheReuseGrowthAndRandomParity() {
        // 1. Alternating A -> B -> A -> B must reuse set 0 and set 1 with zero extra pool allocations
        DescriptorSetCache cache = new DescriptorSetCache(4, 1, 2, 1);
        long[] ubA = {100L}, ubB = {100L};
        long[] viewA = {10L, 20L}, viewB = {11L, 20L};
        long[] sampA = {1L, 2L}, sampB = {1L, 2L};
        int[] layA = {VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        long[] stoA = {500L}, stoB = {501L};
        int[] szA = {4096}, szB = {4096};

        check(!cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szA), "initial matchesCurrent is false");
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szA) == -1, "initial findReusable misses");
        int idxA = cache.recordNew(ubA, viewA, sampA, layA, stoA, szA);
        check(idxA == 0 && cache.currentIdx() == 0 && cache.allocatedCount() == 1, "first record gets idx 0");
        check(cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szA), "MRU matches A immediately");

        // Switch to B
        check(!cache.matchesCurrent(ubB, viewB, sampB, layA, stoB, szB), "B does not match MRU A");
        check(cache.findReusable(ubB, viewB, sampB, layA, stoB, szB) == -1, "B not yet cached");
        int idxB = cache.recordNew(ubB, viewB, sampB, layA, stoB, szB);
        check(idxB == 1 && cache.allocatedCount() == 2, "B gets idx 1");

        // Switch back to A -> MUST reuse idx 0!
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szA) == 0, "returning to A reuses idx 0");
        check(cache.currentIdx() == 0 && cache.allocatedCount() == 2, "reusing A allocates no new set");
        check(cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szA), "MRU updated to A on reuse");

        // Storage buffer size change with same handle MUST miss!
        int[] szAResized = {8192};
        check(!cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szAResized), "storage size change misses MRU");
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szAResized) == -1, "storage size change misses cache");
        int idxAResized = cache.recordNew(ubA, viewA, sampA, layA, stoA, szAResized);
        check(idxAResized == 2, "resized storage gets idx 2");

        // Image layout change MUST miss!
        int[] layGeneral = {VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
        check(cache.findReusable(ubA, viewA, sampA, layGeneral, stoA, szA) == -1, "layout change misses cache");
        check(cache.recordNew(ubA, viewA, sampA, layGeneral, stoA, szA) == 3, "layout change gets idx 3");
        check(cache.needsGrow(), "4/4 slots triggers needsGrow");

        // Pool growth resets cache cleanly AND preserves boundEpoch mid-frame so next draw doesn't overwrite slot 0!
        cache.syncEpoch(10L);
        check(cache.recordNew(ubA, viewA, sampA, layA, stoA, szA) == 0, "epoch 10 slot 0");
        cache.onPoolGrown(8);
        check(cache.allocatedCount() == 0 && cache.currentIdx() == -1 && !cache.needsGrow(), "onPoolGrown resets state");
        check(cache.boundEpoch() == 10L && !cache.syncEpoch(10L), "onPoolGrown preserves current frame epoch mid-frame");
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szA) == -1, "old entries cleared after grow");
        check(cache.recordNew(ubA, viewA, sampA, layA, stoA, szA) == 0, "post-grow allocates from 0");
        check(cache.recordNew(ubB, viewB, sampB, layA, stoB, szB) == 1, "second post-grow draw gets slot 1 without mid-frame reset");

        // Skipped frames / swapchain resize epoch bump MUST invalidate stale cached handles even without resetFrame()!
        check(Renderer.getDescriptorEpoch() >= 1L, "Renderer descriptorEpoch starts positive");
        check(cache.syncEpoch(12L), "epoch advance across skipped frame invalidates cache");
        check(cache.allocatedCount() == 0 && cache.currentIdx() == -1 && cache.boundEpoch() == 12L, "epoch advance clears allocatedCount and currentIdx");
        check(!cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szA), "recycled handles miss MRU after epoch advance");
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szA) == -1, "recycled handles miss cache after epoch advance");
        check(cache.recordNew(ubA, viewA, sampA, layA, stoA, szA) == 0, "new epoch allocates cleanly from slot 0");
        check(!cache.syncEpoch(12L), "same epoch does not reset within frame");
        check(cache.matchesCurrent(ubA, viewA, sampA, layA, stoA, szA), "same epoch keeps MRU hit");

        // resetFrame clears touched slots and zeroes boundEpoch
        cache.resetFrame();
        check(cache.allocatedCount() == 0 && cache.currentIdx() == -1 && cache.boundEpoch() == 0L, "resetFrame resets state and epoch");
        check(cache.findReusable(ubA, viewA, sampA, layA, stoA, szA) == -1, "post-reset misses");
        check(cache.syncEpoch(12L), "post-reset re-syncs cleanly");

        // 0-descriptor pipeline edge case
        DescriptorSetCache emptyCache = new DescriptorSetCache(2, 0, 0, 0);
        check(!emptyCache.matchesCurrent(null, null, null, null, null, null), "empty pipeline initial MRU false");
        check(emptyCache.recordNew(null, null, null, null, null, null) == 0, "empty pipeline gets idx 0");
        check(emptyCache.matchesCurrent(null, null, null, null, null, null), "empty pipeline MRU matches thereafter");

        // Randomized 5,000-step equivalence test against HashMap reference across frames & pool growths
        DescriptorSetCache randCache = new DescriptorSetCache(4, 2, 2, 1);
        int cap = 4;
        Map<List<Long>, Integer> refMap = new HashMap<>();
        int refCurrent = -1;
        Random rng = new Random(987654321L);
        long[] pUB = new long[2], pV = new long[2], pS = new long[2], pSt = new long[1];
        int[] pL = new int[2], pSz = new int[1];
        int hits = 0, misses = 0;
        for (int step = 0; step < 5000; step++) {
            if (step % 250 == 0) {
                randCache.resetFrame();
                refMap.clear();
                refCurrent = -1;
            }
            pUB[0] = 1L;
            pUB[1] = 10L;
            pV[0] = 100 + rng.nextInt(12);
            pV[1] = 200 + rng.nextInt(2);
            pS[0] = 300 + rng.nextInt(2);
            pS[1] = 400L;
            pL[0] = rng.nextInt(16) == 0 ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            pL[1] = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            pSt[0] = 500 + rng.nextInt(2);
            pSz[0] = 1024;

            List<Long> key = List.of(pUB[0], pUB[1], pV[0], pV[1], pS[0], pS[1],
                    (long) pL[0], (long) pL[1], pSt[0], (long) pSz[0]);
            Integer expected = refMap.get(key);
            int got;
            if (randCache.matchesCurrent(pUB, pV, pS, pL, pSt, pSz)) {
                got = randCache.currentIdx();
                if (expected == null || got != refCurrent || got != expected) {
                    throw new AssertionError("MRU mismatch at step " + step);
                }
                hits++;
            } else {
                got = randCache.findReusable(pUB, pV, pS, pL, pSt, pSz);
                if (got >= 0) {
                    if (expected == null || got != expected) {
                        throw new AssertionError("Reuse mismatch at step " + step);
                    }
                    refCurrent = got;
                    hits++;
                } else {
                    if (expected != null) {
                        throw new AssertionError("Missed existing entry at step " + step);
                    }
                    if (randCache.needsGrow()) {
                        cap *= 2;
                        randCache.onPoolGrown(cap);
                        refMap.clear();
                    }
                    got = randCache.recordNew(pUB, pV, pS, pL, pSt, pSz);
                    refMap.put(key, got);
                    refCurrent = got;
                    misses++;
                }
            }
        }
        check(hits > 2500 && misses > 0, "5000-step randomized DescriptorSetCache matched reference 100% (hits=" + hits + ", misses=" + misses + ")");
    }

    private static void testAlignedStructAndPrimitiveUniforms() {
        AlignedStruct.Builder builder = new AlignedStruct.Builder();
        builder.addUniformInfo("vec4", "TestColor");
        builder.addUniformInfo("float", "TestAlpha");
        builder.addUniformInfo("int", "TestMode");
        builder.addUniformInfo("float", "TestZeroDefault");
        UBO ubo = builder.buildUBO(0, 1);

        ByteBuffer colorBuf = MemoryUtil.memAlloc(16);
        ByteBuffer alphaBuf = MemoryUtil.memAlloc(4);
        ByteBuffer modeBuf = MemoryUtil.memAlloc(4);
        ByteBuffer dst = MemoryUtil.memAlloc(ubo.getSize());
        try {
            colorBuf.putFloat(0, 0.25f).putFloat(4, 0.5f).putFloat(8, 0.75f).putFloat(12, 1.0f);
            alphaBuf.putFloat(0, 0.42f);
            modeBuf.putInt(0, 7);
            MappedBuffer colorMb = MappedBuffer.createFromBuffer(colorBuf);
            MappedBuffer alphaMb = MappedBuffer.createFromBuffer(alphaBuf);
            MappedBuffer modeMb = MappedBuffer.createFromBuffer(modeBuf);

            List<Uniform> uniforms = ubo.getUniforms();
            uniforms.get(0).setSupplier(() -> colorMb);
            uniforms.get(1).setSupplier(() -> alphaMb);
            uniforms.get(2).setSupplier(() -> modeMb);
            uniforms.get(3).setZeroDefault();

            long dstPtr = MemoryUtil.memAddress(dst);
            MemoryUtil.memSet(dstPtr, 0x7F, ubo.getSize());
            ubo.update(dstPtr);

            check(dst.getFloat(uniforms.get(0).getOffset() * 4) == 0.25f
                    && dst.getFloat(uniforms.get(0).getOffset() * 4 + 12) == 1.0f, "AlignedStruct vec4 updated");
            check(dst.getFloat(uniforms.get(1).getOffset() * 4) == 0.42f, "AlignedStruct Vec1f updated");
            check(dst.getInt(uniforms.get(2).getOffset() * 4) == 7, "AlignedStruct Vec1i updated");
            check(dst.getFloat(uniforms.get(3).getOffset() * 4) == 0.0f, "AlignedStruct zero default updated");
        } finally {
            MemoryUtil.memFree(colorBuf);
            MemoryUtil.memFree(alphaBuf);
            MemoryUtil.memFree(modeBuf);
            MemoryUtil.memFree(dst);
        }
    }

    private static void testUniformUploadBatchSingleAndPowerOfTwoAlignment() {
        // Power-of-two and non-power-of-two alignedSize checks
        check(UniformUploadBatch.alignedSize(0, 64) == 0, "alignedSize(0, 64) == 0");
        check(UniformUploadBatch.alignedSize(1, 1) == 1, "alignedSize(1, 1) == 1");
        check(UniformUploadBatch.alignedSize(1, 64) == 64, "alignedSize(1, 64) == 64");
        check(UniformUploadBatch.alignedSize(64, 64) == 64, "alignedSize(64, 64) == 64");
        check(UniformUploadBatch.alignedSize(65, 64) == 128, "alignedSize(65, 64) == 128");
        check(UniformUploadBatch.alignedSize(200, 256) == 256, "alignedSize(200, 256) == 256");
        check(UniformUploadBatch.alignedSize(13, 24) == 24, "non-pow2 alignedSize(13, 24) == 24");
        check(UniformUploadBatch.alignedSize(25, 24) == 48, "non-pow2 alignedSize(25, 24) == 48");

        boolean threw = false;
        try {
            UniformUploadBatch.alignedSize(Integer.MAX_VALUE, 64);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "alignedSize overflow rejected");

        // Single-block fast path (global destination)
        final long[] used = {128L};
        final int[] capacityChecks = {0};
        final int[] updates = {0};
        UniformUploadBatch.Destination global = new UniformUploadBatch.Destination() {
            public long getUsedBytes() { return used[0]; }
            public void checkCapacity(int bytes) { capacityChecks[0] = bytes; }
            public long getPointer() { return 0x1000L + used[0]; }
            public void updateOffset(int bytes) { used[0] += bytes; }
        };
        UniformUploadBatch.Block block = new UniformUploadBatch.Block() {
            public int getSize() { return 80; }
            public UniformUploadBatch.Destination getUniformBuffer() { return null; }
            public void update(long pointer) {
                if (pointer != 0x1080L) throw new AssertionError("Unexpected ptr " + pointer);
                updates[0]++;
            }
        };
        IntBuffer offsets = IntBuffer.allocate(1);
        UniformUploadBatch.update(List.of(block), global, offsets, 64);
        check(offsets.get(0) == 128 && used[0] == 256 && capacityChecks[0] == 128 && updates[0] == 1,
                "single-block global UniformUploadBatch fast path exact");

        // Single-block own-buffer path
        final long[] ownUsed = {64L};
        final int[] ownChecks = {0};
        UniformUploadBatch.Destination own = new UniformUploadBatch.Destination() {
            public long getUsedBytes() { return ownUsed[0]; }
            public void checkCapacity(int bytes) { ownChecks[0] = bytes; }
            public long getPointer() { return 0x2000L; }
            public void updateOffset(int bytes) { ownUsed[0] += bytes; }
        };
        UniformUploadBatch.Block ownBlock = new UniformUploadBatch.Block() {
            public int getSize() { return 16; }
            public UniformUploadBatch.Destination getUniformBuffer() { return own; }
            public void update(long pointer) { throw new AssertionError("own block must not call update"); }
        };
        UniformUploadBatch.update(List.of(ownBlock), global, offsets, 64);
        check(offsets.get(0) == 64 && ownChecks[0] == 64 && capacityChecks[0] == 0,
                "single-block own-buffer UniformUploadBatch fast path exact");
    }

    private static void testPipelineStateHashCodeAndDisabledCanonicalization() {
        PipelineState a = new PipelineState(11, 22, 33, 44, 55, 15, null);
        PipelineState b = new PipelineState(11, 22, 33, 44, 55, 15, null);
        PipelineState c = new PipelineState(12, 22, 33, 44, 55, 15, null);
        int expectedHash = Objects.hash(22, 33, 44, 55, 11, 15, null);
        check(a.hashCode() == expectedHash, "precomputed PipelineState.hashCode matches Objects.hash bit-for-bit");
        check(a.equals(b) && a.hashCode() == b.hashCode(), "equal PipelineStates have equal hashCode");
        check(!a.equals(c), "different PipelineStates are not equal");

        // Disabled blend/stencil/logicOp canonicalize to 0
        boolean prevBlend = PipelineState.blendInfo.enabled;
        boolean prevStencil = VRenderSystem.stencilTest;
        boolean prevLogic = VRenderSystem.logicOp;
        try {
            PipelineState.blendInfo.enabled = false;
            check(PipelineState.getBlendState() == 0, "disabled blend canonicalizes to 0");
            PipelineState.blendInfo.enabled = true;
            check(PipelineState.BlendState.enable(PipelineState.getBlendState()), "enabled blend sets ENABLE_BIT");

            VRenderSystem.stencilTest = false;
            check(PipelineState.getStencilState() == 0, "disabled stencil canonicalizes to 0");

            VRenderSystem.logicOp = false;
            check(PipelineState.getLogicOpState() == 0, "disabled logicOp canonicalizes to 0");
        } finally {
            PipelineState.blendInfo.enabled = prevBlend;
            VRenderSystem.stencilTest = prevStencil;
            VRenderSystem.logicOp = prevLogic;
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("Check failed: " + label);
        }
        checks++;
    }
}
