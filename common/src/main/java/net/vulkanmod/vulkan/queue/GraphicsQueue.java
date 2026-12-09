package net.vulkanmod.vulkan.queue;

import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;

import java.util.Arrays;

import static org.lwjgl.vulkan.VK10.*;

public class GraphicsQueue extends Queue {
    public static GraphicsQueue INSTANCE;

    public static final int IMAGE_COPY_BATCH_CAPACITY = 1024;

    private static CommandPool.CommandBuffer currentCmdBuffer;

    private long pendingCopyBufferId;
    private VulkanImage pendingCopyImage;
    private int pendingCopyCount;
    private final int[] pendingMipLevel = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingWidth = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingHeight = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingXOffset = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingYOffset = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final long[] pendingBufferOffset = new long[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingBufferRowLength = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final int[] pendingBufferImageHeight = new int[IMAGE_COPY_BATCH_CAPACITY];
    private final RegionOverlapIndex overlapIndex = new RegionOverlapIndex(IMAGE_COPY_BATCH_CAPACITY);

    private VkBufferImageCopy.Buffer copyRegions;

    private VulkanImage[] recordedImages = new VulkanImage[8];
    private int recordedImageCount;

    public GraphicsQueue(MemoryStack stack, int familyIndex) {
        super(stack, familyIndex);
    }

    public boolean isRecording() {
        return currentCmdBuffer != null;
    }

    public void startRecording() {
        clearPendingImageCopies();
        clearRecordedImages();
        currentCmdBuffer = beginCommands();
    }

    public void queueBufferToImageCopy(long bufferId, VulkanImage image, int mipLevel,
                                         int width, int height, int xOffset, int yOffset,
                                         long bufferOffset, int bufferRowLength, int bufferImageHeight) {
        if (currentCmdBuffer == null || image == null) {
            return;
        }

        if (pendingCopyCount > 0 && (pendingCopyBufferId != bufferId
                || pendingCopyImage != image
                || pendingCopyCount >= IMAGE_COPY_BATCH_CAPACITY
                || overlapIndex.overlaps(mipLevel, xOffset, yOffset, width, height,
                        pendingMipLevel, pendingXOffset, pendingYOffset, pendingWidth, pendingHeight))) {
            flushPendingImageCopies();
        }

        int index = pendingCopyCount++;
        pendingCopyBufferId = bufferId;
        pendingCopyImage = image;
        pendingMipLevel[index] = mipLevel;
        pendingWidth[index] = width;
        pendingHeight[index] = height;
        pendingXOffset[index] = xOffset;
        pendingYOffset[index] = yOffset;
        pendingBufferOffset[index] = bufferOffset;
        pendingBufferRowLength[index] = bufferRowLength;
        pendingBufferImageHeight[index] = bufferImageHeight;
        overlapIndex.record(index, mipLevel, xOffset, yOffset, width, height);
        trackRecordedImage(image);
    }

    public void flushPendingImageCopies(VulkanImage image) {
        if (pendingCopyCount > 0 && pendingCopyImage == image) {
            flushPendingImageCopies();
        }
    }

    public void flushPendingImageCopies() {
        int count = pendingCopyCount;
        if (count == 0) {
            return;
        }

        long bufferId = pendingCopyBufferId;
        VulkanImage image = pendingCopyImage;
        CommandPool.CommandBuffer cmd = currentCmdBuffer;
        clearPendingImageCopies();

        if (cmd == null || image == null) {
            return;
        }

        VkBufferImageCopy.Buffer regions = this.copyRegions;
        if (regions == null) {
            regions = VkBufferImageCopy.calloc(IMAGE_COPY_BATCH_CAPACITY);
            this.copyRegions = regions;
        }

        regions.clear();
        regions.limit(count);
        for (int i = 0; i < count; i++) {
            VkBufferImageCopy region = regions.get(i);
            region.bufferOffset(pendingBufferOffset[i]);
            region.bufferRowLength(pendingBufferRowLength[i]);
            region.bufferImageHeight(pendingBufferImageHeight[i]);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
            region.imageSubresource().mipLevel(pendingMipLevel[i]);
            region.imageSubresource().baseArrayLayer(0);
            region.imageSubresource().layerCount(1);
            region.imageOffset().set(pendingXOffset[i], pendingYOffset[i], 0);
            region.imageExtent().set(pendingWidth[i], pendingHeight[i], 1);
        }

        ImageUtil.copyBufferToImageCmd(cmd.getHandle(), bufferId, image, regions);
    }

    private void clearPendingImageCopies() {
        pendingCopyCount = 0;
        pendingCopyBufferId = 0L;
        pendingCopyImage = null;
        overlapIndex.clear();
    }

    private void trackRecordedImage(VulkanImage image) {
        for (int i = 0; i < recordedImageCount; i++) {
            if (recordedImages[i] == image) {
                return;
            }
        }
        if (recordedImageCount == recordedImages.length) {
            recordedImages = Arrays.copyOf(recordedImages, recordedImages.length * 2);
        }
        recordedImages[recordedImageCount++] = image;
    }

    private void clearRecordedImages() {
        if (recordedImageCount > 0) {
            Arrays.fill(recordedImages, 0, recordedImageCount, null);
            recordedImageCount = 0;
        }
    }

    private void transitionRecordedImagesToReadOnly(CommandPool.CommandBuffer cmd) {
        int count = recordedImageCount;
        if (count == 0) {
            return;
        }
        try {
            for (int i = 0; i < count; i++) {
                VulkanImage image = recordedImages[i];
                recordedImages[i] = null;
                if (image != null
                        && image.getId() != VK_NULL_HANDLE
                        && image.getCurrentLayout() == VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
                        && (image.getUsage() & VK_IMAGE_USAGE_SAMPLED_BIT) != 0) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        image.readOnlyLayout(stack, cmd.getHandle());
                    }
                }
            }
        } finally {
            clearRecordedImages();
        }
    }

    public void endRecordingAndSubmit() {
        flushPendingImageCopies();
        CommandPool.CommandBuffer cmd = currentCmdBuffer;
        if (cmd != null) {
            transitionRecordedImagesToReadOnly(cmd);
            submitCommands(cmd);
            MemoryManager.getInstance().addFrameOp(cmd::reset);
            currentCmdBuffer = null;
        } else {
            clearRecordedImages();
        }
    }

    public CommandPool.CommandBuffer getCommandBuffer() {
        if (currentCmdBuffer != null) {
            return currentCmdBuffer;
        } else {
            return beginCommands();
        }
    }

    public long endIfNeeded(CommandPool.CommandBuffer commandBuffer) {
        if (currentCmdBuffer != null) {
            return VK_NULL_HANDLE;
        } else {
            return submitCommands(commandBuffer);
        }
    }

    @Override
    public void cleanUp() {
        clearPendingImageCopies();
        clearRecordedImages();
        currentCmdBuffer = null;
        if (this.copyRegions != null) {
            this.copyRegions.free();
            this.copyRegions = null;
        }
        super.cleanUp();
    }

    public static final class RegionOverlapIndex {
        private static final int MIP_BUCKETS = 17;
        private static final int OCCUPANCY_WORDS = 64;
        private static final int OCCUPANCY_MASK = (OCCUPANCY_WORDS << 6) - 1;
        private static final int MAX_INDEXED_TILES = 16;

        private final int[] mipHead = new int[MIP_BUCKETS];
        private final int[] nextInMip;
        private final long[] occupancyBits = new long[OCCUPANCY_WORDS];
        private final boolean[] mipHasLargeRegion = new boolean[MIP_BUCKETS];
        private boolean dirty;

        public RegionOverlapIndex(int capacity) {
            this.nextInMip = new int[capacity];
            Arrays.fill(this.mipHead, -1);
        }

        public void clear() {
            if (!dirty) {
                return;
            }
            Arrays.fill(mipHead, -1);
            Arrays.fill(occupancyBits, 0L);
            Arrays.fill(mipHasLargeRegion, false);
            dirty = false;
        }

        public boolean overlaps(int mipLevel, int xOffset, int yOffset, int width, int height,
                                int[] pMip, int[] pX, int[] pY, int[] pW, int[] pH) {
            int bucket = mipBucket(mipLevel);
            int head = mipHead[bucket];
            if (head < 0) {
                return false;
            }

            if (!mipHasLargeRegion[bucket] && xOffset >= 0 && yOffset >= 0 && width > 0 && height > 0) {
                int shift = tileShift(mipLevel);
                long x1 = (long) xOffset + width;
                long y1 = (long) yOffset + height;
                long tx0 = xOffset >>> shift;
                long tx1 = (x1 - 1L) >>> shift;
                long ty0 = yOffset >>> shift;
                long ty1 = (y1 - 1L) >>> shift;
                long tilesX = tx1 - tx0 + 1L;
                long tilesY = ty1 - ty0 + 1L;
                if (tilesX <= MAX_INDEXED_TILES && tilesY <= MAX_INDEXED_TILES
                        && tilesX * tilesY <= MAX_INDEXED_TILES) {
                    boolean mightOverlap = false;
                    outer:
                    for (long ty = ty0; ty <= ty1; ty++) {
                        for (long tx = tx0; tx <= tx1; tx++) {
                            int bit = tileBit(mipLevel, tx, ty);
                            if ((occupancyBits[bit >>> 6] & (1L << bit)) != 0L) {
                                mightOverlap = true;
                                break outer;
                            }
                        }
                    }
                    if (!mightOverlap) {
                        return false;
                    }
                }
            }

            long x1 = (long) xOffset + width;
            long y1 = (long) yOffset + height;
            for (int i = head; i >= 0; i = nextInMip[i]) {
                if (pMip[i] != mipLevel) {
                    continue;
                }
                long px0 = pX[i];
                long py0 = pY[i];
                if (xOffset < px0 + pW[i] && px0 < x1
                        && yOffset < py0 + pH[i] && py0 < y1) {
                    return true;
                }
            }
            return false;
        }

        public void record(int index, int mipLevel, int xOffset, int yOffset, int width, int height) {
            dirty = true;
            int bucket = mipBucket(mipLevel);
            nextInMip[index] = mipHead[bucket];
            mipHead[bucket] = index;

            if (xOffset >= 0 && yOffset >= 0 && width > 0 && height > 0) {
                int shift = tileShift(mipLevel);
                long x1 = (long) xOffset + width;
                long y1 = (long) yOffset + height;
                long tx0 = xOffset >>> shift;
                long tx1 = (x1 - 1L) >>> shift;
                long ty0 = yOffset >>> shift;
                long ty1 = (y1 - 1L) >>> shift;
                long tilesX = tx1 - tx0 + 1L;
                long tilesY = ty1 - ty0 + 1L;
                if (tilesX <= MAX_INDEXED_TILES && tilesY <= MAX_INDEXED_TILES
                        && tilesX * tilesY <= MAX_INDEXED_TILES) {
                    for (long ty = ty0; ty <= ty1; ty++) {
                        for (long tx = tx0; tx <= tx1; tx++) {
                            int bit = tileBit(mipLevel, tx, ty);
                            occupancyBits[bit >>> 6] |= (1L << bit);
                        }
                    }
                    return;
                }
            }
            mipHasLargeRegion[bucket] = true;
        }

        private static int mipBucket(int mipLevel) {
            return (mipLevel >= 0 && mipLevel < 16) ? mipLevel : 16;
        }

        private static int tileShift(int mipLevel) {
            return (mipLevel >= 0 && mipLevel < 4) ? (4 - mipLevel) : 0;
        }

        private static int tileBit(int mipLevel, long tx, long ty) {
            int h = (int) (tx * 0x9E3779B9L ^ ty * 0x85EBCA6BL ^ (long) mipLevel * 0xC2B2AE35L);
            return (h ^ (h >>> 12)) & OCCUPANCY_MASK;
        }
    }
}
