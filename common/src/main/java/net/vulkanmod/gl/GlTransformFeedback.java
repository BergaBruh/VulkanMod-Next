package net.vulkanmod.gl;

import java.nio.IntBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class GlTransformFeedback {
    private static final Set<Integer> TRANSFORM_FEEDBACKS = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

    private GlTransformFeedback() {
    }

    public static int genTransformFeedback() {
        int id = NEXT_ID.getAndIncrement();
        TRANSFORM_FEEDBACKS.add(id);
        return id;
    }

    public static void genTransformFeedbacks(IntBuffer ids) {
        if (ids == null) {
            return;
        }
        for (int i = ids.position(); i < ids.limit(); i++) {
            ids.put(i, genTransformFeedback());
        }
    }

    public static void genTransformFeedbacks(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int i = 0; i < ids.length; i++) {
            ids[i] = genTransformFeedback();
        }
    }

    public static void bindTransformFeedback(int target, int id) {
        if (id != 0) {
            TRANSFORM_FEEDBACKS.add(id);
        }
    }

    public static void deleteTransformFeedback(int id) {
        TRANSFORM_FEEDBACKS.remove(id);
    }

    public static void deleteTransformFeedbacks(IntBuffer ids) {
        if (ids == null) {
            return;
        }
        for (int i = ids.position(); i < ids.limit(); i++) {
            TRANSFORM_FEEDBACKS.remove(ids.get(i));
        }
    }

    public static void deleteTransformFeedbacks(int[] ids) {
        if (ids == null) {
            return;
        }
        for (int id : ids) {
            TRANSFORM_FEEDBACKS.remove(id);
        }
    }

    public static boolean isTransformFeedback(int id) {
        return TRANSFORM_FEEDBACKS.contains(id);
    }
}
