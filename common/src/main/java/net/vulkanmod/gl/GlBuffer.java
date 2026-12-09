package net.vulkanmod.gl;

import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import org.lwjgl.opengl.GL32;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.atomic.AtomicInteger;

public class GlBuffer {
    private static final int GL_COPY_READ_BUFFER_BINDING = 0x8F36;
    private static final int GL_COPY_WRITE_BUFFER_BINDING = 0x8F37;

    private static final int GL_BUFFER_SIZE = 0x8764;
    private static final int GL_BUFFER_USAGE = 0x8765;
    private static final int GL_BUFFER_MAPPED = 0x88BC;
    private static final int GL_STATIC_DRAW = 0x88E4;

    private static final ByteBuffer EMPTY_DIRECT_BUFFER = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());

    private static final int FAST_CACHE_SIZE = 1 << 16;
    private static final int FAST_CACHE_MASK = FAST_CACHE_SIZE - 1;
    private static final GlBuffer[] FAST_CACHE = new GlBuffer[FAST_CACHE_SIZE];
    private static final VarHandle CACHE_ELEMENT = MethodHandles.arrayElementVarHandle(GlBuffer[].class);

    private static final AtomicInteger ID_COUNTER = new AtomicInteger(1);
    private static final Int2ReferenceOpenHashMap<GlBuffer> map = new Int2ReferenceOpenHashMap<>();

    private static volatile GlBuffer arrayBufferBound;
    private static volatile GlBuffer pixelPackBufferBound;
    private static volatile GlBuffer pixelUnpackBufferBound;
    private static volatile GlBuffer copyReadBufferBound;
    private static volatile GlBuffer copyWriteBufferBound;

    private static final VarHandle ARRAY_BUFFER_BOUND;
    private static final VarHandle PIXEL_PACK_BUFFER_BOUND;
    private static final VarHandle PIXEL_UNPACK_BUFFER_BOUND;
    private static final VarHandle COPY_READ_BUFFER_BOUND;
    private static final VarHandle COPY_WRITE_BUFFER_BOUND;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            ARRAY_BUFFER_BOUND = lookup.findStaticVarHandle(GlBuffer.class, "arrayBufferBound", GlBuffer.class);
            PIXEL_PACK_BUFFER_BOUND = lookup.findStaticVarHandle(GlBuffer.class, "pixelPackBufferBound", GlBuffer.class);
            PIXEL_UNPACK_BUFFER_BOUND = lookup.findStaticVarHandle(GlBuffer.class, "pixelUnpackBufferBound", GlBuffer.class);
            COPY_READ_BUFFER_BOUND = lookup.findStaticVarHandle(GlBuffer.class, "copyReadBufferBound", GlBuffer.class);
            COPY_WRITE_BUFFER_BOUND = lookup.findStaticVarHandle(GlBuffer.class, "copyWriteBufferBound", GlBuffer.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final Int2ReferenceOpenHashMap<GlBuffer> otherTargetBindings = new Int2ReferenceOpenHashMap<>();

    private static GlBuffer lookupFast(int id) {
        GlBuffer cached = (GlBuffer) CACHE_ELEMENT.getAcquire(FAST_CACHE, id & FAST_CACHE_MASK);
        return (cached != null && cached.id == id && !cached.removed) ? cached : null;
    }

    private static void putFast(GlBuffer buffer) {
        CACHE_ELEMENT.setRelease(FAST_CACHE, buffer.id & FAST_CACHE_MASK, buffer);
    }

    private static void evictFast(GlBuffer buffer) {
        int slot = buffer.id & FAST_CACHE_MASK;
        if (FAST_CACHE[slot] == buffer) {
            CACHE_ELEMENT.setRelease(FAST_CACHE, slot, null);
        }
    }

    public static int glGenBuffers() {
        synchronized (map) {
            int id = ID_COUNTER.getAndIncrement();
            while (id <= 0 || map.containsKey(id)) {
                id = ID_COUNTER.getAndIncrement();
            }
            GlBuffer created = new GlBuffer(id);
            map.put(id, created);
            putFast(created);
            return id;
        }
    }

    public static void glBindBuffer(int target, int buffer) {
        if (buffer <= 0) {
            switch (target) {
                case GL32.GL_ARRAY_BUFFER -> {
                    if (arrayBufferBound != null) ARRAY_BUFFER_BOUND.setRelease(null);
                    return;
                }
                case GL32.GL_ELEMENT_ARRAY_BUFFER -> {
                    GlVertexArray.bindElementBuffer(null);
                    return;
                }
                case GL32.GL_PIXEL_PACK_BUFFER -> {
                    if (pixelPackBufferBound != null) PIXEL_PACK_BUFFER_BOUND.setRelease(null);
                    return;
                }
                case GL32.GL_PIXEL_UNPACK_BUFFER -> {
                    if (pixelUnpackBufferBound != null) PIXEL_UNPACK_BUFFER_BOUND.setRelease(null);
                    return;
                }
                case GL32.GL_COPY_READ_BUFFER -> {
                    if (copyReadBufferBound != null) COPY_READ_BUFFER_BOUND.setRelease(null);
                    return;
                }
                case GL32.GL_COPY_WRITE_BUFFER -> {
                    if (copyWriteBufferBound != null) COPY_WRITE_BUFFER_BOUND.setRelease(null);
                    return;
                }
                default -> {
                    synchronized (map) {
                        otherTargetBindings.remove(target);
                    }
                    return;
                }
            }
        }

        switch (target) {
            case GL32.GL_ARRAY_BUFFER -> {
                GlBuffer current = arrayBufferBound;
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    arrayBufferBound = cached;
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            case GL32.GL_ELEMENT_ARRAY_BUFFER -> {
                GlBuffer current = GlVertexArray.elementBuffer();
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    GlVertexArray.bindElementBuffer(cached);
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            case GL32.GL_PIXEL_PACK_BUFFER -> {
                GlBuffer current = pixelPackBufferBound;
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    pixelPackBufferBound = cached;
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            case GL32.GL_PIXEL_UNPACK_BUFFER -> {
                GlBuffer current = pixelUnpackBufferBound;
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    pixelUnpackBufferBound = cached;
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            case GL32.GL_COPY_READ_BUFFER -> {
                GlBuffer current = copyReadBufferBound;
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    copyReadBufferBound = cached;
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            case GL32.GL_COPY_WRITE_BUFFER -> {
                GlBuffer current = copyWriteBufferBound;
                if (current != null && current.id == buffer && !current.removed) {
                    if (current.target != target) current.target = target;
                    return;
                }
                GlBuffer cached = lookupFast(buffer);
                if (cached != null) {
                    if (cached.target != target) cached.target = target;
                    copyWriteBufferBound = cached;
                    if (!cached.removed) return;
                    unbindRemovedTarget(target, cached);
                    return;
                }
            }
            default -> {
            }
        }

        bindBufferSlow(target, buffer);
    }

    private static void bindBufferSlow(int target, int buffer) {
        GlBuffer glBuffer;
        synchronized (map) {
            glBuffer = map.get(buffer);

            if (buffer > 0 && glBuffer == null) {
                glBuffer = new GlBuffer(buffer);
                map.put(buffer, glBuffer);
                ID_COUNTER.accumulateAndGet(buffer + 1, Math::max);
            }

            if (glBuffer != null) {
                glBuffer.target = target;
                putFast(glBuffer);
            }

            switch (target) {
                case GL32.GL_ARRAY_BUFFER -> arrayBufferBound = glBuffer;
                case GL32.GL_ELEMENT_ARRAY_BUFFER -> {
                    // Bound outside the map lock below.
                }
                case GL32.GL_PIXEL_PACK_BUFFER -> pixelPackBufferBound = glBuffer;
                case GL32.GL_PIXEL_UNPACK_BUFFER -> pixelUnpackBufferBound = glBuffer;
                case GL32.GL_COPY_READ_BUFFER -> copyReadBufferBound = glBuffer;
                case GL32.GL_COPY_WRITE_BUFFER -> copyWriteBufferBound = glBuffer;
                default -> {
                    if (glBuffer == null) {
                        otherTargetBindings.remove(target);
                    } else {
                        otherTargetBindings.put(target, glBuffer);
                    }
                }
            }
        }

        if (target == GL32.GL_ELEMENT_ARRAY_BUFFER) {
            GlVertexArray.bindElementBuffer(glBuffer);
            if (glBuffer != null && glBuffer.removed) {
                unbindRemovedTarget(target, glBuffer);
            }
        }
    }

    private static void unbindRemovedTarget(int target, GlBuffer removedBuffer) {
        if (target == GL32.GL_ELEMENT_ARRAY_BUFFER) {
            if (GlVertexArray.elementBuffer() == removedBuffer) {
                GlVertexArray.bindElementBuffer(null);
            }
            return;
        }
        synchronized (map) {
            switch (target) {
                case GL32.GL_ARRAY_BUFFER -> ARRAY_BUFFER_BOUND.compareAndSet(removedBuffer, null);
                case GL32.GL_PIXEL_PACK_BUFFER -> PIXEL_PACK_BUFFER_BOUND.compareAndSet(removedBuffer, null);
                case GL32.GL_PIXEL_UNPACK_BUFFER -> PIXEL_UNPACK_BUFFER_BOUND.compareAndSet(removedBuffer, null);
                case GL32.GL_COPY_READ_BUFFER -> COPY_READ_BUFFER_BOUND.compareAndSet(removedBuffer, null);
                case GL32.GL_COPY_WRITE_BUFFER -> COPY_WRITE_BUFFER_BOUND.compareAndSet(removedBuffer, null);
                default -> {
                }
            }
        }
    }

    public static void glBufferData(int target, ByteBuffer byteBuffer, int usage) {
        bufferData(getRequiredBoundBuffer(target), byteBuffer);
    }

    public static void glBufferData(int target, long size, int usage) {
        bufferData(getRequiredBoundBuffer(target), size);
    }

    public static void glBufferData(int target, ShortBuffer shortBuffer, int usage) {
        if (shortBuffer == null) {
            glBufferData(target, (ByteBuffer) null, usage);
            return;
        }
        if (shortBuffer.isDirect() && shortBuffer.order() == ByteOrder.nativeOrder()) {
            ByteBuffer byteBuffer = MemoryUtil.memByteBuffer(MemoryUtil.memAddress(shortBuffer), shortBuffer.remaining() * Short.BYTES);
            glBufferData(target, byteBuffer, usage);
            return;
        }

        GlBuffer buffer = getRequiredBoundBuffer(target);
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            int byteCount = shortBuffer.remaining() * Short.BYTES;
            buffer.allocate(byteCount);
            if (byteCount > 0) {
                buffer.data.position(0);
                buffer.data.asShortBuffer().put(shortBuffer.duplicate());
                buffer.data.position(0);
            }
            buffer.version++;
        }
    }

    public static void glBufferData(int target, int[] ints, int usage) {
        GlBuffer buffer = getRequiredBoundBuffer(target);
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            int size = ints == null ? 0 : ints.length * Integer.BYTES;
            buffer.allocate(size);
            if (ints != null && ints.length > 0) {
                buffer.data.position(0);
                buffer.data.asIntBuffer().put(ints);
                buffer.data.position(0);
            }
            buffer.version++;
        }
    }

    public static void glBufferData(int target, float[] floats, int usage) {
        GlBuffer buffer = getRequiredBoundBuffer(target);
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            int size = floats == null ? 0 : floats.length * Float.BYTES;
            buffer.allocate(size);
            if (floats != null && floats.length > 0) {
                buffer.data.position(0);
                buffer.data.asFloatBuffer().put(floats);
                buffer.data.position(0);
            }
            buffer.version++;
        }
    }

    public static void glBufferSubData(int target, long offset, ByteBuffer byteBuffer) {
        if (byteBuffer == null) {
            return;
        }

        GlBuffer buffer = getRequiredBoundBuffer(target);
        if (buffer == null) {
            return;
        }

        glBufferSubDataInto(buffer, offset, byteBuffer.slice());
    }

    public static void glBufferStorage(int target, ByteBuffer byteBuffer, int flags) {
        glBufferData(target, byteBuffer, GL32.GL_STATIC_DRAW);
    }

    public static boolean glIsBuffer(int id) {
        if (id == 0) {
            return true;
        }
        if (id < 0) {
            return false;
        }
        if (lookupFast(id) != null) {
            return true;
        }
        synchronized (map) {
            GlBuffer buffer = map.get(id);
            if (buffer != null) {
                putFast(buffer);
                return true;
            }
            return false;
        }
    }

    public static ByteBuffer glMapBuffer(int target, int access) {
        return mapBuffer(getRequiredBoundBuffer(target));
    }

    public static boolean glUnmapBuffer(int i) {
        GlBuffer buffer = getBoundBuffer(i);
        if (buffer != null) {
            synchronized (buffer) {
                if (!buffer.deleted) {
                    buffer.version++;
                }
            }
        }
        return true;
    }

    public static void glDeleteBuffers(IntBuffer intBuffer) {
        for (int i = intBuffer.position(); i < intBuffer.limit(); i++) {
            glDeleteBuffers(intBuffer.get(i));
        }
    }

    public static void glDeleteBuffers(int id) {
        GlBuffer buffer;
        synchronized (map) {
            buffer = map.remove(id);
            if (buffer == null) {
                return;
            }
            buffer.removed = true;
            evictFast(buffer);
            ARRAY_BUFFER_BOUND.compareAndSet(buffer, null);
            PIXEL_PACK_BUFFER_BOUND.compareAndSet(buffer, null);
            PIXEL_UNPACK_BUFFER_BOUND.compareAndSet(buffer, null);
            COPY_READ_BUFFER_BOUND.compareAndSet(buffer, null);
            COPY_WRITE_BUFFER_BOUND.compareAndSet(buffer, null);
            if (!otherTargetBindings.isEmpty()) {
                otherTargetBindings.values().removeIf(bound -> bound == buffer);
            }
        }

        GlVertexArray.onBufferDeleted(buffer);
        synchronized (buffer) {
            buffer.deleted = true;
            buffer.externalLodVertexUpload = null;
            buffer.freeData();
        }
        ExternalTerrainRenderBridge.onBufferDeleted(id);
    }

    public static GlBuffer getPixelUnpackBufferBound() {
        return pixelUnpackBufferBound;
    }

    public static GlBuffer getPixelPackBufferBound() {
        return pixelPackBufferBound;
    }

    public static GlBuffer getArrayBufferBound() {
        return arrayBufferBound;
    }

    public static GlBuffer getById(int id) {
        if (id <= 0) {
            return null;
        }
        GlBuffer cached = lookupFast(id);
        if (cached != null) {
            return cached;
        }
        synchronized (map) {
            GlBuffer buffer = map.get(id);
            if (buffer != null) {
                putFast(buffer);
            }
            return buffer;
        }
    }

    public static GlBuffer getElementArrayBufferBound() {
        return GlVertexArray.elementBuffer();
    }

    public static int getBoundId(int pname) {
        GlBuffer buffer = switch (pname) {
            case GL32.GL_ARRAY_BUFFER_BINDING -> arrayBufferBound;
            case GL32.GL_ELEMENT_ARRAY_BUFFER_BINDING -> GlVertexArray.elementBuffer();
            case GL32.GL_PIXEL_PACK_BUFFER_BINDING -> pixelPackBufferBound;
            case GL32.GL_PIXEL_UNPACK_BUFFER_BINDING -> pixelUnpackBufferBound;
            case GL_COPY_READ_BUFFER_BINDING -> copyReadBufferBound;
            case GL_COPY_WRITE_BUFFER_BINDING -> copyWriteBufferBound;
            default -> null;
        };

        return buffer != null ? buffer.id : 0;
    }

    private static GlBuffer getRequiredBoundBuffer(int target) {
        GlBuffer buffer = getBoundBuffer(target);
        if (buffer == null) {
            GlEmulationLog.warnOnce("buffer.unbound." + target,
                    "Buffer operation on target 0x{} with no bound buffer; operation skipped", Integer.toHexString(target));
        }
        return buffer;
    }

    private static GlBuffer getBoundBuffer(int target) {
        return switch (target) {
            case GL32.GL_ARRAY_BUFFER -> arrayBufferBound;
            case GL32.GL_ELEMENT_ARRAY_BUFFER -> GlVertexArray.elementBuffer();
            case GL32.GL_PIXEL_PACK_BUFFER -> pixelPackBufferBound;
            case GL32.GL_PIXEL_UNPACK_BUFFER -> pixelUnpackBufferBound;
            case GL32.GL_COPY_READ_BUFFER -> copyReadBufferBound;
            case GL32.GL_COPY_WRITE_BUFFER -> copyWriteBufferBound;
            default -> {
                synchronized (map) {
                    yield otherTargetBindings.get(target);
                }
            }
        };
    }

    public static int glGetBufferParameteri(int target, int pname) {
        GlBuffer buffer = getBoundBuffer(target);
        if (buffer == null) {
            return 0;
        }

        return switch (pname) {
            case GL_BUFFER_SIZE -> buffer.size;
            case GL_BUFFER_USAGE -> GL_STATIC_DRAW;
            case GL_BUFFER_MAPPED -> 0;
            default -> 0;
        };
    }

    public static void glGetBufferSubData(int target, long offset, ByteBuffer dest) {
        GlBuffer buffer = getRequiredBoundBuffer(target);
        if (buffer == null || dest == null || offset < 0) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted || buffer.data == null) {
                return;
            }
            long available = Math.max((long) buffer.size - offset, 0L);
            int length = (int) Math.min(dest.remaining(), available);
            if (length <= 0) {
                return;
            }

            ByteBuffer src = buffer.data.duplicate();
            src.position((int) offset);
            src.limit((int) offset + length);
            dest.duplicate().put(src);
        }
    }

    public static void glCopyBufferSubData(int readTarget, int writeTarget, long readOffset, long writeOffset, long size) {
        copyBufferSubDataBetween(getRequiredBoundBuffer(readTarget), getRequiredBoundBuffer(writeTarget), readOffset, writeOffset, size);
    }

    public static ByteBuffer glMapBufferRange(int target, long offset, long length, int access) {
        if (offset < 0 || length <= 0 || offset + length > Integer.MAX_VALUE) {
            return null;
        }
        return mapBufferRange(getRequiredBoundBuffer(target), offset, length);
    }

    public static void flushMappedBufferRange(int target, long offset, long length) {
        flushMappedRange(getBoundBuffer(target), offset, length);
    }

    public static void flushMappedNamedBufferRange(int id, long offset, long length) {
        flushMappedRange(getById(id), offset, length);
    }

    public static void namedBufferData(int id, ByteBuffer byteBuffer, int usage) {
        bufferData(getById(id), byteBuffer);
    }

    public static void namedBufferData(int id, long size, int usage) {
        bufferData(getById(id), size);
    }

    public static void namedBufferSubData(int id, long offset, ByteBuffer byteBuffer) {
        if (byteBuffer == null) {
            return;
        }

        GlBuffer buffer = getById(id);
        if (buffer == null) {
            return;
        }

        glBufferSubDataInto(buffer, offset, byteBuffer.slice());
    }

    public static ByteBuffer mapNamedBufferRange(int id, long offset, long length) {
        if (offset < 0 || length <= 0 || offset + length > Integer.MAX_VALUE) {
            return null;
        }
        return mapBufferRange(getById(id), offset, length);
    }

    public static void copyNamedBufferSubData(int readId, int writeId, long readOffset, long writeOffset, long size) {
        copyBufferSubDataBetween(getById(readId), getById(writeId), readOffset, writeOffset, size);
    }

    public static ByteBuffer mapNamedBuffer(int id) {
        return mapBuffer(getById(id));
    }

    public static boolean unmapNamedBuffer(int id) {
        GlBuffer buffer = getById(id);
        if (buffer != null) {
            synchronized (buffer) {
                if (!buffer.deleted) {
                    buffer.version++;
                }
            }
        }
        return true;
    }

    private static void bufferData(GlBuffer buffer, ByteBuffer byteBuffer) {
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            if (byteBuffer == null) {
                buffer.allocate(0);
            } else {
                ByteBuffer src = byteBuffer.slice();
                buffer.allocate(src.remaining());
                buffer.data.position(0);
                buffer.data.put(src);
                buffer.data.position(0);
            }
            buffer.version++;
        }
    }

    private static void bufferData(GlBuffer buffer, long size) {
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            buffer.allocate((int) Math.max(0L, Math.min(size, Integer.MAX_VALUE)));
            buffer.version++;
        }
    }

    private static ByteBuffer mapBuffer(GlBuffer buffer) {
        if (buffer == null) {
            return null;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return null;
            }
            if (buffer.data == null) {
                buffer.allocate(0);
            }
            ByteBuffer view = buffer.data.duplicate().order(buffer.data.order());
            view.position(0);
            return view;
        }
    }

    private static ByteBuffer mapBufferRange(GlBuffer buffer, long offset, long length) {
        if (buffer == null) {
            return null;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return null;
            }
            int end = (int) (offset + length);
            if (buffer.data == null || end > buffer.data.capacity()) {
                buffer.growPreservingData(end);
            } else if (end > buffer.size) {
                buffer.size = end;
            }
            return MemoryUtil.memByteBuffer(MemoryUtil.memAddress0(buffer.data) + offset, (int) length);
        }
    }

    private static void flushMappedRange(GlBuffer buffer, long offset, long length) {
        if (buffer == null) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            if (offset >= 0 && length > 0 && offset + length <= Integer.MAX_VALUE && buffer.data != null) {
                int end = (int) Math.min(offset + length, buffer.data.capacity());
                if (end > buffer.size) {
                    buffer.size = end;
                }
            }
            buffer.version++;
        }
    }

    private static void copyBufferSubDataBetween(GlBuffer read, GlBuffer write, long readOffset, long writeOffset, long size) {
        if (read == null || write == null || size <= 0 || readOffset < 0 || writeOffset < 0) {
            return;
        }

        if (read == write) {
            synchronized (read) {
                if (read.deleted || read.data == null) {
                    return;
                }
                int length = (int) Math.min(size, Math.max((long) read.size - readOffset, 0L));
                if (length <= 0 || writeOffset + length > Integer.MAX_VALUE) {
                    return;
                }
                ByteBuffer temp = MemoryUtil.memAlloc(length);
                try {
                    ByteBuffer src = read.data.duplicate();
                    src.position((int) readOffset);
                    src.limit((int) readOffset + length);
                    temp.put(src);
                    temp.flip();
                    glBufferSubDataLocked(write, writeOffset, temp);
                } finally {
                    MemoryUtil.memFree(temp);
                }
            }
            return;
        }

        GlBuffer first = read.id < write.id ? read : write;
        GlBuffer second = read.id < write.id ? write : read;
        synchronized (first) {
            synchronized (second) {
                if (read.deleted || write.deleted || read.data == null) {
                    return;
                }
                int length = (int) Math.min(size, Math.max((long) read.size - readOffset, 0L));
                if (length <= 0) {
                    return;
                }
                ByteBuffer src = read.data.duplicate();
                src.position((int) readOffset);
                src.limit((int) readOffset + length);
                glBufferSubDataLocked(write, writeOffset, src);
            }
        }
    }

    private static void glBufferSubDataInto(GlBuffer buffer, long offset, ByteBuffer src) {
        if (buffer == null || src == null || offset < 0) {
            return;
        }

        synchronized (buffer) {
            if (buffer.deleted) {
                return;
            }
            glBufferSubDataLocked(buffer, offset, src);
        }
    }

    private static void glBufferSubDataLocked(GlBuffer buffer, long offset, ByteBuffer src) {
        long endLong = offset + src.remaining();
        if (endLong > Integer.MAX_VALUE) {
            return;
        }
        int end = (int) endLong;
        if (buffer.data == null || end > buffer.data.capacity()) {
            buffer.growPreservingData(end);
        }

        ByteBuffer dst = buffer.data.duplicate();
        dst.position((int) offset);
        dst.put(src);
        buffer.size = Math.max(buffer.size, end);
        buffer.version++;
    }

    final int id;
    volatile int target;
    volatile int size;
    volatile int version;
    volatile boolean removed;
    private boolean deleted;
    private volatile Object externalLodVertexUpload;

    ByteBuffer data;

    public GlBuffer(int id) {
        this.id = id;
    }

    private void allocate(int size) {
        if (this.data != null)
            this.freeData();

        int targetSize = Math.max(size, 0);
        this.data = MemoryUtil.memAlloc(targetSize);
        this.size = targetSize;
    }

    private void growPreservingData(int capacity) {
        int targetCapacity = Math.max(capacity, 0);
        ByteBuffer oldData = this.data;
        int oldSize = Math.min(this.size, oldData != null ? oldData.capacity() : 0);
        ByteBuffer newData = MemoryUtil.memAlloc(targetCapacity);
        if (oldData != null) {
            if (oldSize > 0) {
                ByteBuffer oldCopy = oldData.duplicate();
                oldCopy.position(0);
                oldCopy.limit(Math.min(oldSize, targetCapacity));
                newData.put(oldCopy);
            }
            MemoryUtil.memFree(oldData);
        }
        newData.position(0);
        this.data = newData;
        this.size = targetCapacity;
    }

    public int getId() {
        return id;
    }

    public int getSize() {
        return size;
    }

    public int getVersion() {
        return version;
    }

    public Object getExternalLodVertexUpload() {
        return externalLodVertexUpload;
    }

    public void setExternalLodVertexUpload(Object upload) {
        this.externalLodVertexUpload = upload;
    }

    public synchronized ByteBuffer copyData() {
        if (this.deleted || this.data == null) {
            return EMPTY_DIRECT_BUFFER.duplicate();
        }

        ByteBuffer copy = this.data.duplicate();
        copy.order(this.data.order());
        copy.position(0);
        copy.limit(this.size);
        return copy;
    }

    private void freeData() {
        if (data != null) {
            MemoryUtil.memFree(data);
            data = null;
        }
        size = 0;
    }

}
