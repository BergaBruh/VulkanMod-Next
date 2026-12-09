package net.vulkanmod.compat.opengl;

import org.lwjgl.system.APIUtil;
import org.lwjgl.system.Callback;
import org.lwjgl.system.CallbackI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Pointer;
import org.lwjgl.system.libffi.FFICIF;
import org.lwjgl.system.libffi.FFIType;
import org.lwjgl.system.libffi.LibFFI;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class GlTrampolines {
    private static final int DIAGNOSTIC_KEY_LIMIT = 256;
    private static final long PTR_SIZE = Pointer.POINTER_SIZE;

    @FunctionalInterface
    interface Handler {
        void invoke(long ret, long args);
    }

    @FunctionalInterface
    interface DirectCallbackFactory {
        DirectCallback create(FFICIF cif, String name);
    }

    @FunctionalInterface
    interface VoidI {
        void invoke(int a0);
    }

    @FunctionalInterface
    interface VoidII {
        void invoke(int a0, int a1);
    }

    @FunctionalInterface
    interface VoidIII {
        void invoke(int a0, int a1, int a2);
    }

    @FunctionalInterface
    interface VoidIF {
        void invoke(int a0, float a1);
    }

    @FunctionalInterface
    interface VoidIFF {
        void invoke(int a0, float a1, float a2);
    }

    @FunctionalInterface
    interface VoidIFFF {
        void invoke(int a0, float a1, float a2, float a3);
    }

    @FunctionalInterface
    interface VoidIFFFF {
        void invoke(int a0, float a1, float a2, float a3, float a4);
    }

    @FunctionalInterface
    interface VoidIIIP {
        void invoke(int a0, int a1, int a2, long a3);
    }

    @FunctionalInterface
    interface VoidIIIIP {
        void invoke(int a0, int a1, int a2, int a3, long a4);
    }

    @FunctionalInterface
    interface VoidIIIBIP {
        void invoke(int a0, int a1, int a2, boolean a3, int a4, long a5);
    }

    @FunctionalInterface
    interface VoidIIBP {
        void invoke(int a0, int a1, boolean a2, long a3);
    }

    @FunctionalInterface
    interface IntVoid {
        int invoke();
    }

    @FunctionalInterface
    interface IntI {
        int invoke(int a0);
    }

    private static final class Log {
        static final org.apache.logging.log4j.Logger IMPL =
                org.apache.logging.log4j.LogManager.getLogger("VulkanMod-GlEmulation");
    }

    static void logInfo(String message, Object... args) {
        try {
            Log.IMPL.info(message, args);
        } catch (Throwable ignored) {
        }
    }

    static void logWarn(String message, Object... args) {
        try {
            Log.IMPL.warn(message, args);
        } catch (Throwable ignored) {
        }
    }

    static void logError(String message, Object... args) {
        try {
            Log.IMPL.error(message, args);
        } catch (Throwable ignored) {
        }
    }

    private static final Map<String, FFICIF> CIF_CACHE = new HashMap<>();
    private static final Map<String, NoopTrampoline> NOOP_TRAMPOLINES = new HashMap<>();
    private static final List<Callback> LIVE_TRAMPOLINES = new ArrayList<>();
    private static final Map<String, ByteBuffer> PINNED_STRINGS = new HashMap<>();
    private static final Set<String> FAULTED = ConcurrentHashMap.newKeySet();

    private GlTrampolines() {
    }

    static Set<String> faultedFunctionsSnapshot() {
        return Set.copyOf(new java.util.TreeSet<>(FAULTED));
    }

    static synchronized long create(String name, String shape, Handler handler) {
        GlTrampoline trampoline = new GlTrampoline(cifFor(shape), shape.charAt(0), name, handler);
        LIVE_TRAMPOLINES.add(trampoline);
        return trampoline.address();
    }

    static synchronized long createDirect(String name, String shape, DirectCallbackFactory factory) {
        DirectCallback trampoline = factory.create(cifFor(shape), name);
        LIVE_TRAMPOLINES.add(trampoline);
        return trampoline.address();
    }

    static synchronized long createNoop(String name, String shape) {
        if (shape.isEmpty() || shape.charAt(0) != 'V') {
            throw new IllegalArgumentException("noop trampoline requires void return shape: " + shape);
        }
        NoopTrampoline cached = NOOP_TRAMPOLINES.get(shape);
        if (cached != null) {
            return cached.address();
        }
        NoopTrampoline trampoline = new NoopTrampoline(cifFor(shape), "noop:" + shape);
        NOOP_TRAMPOLINES.put(shape, trampoline);
        LIVE_TRAMPOLINES.add(trampoline);
        return trampoline.address();
    }

    static synchronized long createVoidI(String name, VoidI handler) {
        return registerCallback(new TrampolineVoidI(cifFor("V:i"), name, handler));
    }

    static synchronized long createVoidII(String name, VoidII handler) {
        return registerCallback(new TrampolineVoidII(cifFor("V:ii"), name, handler));
    }

    static synchronized long createVoidIII(String name, VoidIII handler) {
        return registerCallback(new TrampolineVoidIII(cifFor("V:iii"), name, handler));
    }

    static synchronized long createVoidIF(String name, VoidIF handler) {
        return registerCallback(new TrampolineVoidIF(cifFor("V:if"), name, handler));
    }

    static synchronized long createVoidIFF(String name, VoidIFF handler) {
        return registerCallback(new TrampolineVoidIFF(cifFor("V:iff"), name, handler));
    }

    static synchronized long createVoidIFFF(String name, VoidIFFF handler) {
        return registerCallback(new TrampolineVoidIFFF(cifFor("V:ifff"), name, handler));
    }

    static synchronized long createVoidIFFFF(String name, VoidIFFFF handler) {
        return registerCallback(new TrampolineVoidIFFFF(cifFor("V:iffff"), name, handler));
    }

    static synchronized long createVoidIIIP(String name, VoidIIIP handler) {
        return registerCallback(new TrampolineVoidIIIP(cifFor("V:iiip"), name, handler));
    }

    static synchronized long createVoidIIIIP(String name, VoidIIIIP handler) {
        return registerCallback(new TrampolineVoidIIIIP(cifFor("V:iiiip"), name, handler));
    }

    static synchronized long createVoidIIIBIP(String name, VoidIIIBIP handler) {
        return registerCallback(new TrampolineVoidIIIBIP(cifFor("V:iiibip"), name, handler));
    }

    static synchronized long createVoidIIBP(String name, VoidIIBP handler) {
        return registerCallback(new TrampolineVoidIIBP(cifFor("V:iibp"), name, handler));
    }

    static synchronized long createIntVoid(String name, IntVoid handler) {
        return registerCallback(new TrampolineIntVoid(cifFor("I:"), name, handler));
    }

    static synchronized long createIntI(String name, IntI handler) {
        return registerCallback(new TrampolineIntI(cifFor("I:i"), name, handler));
    }

    private static long registerCallback(Callback trampoline) {
        LIVE_TRAMPOLINES.add(trampoline);
        return trampoline.address();
    }

    private static FFICIF cifFor(String shape) {
        FFICIF cached = CIF_CACHE.get(shape);
        if (cached != null) {
            return cached;
        }

        int sep = shape.indexOf(':');
        FFIType ret = ffiType(shape.charAt(0));
        String args = sep >= 0 ? shape.substring(sep + 1) : "";
        FFIType[] argTypes = new FFIType[args.length()];
        for (int i = 0; i < args.length(); i++) {
            argTypes[i] = ffiType(args.charAt(i));
        }

        FFICIF cif = APIUtil.apiCreateCIF(LibFFI.FFI_DEFAULT_ABI, ret, argTypes);
        CIF_CACHE.put(shape, cif);
        return cif;
    }

    private static FFIType ffiType(char kind) {
        return switch (kind) {
            case 'V' -> LibFFI.ffi_type_void;
            case 'I', 'i' -> LibFFI.ffi_type_sint32;
            case 'L', 'l' -> LibFFI.ffi_type_sint64;
            case 'P', 'p' -> LibFFI.ffi_type_pointer;
            case 'F', 'f' -> LibFFI.ffi_type_float;
            case 's' -> LibFFI.ffi_type_sint16;
            case 'b' -> LibFFI.ffi_type_uint8;
            case 'd' -> LibFFI.ffi_type_double;
            default -> throw new IllegalArgumentException("unknown shape kind: " + kind);
        };
    }

    private static long slot(long args, int index) {
        return MemoryUtil.memGetAddress(args + index * PTR_SIZE);
    }

    static int argI(long args, int index) {
        return MemoryUtil.memGetInt(slot(args, index));
    }

    static long argL(long args, int index) {
        return MemoryUtil.memGetLong(slot(args, index));
    }

    static long argP(long args, int index) {
        return MemoryUtil.memGetAddress(slot(args, index));
    }

    static float argF(long args, int index) {
        return MemoryUtil.memGetFloat(slot(args, index));
    }

    static double argD(long args, int index) {
        return MemoryUtil.memGetDouble(slot(args, index));
    }

    static boolean argB(long args, int index) {
        return MemoryUtil.memGetByte(slot(args, index)) != 0;
    }

    static void retI(long ret, int value) {
        APIUtil.apiClosureRet(ret, value);
    }

    static void retL(long ret, long value) {
        APIUtil.apiClosureRetL(ret, value);
    }

    static void retP(long ret, long value) {
        APIUtil.apiClosureRetP(ret, value);
    }

    static void retF(long ret, float value) {
        APIUtil.apiClosureRet(ret, value);
    }

    static void retB(long ret, boolean value) {
        APIUtil.apiClosureRet(ret, value);
    }

    static void retD(long ret, double value) {
        APIUtil.apiClosureRet(ret, value);
    }

    static synchronized long pinnedString(String value) {
        ByteBuffer pinned = PINNED_STRINGS.computeIfAbsent(value, v -> MemoryUtil.memUTF8(v, true));
        return MemoryUtil.memAddress(pinned);
    }

    private static void recordFault(String name, Throwable t) {
        if (!FAULTED.contains(name) && FAULTED.size() < DIAGNOSTIC_KEY_LIMIT && FAULTED.add(name)) {
            logError("Emulated GL function {} failed; returning default", name, t);
        }
    }

    private static void writeDefaultReturn(long ret, char retKind) {
        switch (retKind) {
            case 'I' -> retI(ret, 0);
            case 'L' -> retL(ret, 0L);
            case 'P' -> retP(ret, 0L);
            case 'F' -> retF(ret, 0.0f);
            case 'b' -> retB(ret, false);
            case 'd' -> retD(ret, 0.0);
            default -> { }
        }
    }

    abstract static class DirectCallback extends Callback implements CallbackI {
        private final FFICIF cif;
        private final String name;

        DirectCallback(FFICIF cif, String name) {
            super(cif);
            this.cif = cif;
            this.name = name;
        }

        @Override
        public final FFICIF getCallInterface() {
            return cif;
        }

        protected final void fault(Throwable t) {
            recordFault(name, t);
        }

        protected final void fault(long ret, char retKind, Throwable t) {
            recordFault(name, t);
            writeDefaultReturn(ret, retKind);
        }
    }

    private static final class NoopTrampoline extends DirectCallback {
        NoopTrampoline(FFICIF cif, String name) {
            super(cif, name);
        }

        @Override
        public void callback(long ret, long args) {
        }
    }

    private static final class TrampolineVoidI extends DirectCallback {
        private final VoidI handler;

        TrampolineVoidI(FFICIF cif, String name, VoidI handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidII extends DirectCallback {
        private final VoidII handler;

        TrampolineVoidII(FFICIF cif, String name, VoidII handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIII extends DirectCallback {
        private final VoidIII handler;

        TrampolineVoidIII(FFICIF cif, String name, VoidIII handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1), argI(args, 2));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIF extends DirectCallback {
        private final VoidIF handler;

        TrampolineVoidIF(FFICIF cif, String name, VoidIF handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argF(args, 1));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIFF extends DirectCallback {
        private final VoidIFF handler;

        TrampolineVoidIFF(FFICIF cif, String name, VoidIFF handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argF(args, 1), argF(args, 2));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIFFF extends DirectCallback {
        private final VoidIFFF handler;

        TrampolineVoidIFFF(FFICIF cif, String name, VoidIFFF handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argF(args, 1), argF(args, 2), argF(args, 3));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIFFFF extends DirectCallback {
        private final VoidIFFFF handler;

        TrampolineVoidIFFFF(FFICIF cif, String name, VoidIFFFF handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argF(args, 1), argF(args, 2), argF(args, 3), argF(args, 4));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIIIP extends DirectCallback {
        private final VoidIIIP handler;

        TrampolineVoidIIIP(FFICIF cif, String name, VoidIIIP handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1), argI(args, 2), argP(args, 3));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIIIIP extends DirectCallback {
        private final VoidIIIIP handler;

        TrampolineVoidIIIIP(FFICIF cif, String name, VoidIIIIP handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1), argI(args, 2), argI(args, 3), argP(args, 4));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIIIBIP extends DirectCallback {
        private final VoidIIIBIP handler;

        TrampolineVoidIIIBIP(FFICIF cif, String name, VoidIIIBIP handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1), argI(args, 2), argB(args, 3), argI(args, 4), argP(args, 5));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineVoidIIBP extends DirectCallback {
        private final VoidIIBP handler;

        TrampolineVoidIIBP(FFICIF cif, String name, VoidIIBP handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(argI(args, 0), argI(args, 1), argB(args, 2), argP(args, 3));
            } catch (Throwable t) {
                fault(t);
            }
        }
    }

    private static final class TrampolineIntVoid extends DirectCallback {
        private final IntVoid handler;

        TrampolineIntVoid(FFICIF cif, String name, IntVoid handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                retI(ret, handler.invoke());
            } catch (Throwable t) {
                fault(ret, 'I', t);
            }
        }
    }

    private static final class TrampolineIntI extends DirectCallback {
        private final IntI handler;

        TrampolineIntI(FFICIF cif, String name, IntI handler) {
            super(cif, name);
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                retI(ret, handler.invoke(argI(args, 0)));
            } catch (Throwable t) {
                fault(ret, 'I', t);
            }
        }
    }

    private static final class GlTrampoline extends DirectCallback {
        private final char retKind;
        private final Handler handler;

        GlTrampoline(FFICIF cif, char retKind, String name, Handler handler) {
            super(cif, name);
            this.retKind = retKind;
            this.handler = handler;
        }

        @Override
        public void callback(long ret, long args) {
            try {
                handler.invoke(ret, args);
            } catch (Throwable t) {
                fault(ret, retKind, t);
            }
        }
    }
}
