package net.vulkanmod.gl;

import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.opengl.GL32.*;
import static org.lwjgl.opengl.GL33.GL_VERTEX_ATTRIB_ARRAY_DIVISOR;

public final class GlVertexArray {

    private static final int MAX_ATTRIBUTES = 16;
    private static final int FAST_VAO_LIMIT = 256;
    private static int nextId = 1;
    private static int boundId;
    private static ArrayState boundState;
    private static final IntOpenHashSet ARRAYS = new IntOpenHashSet();
    private static final Int2ReferenceOpenHashMap<ArrayState> STATES = new Int2ReferenceOpenHashMap<>();
    private static final boolean[] FAST_EXISTS = new boolean[FAST_VAO_LIMIT];
    private static final ArrayState[] FAST_STATES = new ArrayState[FAST_VAO_LIMIT];
    private static final VarHandle ELEMENT_BUFFER;

    static {
        try {
            ELEMENT_BUFFER = MethodHandles.lookup()
                    .findVarHandle(ArrayState.class, "elementBuffer", GlBuffer.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public record Attribute(int location, int size, int type, boolean normalized, boolean integer,
                            int stride, long offset, GlBuffer buffer, int divisor) {
    }

    private static final int EXTERNAL_LOD_VERTEX_SIZE_BYTES = 16;

    private static final class ArrayState {
        final AttributeState[] attributes = new AttributeState[MAX_ATTRIBUTES];
        int enabledMask;
        volatile GlBuffer elementBuffer;
        boolean externalLodLayoutDirty = true;
        boolean externalLodLayoutValid = true;
    }

    private static final class AttributeState {
        boolean enabled;
        int size = 4;
        int type = GL_FLOAT;
        boolean normalized;
        boolean integer;
        int stride;
        long offset;
        GlBuffer buffer;
        int divisor;

        Attribute snapshot(int location) {
            return new Attribute(location, size, type, normalized, integer, stride, offset, buffer, divisor);
        }
    }

    private GlVertexArray() {
    }

    public static int genVertexArray() {
        while (nextId > 0 && nextId < FAST_VAO_LIMIT ? FAST_EXISTS[nextId] : ARRAYS.contains(nextId)) nextId++;
        int id = nextId++;
        ARRAYS.add(id);
        if (id > 0 && id < FAST_VAO_LIMIT) {
            FAST_EXISTS[id] = true;
        }
        return id;
    }

    public static void genVertexArrays(IntBuffer arrays) {
        for (int i = arrays.position(); i < arrays.limit(); i++) {
            arrays.put(i, genVertexArray());
        }
    }

    public static void bindVertexArray(int id) {
        if (id == boundId) {
            return;
        }
        if (id >= 0 && id < FAST_VAO_LIMIT) {
            if (id != 0 && !FAST_EXISTS[id]) {
                FAST_EXISTS[id] = true;
                ARRAYS.add(id);
            }
            boundId = id;
            boundState = FAST_STATES[id];
            return;
        }
        if (id != 0 && !ARRAYS.contains(id)) {
            ARRAYS.add(id);
        }
        boundId = id;
        boundState = STATES.get(id);
    }

    public static void deleteVertexArray(int id) {
        if (id == 0) return;
        ARRAYS.remove(id);
        STATES.remove(id);
        if (id > 0 && id < FAST_VAO_LIMIT) {
            FAST_EXISTS[id] = false;
            FAST_STATES[id] = null;
        }
        if (boundId == id) {
            boundId = 0;
            boundState = FAST_STATES[0];
        }
    }

    public static void deleteVertexArrays(IntBuffer arrays) {
        for (int i = arrays.position(); i < arrays.limit(); i++) {
            deleteVertexArray(arrays.get(i));
        }
    }

    public static boolean isVertexArray(int id) {
        if (id == 0) return true;
        if (id > 0 && id < FAST_VAO_LIMIT) return FAST_EXISTS[id];
        return ARRAYS.contains(id);
    }

    public static int boundId() {
        return boundId;
    }


    public static List<Attribute> attributes() {
        ArrayState state = boundState;
        if (state == null || state.enabledMask == 0) return List.of();
        int mask = state.enabledMask;
        List<Attribute> attributes = new ArrayList<>(Integer.bitCount(mask));
        AttributeState[] slots = state.attributes;
        while (mask != 0) {
            int index = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            attributes.add(slots[index].snapshot(index));
        }
        return List.copyOf(attributes);
    }

    public static GlBuffer resolveExternalLodVertexBuffer(GlBuffer fallbackArrayBuffer) {
        ArrayState state = boundState;
        if (state == null) {
            return fallbackArrayBuffer;
        }
        int mask = state.enabledMask;
        if (mask == 0) {
            return fallbackArrayBuffer;
        }
        AttributeState attr = state.attributes[Integer.numberOfTrailingZeros(mask)];
        return attr.buffer != null ? attr.buffer : fallbackArrayBuffer;
    }

    public static boolean isCompatibleExternalLodLayout(long vertexBufferBytes) {
        if (vertexBufferBytes <= 0L || (vertexBufferBytes % EXTERNAL_LOD_VERTEX_SIZE_BYTES) != 0L) {
            return false;
        }
        ArrayState state = boundState;
        if (state == null || state.enabledMask == 0) {
            return true;
        }
        if (state.externalLodLayoutDirty) {
            boolean valid = true;
            int mask = state.enabledMask;
            AttributeState[] slots = state.attributes;
            while (mask != 0) {
                int index = Integer.numberOfTrailingZeros(mask);
                mask &= mask - 1;
                AttributeState attr = slots[index];
                if (attr.stride != 0 && attr.stride != EXTERNAL_LOD_VERTEX_SIZE_BYTES) {
                    valid = false;
                    break;
                }
                if (attr.divisor != 0) {
                    valid = false;
                    break;
                }
                if (index == 0 && (attr.offset != 0L || attr.type == GL_FLOAT || attr.type == GL_DOUBLE)) {
                    valid = false;
                    break;
                }
            }
            state.externalLodLayoutValid = valid;
            state.externalLodLayoutDirty = false;
        }
        return state.externalLodLayoutValid;
    }

    public static GlBuffer elementBuffer() {
        ArrayState state = boundState;
        return state == null ? null : state.elementBuffer;
    }

    static void bindElementBuffer(GlBuffer buffer) {
        ArrayState state = boundState;
        if (buffer == null) {
            if (state != null && state.elementBuffer != null) {
                ELEMENT_BUFFER.setRelease(state, null);
            }
            return;
        }
        if (state == null) {
            state = currentState();
        }
        if (state.elementBuffer != buffer) {
            state.elementBuffer = buffer;
        }
    }

    static void onBufferDeleted(GlBuffer buffer) {
        if (STATES.isEmpty()) return;
        for (ArrayState state : STATES.values()) {
            if (state.elementBuffer == buffer) {
                ELEMENT_BUFFER.compareAndSet(state, buffer, null);
            }
            AttributeState[] slots = state.attributes;
            for (int i = 0; i < MAX_ATTRIBUTES; i++) {
                AttributeState attribute = slots[i];
                if (attribute != null && attribute.buffer == buffer) attribute.buffer = null;
            }
        }
    }

    public static void enableVertexAttribArray(int index) {
        if (!validIndex(index)) return;
        ArrayState state = currentState();
        AttributeState attribute = attribute(state, index);
        if (attribute.enabled) return;
        attribute.enabled = true;
        state.enabledMask |= (1 << index);
        state.externalLodLayoutDirty = true;
    }

    public static void disableVertexAttribArray(int index) {
        if (!validIndex(index)) return;
        ArrayState state = boundState;
        if (state == null) return;
        AttributeState attribute = state.attributes[index];
        if (attribute == null || !attribute.enabled) return;
        attribute.enabled = false;
        state.enabledMask &= ~(1 << index);
        state.externalLodLayoutDirty = true;
    }

    public static void vertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long offset) {
        definePointer(index, size, type, normalized, false, stride, offset);
    }

    public static void vertexAttribIPointer(int index, int size, int type, int stride, long offset) {
        definePointer(index, size, type, false, true, stride, offset);
    }

    private static void definePointer(int index, int size, int type, boolean normalized, boolean integer,
                                      int stride, long offset) {
        if (index >= 0 && index < MAX_ATTRIBUTES) {
            ArrayState state = boundState;
            if (state != null) {
                AttributeState attribute = state.attributes[index];
                if (attribute != null
                        && attribute.size == size
                        && attribute.type == type
                        && attribute.normalized == normalized
                        && attribute.integer == integer
                        && attribute.stride == stride
                        && attribute.offset == offset) {
                    attribute.buffer = GlBuffer.getArrayBufferBound();
                    return;
                }
            }
        }
        if (!validIndex(index)) return;
        if (size < 1 || size > 4 || stride < 0 || offset < 0 || !validType(type, integer)) {
            GlEmulationLog.warnContractGap("draw_path", "vertex_attribute_format",
                    "Invalid or unsupported vertex attribute format; pointer definition skipped");
            return;
        }
        ArrayState state = currentState();
        AttributeState attribute = attribute(state, index);
        if (attribute.size != size
                || attribute.type != type
                || attribute.normalized != normalized
                || attribute.integer != integer
                || attribute.stride != stride
                || attribute.offset != offset) {
            attribute.size = size;
            attribute.type = type;
            attribute.normalized = normalized;
            attribute.integer = integer;
            attribute.stride = stride;
            attribute.offset = offset;
            if (attribute.enabled) {
                state.externalLodLayoutDirty = true;
            }
        }

        attribute.buffer = GlBuffer.getArrayBufferBound();
    }

    public static void unsupportedClientPointer() {
        GlEmulationLog.warnContractGap("draw_path", "client_vertex_attribute_pointer",
                "Client-memory vertex attribute pointers are unsupported; pointer definition skipped");
    }

    private static boolean validType(int type, boolean integer) {
        return switch (type) {
            case GL_BYTE, GL_UNSIGNED_BYTE, GL_SHORT, GL_UNSIGNED_SHORT, GL_INT, GL_UNSIGNED_INT -> true;
            case GL_FLOAT, GL_DOUBLE, GL_HALF_FLOAT, 0x140C                -> !integer;
            default -> false;
        };
    }

    private static boolean validIndex(int index) {
        if (index >= 0 && index < MAX_ATTRIBUTES) return true;
        GlEmulationLog.warnContractGap("draw_path", "vertex_attribute_index",
                "Vertex attribute index {} is outside the supported range 0..{}; operation skipped",
                index, MAX_ATTRIBUTES - 1);
        return false;
    }

    private static ArrayState currentState() {
        ArrayState state = boundState;
        if (state == null) {
            state = state(boundId);
            boundState = state;
        }
        return state;
    }

    private static ArrayState state(int array) {
        if (array == boundId && boundState != null) {
            return boundState;
        }
        ArrayState state = (array >= 0 && array < FAST_VAO_LIMIT) ? FAST_STATES[array] : STATES.get(array);
        if (state == null) {
            state = new ArrayState();
            STATES.put(array, state);
            if (array >= 0 && array < FAST_VAO_LIMIT) {
                FAST_STATES[array] = state;
            }
        }
        if (array == boundId) {
            boundState = state;
        }
        return state;
    }

    private static AttributeState attribute(ArrayState state, int index) {
        AttributeState attribute = state.attributes[index];
        if (attribute == null) {
            attribute = new AttributeState();
            state.attributes[index] = attribute;
        }
        return attribute;
    }

    public static void vertexAttribDivisor(int index, int divisor) {
        if (!validIndex(index)) return;
        if (divisor < 0) {
            GlEmulationLog.warnContractGap("draw_path", "vertex_attribute_divisor",
                    "Vertex attribute divisor exceeds the supported signed range; operation skipped");
            return;
        }
        ArrayState state = boundState;
        if (divisor == 0) {
            if (state == null) return;
            AttributeState existing = state.attributes[index];
            if (existing == null || existing.divisor == 0) return;
            existing.divisor = 0;
            if (existing.enabled) {
                state.externalLodLayoutDirty = true;
            }
            return;
        }
        if (state == null) {
            state = currentState();
        }
        AttributeState attribute = attribute(state, index);
        if (attribute.divisor == divisor) return;
        attribute.divisor = divisor;
        if (attribute.enabled) {
            state.externalLodLayoutDirty = true;
        }
    }

    public static void vertexArrayVertexAttribDivisor(int array, int index, int divisor) {
        if (array != 0 && !((array > 0 && array < FAST_VAO_LIMIT) ? FAST_EXISTS[array] : ARRAYS.contains(array))) return;
        if (!validIndex(index)) return;
        if (divisor < 0) {
            GlEmulationLog.warnContractGap("draw_path", "vertex_attribute_divisor",
                    "Vertex attribute divisor exceeds the supported signed range; operation skipped");
            return;
        }
        ArrayState state = (array == boundId)
                ? boundState
                : ((array >= 0 && array < FAST_VAO_LIMIT) ? FAST_STATES[array] : STATES.get(array));
        if (divisor == 0) {
            if (state == null) return;
            AttributeState existing = state.attributes[index];
            if (existing == null || existing.divisor == 0) return;
            existing.divisor = 0;
            if (existing.enabled) {
                state.externalLodLayoutDirty = true;
            }
            return;
        }
        if (state == null) {
            state = state(array);
        }
        AttributeState attribute = attribute(state, index);
        if (attribute.divisor == divisor) return;
        attribute.divisor = divisor;
        if (attribute.enabled) {
            state.externalLodLayoutDirty = true;
        }
    }

    public static int getVertexAttribDivisor(int index) {
        return getVertexAttribi(index, GL_VERTEX_ATTRIB_ARRAY_DIVISOR);
    }

    public static int getVertexAttribi(int index, int pname) {
        if (!validIndex(index)) return 0;
        ArrayState state = boundState;
        AttributeState attribute = state == null ? null : state.attributes[index];
        return switch (pname) {
            case GL_VERTEX_ATTRIB_ARRAY_ENABLED -> attribute != null && attribute.enabled ? 1 : 0;
            case GL_VERTEX_ATTRIB_ARRAY_SIZE -> attribute == null ? 4 : attribute.size;
            case GL_VERTEX_ATTRIB_ARRAY_TYPE -> attribute == null ? GL_FLOAT : attribute.type;
            case GL_VERTEX_ATTRIB_ARRAY_NORMALIZED -> attribute != null && attribute.normalized ? 1 : 0;
            case GL_VERTEX_ATTRIB_ARRAY_INTEGER -> attribute != null && attribute.integer ? 1 : 0;
            case GL_VERTEX_ATTRIB_ARRAY_STRIDE -> attribute == null ? 0 : attribute.stride;
            case GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING -> attribute == null || attribute.buffer == null ? 0 : attribute.buffer.getId();
            case GL_VERTEX_ATTRIB_ARRAY_DIVISOR -> attribute == null ? 0 : attribute.divisor;
            default -> 0;
        };
    }

    public static long getVertexAttribPointer(int index, int pname) {
        if (!validIndex(index) || pname != GL_VERTEX_ATTRIB_ARRAY_POINTER) return 0L;
        ArrayState state = boundState;
        AttributeState attribute = state == null ? null : state.attributes[index];
        return attribute == null ? 0L : attribute.offset;
    }
}
