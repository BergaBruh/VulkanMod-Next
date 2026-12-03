package net.vulkanmod.gl;

import java.nio.IntBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class GlProgramPipeline {
    private static final Set<Integer> PROGRAM_PIPELINES = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

    private GlProgramPipeline() {
    }

    public static int genProgramPipeline() {
        int id = NEXT_ID.getAndIncrement();
        PROGRAM_PIPELINES.add(id);
        return id;
    }

    public static void genProgramPipelines(IntBuffer ids) {
        if (ids == null) {
            return;
        }
        for (int i = ids.position(); i < ids.limit(); i++) {
            ids.put(i, genProgramPipeline());
        }
    }

    public static void genProgramPipelines(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int i = 0; i < ids.length; i++) {
            ids[i] = genProgramPipeline();
        }
    }

    public static void deleteProgramPipeline(int id) {
        PROGRAM_PIPELINES.remove(id);
    }

    public static void deleteProgramPipelines(IntBuffer ids) {
        if (ids == null) {
            return;
        }
        for (int i = ids.position(); i < ids.limit(); i++) {
            PROGRAM_PIPELINES.remove(ids.get(i));
        }
    }

    public static void deleteProgramPipelines(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int id : ids) {
            PROGRAM_PIPELINES.remove(id);
        }
    }

    public static boolean isProgramPipeline(int id) {
        return PROGRAM_PIPELINES.contains(id);
    }
}
