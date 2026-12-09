package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceHandle;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.api.model.Model;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class VulkanInstancer<I extends Instance> implements Instancer<I>, AutoCloseable {
    // ponytail: serialize ownership and frame packing across instancers; split locks if parallel visuals contend.
    static final Object LOCK = new Object();
    private static final ByteBuffer EMPTY_PACKED_BYTES =
            ByteBuffer.allocateDirect(0).asReadOnlyBuffer().order(ByteOrder.nativeOrder());

    private final InstanceType<I> type;
    private final Model model;
    private final int bias;
    private final LifecycleListener listener;
    private final int recordBytes;
    private final int stride;
    private final Map<Handle, I> instances = new LinkedHashMap<>();
    private final DirtyRangeTracker dirtyRanges = new DirtyRangeTracker();
    private ByteBuffer shadowStorage;
    private int visibleCount;
    private boolean repack;
    private boolean hasDirtyHandles;
    private boolean closed;
    private long contentVersion;
    private long packRuns;
    private FrameStorageRing<StorageBuffer> gpuStorage;

    // Intrusive O(1) bookkeeping fields owned by InstancerGroup, guarded by LOCK.
    int liveIndex = -1;
    int activeIndex = -1;
    boolean registeredInLookup;
    boolean inDirtyList;
    boolean inEmptyCandidates;

    VulkanInstancer(InstanceType<I> type, Model model) {
        this(type, model, 0, null);
    }

    VulkanInstancer(InstanceType<I> type, Model model, int bias, LifecycleListener listener) {
        this.type = type;
        this.model = model;
        this.bias = bias;
        this.listener = listener;
        this.recordBytes = type.layout().byteSize();
        this.stride = Math.addExact(recordBytes, 3) & ~3;
    }

    @Override
    public I createInstance() {
        synchronized (LOCK) {
            ensureOpen();
            Handle handle = new Handle(this);
            I instance = type.create(handle);
            if (handle.owner == this) {
                boolean wasEmpty = instances.isEmpty();
                instances.put(handle, instance);
                if (listener != null && (wasEmpty || liveIndex < 0)) {
                    listener.onReactivatedLocked(this);
                }
                if (handle.visible) {
                    boolean wasInvisible = visibleCount == 0;
                    visibleCount++;
                    hasDirtyHandles = true;
                    if (listener != null) {
                        if (wasInvisible) {
                            listener.onBecameVisibleLocked(this);
                        }
                        listener.onDirtyLocked(this);
                    }
                }
            }
            return instance;
        }
    }

    @Override
    public void stealInstance(I instance) {
        if (instance == null || instance.type() != type || !(instance.handle() instanceof Handle handle)) {
            return;
        }
        synchronized (LOCK) {
            ensureOpen();
            VulkanInstancer<?> previous = handle.owner;
            if (previous == null || previous == this || previous.instances.get(handle) != instance) {
                return;
            }
            previous.instances.remove(handle);
            boolean wasEmpty = instances.isEmpty();
            instances.put(handle, instance);
            handle.owner = this;
            handle.changed = true;
            if (listener != null && (wasEmpty || liveIndex < 0)) {
                listener.onReactivatedLocked(this);
            }
            if (handle.visible) {
                previous.visibleCount--;
                previous.repack = true;
                if (previous.listener != null) {
                    if (previous.visibleCount == 0) {
                        previous.listener.onBecameInvisibleLocked(previous);
                    } else {
                        previous.listener.onDirtyLocked(previous);
                    }
                }
                boolean wasInvisible = visibleCount == 0;
                visibleCount++;
                hasDirtyHandles = true;
                if (listener != null) {
                    if (wasInvisible) {
                        listener.onBecameVisibleLocked(this);
                    }
                    listener.onDirtyLocked(this);
                }
            }
            if (previous.instances.isEmpty() && previous.listener != null) {
                previous.listener.onBecameEmptyLocked(previous);
            }
        }
    }

    /** Run the upload while borrowed native storage remains protected from repacking and close. */
    <T> T withPackedSnapshot(java.util.function.Function<PackedSnapshot, T> upload) {
        synchronized (LOCK) {
            packVisible();
            return upload.apply(new PackedSnapshot(packedBytes(), visibleCount, stride));
        }
    }

    /** Borrowed native storage; copy/upload before this instancer packs again or closes. */
    PackedSnapshot packedSnapshot() {
        synchronized (LOCK) {
            packVisible();
            return new PackedSnapshot(packedBytes(), visibleCount, stride);
        }
    }

    /**
     * Quick check before draw setup; also releases cached native and GPU storage once all instances
     * in this instancer have been deleted so abandoned instancers do not retain native memory or VRAM.
     */
    boolean hasVisibleInstances() {
        FrameStorageRing<StorageBuffer> ringToRetire = null;
        Object[] detached = null;
        boolean hasVisible;
        synchronized (LOCK) {
            if (isClosedLocked()) {
                return false;
            }
            hasVisible = visibleCount > 0;
            if (!hasVisible && instances.isEmpty()) {
                if (shadowStorage != null) {
                    MemoryUtil.memFree(shadowStorage);
                    shadowStorage = null;
                }
                if (gpuStorage != null && gpuStorage.hasActiveBuffer()) {
                    ringToRetire = gpuStorage;
                    detached = gpuStorage.detachAllForRetirement();
                }
            }
        }
        if (ringToRetire != null) {
            ringToRetire.retireDetached(detached);
        }
        return hasVisible;
    }

    /**
     * Packs dirty instances if needed and returns a frame-in-flight safe GPU {@link StorageBuffer}
     * owned by this instancer, reusing the existing buffer across frames whenever unchanged.
     */
    UploadedBatch<StorageBuffer> acquireGpuBuffer() {
        FrameStorageRing<StorageBuffer> ringToRetire = null;
        Object[] detached = null;
        UploadedBatch<StorageBuffer> result = null;
        synchronized (LOCK) {
            if (isClosedLocked()) {
                return null;
            }
            packVisible();
            if (visibleCount == 0) {
                if (instances.isEmpty()) {
                    if (shadowStorage != null) {
                        MemoryUtil.memFree(shadowStorage);
                        shadowStorage = null;
                    }
                    if (gpuStorage != null && gpuStorage.hasActiveBuffer()) {
                        ringToRetire = gpuStorage;
                        detached = gpuStorage.detachAllForRetirement();
                    }
                }
            } else {
                if (gpuStorage == null) {
                    gpuStorage = FrameStorageRing.createVulkan("instance storage buffer", stride);
                }
                result = acquireBufferLocked(gpuStorage);
            }
        }
        if (ringToRetire != null) {
            ringToRetire.retireDetached(detached);
        }
        return result;
    }

    /** Test seam: runs the exact same dirty-versioned acquire path against a custom ring. */
    <B> UploadedBatch<B> acquireBuffer(FrameStorageRing<B> ring) {
        synchronized (LOCK) {
            packVisible();
            if (visibleCount == 0) {
                if (instances.isEmpty() && ring.hasActiveBuffer()) {
                    ring.releaseAll();
                }
                return null;
            }
            return acquireBufferLocked(ring);
        }
    }

    private <B> UploadedBatch<B> acquireBufferLocked(FrameStorageRing<B> ring) {
        int byteCount = Math.multiplyExact(visibleCount, stride);
        long srcAddress = MemoryUtil.memAddress(shadowStorage);
        B buffer = ring.acquire(contentVersion, byteCount, (dstAddress, usedBytes, capacityBytes) ->
                MemoryUtil.memCopy(srcAddress, dstAddress, usedBytes));
        return new UploadedBatch<>(buffer, visibleCount);
    }

    DirtyRangeTracker.Range writeDirtyInstances() {
        synchronized (LOCK) {
            packVisible();
            return takeDirtyRangeLocked();
        }
    }

    void writeDirtyInstancesIfOpenLocked() {
        if (isClosedLocked()) {
            return;
        }
        packVisible();
        dirtyRanges.take();
    }

    private DirtyRangeTracker.Range takeDirtyRangeLocked() {
        var range = dirtyRanges.take().orElse(null);
        int end = visibleCount * stride;
        return range == null || range.startInclusive() >= end ? null
                : new DirtyRangeTracker.Range(range.startInclusive(), Math.min(range.endExclusive(), end));
    }

    /**
     * Releases native shadow storage and detaches any GPU buffers when this instancer has zero
     * live instances. Must be called under {@link #LOCK}; detached rings must be retired outside {@link #LOCK}.
     */
    boolean releaseResourcesIfEmptyLocked(List<DetachedRing> retiredOut) {
        if (!instances.isEmpty()) {
            return false;
        }
        if (shadowStorage != null) {
            MemoryUtil.memFree(shadowStorage);
            shadowStorage = null;
        }
        repack = false;
        hasDirtyHandles = false;
        dirtyRanges.take();
        if (gpuStorage != null) {
            Object[] detached = gpuStorage.detachAllForRetirement();
            if (detached != null) {
                retiredOut.add(new DetachedRing(gpuStorage, detached));
            }
            gpuStorage = null;
        }
        return true;
    }

    List<I> visibleInstances() {
        synchronized (LOCK) {
            return instances.entrySet().stream().filter(entry -> entry.getKey().visible).map(Map.Entry::getValue).toList();
        }
    }

    Model model() {
        return model;
    }

    InstanceType<I> type() {
        return type;
    }

    int bias() {
        return bias;
    }

    int recordBytes() {
        return recordBytes;
    }

    int stride() {
        return stride;
    }

    long contentVersion() {
        synchronized (LOCK) {
            return contentVersion;
        }
    }

    long packRuns() {
        synchronized (LOCK) {
            return packRuns;
        }
    }

    boolean hasNativeShadowStorage() {
        synchronized (LOCK) {
            return shadowStorage != null;
        }
    }

    boolean isEmptyLocked() {
        return instances.isEmpty();
    }

    boolean hasVisibleLocked() {
        return visibleCount > 0;
    }

    ByteBuffer shadowStorage() {
        return packedSnapshot().bytes();
    }

    private ByteBuffer packedBytes() {
        if (visibleCount == 0 || shadowStorage == null) {
            return EMPTY_PACKED_BYTES.duplicate().order(ByteOrder.nativeOrder());
        }
        return shadowStorage.asReadOnlyBuffer().limit(visibleCount * stride).order(ByteOrder.nativeOrder());
    }

    private void packVisible() {
        ensureOpen();
        if (!repack && !hasDirtyHandles) {
            return;
        }
        packRuns++;
        int required = Math.multiplyExact(visibleCount, stride);
        if (required > 0) {
            if (shadowStorage == null) {
                shadowStorage = MemoryUtil.memAlloc(required);
            } else if (shadowStorage.capacity() < required) {
                int growth = (int) Math.min(Integer.MAX_VALUE, (long) shadowStorage.capacity() * 2);
                shadowStorage = MemoryUtil.memRealloc(shadowStorage, Math.max(required, growth));
            }
        } else if (instances.isEmpty() && shadowStorage != null) {
            MemoryUtil.memFree(shadowStorage);
            shadowStorage = null;
        }

        boolean modified = repack;
        if (visibleCount > 0) {
            var writer = type.writer();
            long address = MemoryUtil.memAddress(shadowStorage);
            int offset = 0;
            for (var entry : instances.entrySet()) {
                Handle handle = entry.getKey();
                if (!handle.visible) {
                    continue;
                }
                if (repack || handle.changed) {
                    writer.write(address + offset, entry.getValue());
                    if (stride != recordBytes) {
                        MemoryUtil.memSet(address + offset + recordBytes, 0, stride - recordBytes);
                    }
                    handle.changed = false;
                    dirtyRanges.mark(offset, offset + stride);
                    modified = true;
                }
                offset += stride;
            }
        }
        repack = false;
        hasDirtyHandles = false;
        if (modified) {
            contentVersion++;
        }
    }

    private boolean isClosedLocked() {
        return closed || (listener != null && listener.isClosedLocked());
    }

    private void ensureOpen() {
        if (isClosedLocked()) {
            throw new IllegalStateException("Instancer is closed");
        }
    }

    void closeLocked(List<DetachedRing> retiredOut) {
        if (closed) {
            return;
        }
        closed = true;
        if (shadowStorage != null) {
            MemoryUtil.memFree(shadowStorage);
            shadowStorage = null;
        }
        for (Handle handle : instances.keySet()) {
            handle.owner = null;
        }
        instances.clear();
        visibleCount = 0;
        repack = false;
        hasDirtyHandles = false;
        dirtyRanges.take();
        liveIndex = -1;
        activeIndex = -1;
        registeredInLookup = false;
        inDirtyList = false;
        inEmptyCandidates = false;
        if (gpuStorage != null) {
            Object[] detached = gpuStorage.detachAllForRetirement();
            if (detached != null) {
                retiredOut.add(new DetachedRing(gpuStorage, detached));
            }
            gpuStorage = null;
        }
    }

    @Override
    public void close() {
        FrameStorageRing<StorageBuffer> ringToClose = null;
        Object[] detached = null;
        synchronized (LOCK) {
            if (!closed) {
                closed = true;
                if (shadowStorage != null) {
                    MemoryUtil.memFree(shadowStorage);
                    shadowStorage = null;
                }
                for (Handle handle : instances.keySet()) {
                    handle.owner = null;
                }
                instances.clear();
                visibleCount = 0;
                repack = false;
                hasDirtyHandles = false;
                dirtyRanges.take();
                liveIndex = -1;
                activeIndex = -1;
                registeredInLookup = false;
                inDirtyList = false;
                inEmptyCandidates = false;
                if (gpuStorage != null) {
                    ringToClose = gpuStorage;
                    detached = gpuStorage.detachAllForRetirement();
                    gpuStorage = null;
                }
            }
        }
        if (ringToClose != null) {
            ringToClose.retireDetached(detached);
        }
    }

    interface LifecycleListener {
        boolean isClosedLocked();

        void onReactivatedLocked(VulkanInstancer<?> instancer);

        void onBecameVisibleLocked(VulkanInstancer<?> instancer);

        void onBecameInvisibleLocked(VulkanInstancer<?> instancer);

        void onDirtyLocked(VulkanInstancer<?> instancer);

        void onBecameEmptyLocked(VulkanInstancer<?> instancer);
    }

    static final class DetachedRing {
        final FrameStorageRing<StorageBuffer> ring;
        final Object[] buffers;

        DetachedRing(FrameStorageRing<StorageBuffer> ring, Object[] buffers) {
            this.ring = ring;
            this.buffers = buffers;
        }

        void retire() {
            ring.retireDetached(buffers);
        }
    }

    record PackedSnapshot(ByteBuffer bytes, int count, int stride) {
    }

    record UploadedBatch<B>(B buffer, int count) {
    }

    static final class Handle implements InstanceHandle {
        private VulkanInstancer<?> owner;
        private boolean changed = true;
        private boolean visible = true;

        private Handle(VulkanInstancer<?> owner) {
            this.owner = owner;
        }

        VulkanInstancer<?> instancer() {
            synchronized (LOCK) {
                return owner;
            }
        }

        @Override
        public void setChanged() {
            synchronized (LOCK) {
                changed = true;
                if (owner != null && visible) {
                    owner.hasDirtyHandles = true;
                    if (owner.listener != null) {
                        owner.listener.onDirtyLocked(owner);
                    }
                }
            }
        }

        @Override
        public void setDeleted() {
            synchronized (LOCK) {
                VulkanInstancer<?> oldOwner = owner;
                if (oldOwner != null && oldOwner.instances.remove(this) != null) {
                    if (visible) {
                        oldOwner.visibleCount--;
                        oldOwner.repack = true;
                        if (oldOwner.listener != null) {
                            if (oldOwner.visibleCount == 0) {
                                oldOwner.listener.onBecameInvisibleLocked(oldOwner);
                            } else {
                                oldOwner.listener.onDirtyLocked(oldOwner);
                            }
                        }
                    }
                    if (oldOwner.instances.isEmpty() && oldOwner.listener != null) {
                        oldOwner.listener.onBecameEmptyLocked(oldOwner);
                    }
                }
                owner = null;
            }
        }

        @Override
        public void setVisible(boolean visible) {
            synchronized (LOCK) {
                if (owner != null && this.visible != visible) {
                    if (owner.instances.containsKey(this)) {
                        int nextVisible = owner.visibleCount + (visible ? 1 : -1);
                        owner.visibleCount = nextVisible;
                        owner.repack = true;
                        if (owner.listener != null) {
                            if (visible && nextVisible == 1) {
                                owner.listener.onBecameVisibleLocked(owner);
                            } else if (!visible && nextVisible == 0) {
                                owner.listener.onBecameInvisibleLocked(owner);
                            }
                            if (nextVisible > 0) {
                                owner.listener.onDirtyLocked(owner);
                            }
                        }
                    }
                    this.visible = visible;
                }
            }
        }

        @Override
        public boolean isVisible() {
            synchronized (LOCK) {
                return owner != null && visible;
            }
        }
    }
}
