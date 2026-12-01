package net.vulkanmod.vulkan.memory;

import net.vulkanmod.vulkan.texture.SubTextureUploadSlice;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public final class StagingSubTextureUploadSmokeTest {
    private static int checks;

    private static final class NativeMemoryStagingBuffer extends StagingBuffer {
        private final List<ByteBuffer> allocations = new ArrayList<>();
        private int resizeCount;

        NativeMemoryStagingBuffer(int initialSize) {
            super();
            allocateBacking(initialSize);
        }

        private void allocateBacking(int size) {
            ByteBuffer backing = MemoryUtil.memAlloc(size);
            allocations.add(backing);
            this.bufferSize = size;
            this.data = MemoryUtil.memAllocPointer(1);
            this.data.put(0, MemoryUtil.memAddress(backing));
        }

        @Override
        protected void replaceBackingBuffer(int newSize) {
            resizeCount++;
            if (this.data != null) {
                MemoryUtil.memFree(this.data);
                this.data = null;
            }
            allocateBacking(newSize);
        }

        ByteBuffer currentBacking() {
            return allocations.get(allocations.size() - 1);
        }

        void close() {
            if (this.data != null) {
                MemoryUtil.memFree(this.data);
                this.data = null;
            }
            for (ByteBuffer buf : allocations) {
                MemoryUtil.memFree(buf);
            }
            allocations.clear();
        }
    }

    public static void main(String[] args) {
        testStagingBufferGrowthAndCap();
        testStagingBufferAlignUp();
        testSubTextureSliceSubRegion();
        testSubTextureSliceFullAndEdgeCases();
        testRealNativeCopyStridedAndRollover();
        System.out.println("StagingSubTextureUploadSmokeTest passed (" + checks + " checks)");
    }

    private static void testStagingBufferGrowthAndCap() {
        int size = 30 * 1024 * 1024;
        size = StagingBuffer.computeNextBufferSize(size, 16 * 1024 * 1024);
        check(size == 60 * 1024 * 1024, "30MB -> 60MB growth");

        size = StagingBuffer.computeNextBufferSize(size, 16 * 1024 * 1024);
        check(size == 120 * 1024 * 1024, "60MB -> 120MB growth");

        size = StagingBuffer.computeNextBufferSize(size, 16 * 1024 * 1024);
        check(size == 240 * 1024 * 1024, "120MB -> 240MB growth");

        size = StagingBuffer.computeNextBufferSize(size, 16 * 1024 * 1024);
        check(size == StagingBuffer.MAX_AUTO_GROW_SIZE, "240MB caps at 256MB");

        // Repeated rollovers at cap must stay capped and never overflow signed int.
        for (int i = 0; i < 64; i++) {
            size = StagingBuffer.computeNextBufferSize(size, 16 * 1024 * 1024);
            check(size == StagingBuffer.MAX_AUTO_GROW_SIZE, "rollover stays at 256MB cap");
        }

        // Single huge upload > MAX_AUTO_GROW_SIZE is still accommodated without overflow.
        int huge = 300 * 1024 * 1024;
        check(StagingBuffer.computeNextBufferSize(30 * 1024 * 1024, huge) == huge,
                "single upload larger than auto-grow cap fits exactly");

        // Extreme values near Integer.MAX_VALUE never go negative.
        int nearMax = StagingBuffer.computeNextBufferSize(Integer.MAX_VALUE - 1024, 16 * 1024 * 1024);
        check(nearMax == StagingBuffer.MAX_AUTO_GROW_SIZE && nearMax > 0,
                "near-MAX_VALUE currentBufferSize does not overflow");

        int exactMax = StagingBuffer.computeNextBufferSize(30 * 1024 * 1024, Integer.MAX_VALUE);
        check(exactMax == Integer.MAX_VALUE, "MAX_VALUE requiredSize stays positive");

        boolean rejectedNegative = false;
        try {
            StagingBuffer.computeNextBufferSize(30 * 1024 * 1024, -1);
        } catch (IllegalArgumentException expected) {
            rejectedNegative = true;
        }
        check(rejectedNegative, "negative requiredSize rejected");
    }

    private static void testStagingBufferAlignUp() {
        check(StagingBuffer.alignUp(0L, 4) == 0L, "align 0 to 4");
        check(StagingBuffer.alignUp(1L, 4) == 4L, "align 1 to 4");
        check(StagingBuffer.alignUp(4L, 4) == 4L, "align 4 to 4");
        check(StagingBuffer.alignUp(5L, 4) == 8L, "align 5 to 4");
        check(StagingBuffer.alignUp(13L, 1) == 13L, "align to 1 is no-op");
        check(StagingBuffer.alignUp(13L, 0) == 13L, "align to 0 is no-op");
        check(StagingBuffer.alignUp((long) Integer.MAX_VALUE, 4) == (long) Integer.MAX_VALUE + 1L,
                "alignUp uses long arithmetic without int overflow");
    }

    private static void testSubTextureSliceSubRegion() {
        // Simulates BloodStainAtlas (2048x2048 RGBA = 16 MiB) uploading one 32x32 blood stain tile.
        int atlasWidth = 2048;
        int atlasHeight = 2048;
        int formatSize = 4;
        int availableBytes = atlasWidth * atlasHeight * formatSize;

        SubTextureUploadSlice slice = SubTextureUploadSlice.resolve(
                32, 32, 128, 640, atlasWidth, formatSize, availableBytes
        );
        check(slice != null, "valid sub-region slice is non-null");
        check(slice.packSubRegion(), "sub-region packs tightly");
        check(slice.srcByteOffset() == ((128L * atlasWidth + 640L) * formatSize), "exact srcByteOffset");
        check(slice.rowBytes() == 32 * formatSize, "exact rowBytes");
        check(slice.srcRowStride() == (long) atlasWidth * formatSize, "exact srcRowStride");
        check(slice.rowCount() == 32, "exact rowCount");
        check(slice.uploadBytes() == 32L * 32L * formatSize, "uploads 4 KiB instead of 16 MiB");
        check(slice.bufferRowLength() == 32, "tightly packed bufferRowLength equals width");

        // Bottom-right corner of the atlas must still pass bounds checks exactly.
        SubTextureUploadSlice corner = SubTextureUploadSlice.resolve(
                32, 32, atlasHeight - 32, atlasWidth - 32, atlasWidth, formatSize, availableBytes
        );
        check(corner != null && corner.packSubRegion(), "bottom-right corner tile packs cleanly");
        check(corner.srcByteOffset() + (31L * corner.srcRowStride()) + corner.rowBytes() == availableBytes,
                "bottom-right corner ends exactly at buffer end");
    }

    private static void testSubTextureSliceFullAndEdgeCases() {
        // unpackRowLength == 0 (createWhiteTexture / GlRenderbuffer) means tightly packed width.
        SubTextureUploadSlice tight = SubTextureUploadSlice.resolve(1, 1, 0, 0, 0, 4, 4);
        check(tight != null && tight.packSubRegion() && tight.uploadBytes() == 4L
                && tight.srcRowStride() == 4L && tight.bufferRowLength() == 1,
                "unpackRowLength=0 resolves to tightly packed width");

        // Empty extent returns null (no-op).
        check(SubTextureUploadSlice.resolve(0, 16, 0, 0, 16, 4, 1024) == null, "zero width is no-op");
        check(SubTextureUploadSlice.resolve(16, 0, 0, 0, 16, 4, 1024) == null, "zero height is no-op");

        // Unknown formatSize (0) falls back safely instead of dropping upload.
        SubTextureUploadSlice unknownFmt = SubTextureUploadSlice.resolve(16, 16, 0, 0, 16, 0, 1024);
        check(unknownFmt != null && !unknownFmt.packSubRegion() && unknownFmt.uploadBytes() == 1024L,
                "formatSize=0 falls back to legacy full-buffer upload");

        // Out-of-bounds skip falls back safely without crashing with negative/OOB memcpy.
        SubTextureUploadSlice oob = SubTextureUploadSlice.resolve(32, 32, 1000, 0, 32, 4, 4096);
        check(oob != null && !oob.packSubRegion(), "out-of-bounds slice falls back safely");
    }

    private static void testRealNativeCopyStridedAndRollover() {
        // 16x16 RGBA atlas where pixel (x, y) stores (x, y, x^y, 0xFF).
        int atlasW = 16;
        int atlasH = 16;
        int bpp = 4;
        ByteBuffer atlas = MemoryUtil.memAlloc(atlasW * atlasH * bpp);
        NativeMemoryStagingBuffer staging = new NativeMemoryStagingBuffer(64);
        try {
            for (int y = 0; y < atlasH; y++) {
                for (int x = 0; x < atlasW; x++) {
                    int idx = (y * atlasW + x) * bpp;
                    atlas.put(idx, (byte) x);
                    atlas.put(idx + 1, (byte) y);
                    atlas.put(idx + 2, (byte) (x ^ y));
                    atlas.put(idx + 3, (byte) 0xFF);
                }
            }

            // Extract 4x3 tile at skipPixels=5, skipRows=7 -> 4*3*4 = 48 bytes.
            int tileW = 4, tileH = 3, skipX = 5, skipY = 7;
            SubTextureUploadSlice slice = SubTextureUploadSlice.resolve(
                    tileW, tileH, skipY, skipX, atlasW, bpp, atlas.remaining()
            );
            check(slice != null && slice.packSubRegion() && slice.uploadBytes() == 48L, "4x3 tile slice");

            staging.align(bpp);
            staging.copyStrided(MemoryUtil.memAddress(atlas) + slice.srcByteOffset(),
                    slice.rowBytes(), slice.srcRowStride(), slice.rowCount());
            check(staging.getOffset() == 0L && staging.getUsedBytes() == 48L, "first copy offset=0 used=48");
            check(staging.getFrameUploadedBytes() == 48L, "frameUploadedBytes=48");

            ByteBuffer out = staging.currentBacking();
            for (int row = 0; row < tileH; row++) {
                for (int col = 0; col < tileW; col++) {
                    int outIdx = (row * tileW + col) * bpp;
                    int expectedX = skipX + col;
                    int expectedY = skipY + row;
                    check((out.get(outIdx) & 0xFF) == expectedX
                                    && (out.get(outIdx + 1) & 0xFF) == expectedY
                                    && (out.get(outIdx + 2) & 0xFF) == (expectedX ^ expectedY)
                                    && (out.get(outIdx + 3) & 0xFF) == 0xFF,
                            "packed pixel (" + expectedX + "," + expectedY + ") matches");
                }
            }

            // Trigger rollover via copyStrided (remaining 16 bytes < 48 bytes):
            // must resize to 128 bytes AND reset usedBytes to 0 before writing (so offset=0, usedBytes=48).
            staging.copyStrided(MemoryUtil.memAddress(atlas) + slice.srcByteOffset(),
                    slice.rowBytes(), slice.srcRowStride(), slice.rowCount());
            check(staging.resizeCount == 1, "resized once on overflow");
            check(staging.getBufferSize() == 128, "resized 64 -> 128");
            check(staging.getOffset() == 0L, "post-rollover offset reset to 0");
            check(staging.getUsedBytes() == 48L, "post-rollover usedBytes is 48 (not 96)");
            check(staging.getFrameUploadedBytes() == 96L, "frameUploadedBytes stays monotonic across resize");

            // Fill near end (128 - 48 = 80 left), write 79 bytes -> usedBytes = 127, then align(4) -> 128 fits.
            ByteBuffer pad79 = MemoryUtil.memAlloc(79);
            try {
                staging.copyBuffer(79, pad79);
                check(staging.getUsedBytes() == 127L, "usedBytes=127");
                staging.align(4);
                check(staging.getUsedBytes() == 128L && staging.resizeCount == 1, "align 127->128 fits without resize");

                // Copy 128 bytes -> triggers resize 128 -> 256 (usedBytes=128), then 127 bytes -> usedBytes=255.
                // Aligning to 12 requires 264 > 256, triggering resize to 512 and resetting usedBytes to 0.
                ByteBuffer pad128 = MemoryUtil.memAlloc(128);
                try {
                    staging.copyBuffer(128, pad128);
                    check(staging.resizeCount == 2 && staging.getBufferSize() == 256 && staging.getUsedBytes() == 128L,
                            "resized to 256 with 128 used");
                    staging.copyBuffer(127, pad128);
                    check(staging.resizeCount == 2 && staging.getUsedBytes() == 255L, "usedBytes=255 without resize");
                    staging.align(12);
                    check(staging.resizeCount == 3 && staging.getUsedBytes() == 0L && staging.getBufferSize() == 512,
                            "align overflow resizes and resets usedBytes to 0");
                } finally {
                    MemoryUtil.memFree(pad128);
                }
            } finally {
                MemoryUtil.memFree(pad79);
            }

            // Frame reset clears both usedBytes and frameUploadedBytes.
            staging.reset();
            check(staging.getUsedBytes() == 0L && staging.getFrameUploadedBytes() == 0L, "reset clears frame counters");
        } finally {
            staging.close();
            MemoryUtil.memFree(atlas);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("Check failed: " + label);
        }
        checks++;
    }
}
