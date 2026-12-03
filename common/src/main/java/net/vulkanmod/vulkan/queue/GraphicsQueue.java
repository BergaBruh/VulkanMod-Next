package net.vulkanmod.vulkan.queue;

import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;

import static org.lwjgl.vulkan.VK10.*;

public class GraphicsQueue extends Queue {
    public static GraphicsQueue INSTANCE;

    private static final int IMAGE_COPY_BATCH_CAPACITY = 256;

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

    public GraphicsQueue(MemoryStack stack, int familyIndex) {
        super(stack, familyIndex);
    }

    public boolean isRecording() {
        return currentCmdBuffer != null;
    }

    public void startRecording() {
        clearPendingImageCopies();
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
                || overlapsPendingRegion(mipLevel, xOffset, yOffset, width, height))) {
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

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferImageCopy.Buffer regions = VkBufferImageCopy.calloc(count, stack);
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
    }

    private boolean overlapsPendingRegion(int mipLevel, int xOffset, int yOffset, int width, int height) {
        int x1 = xOffset + width;
        int y1 = yOffset + height;
        for (int i = 0; i < pendingCopyCount; i++) {
            if (pendingMipLevel[i] != mipLevel) {
                continue;
            }
            int px0 = pendingXOffset[i];
            int py0 = pendingYOffset[i];
            if (xOffset < px0 + pendingWidth[i] && px0 < x1
                    && yOffset < py0 + pendingHeight[i] && py0 < y1) {
                return true;
            }
        }
        return false;
    }

    private void clearPendingImageCopies() {
        pendingCopyCount = 0;
        pendingCopyBufferId = 0L;
        pendingCopyImage = null;
    }

    public void endRecordingAndSubmit() {
        flushPendingImageCopies();
        submitCommands(currentCmdBuffer);
        MemoryManager.getInstance().addFrameOp(currentCmdBuffer::reset);

        currentCmdBuffer = null;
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

}
