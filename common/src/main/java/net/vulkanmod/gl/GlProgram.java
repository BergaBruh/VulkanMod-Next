package net.vulkanmod.gl;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.vulkanmod.compat.gl.TextureUnitLimits;
import net.vulkanmod.vulkan.util.MappedBuffer;
import net.vulkanmod.vulkan.shader.parser.LevititeShaderConverter;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntConsumer;

public final class GlProgram {
    private static int nextShaderId = 1;
    private static int nextProgramId = 1;
    private static int nextUniformLocation = 1;
    private static long nextProgramStateToken = 1L;
    private static final int MAX_FAST_UNIFORM_LOCATIONS = 1 << 16;
    private static final int MAX_FAST_PROGRAMS = 256;

    private static final Int2ReferenceOpenHashMap<Shader> SHADERS = new Int2ReferenceOpenHashMap<>();
    private static final Int2ReferenceOpenHashMap<Program> PROGRAMS = new Int2ReferenceOpenHashMap<>();
    private static final Program[] FAST_PROGRAMS = new Program[MAX_FAST_PROGRAMS];
    private static UniformLocation[] uniformLocationTable = new UniformLocation[256];
    private static final Int2ObjectOpenHashMap<UniformLocation> UNIFORM_LOCATIONS = new Int2ObjectOpenHashMap<>();

    private static int currentProgramId;
    private static Program currentProgram;
    private static final CopyOnWriteArrayList<IntConsumer> LIFECYCLE_LISTENERS = new CopyOnWriteArrayList<>();

    private static Program getProgram(int id) {
        if (id > 0 && id < MAX_FAST_PROGRAMS) {
            return FAST_PROGRAMS[id];
        }
        return PROGRAMS.get(id);
    }

    private static void putUniformLocation(int location, UniformLocation entry) {
        if (location > 0 && location < MAX_FAST_UNIFORM_LOCATIONS) {
            UniformLocation[] table = uniformLocationTable;
            if (location >= table.length) {
                int newLength = table.length;
                while (newLength <= location) {
                    newLength <<= 1;
                }
                table = Arrays.copyOf(table, Math.min(newLength, MAX_FAST_UNIFORM_LOCATIONS));
                uniformLocationTable = table;
            }
            table[location] = entry;
        } else {
            UNIFORM_LOCATIONS.put(location, entry);
        }
    }

    private static UniformLocation getUniformLocationEntry(int location) {
        if (location <= 0) {
            return null;
        }
        UniformLocation[] table = uniformLocationTable;
        if (location < table.length) {
            return table[location];
        }
        return UNIFORM_LOCATIONS.get(location);
    }

    private static void removeUniformLocation(int location) {
        if (location > 0 && location < uniformLocationTable.length) {
            uniformLocationTable[location] = null;
        } else {
            UNIFORM_LOCATIONS.remove(location);
        }
    }

    public static AutoCloseable addLifecycleListener(IntConsumer listener) {
        java.util.Objects.requireNonNull(listener, "listener");
        IntConsumer subscription = listener::accept;
        LIFECYCLE_LISTENERS.add(subscription);
        return () -> LIFECYCLE_LISTENERS.remove(subscription);
    }

