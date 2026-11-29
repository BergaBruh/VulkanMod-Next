package net.vulkanmod.vulkan.shader;

import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class SpirvIncludeReleaseSmokeTest {
    private static int checks;

    public static void main(String[] args) {
        testEncodeIncludeSourceName();
        testCreateAndReleaseIncludeResults();
        testReleaseUnteminatedRawBuffer();
        testReleaseNull();
        System.out.println("SpirvIncludeReleaseSmokeTest: " + checks + " checks passed");
    }

    private static void testEncodeIncludeSourceName() {
        ByteBuffer empty = SPIRVUtils.encodeIncludeSourceName("");
        try {
            assertEquals(0, empty.remaining(), "empty sourceName remaining");
            assertEquals(0, MemoryUtil.memGetByte(MemoryUtil.memAddress(empty)), "empty sourceName NUL terminator");
        } finally {
            MemoryUtil.memFree(empty);
        }

        String path = "compat/sable/terrain.glsl";
        byte[] expected = path.getBytes(StandardCharsets.UTF_8);
        ByteBuffer encoded = SPIRVUtils.encodeIncludeSourceName(path);
        try {
            long addr = MemoryUtil.memAddress(encoded);
            assertEquals(expected.length, encoded.remaining(), "path sourceName remaining");
            assertEquals(0, MemoryUtil.memGetByte(addr + expected.length), "path sourceName NUL terminator");
            assertEquals(path, MemoryUtil.memUTF8(addr, expected.length), "path sourceName UTF-8 content");
        } finally {
            MemoryUtil.memFree(encoded);
        }
    }

    private static void testCreateAndReleaseIncludeResults() {
        byte[] errBytes = "missing include".getBytes(StandardCharsets.UTF_8);
        long errStruct = SPIRVUtils.createIncludeResult("", errBytes, 7L);
        try {
            assertEquals(0L, ShadercIncludeResult.nsource_name_length(errStruct), "error source_name_length");
            assertEquals((long) errBytes.length, ShadercIncludeResult.ncontent_length(errStruct), "error content_length");
            assertEquals(7L, ShadercIncludeResult.nuser_data(errStruct), "error user_data");
            long contentPtr = MemoryUtil.memGetAddress(errStruct + ShadercIncludeResult.CONTENT);
            assertEquals(0, MemoryUtil.memGetByte(contentPtr + errBytes.length), "error content NUL terminator");
        } finally {
            SPIRVUtils.releaseIncludeResult(errStruct);
        }

        String path = "compat/sable/terrain.glsl";
        int[] sizes = {0, 1, 15, 16, 256, 1024, 4096, 8192};
        for (int size : sizes) {
            byte[] content = new byte[size];
            Arrays.fill(content, (byte) 'a');
            for (int iter = 0; iter < 32; iter++) {
                long ptr = SPIRVUtils.createIncludeResult(path, content, 42L);
                try {
                    assertEquals((long) path.length(), ShadercIncludeResult.nsource_name_length(ptr), "source_name_length for size " + size);
                    assertEquals((long) size, ShadercIncludeResult.ncontent_length(ptr), "content_length for size " + size);
                    assertEquals(42L, ShadercIncludeResult.nuser_data(ptr), "user_data for size " + size);
                    long contentPtr = MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.CONTENT);
                    assertEquals(0, MemoryUtil.memGetByte(contentPtr + size), "NUL terminator for size " + size);
                } finally {
                    SPIRVUtils.releaseIncludeResult(ptr);
                }
            }
        }
    }

    private static void testReleaseUnteminatedRawBuffer() {
        // Explicitly test freeing an exact 1024-byte non-NUL-terminated buffer without calling strlen64NT1.
        for (int iter = 0; iter < 64; iter++) {
            ByteBuffer src = MemoryUtil.memAlloc(16);
            ByteBuffer raw = MemoryUtil.memAlloc(1024);
            for (int i = 0; i < 16; i++) src.put((byte) 's');
            for (int i = 0; i < 1024; i++) raw.put((byte) 'x');
            src.flip();
            raw.flip();

            long ptr = ShadercIncludeResult.malloc()
                    .source_name(src)
                    .content(raw)
                    .user_data(0L)
                    .address();
            SPIRVUtils.releaseIncludeResult(ptr);
        }
        checks++;
    }

    private static void testReleaseNull() {
        SPIRVUtils.releaseIncludeResult(MemoryUtil.NULL);
        checks++;
    }

    private static void assertEquals(long expected, long actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
        checks++;
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
        checks++;
    }
}
