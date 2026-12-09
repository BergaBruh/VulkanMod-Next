package net.vulkanmod.compat.sable.flywheel;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Frame-in-flight safe ring of GPU storage buffers.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>When {@code contentVersion} is unchanged, the current active buffer is reused with zero
 *       allocation and zero host writes, while still marking it in-flight for the current frame.</li>
 *   <li>A buffer is overwritten in place via {@link MemoryManager#MapAndCopy} ONLY when its
 *       per-frame fence bitmask ({@code inFlightMask}) is zero — proven idle by Vulkan frame fences
 *       via {@link MemoryManager#addFrameOp}.</li>
 *   <li>If the slot for the current frame is still in flight (e.g. a second mutation in the same
 *       frame, or a previously static buffer mutating while the prior frame is still executing),
 *       another idle slot is used or the old buffer is safely retired via {@code freeBuffer()} and
 *       replaced with a fresh allocation.</li>
 *   <li>Closing detaches every live buffer once and retires it, making double-free impossible.</li>
 * </ul>
 */
final class FrameStorageRing<B> {
    private static final int SHRINK_THRESHOLD_BYTES = 64 * 1024;
    private static final int MIN_GROWTH_BYTES = 256;
    private static final int MAX_TRACKED_FRAMES = 31;

    @FunctionalInterface
    interface Writer {
        /** Writes {@code usedBytes} starting at {@code dstAddress} (valid for {@code capacityBytes}). */
        void write(long dstAddress, int usedBytes, int capacityBytes);
    }

    interface BufferOps<B> {
        int currentFrame();

        int framesNum();

        long maxBufferSize();

        boolean supportsInPlaceWrite();

        B allocateAndWrite(int capacityBytes, int usedBytes, Writer writer);

        void writeInPlace(B buffer, int usedBytes, int capacityBytes, Writer writer);

        void scheduleFrameOp(Runnable op);

        void retire(B buffer);
    }

    private final BufferOps<B> ops;
    private final int minBufferBytes;
    private Slot<B>[] slots;
    private Slot<B> activeSlot;
    private long activeVersion = Long.MIN_VALUE;
    private boolean everUploaded;

    FrameStorageRing(BufferOps<B> ops, int minBufferBytes) {
        if (minBufferBytes <= 0) {
            throw new IllegalArgumentException("minBufferBytes must be positive: " + minBufferBytes);
        }
        this.ops = ops;
        this.minBufferBytes = minBufferBytes;
    }

    static FrameStorageRing<StorageBuffer> createVulkan(String label, int minBufferBytes) {
        return new FrameStorageRing<>(new VulkanStorageOps(label), minBufferBytes);
    }

    /**
     * Returns the buffer holding {@code contentVersion}, uploading only when {@code contentVersion}
     * differs from the currently active buffer, and marks the returned buffer in-flight for the
     * current Vulkan frame.
     */
    B acquire(long contentVersion, int usedBytes, Writer writer) {
        if (usedBytes < 0) {
            throw new IllegalArgumentException("Negative upload size: " + usedBytes);
        }
        int frame = ops.currentFrame();
        int framesNum = Math.max(1, ops.framesNum());
        ensureSlotArray(framesNum);

        if (activeSlot != null && activeSlot.buffer != null && activeVersion == contentVersion) {
            markInFlight(activeSlot, frame);
            return activeSlot.buffer;
        }

        int uploadSize = Math.max(usedBytes, minBufferBytes);
        int targetIdx = (frame >= 0 && frame < slots.length) ? frame : 0;

        if (ops.supportsInPlaceWrite()) {
            Slot<B> preferred = slots[targetIdx];
            if (canReuseInPlace(preferred, uploadSize)) {
                ops.writeInPlace(preferred.buffer, usedBytes, preferred.capacity, writer);
                activeSlot = preferred;
                activeVersion = contentVersion;
                markInFlight(preferred, frame);
                return preferred.buffer;
            }
            for (int i = 0; i < slots.length; i++) {
                if (i == targetIdx) continue;
                Slot<B> candidate = slots[i];
                if (canReuseInPlace(candidate, uploadSize)) {
                    ops.writeInPlace(candidate.buffer, usedBytes, candidate.capacity, writer);
                    activeSlot = candidate;
                    activeVersion = contentVersion;
                    markInFlight(candidate, frame);
                    return candidate.buffer;
                }
            }
        }

        int allocCapacity = computeAllocationCapacity(uploadSize);
        B newBuffer = ops.allocateAndWrite(allocCapacity, usedBytes, writer);

        Slot<B> replaced = slots[targetIdx];
        Slot<B> fresh = new Slot<>(newBuffer, allocCapacity);
        slots[targetIdx] = fresh;
        activeSlot = fresh;
        activeVersion = contentVersion;
        everUploaded = true;
        markInFlight(fresh, frame);

        if (replaced != null && replaced.buffer != null) {
            B toRetire = replaced.buffer;
            replaced.buffer = null;
            ops.retire(toRetire);
        }
        return newBuffer;
    }

    /** Returns the currently active buffer without uploading, or {@code null} if none is uploaded. */
    B activeBuffer() {
        return activeSlot == null ? null : activeSlot.buffer;
    }

    long activeVersion() {
        return activeSlot == null || activeSlot.buffer == null ? Long.MIN_VALUE : activeVersion;
    }

    boolean hasActiveBuffer() {
        return activeSlot != null && activeSlot.buffer != null;
    }

    /** Invalidates the cached version so the next {@link #acquire} must upload, without freeing slots. */
    void invalidateVersion() {
        activeVersion = Long.MIN_VALUE;
    }

    /** Detaches and retires every live buffer in this ring. Idempotent and safe to call repeatedly. */
    void releaseAll() {
        Slot<B>[] toClear = slots;
        slots = null;
        activeSlot = null;
        activeVersion = Long.MIN_VALUE;
        everUploaded = false;
        if (toClear == null) {
            return;
        }
        for (int i = 0; i < toClear.length; i++) {
            Slot<B> slot = toClear[i];
            toClear[i] = null;
            if (slot != null && slot.buffer != null) {
                B buf = slot.buffer;
                slot.buffer = null;
                ops.retire(buf);
            }
        }
    }

    /**
     * Detaches every live buffer so the caller can retire them outside a lock (e.g. from
     * {@link VulkanInstancer#close()}).
     */
    Object[] detachAllForRetirement() {
        Slot<B>[] toClear = slots;
        slots = null;
        activeSlot = null;
        activeVersion = Long.MIN_VALUE;
        everUploaded = false;
        if (toClear == null) {
            return null;
        }
        Object[] detached = null;
        int count = 0;
        for (int i = 0; i < toClear.length; i++) {
            Slot<B> slot = toClear[i];
            toClear[i] = null;
            if (slot != null && slot.buffer != null) {
                if (detached == null) {
                    detached = new Object[toClear.length];
                }
                detached[count++] = slot.buffer;
                slot.buffer = null;
            }
        }
        return detached;
    }

    @SuppressWarnings("unchecked")
    void retireDetached(Object[] detached) {
        if (detached == null) {
            return;
        }
        for (Object item : detached) {
            if (item != null) {
                ops.retire((B) item);
            }
        }
    }

    private boolean canReuseInPlace(Slot<B> slot, int uploadSize) {
        if (slot == null || slot.buffer == null || !slot.isIdle()) {
            return false;
        }
        if (slot.capacity < uploadSize) {
            return false;
        }
        return !shouldShrink(slot.capacity, uploadSize);
    }

    private static boolean shouldShrink(int capacity, int required) {
        return capacity > SHRINK_THRESHOLD_BYTES && (long) capacity > (long) required * 4L;
    }

    private int computeAllocationCapacity(int uploadSize) {
        if (!everUploaded) {
            // Static buffers allocate exact size on first upload so stationary geometry wastes no VRAM.
            return uploadSize;
        }
        long maxAllowed = Math.min(Integer.MAX_VALUE, ops.maxBufferSize());
        if (uploadSize >= maxAllowed) {
            return uploadSize;
        }
        long desired = Math.max(MIN_GROWTH_BYTES, (long) uploadSize + (uploadSize >>> 1));
        desired = (desired + 63L) & ~63L;
        if (desired > maxAllowed) {
            desired = maxAllowed;
        }
        return (int) Math.max(uploadSize, desired);
    }

    @SuppressWarnings("unchecked")
    private void ensureSlotArray(int framesNum) {
        if (slots == null) {
            slots = new Slot[framesNum];
            return;
        }
        if (slots.length == framesNum) {
            return;
        }
        Slot<B>[] resized = Arrays.copyOf(slots, framesNum);
        for (int i = framesNum; i < slots.length; i++) {
            Slot<B> dropped = slots[i];
            if (dropped != null) {
                if (dropped == activeSlot) {
                    activeSlot = null;
                    activeVersion = Long.MIN_VALUE;
                }
                if (dropped.buffer != null) {
                    B toRetire = dropped.buffer;
                    dropped.buffer = null;
                    ops.retire(toRetire);
                }
            }
        }
        slots = resized;
    }

    private void markInFlight(Slot<B> slot, int frame) {
        if (frame < 0 || frame >= MAX_TRACKED_FRAMES) {
            // Conservative fallback: never reuse in-place if frame index is outside bitmask range.
            slot.markUnboundedInFlight();
            return;
        }
        if (slot.markFrameInFlight(frame)) {
            ops.scheduleFrameOp(slot.clearOp(frame));
        }
    }

    private static final class Slot<B> {
        private static final int UNBOUNDED_BIT = 1 << MAX_TRACKED_FRAMES;

        B buffer;
        final int capacity;
        private final AtomicInteger inFlightMask = new AtomicInteger();
        private Runnable[] clearOps;

        Slot(B buffer, int capacity) {
            this.buffer = buffer;
            this.capacity = capacity;
        }

        boolean isIdle() {
            return inFlightMask.get() == 0;
        }

        void markUnboundedInFlight() {
            inFlightMask.getAndUpdate(mask -> mask | UNBOUNDED_BIT);
        }

        /** Sets bit {@code frame} and returns {@code true} iff it transitioned from 0 to 1. */
        boolean markFrameInFlight(int frame) {
            int bit = 1 << frame;
            int prev = inFlightMask.getAndUpdate(mask -> mask | bit);
            return (prev & bit) == 0;
        }

        Runnable clearOp(int frame) {
            if (clearOps == null || frame >= clearOps.length) {
                clearOps = clearOps == null ? new Runnable[frame + 1] : Arrays.copyOf(clearOps, frame + 1);
            }
            Runnable op = clearOps[frame];
            if (op == null) {
                int bit = 1 << frame;
                op = () -> inFlightMask.getAndUpdate(mask -> mask & ~bit);
                clearOps[frame] = op;
            }
            return op;
        }
    }

    private static final class VulkanStorageOps implements BufferOps<StorageBuffer> {
        private final String label;

        private VulkanStorageOps(String label) {
            this.label = label;
        }

        @Override
        public int currentFrame() {
            return Renderer.getCurrentFrame();
        }

        @Override
        public int framesNum() {
            return Renderer.getFramesNum();
        }

        @Override
        public long maxBufferSize() {
            if (DeviceManager.deviceProperties == null) {
                return Integer.MAX_VALUE;
            }
            return Integer.toUnsignedLong(DeviceManager.deviceProperties.limits().maxStorageBufferRange());
        }

        @Override
        public boolean supportsInPlaceWrite() {
            return true;
        }

        @Override
        public StorageBuffer allocateAndWrite(int capacityBytes, int usedBytes, Writer writer) {
            ByteBuffer staging = MemoryUtil.memAlloc(capacityBytes);
            try {
                long addr = MemoryUtil.memAddress(staging);
                writer.write(addr, usedBytes, capacityBytes);
                if (usedBytes < capacityBytes) {
                    MemoryUtil.memSet(addr + usedBytes, 0, capacityBytes - usedBytes);
                }
                staging.position(0).limit(capacityBytes);
                return new StorageBuffer(staging);
            } finally {
                MemoryUtil.memFree(staging);
            }
        }

        @Override
        public void writeInPlace(StorageBuffer buffer, int usedBytes, int capacityBytes, Writer writer) {
            // StorageBuffer is HOST_VISIBLE | HOST_COHERENT and stays persistently mapped by VMA.
            // VMA ref-counts vmaMapMemory/vmaUnmapMemory; MapAndCopy returns the existing mapped pointer
            // in O(1) without allocating native staging buffers or VMA blocks.
            MemoryManager.MapAndCopy(buffer.getAllocation(), ptr -> {
                long dst = ptr.get(0);
                writer.write(dst, usedBytes, capacityBytes);
            });
        }

        @Override
        public void scheduleFrameOp(Runnable op) {
            MemoryManager memoryManager = MemoryManager.getInstance();
            if (memoryManager != null) {
                memoryManager.addFrameOp(op);
            }
        }

        @Override
        public void retire(StorageBuffer buffer) {
            if (buffer == null) {
                return;
            }
            try {
                if (MemoryManager.getInstance() != null) {
                    buffer.freeBuffer();
                }
            } catch (RuntimeException e) {
                Initializer.LOGGER.error(
                        "Failed to release the Flywheel {}; leaking it instead of crashing the render loop",
                        label, e);
            }
        }
    }
}
