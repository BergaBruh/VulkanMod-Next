package net.vulkanmod.vulkan.memory;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.system.libc.LibCString.nmemcpy;
import static org.lwjgl.vulkan.VK10.*;

public class StagingBuffer extends Buffer {
    public static final int MAX_AUTO_GROW_SIZE = 256 * 1024 * 1024;

    private long frameUploadedBytes;

    public StagingBuffer(int bufferSize) {
        super(VK_BUFFER_USAGE_TRANSFER_SRC_BIT, MemoryTypes.HOST_MEM);
        this.usedBytes = 0;
        this.offset = 0;
        this.frameUploadedBytes = 0L;

        this.createBuffer(bufferSize);
    }

    protected StagingBuffer() {
        super(VK_BUFFER_USAGE_TRANSFER_SRC_BIT, null);
        this.usedBytes = 0;
        this.offset = 0;
        this.frameUploadedBytes = 0L;
    }

    public static int computeNextBufferSize(int currentBufferSize, int requiredSize) {
        if (requiredSize < 0) {
            throw new IllegalArgumentException("Required staging buffer size must be non-negative: " + requiredSize);
        }

        long base = Math.max(Math.max((long) currentBufferSize, (long) requiredSize), 1L);
        long doubled = base * 2L;
        long capped = Math.min(doubled, MAX_AUTO_GROW_SIZE);
        long nextSize = Math.max(capped, requiredSize);
        return (int) Math.min(nextSize, Integer.MAX_VALUE);
    }

    public static long alignUp(long value, int alignment) {
        if (alignment <= 1) {
            return value;
        }

        long remainder = value % alignment;
        return remainder != 0L ? value + (alignment - remainder) : value;
    }

    @Override
    public void reset() {
        super.reset();
        this.offset = 0;
        this.frameUploadedBytes = 0L;
    }

    public long getFrameUploadedBytes() {
        return this.frameUploadedBytes;
    }

    public void copyBuffer(int size, ByteBuffer byteBuffer) {
        copyBuffer(size, MemoryUtil.memAddress(byteBuffer));
    }

    public void copyBuffer(int size, long srcAddress) {
        if (size < 0) {
            throw new IllegalArgumentException("Staging copy size must be non-negative: " + size);
        }
        if (size == 0) {
            this.offset = this.usedBytes;
            return;
        }

        ensureCapacity(size);

        nmemcpy(this.data.get(0) + (long) this.usedBytes, srcAddress, size);

        this.offset = this.usedBytes;
        this.usedBytes += size;
        this.frameUploadedBytes += size;

        if (net.vulkanmod.compat.observer.CompatProfiler.ENABLED) {
            net.vulkanmod.compat.observer.CompatProfiler.bufferUploadBytes += size;
        }
    }

    public void copyStrided(long srcAddress, int rowBytes, long srcRowStride, int rowCount) {
        if (rowBytes < 0 || rowCount < 0) {
            throw new IllegalArgumentException("Staging strided copy dimensions must be non-negative: rowBytes=" + rowBytes + ", rowCount=" + rowCount);
        }
        if (rowCount > 1 && srcRowStride < rowBytes) {
            throw new IllegalArgumentException("Staging strided copy row stride is smaller than rowBytes: stride=" + srcRowStride + ", rowBytes=" + rowBytes);
        }

        long totalBytes = (long) rowBytes * rowCount;
        if (totalBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Staging strided copy exceeds maximum buffer size: " + totalBytes);
        }
        if (totalBytes == 0L) {
            this.offset = this.usedBytes;
            return;
        }

        int size = (int) totalBytes;
        ensureCapacity(size);

        long dstBase = this.data.get(0) + (long) this.usedBytes;
        if (rowCount == 1 || srcRowStride == rowBytes) {
            nmemcpy(dstBase, srcAddress, size);
        } else {
            for (int row = 0; row < rowCount; row++) {
                nmemcpy(dstBase + (long) row * rowBytes, srcAddress + (long) row * srcRowStride, rowBytes);
            }
        }

        this.offset = this.usedBytes;
        this.usedBytes += size;
        this.frameUploadedBytes += size;

        if (net.vulkanmod.compat.observer.CompatProfiler.ENABLED) {
            net.vulkanmod.compat.observer.CompatProfiler.bufferUploadBytes += size;
        }
    }

    public void align(int alignment) {
        if (alignment <= 1) {
            return;
        }

        long alignedValue = alignUp(this.usedBytes, alignment);

        if (alignedValue > this.bufferSize) {
            resizeBuffer(computeNextBufferSize(this.bufferSize, alignment));
            return;
        }

        this.usedBytes = (int) alignedValue;
    }

    private void ensureCapacity(int size) {
        if (size > this.bufferSize - this.usedBytes) {
            resizeBuffer(computeNextBufferSize(this.bufferSize, size));
        }
    }

    protected void replaceBackingBuffer(int newSize) {
        MemoryManager.getInstance().addToFreeable(this);
        this.createBuffer(newSize);
    }

    private void resizeBuffer(int newSize) {
        replaceBackingBuffer(newSize);
        this.usedBytes = 0;
        this.offset = 0;

        if (net.vulkanmod.compat.RuntimeOptions.diagnosticsEnabled()) {
            net.vulkanmod.Initializer.LOGGER.info("Resized staging buffer to {}", newSize);
        }
    }
}