    private static void notifyLifecycleListeners(int program) {
        RuntimeException failure = null;
        for (IntConsumer listener : LIFECYCLE_LISTENERS) {
            try { listener.accept(program); }
            catch (RuntimeException error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    private GlProgram() {
    }

    public static int createShader(int type) {
        int id = nextShaderId++;
        SHADERS.put(id, new Shader(type));
        return id;
    }

    public static void shaderSource(int shader, CharSequence source) {
        Shader shaderObj = SHADERS.get(shader);
        if (shaderObj != null) {
            shaderObj.source = source != null ? source.toString() : "";
        }
    }

    public static void compileShader(int shader) {
        Shader shaderObj = SHADERS.get(shader);
        if (shaderObj != null) {
            shaderObj.compiledSource = shaderObj.source;
            shaderObj.compiled = true;
        }
    }

    public static int getShaderi(int shader, int pname) {
        return GL20.GL_TRUE;
    }

    public static String getShaderInfoLog(int shader) {
        return "";
    }

    public static void deleteShader(int shader) {
        Shader owner = SHADERS.get(shader);
        if (owner == null) return;
        owner.deleteRequested = true;
        if (owner.attachmentCount == 0) SHADERS.remove(shader);
    }

    public static boolean isShader(int shader) {
        return SHADERS.containsKey(shader);
    }

    public static int createProgram() {
        int id = nextProgramId++;
        Program created = new Program(nextProgramStateToken++);
        PROGRAMS.put(id, created);
        if (id > 0 && id < MAX_FAST_PROGRAMS) {
            FAST_PROGRAMS[id] = created;
        }
        return id;
    }

    public static void attachShader(int program, int shader) {
        Program programObj = getProgram(program);
        Shader source = SHADERS.get(shader);
        if (programObj != null && source != null && !programObj.attachedShaders.containsKey(shader)) {
            programObj.attachedShaders.put(shader, source);
            source.attachmentCount++;
        }
    }

    public static void detachShader(int program, int shader) {
        Program owner = getProgram(program);
        if (owner != null) {
            Shader detached = owner.attachedShaders.remove(shader);
            if (detached != null) releaseShader(shader, detached);
        }
    }

    public static LinkedProgram linkedProgram(int program) {
        Program owner = getProgram(program);
        return owner != null ? owner.linkedProgram : null;
    }


    public record ShaderSource(int shaderId, int type, String source, boolean compiled) {}


    public record LinkedProgram(long generation, List<ShaderSource> shaders,
                                Map<String, Integer> attributeBindings) {
        public LinkedProgram {
            shaders = List.copyOf(shaders);
            attributeBindings = Map.copyOf(attributeBindings);
        }
    }

    public static void bindAttribLocation(int program, int index, CharSequence name) {
        Program programObj = getProgram(program);
        if (programObj != null && name != null) {
            programObj.explicitAttributeBindings.put(name.toString(), index);
            programObj.attributeLocations.put(name.toString(), index);
        }
    }

    public static void linkProgram(int program) {
        Program programObj = getProgram(program);
        if (programObj != null) {
            int[] ids = programObj.attachedShaders.keySet().toIntArray();
            Arrays.sort(ids);
            List<ShaderSource> sources = new ArrayList<>(ids.length);
            for (int id : ids) {
                Shader shader = programObj.attachedShaders.get(id);
                sources.add(new ShaderSource(id, shader.type, shader.compiledSource, shader.compiled));
            }
            LinkedProgram captured = new LinkedProgram(programObj.linkGeneration + 1, sources,
                    programObj.explicitAttributeBindings);
            LevititeProgramReflection reflection = LevititeProgramReflection.tryCreate(captured);
            clearUniforms(programObj);
            programObj.linkGeneration = captured.generation();
            programObj.stateToken = nextProgramStateToken++;
            programObj.linkedProgram = captured;
            programObj.linked = true;
            programObj.reflection = reflection;
            initializeReflectedUniforms(programObj);
            programObj.storageRevision++;
            notifyLifecycleListeners(program);
        }
    }

    public static int getProgrami(int program, int pname) {
        Program owner = getProgram(program);
        LevititeProgramReflection reflection = owner != null ? owner.reflection : null;
        if (reflection != null) {
            switch (pname) {
                case GL20.GL_ACTIVE_UNIFORMS: return reflection.uniforms().size();
                case GL20.GL_ACTIVE_ATTRIBUTES: return reflection.attributes().size();
                case GL20.GL_ACTIVE_UNIFORM_MAX_LENGTH: return reflection.uniformMaxNameLength();
                case GL20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH: return reflection.attributeMaxNameLength();
            }
        }
        return switch (pname) {

            case GL20.GL_ACTIVE_UNIFORMS, GL20.GL_ACTIVE_ATTRIBUTES,
                    GL20.GL_ACTIVE_UNIFORM_MAX_LENGTH, GL20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH,
                    GL20.GL_INFO_LOG_LENGTH, GL20.GL_ATTACHED_SHADERS,
                    GL_ACTIVE_UNIFORM_BLOCKS, GL_ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH,
                    GL_PROGRAM_BINARY_LENGTH -> 0;
            case GL20.GL_DELETE_STATUS -> GL20.GL_FALSE;

            default -> GL20.GL_TRUE;
        };
    }

    private static final int GL_ACTIVE_UNIFORM_BLOCKS = 0x8A36;
    private static final int GL_ACTIVE_UNIFORM_BLOCK_MAX_NAME_LENGTH = 0x8A35;
    private static final int GL_PROGRAM_BINARY_LENGTH = 0x8741;

    public static String getProgramInfoLog(int program) {
        return "";
    }


    public record ActiveVariable(String name, int size, int type) {}

    public static ActiveVariable activeUniform(int program, int index) {
        Program owner = getProgram(program);
        return owner != null && index >= 0 && index < owner.activeUniforms.size()
                ? owner.activeUniforms.get(index) : null;
    }

    public static ActiveVariable activeAttribute(int program, int index) {
        Program owner = getProgram(program);
        return owner != null && index >= 0 && index < owner.activeAttributes.size()
                ? owner.activeAttributes.get(index) : null;
    }

    public static LevititeShaderConverter.Result convertedProgram(int program) {
        Program owner = getProgram(program);
        return owner != null && owner.reflection != null ? owner.reflection.conversion() : null;
    }

    public static void useProgram(int program) {
        if (program == currentProgramId) {
            return;
        }
        if (program == 0) {
            currentProgramId = 0;
            currentProgram = null;
            return;
        }
        Program programObj = getProgram(program);
        if (programObj != null) {
            currentProgramId = program;
            currentProgram = programObj;
        } else {
            currentProgramId = 0;
            currentProgram = null;
        }
    }

    public static boolean isProgram(int program) {
        if (program == 0) {
            return true;
        }
        if (program > 0 && program < MAX_FAST_PROGRAMS) {
            return FAST_PROGRAMS[program] != null;
        }
        return PROGRAMS.containsKey(program);
    }

    public static void deleteProgram(int program) {
        if (program > 0 && program < MAX_FAST_PROGRAMS) {
            FAST_PROGRAMS[program] = null;
        }
        Program removed = PROGRAMS.remove(program);
        if (removed != null) {
            removed.stateToken = 0L;
            for (var entry : removed.attachedShaders.int2ReferenceEntrySet()) {
                releaseShader(entry.getIntKey(), entry.getValue());
            }
            removed.attachedShaders.clear();
            clearUniforms(removed);
        }
        if (currentProgramId == program) {
            currentProgramId = 0;
            currentProgram = null;
        }
        if (removed != null) {
            notifyLifecycleListeners(program);
        }
    }

    public static int currentProgramId() {
        return currentProgramId;
    }

    public static long linkGeneration(int program) {
        Program programObj = getProgram(program);
        return programObj != null ? programObj.linkGeneration : 0L;
    }

    public static long currentProgramStateToken() {
        Program programObj = currentProgram;
        return programObj != null ? programObj.stateToken : 0L;
    }

    public static int currentProgramStorageRevision() {
        Program programObj = currentProgram;
        return programObj != null ? programObj.storageRevision : 0;
    }

    public static UniformSlot resolveCurrentUniformSlot(String name) {
        Program programObj = currentProgram;
        if (programObj == null || name == null) {
            return null;
        }
        UniformValue direct = programObj.uniformValues.get(name);
        if (direct != null) {
            return new UniformSlot(direct, null);
        }
        if (programObj.reflection != null) {
            UniformLocation alias = ownedLocation(programObj, name);
            if (alias != null && alias.value != null) {
                return new UniformSlot(null, alias);
            }
        }
        return null;
    }

    public static int getAttribLocation(int program, CharSequence name) {
        Program programObj = getProgram(program);
        if (programObj == null || name == null) {
            return -1;
        }

        if (programObj.reflection != null) {
            return programObj.reflectedAttributeLocations.getOrDefault(name.toString(), -1);
        }

        return programObj.attributeLocations.computeIfAbsent(name.toString(), ignored -> {
            String lowerName = name.toString().toLowerCase(Locale.ROOT);
            if (lowerName.contains("position")) {
                return 0;
            }
            if (lowerName.contains("color")) {
                return 1;
            }
            return programObj.attributeLocations.size();
        });
    }

    public static int getUniformLocation(int program, CharSequence name) {
        Program programObj = getProgram(program);
        if (programObj == null || name == null) {
            return -1;
        }

        if (programObj.reflection != null) {
            return programObj.uniformLocations.getOrDefault(name.toString(), -1);
        }

        return programObj.uniformLocations.computeIfAbsent(name.toString(), uniformName -> {
            int location = nextUniformLocation++;
            putUniformLocation(location, new UniformLocation(programObj, uniformName));
            return location;
        });
    }

    public static void uniform1i(int location, int value) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 1) {
            if (type == 0) {
                if (val.ints != null && val.ints.length >= 1 && val.floats.length >= 1) {
                    int off = target.offset;
                    val.floats[off] = value;
                    val.ints[off] = value;
                    val.markWrittenAndSync();
                    return;
                }
            } else if (type == GL20.GL_SAMPLER_2D) {
                if (value < 0 || value >= TextureUnitLimits.COMBINED) return;
                int off = target.offset;
                val.floats[off] = value;
                if (val.ints != null) {
                    val.ints[off] = value;
                }
                val.markWrittenAndSync();
                return;
            } else if (type == GL20.GL_INT) {
                int off = target.offset;
                val.floats[off] = value;
                if (val.ints != null) {
                    val.ints[off] = value;
                }
                val.markWrittenAndSync();
                return;
            }
        }
        target = prepareWrite(location, GL20.GL_INT, 1, 1);
        if (target != null) {
            if (target.type == GL20.GL_SAMPLER_2D && (value < 0 || value >= TextureUnitLimits.COMBINED)) return;
            target.value.floats[target.offset] = value;
            if (target.value.ints != null) {
                target.value.ints[target.offset] = value;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform1f(int location, float value) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 1
                && ((type == 0 && val.ints == null && val.floats.length >= 1) || type == GL20.GL_FLOAT)) {
            val.floats[target.offset] = value;
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_FLOAT, 1, 1);
        if (target != null) {
            target.value.floats[target.offset] = value;
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform2f(int location, float x, float y) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 2
                && ((type == 0 && val.ints == null && val.floats.length >= 2) || type == GL20.GL_FLOAT_VEC2)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_FLOAT_VEC2, 2, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform3f(int location, float x, float y, float z) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 3
                && ((type == 0 && val.ints == null && val.floats.length >= 3) || type == GL20.GL_FLOAT_VEC3)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            floats[off + 2] = z;
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_FLOAT_VEC3, 3, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            target.value.floats[target.offset + 2] = z;
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform2i(int location, int x, int y) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 2
                && ((type == 0 && val.ints != null && val.ints.length >= 2 && val.floats.length >= 2)
                || type == GL20.GL_INT_VEC2)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            if (val.ints != null) {
                int[] ints = val.ints;
                ints[off] = x;
                ints[off + 1] = y;
            }
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_INT_VEC2, 2, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform3i(int location, int x, int y, int z) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 3
                && ((type == 0 && val.ints != null && val.ints.length >= 3 && val.floats.length >= 3)
                || type == GL20.GL_INT_VEC3)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            floats[off + 2] = z;
            if (val.ints != null) {
                int[] ints = val.ints;
                ints[off] = x;
                ints[off + 1] = y;
                ints[off + 2] = z;
            }
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_INT_VEC3, 3, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            target.value.floats[target.offset + 2] = z;
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
                target.value.ints[target.offset + 2] = z;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform4i(int location, int x, int y, int z, int w) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 4
                && ((type == 0 && val.ints != null && val.ints.length >= 4 && val.floats.length >= 4)
                || type == GL20.GL_INT_VEC4)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            floats[off + 2] = z;
            floats[off + 3] = w;
            if (val.ints != null) {
                int[] ints = val.ints;
                ints[off] = x;
                ints[off + 1] = y;
                ints[off + 2] = z;
                ints[off + 3] = w;
            }
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_INT_VEC4, 4, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            target.value.floats[target.offset + 2] = z;
            target.value.floats[target.offset + 3] = w;
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
                target.value.ints[target.offset + 2] = z;
                target.value.ints[target.offset + 3] = w;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform1ui(int location, int v0) {
        UniformLocation target = prepareWrite(location, GL11.GL_UNSIGNED_INT, 1, 1);
        if (target != null) {
            target.value.floats[target.offset] = (float) Integer.toUnsignedLong(v0);
            if (target.value.ints != null) {
                target.value.ints[target.offset] = v0;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform2ui(int location, int x, int y) {
        UniformLocation target = prepareWrite(location, GL30.GL_UNSIGNED_INT_VEC2, 2, 1);
        if (target != null) {
            target.value.floats[target.offset] = (float) Integer.toUnsignedLong(x);
            target.value.floats[target.offset + 1] = (float) Integer.toUnsignedLong(y);
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform3ui(int location, int x, int y, int z) {
        UniformLocation target = prepareWrite(location, GL30.GL_UNSIGNED_INT_VEC3, 3, 1);
        if (target != null) {
            target.value.floats[target.offset] = (float) Integer.toUnsignedLong(x);
            target.value.floats[target.offset + 1] = (float) Integer.toUnsignedLong(y);
            target.value.floats[target.offset + 2] = (float) Integer.toUnsignedLong(z);
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
                target.value.ints[target.offset + 2] = z;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform4ui(int location, int x, int y, int z, int w) {
        UniformLocation target = prepareWrite(location, GL30.GL_UNSIGNED_INT_VEC4, 4, 1);
        if (target != null) {
            target.value.floats[target.offset] = (float) Integer.toUnsignedLong(x);
            target.value.floats[target.offset + 1] = (float) Integer.toUnsignedLong(y);
            target.value.floats[target.offset + 2] = (float) Integer.toUnsignedLong(z);
            target.value.floats[target.offset + 3] = (float) Integer.toUnsignedLong(w);
            if (target.value.ints != null) {
                target.value.ints[target.offset] = x;
                target.value.ints[target.offset + 1] = y;
                target.value.ints[target.offset + 2] = z;
                target.value.ints[target.offset + 3] = w;
            }
            target.value.markWrittenAndSync();
        }
    }

    public static void uniformiv(int location, int components, IntBuffer value) {
        uniformIntVector(location, components, false, value);
    }

    public static void uniformiv(int location, int components, int[] value) {
        uniformIntVector(location, components, false, value);
    }

    public static void uniformiv(int location, int components, int count, long value) {
        uniformIntVector(location, components, false, count, value);
    }

    public static void uniformuiv(int location, int components, IntBuffer value) {
        uniformIntVector(location, components, true, value);
    }

    public static void uniformuiv(int location, int components, int[] value) {
        uniformIntVector(location, components, true, value);
    }

    public static void uniformuiv(int location, int components, int count, long value) {
        uniformIntVector(location, components, true, count, value);
    }

    private static void uniformIntVector(int location, int components, boolean unsigned, IntBuffer value) {
        if (value == null || components < 1 || components > 4) return;
        int elementCount = value.remaining() / components;
        if (elementCount <= 0) return;
        UniformLocation target = prepareWrite(location, intUniformType(components, unsigned), components, elementCount);
        if (target == null) return;
        int totalInts = target.writeCount(elementCount) * components;
        int base = value.position();
        if (target.type == GL20.GL_SAMPLER_2D) {
            int maxUnits = TextureUnitLimits.COMBINED;
            for (int i = 0; i < totalInts; i++) {
                int v = value.get(base + i);
                if (v < 0 || v >= maxUnits) return;
            }
        }
        for (int i = 0; i < totalInts; i++) {
            int v = value.get(base + i);
            target.value.floats[target.offset + i] = unsigned ? (float) Integer.toUnsignedLong(v) : v;
            if (target.value.ints != null) {
                target.value.ints[target.offset + i] = v;
            }
        }
        target.value.markWrittenAndSync();
    }

    private static void uniformIntVector(int location, int components, boolean unsigned, int[] value) {
        if (value == null || components < 1 || components > 4) return;
        int elementCount = value.length / components;
        if (elementCount <= 0) return;
        UniformLocation target = prepareWrite(location, intUniformType(components, unsigned), components, elementCount);
        if (target == null) return;
        int totalInts = target.writeCount(elementCount) * components;
        if (target.type == GL20.GL_SAMPLER_2D) {
            int maxUnits = TextureUnitLimits.COMBINED;
            for (int i = 0; i < totalInts; i++) {
                int v = value[i];
                if (v < 0 || v >= maxUnits) return;
            }
        }
        for (int i = 0; i < totalInts; i++) {
            int v = value[i];
            target.value.floats[target.offset + i] = unsigned ? (float) Integer.toUnsignedLong(v) : v;
            if (target.value.ints != null) {
                target.value.ints[target.offset + i] = v;
            }
        }
        target.value.markWrittenAndSync();
    }

    private static void uniformIntVector(int location, int components, boolean unsigned, int count, long value) {
        if (value == 0 || count <= 0 || components < 1 || components > 4 || count > Integer.MAX_VALUE / components) return;
        UniformLocation target = prepareWrite(location, intUniformType(components, unsigned), components, count);
        if (target == null) return;
        int totalInts = target.writeCount(count) * components;
        if (target.type == GL20.GL_SAMPLER_2D) {
            int maxUnits = TextureUnitLimits.COMBINED;
            for (int i = 0; i < totalInts; i++) {
                int v = MemoryUtil.memGetInt(value + (long) i * Integer.BYTES);
                if (v < 0 || v >= maxUnits) return;
            }
        }
        for (int i = 0; i < totalInts; i++) {
            int v = MemoryUtil.memGetInt(value + (long) i * Integer.BYTES);
            target.value.floats[target.offset + i] = unsigned ? (float) Integer.toUnsignedLong(v) : v;
            if (target.value.ints != null) {
                target.value.ints[target.offset + i] = v;
            }
        }
        target.value.markWrittenAndSync();
    }

    private static int intUniformType(int components, boolean unsigned) {
        if (unsigned) {
            return switch (components) {
                case 1 -> GL11.GL_UNSIGNED_INT;
                case 2 -> GL30.GL_UNSIGNED_INT_VEC2;
                case 3 -> GL30.GL_UNSIGNED_INT_VEC3;
                default -> GL30.GL_UNSIGNED_INT_VEC4;
            };
        }
        return switch (components) {
            case 1 -> GL20.GL_INT;
            case 2 -> GL20.GL_INT_VEC2;
            case 3 -> GL20.GL_INT_VEC3;
            default -> GL20.GL_INT_VEC4;
        };
    }

    private static boolean isIntegerUniformType(int type) {
        return type == GL20.GL_INT
                || type == GL20.GL_INT_VEC2
                || type == GL20.GL_INT_VEC3
                || type == GL20.GL_INT_VEC4
                || type == GL11.GL_UNSIGNED_INT
                || type == GL30.GL_UNSIGNED_INT_VEC2
                || type == GL30.GL_UNSIGNED_INT_VEC3
                || type == GL30.GL_UNSIGNED_INT_VEC4;
    }

    public static void uniform4f(int location, float x, float y, float z, float w) {
        Program programObj = currentProgram;
        if (programObj == null || location <= 0) return;
        UniformLocation[] table = uniformLocationTable;
        UniformLocation target = (location < table.length) ? table[location] : UNIFORM_LOCATIONS.get(location);
        if (target == null || target.owner != programObj) return;
        UniformValue val = target.value;
        int type = target.type;
        if (val != null && target.components == 4
                && ((type == 0 && val.ints == null && val.floats.length >= 4) || type == GL20.GL_FLOAT_VEC4)) {
            int off = target.offset;
            float[] floats = val.floats;
            floats[off] = x;
            floats[off + 1] = y;
            floats[off + 2] = z;
            floats[off + 3] = w;
            val.markWrittenAndSync();
            return;
        }
        target = prepareWrite(location, GL20.GL_FLOAT_VEC4, 4, 1);
        if (target != null) {
            target.value.floats[target.offset] = x;
            target.value.floats[target.offset + 1] = y;
            target.value.floats[target.offset + 2] = z;
            target.value.floats[target.offset + 3] = w;
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform1fv(int location, FloatBuffer value) {
        if (value == null || !value.hasRemaining()) return;
        UniformLocation target = prepareWrite(location, GL20.GL_FLOAT, 1, value.remaining());
        if (target == null) return;
        value.get(value.position(), target.value.floats, target.offset, target.writeCount(value.remaining()));
        target.value.markWrittenAndSync();
    }

    public static void uniform1fv(int location, float[] value) {
        if (value == null || value.length == 0) return;
        UniformLocation target = prepareWrite(location, GL20.GL_FLOAT, 1, value.length);
        if (target != null) {
            System.arraycopy(value, 0, target.value.floats, target.offset, target.writeCount(value.length));
            target.value.markWrittenAndSync();
        }
    }

    public static void uniform1fv(int location, int count, long value) {
        if (value == 0 || count <= 0) return;
        UniformLocation target = prepareWrite(location, GL20.GL_FLOAT, 1, count);
        if (target == null) return;
        int writableCount = target.writeCount(count);
        for (int i = 0; i < writableCount; i++) {
            target.value.floats[target.offset + i] = MemoryUtil.memGetFloat(value + i * (long) Float.BYTES);
        }
        target.value.markWrittenAndSync();
    }

    public static void uniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
        uniformMatrix(location, transpose, 3, value);
    }

    public static void uniformMatrix3fv(int location, boolean transpose, float[] value) {
        uniformMatrix(location, transpose, 3, value);
    }

    public static void uniformMatrix3fv(int location, int count, boolean transpose, long value) {
        uniformMatrix(location, transpose, 3, count, value);
    }

    public static void uniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
        uniformMatrix(location, transpose, 4, value);
    }

    public static void uniformMatrix4fv(int location, boolean transpose, float[] value) {
        uniformMatrix(location, transpose, 4, value);
    }

    public static void uniformMatrix4fv(int location, int count, boolean transpose, long value) {
        uniformMatrix(location, transpose, 4, count, value);
    }

    private static void uniformMatrix(int location, boolean transpose, int dimension, FloatBuffer value) {
        if (value == null) return;
        int width = dimension * dimension;
        int floatCount = value.remaining() / width * width;
        if (floatCount == 0) return;
        UniformLocation target = prepareWrite(location, matrixType(dimension), width, floatCount / width);
        if (target == null) return;
        floatCount = target.writeCount(floatCount / width) * width;
        value.get(value.position(), target.value.floats, target.offset, floatCount);
        if (transpose) transposeMatrices(target.value.floats, target.offset, dimension, floatCount);
        target.value.markWrittenAndSync();
    }

    private static void uniformMatrix(int location, boolean transpose, int dimension, float[] value) {
        if (value == null) return;
        int width = dimension * dimension;
        int floatCount = value.length / width * width;
        if (floatCount == 0) return;
        UniformLocation target = prepareWrite(location, matrixType(dimension), width, floatCount / width);
        if (target == null) return;
        floatCount = target.writeCount(floatCount / width) * width;
        System.arraycopy(value, 0, target.value.floats, target.offset, floatCount);
        if (transpose) transposeMatrices(target.value.floats, target.offset, dimension, floatCount);
        target.value.markWrittenAndSync();
    }

    private static void uniformMatrix(int location, boolean transpose, int dimension, int count, long value) {
        int width = dimension * dimension;
        if (value == 0 || count <= 0 || count > Integer.MAX_VALUE / width) return;
        int floatCount = count * width;
        UniformLocation target = prepareWrite(location, matrixType(dimension), width, count);
        if (target == null) return;
        floatCount = target.writeCount(count) * width;
        for (int i = 0; i < floatCount; i++) {
            target.value.floats[target.offset + i] = MemoryUtil.memGetFloat(value + i * (long) Float.BYTES);
        }
        if (transpose) transposeMatrices(target.value.floats, target.offset, dimension, floatCount);
        target.value.markWrittenAndSync();
    }

    private static int matrixType(int dimension) {
        return dimension == 3 ? GL20.GL_FLOAT_MAT3 : GL20.GL_FLOAT_MAT4;
    }

    private static void transposeMatrices(float[] values, int offset, int dimension, int floatCount) {
        int width = dimension * dimension;

        for (int base = offset; base < offset + floatCount; base += width) {
            for (int column = 0; column < dimension; column++) {
                for (int row = column + 1; row < dimension; row++) {
                    int first = base + column * dimension + row;
                    int second = base + row * dimension + column;
                    float saved = values[first];
                    values[first] = values[second];
                    values[second] = saved;
                }
            }
        }
    }

    public static float[] getFloatUniform(String name) {
        Program programObj = currentProgram;
        if (programObj == null) {
            return null;
        }

        UniformValue value = programObj.uniformValues.get(name);
        if (value == null && programObj.reflection != null) {
            UniformLocation alias = ownedLocation(programObj, name);
            return alias != null ? Arrays.copyOfRange(alias.value.floats, alias.offset, alias.offset + alias.components) : null;
        }
        return value != null ? value.floats : null;
    }

    public static int[] getIntUniform(String name) {
        Program programObj = currentProgram;
        if (programObj == null) {
            return null;
        }

        UniformValue value = programObj.uniformValues.get(name);
        if (value == null && programObj.reflection != null) {
            UniformLocation alias = ownedLocation(programObj, name);
            return alias != null && alias.value.ints != null
                    ? Arrays.copyOfRange(alias.value.ints, alias.offset, alias.offset + alias.components) : null;
        }
        return value != null ? value.ints : null;
    }

    public static float[] getWrittenFloatUniform(String name) {
        Program programObj = currentProgram;
        if (programObj == null || name == null) {
            return null;
        }

        UniformValue value = programObj.uniformValues.get(name);
        if (value != null) {
            return value.written ? value.floats : null;
        }
        if (programObj.reflection != null) {
            UniformLocation alias = ownedLocation(programObj, name);
            return alias != null && alias.value != null && alias.value.written
                    ? Arrays.copyOfRange(alias.value.floats, alias.offset, alias.offset + alias.components) : null;
        }
        return null;
    }

    public static int[] getWrittenIntUniform(String name) {
        Program programObj = currentProgram;
        if (programObj == null || name == null) {
            return null;
        }

        UniformValue value = programObj.uniformValues.get(name);
        if (value != null) {
            return value.written ? value.ints : null;
        }
        if (programObj.reflection != null) {
            UniformLocation alias = ownedLocation(programObj, name);
            return alias != null && alias.value != null && alias.value.written && alias.value.ints != null
                    ? Arrays.copyOfRange(alias.value.ints, alias.offset, alias.offset + alias.components) : null;
        }
        return null;
    }

    public static MappedBuffer uniformBuffer(int program, String name) {
        Program owner = getProgram(program);
        if (owner == null || !owner.linked || name == null) return null;
        UniformValue value = owner.uniformValues.get(name);
        if (value == null && owner.reflection != null) {
            UniformLocation alias = ownedLocation(owner, name);
            if (alias != null) value = alias.value;
        }


        return value != null ? value.mappedBuffer() : null;
    }

    private static UniformLocation prepareWrite(int location, int type, int components, int count) {
        if (count <= 0 || count > Integer.MAX_VALUE / components) return null;
        Program programObj = currentProgram;
        if (programObj == null) {
            return null;
        }
        UniformLocation uniformLocation = getUniformLocationEntry(location);
        if (uniformLocation == null || uniformLocation.owner != programObj) {
            return null;
        }

        if (uniformLocation.type != 0) {
            boolean matrixType = type == GL20.GL_FLOAT_MAT3 || type == GL20.GL_FLOAT_MAT4;
            if (!matchesReflectedType(uniformLocation.type, type) || uniformLocation.components != components
                    || (uniformLocation.arraySize == 1 && count != 1 && !matrixType)) return null;
            return uniformLocation;
        }

        int floatCount = components * count;
        int intCount = isIntegerUniformType(type) ? floatCount : 0;
        UniformValue value = uniformLocation.value;
        if (value == null || !hasCapacity(value, floatCount, intCount)) {
            String name = uniformLocation.name;
            value = programObj.uniformValues.get(name);
            if (value == null || !hasCapacity(value, floatCount, intCount)) {
                value = new UniformValue(new float[floatCount], intCount > 0 ? new int[intCount] : null);
                programObj.uniformValues.put(name, value);
                programObj.storageRevision++;
            }
            uniformLocation.value = value;
        }

        uniformLocation.components = components;
        return uniformLocation;
    }

    private static boolean matchesReflectedType(int reflectedType, int writeType) {
        if (reflectedType == writeType) {
            return true;
        }
        return switch (reflectedType) {
            case GL20.GL_SAMPLER_2D -> writeType == GL20.GL_INT;
            case GL20.GL_BOOL -> writeType == GL20.GL_INT || writeType == GL11.GL_UNSIGNED_INT || writeType == GL20.GL_FLOAT;
            case GL20.GL_BOOL_VEC2 -> writeType == GL20.GL_INT_VEC2 || writeType == GL30.GL_UNSIGNED_INT_VEC2 || writeType == GL20.GL_FLOAT_VEC2;
            case GL20.GL_BOOL_VEC3 -> writeType == GL20.GL_INT_VEC3 || writeType == GL30.GL_UNSIGNED_INT_VEC3 || writeType == GL20.GL_FLOAT_VEC3;
            case GL20.GL_BOOL_VEC4 -> writeType == GL20.GL_INT_VEC4 || writeType == GL30.GL_UNSIGNED_INT_VEC4 || writeType == GL20.GL_FLOAT_VEC4;
            default -> false;
        };
    }

    private static UniformLocation ownedLocation(Program owner, String name) {
        Integer location = owner.uniformLocations.get(name);
        return location != null ? getUniformLocationEntry(location.intValue()) : null;
    }

    private static void initializeReflectedUniforms(Program owner) {
        owner.activeUniforms = List.of();
        owner.activeAttributes = List.of();
        owner.reflectedAttributeLocations.clear();
        if (owner.reflection == null) return;
        List<ActiveVariable> uniforms = new ArrayList<>();
        for (LevititeProgramReflection.Variable field : owner.reflection.uniforms()) {
            String name = field.size() > 1 ? field.name().substring(0, field.name().length() - 3) : field.name();
            int count = Math.multiplyExact(field.size(), field.components());
            UniformValue value = new UniformValue(new float[count], field.integer() ? new int[count] : null);
            owner.uniformValues.put(name, value);
            for (int index = 0; index < field.size(); index++) {
                int location = nextUniformLocation++;
                UniformLocation alias = new UniformLocation(owner, name, index * field.components(),
                        field.type(), field.size(), field.components(), value);
                putUniformLocation(location, alias);
                if (index == 0) owner.uniformLocations.put(name, location);
                if (field.size() > 1) owner.uniformLocations.put(name + "[" + index + "]", location);
            }
            uniforms.add(new ActiveVariable(field.name(), field.size(), field.type()));
        }
        owner.activeUniforms = List.copyOf(uniforms);
        List<ActiveVariable> attributes = new ArrayList<>();
        for (LevititeProgramReflection.Variable input : owner.reflection.attributes()) {
            attributes.add(new ActiveVariable(input.name(), input.size(), input.type()));
            owner.reflectedAttributeLocations.put(input.name(), input.location());
        }
        owner.activeAttributes = List.copyOf(attributes);
    }

    private static UniformLocation readableUniform(int program, int location) {
        Program owner = (program == currentProgramId) ? currentProgram : getProgram(program);
        UniformLocation entry = getUniformLocationEntry(location);
        if (owner == null || !owner.linked || entry == null || entry.owner != owner || entry.value == null) return null;
        return entry;
    }

    public static float getUniformf(int program, int location) {
        UniformLocation entry = readableUniform(program, location);
        return entry != null ? readFloat(entry, 0) : 0;
    }

    public static int getUniformi(int program, int location) {
        UniformLocation entry = readableUniform(program, location);
        return entry != null ? readInt(entry, 0) : 0;
    }

    public static void getUniformfv(int program, int location, FloatBuffer output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == null) return;
        int count = Math.min(entry.components, output.remaining());
        for (int i = 0; i < count; i++) output.put(output.position() + i, readFloat(entry, i));
    }

    public static void getUniformfv(int program, int location, float[] output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == null) return;
        int count = Math.min(entry.components, output.length);
        for (int i = 0; i < count; i++) output[i] = readFloat(entry, i);
    }

    public static void getUniformfv(int program, int location, long output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == 0) return;
        for (int i = 0; i < entry.components; i++) MemoryUtil.memPutFloat(output + (long) i * Float.BYTES, readFloat(entry, i));
    }

    public static void getUniformiv(int program, int location, IntBuffer output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == null) return;
        int count = Math.min(entry.components, output.remaining());
        for (int i = 0; i < count; i++) output.put(output.position() + i, readInt(entry, i));
    }

    public static void getUniformiv(int program, int location, int[] output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == null) return;
        int count = Math.min(entry.components, output.length);
        for (int i = 0; i < count; i++) output[i] = readInt(entry, i);
    }

    public static void getUniformiv(int program, int location, long output) {
        UniformLocation entry = readableUniform(program, location);
        if (entry == null || output == 0) return;
        for (int i = 0; i < entry.components; i++) MemoryUtil.memPutInt(output + (long) i * Integer.BYTES, readInt(entry, i));
    }

    private static float readFloat(UniformLocation entry, int component) {
        int index = entry.offset + component;
        return entry.value.ints != null ? entry.value.ints[index] : entry.value.floats[index];
    }

    private static int readInt(UniformLocation entry, int component) {
        int index = entry.offset + component;
        return entry.value.ints != null ? entry.value.ints[index] : Math.round(entry.value.floats[index]);
    }

    private static void clearUniforms(Program program) {
        for (int location : program.uniformLocations.values()) {
            removeUniformLocation(location);
        }
        program.uniformLocations.clear();
        program.uniformValues.clear();
        program.storageRevision++;
    }

    private static void releaseShader(int id, Shader shader) {
        shader.attachmentCount--;
        if (shader.attachmentCount == 0 && shader.deleteRequested) SHADERS.remove(id);
    }

    private static boolean hasCapacity(UniformValue value, int floatCount, int intCount) {
        return value.floats.length >= floatCount
                && (intCount == 0 ? value.ints == null : value.ints != null && value.ints.length >= intCount);
    }

    private static final class Shader {
        final int type;
        String source = "";
        String compiledSource = "";
        boolean compiled;
        int attachmentCount;
        boolean deleteRequested;

        Shader(int type) {
            this.type = type;
        }
    }

    private static final class Program {
        final Int2ReferenceOpenHashMap<Shader> attachedShaders = new Int2ReferenceOpenHashMap<>();
        final Map<String, Integer> explicitAttributeBindings = new HashMap<>();
        final Map<String, Integer> attributeLocations = new HashMap<>();
        final Map<String, Integer> uniformLocations = new HashMap<>();
        final Map<String, UniformValue> uniformValues = new HashMap<>();
        final Map<String, Integer> reflectedAttributeLocations = new HashMap<>();
        List<ActiveVariable> activeUniforms = List.of();
        List<ActiveVariable> activeAttributes = List.of();
        LevititeProgramReflection reflection;
        long linkGeneration;
        long stateToken;
        int storageRevision;
        LinkedProgram linkedProgram;
        boolean linked;

        Program(long stateToken) {
            this.stateToken = stateToken;
        }
    }

    public static final class UniformSlot {
        private final UniformValue directValue;
        private final UniformLocation aliasLocation;

        private UniformSlot(UniformValue directValue, UniformLocation aliasLocation) {
            this.directValue = directValue;
            this.aliasLocation = aliasLocation;
        }

        public float[] writtenFloats() {
            if (directValue != null) {
                return directValue.written ? directValue.floats : null;
            }
            if (aliasLocation != null && aliasLocation.value != null && aliasLocation.value.written) {
                return Arrays.copyOfRange(aliasLocation.value.floats, aliasLocation.offset,
                        aliasLocation.offset + aliasLocation.components);
            }
            return null;
        }

        public int[] writtenInts() {
            if (directValue != null) {
                return directValue.written ? directValue.ints : null;
            }
            if (aliasLocation != null && aliasLocation.value != null && aliasLocation.value.written
                    && aliasLocation.value.ints != null) {
                return Arrays.copyOfRange(aliasLocation.value.ints, aliasLocation.offset,
                        aliasLocation.offset + aliasLocation.components);
            }
            return null;
        }

        public long writeVersion() {
            if (directValue != null) {
                return directValue.writeVersion;
            }
            return aliasLocation != null && aliasLocation.value != null ? aliasLocation.value.writeVersion : -1L;
        }
    }

    private static final class UniformValue {
        final float[] floats;
        final int[] ints;
        boolean written;
        long writeVersion;
        private MappedBuffer mapped;

        UniformValue(float[] floats, int[] ints) {
            this.floats = floats;
            this.ints = ints;
        }

        MappedBuffer mappedBuffer() {
            if (mapped == null) {


                ByteBuffer storage = ByteBuffer.allocateDirect(Math.multiplyExact(floats.length, Float.BYTES))
                        .order(ByteOrder.nativeOrder());
                mapped = MappedBuffer.createFromBuffer(storage);
                syncMapped();
            }
            return mapped;
        }

        void markWrittenAndSync() {
            this.written = true;
            this.writeVersion++;
            if (mapped != null) {
                syncMapped();
            }
        }

        void syncMapped() {
            if (mapped == null) return;
            if (ints != null) {
                for (int i = 0; i < ints.length; i++) mapped.putInt(i * Integer.BYTES, ints[i]);
            } else {
                for (int i = 0; i < floats.length; i++) mapped.putFloat(i * Float.BYTES, floats[i]);
            }
        }
    }

    private static final class UniformLocation {
        final Program owner;
        final String name;
        final int offset;
        final int type;
        final int arraySize;
        int components;
        UniformValue value;

        UniformLocation(Program owner, String name) {
            this(owner, name, 0, 0, 1, 1, null);
        }

        UniformLocation(Program owner, String name, int offset, int type, int arraySize,
                        int components, UniformValue value) {
            this.owner = owner;
            this.name = name;
            this.offset = offset;
            this.type = type;
            this.arraySize = arraySize;
            this.components = components;
            this.value = value;
        }

        int writeCount(int requested) {
            return type != 0 ? Math.min(requested, arraySize - offset / components) : requested;
        }
    }
}
