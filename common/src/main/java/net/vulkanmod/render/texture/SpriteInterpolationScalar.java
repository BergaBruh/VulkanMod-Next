package net.vulkanmod.render.texture;

import com.mojang.blaze3d.platform.NativeImage;
import net.vulkanmod.mixin.texture.SpriteInterpolationImageAccessor;
import net.vulkanmod.mixin.texture.image.NativeImageAccessor;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.system.MemoryUtil;


final class SpriteInterpolationScalar {
    private static final int MAX_MIPS = 31;
    private static final int CHUNK_PIXELS = 256;
    private static final int BULK_THRESHOLD = 8;
    private static final long INT_ARRAY_BASE_OFFSET = VUtil.UNSAFE.arrayBaseOffset(int[].class);

    private static final int MODE_DOUBLE = 0;
    private static final int MODE_ONE = 1;
    private static final int MODE_ZERO = 2;
    private static final int MODE_HALF = 3;
    private static final int MODE_DYADIC8 = 4;
    private static final int MODE_DYADIC16 = 5;

    private static final class Scratch {
        final long[] inPtr = new long[MAX_MIPS];
        final long[] inEnd = new long[MAX_MIPS];
        final long[] outPtr = new long[MAX_MIPS];
        final long[] outEnd = new long[MAX_MIPS];
        final int[] inWidth = new int[MAX_MIPS];
        final int[] outWidth = new int[MAX_MIPS];
        final int[] firstBuf = new int[CHUNK_PIXELS];
        final int[] nextBuf = new int[CHUNK_PIXELS];
        final int[] outBuf = new int[CHUNK_PIXELS];
        final double[] fa2 = new double[CHUNK_PIXELS];
        final double[] na2 = new double[CHUNK_PIXELS];
        final double[] fa1 = new double[CHUNK_PIXELS];
        final double[] na1 = new double[CHUNK_PIXELS];
        final double[] fa0 = new double[CHUNK_PIXELS];
        final double[] na0 = new double[CHUNK_PIXELS];
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private SpriteInterpolationScalar() {}

    static final Memory NATIVE_MEMORY = new Memory() {
        public long pixels(NativeImage image) {
            return (Object) image instanceof NativeImageAccessor accessor ? accessor.getPixels() : 0;
        }
        public long size(NativeImage image) {
            return (Object) image instanceof SpriteInterpolationImageAccessor accessor ? accessor.vulkanmod$getSize() : 0;
        }
    };

    interface Memory {
        long pixels(NativeImage image);
        long size(NativeImage image);
    }

    public static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                                      int firstX, int firstY, int nextX, int nextY, double delta) {
        return interpolate(source, output, width, height, firstX, firstY, nextX, nextY, delta, NATIVE_MEMORY);
    }

    static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                               int firstX, int firstY, int nextX, int nextY, double delta, Memory memory) {
        if (source == null || output == null || memory == null || source.length != output.length
                || output.length > MAX_MIPS || width < 1 || height < 1
                || !validOrigin(firstX, width) || !validOrigin(firstY, height)
                || !validOrigin(nextX, width) || !validOrigin(nextY, height)) return false;

        int mipCount = output.length;
        if (mipCount == 0) {
            return true;
        }

        Scratch scratch = SCRATCH.get();
        long[] inPtrs = scratch.inPtr;
        long[] inEnds = scratch.inEnd;
        long[] outPtrs = scratch.outPtr;
        long[] outEnds = scratch.outEnd;
        int[] inWidths = scratch.inWidth;
        int[] outWidths = scratch.outWidth;

        int firstBaseX = firstX * width;
        int firstBaseY = firstY * height;
        int nextBaseX = nextX * width;
        int nextBaseY = nextY * height;

        long minIn = Long.MAX_VALUE, maxIn = Long.MIN_VALUE;
        long minOut = Long.MAX_VALUE, maxOut = Long.MIN_VALUE;
        boolean outAsc = true, outDesc = true;
        long prevOutPtr = 0L, prevOutEnd = 0L;
        int activeMips = 0;

        for (int mip = 0; mip < mipCount; mip++) {
            int w = width >> mip, h = height >> mip;
            if (w < 1 || h < 1) break;

            NativeImage input = source[mip], destination = output[mip];
            if (input == null || destination == null
                    || input.format() != NativeImage.Format.RGBA
                    || destination.format() != NativeImage.Format.RGBA) return false;

            int inW = input.getWidth(), inH = input.getHeight();
            int outW = destination.getWidth(), outH = destination.getHeight();
            if (inW < w || inH < h || outW < w || outH < h) return false;

            int fx = firstBaseX >> mip, fy = firstBaseY >> mip;
            int nx = nextBaseX >> mip, ny = nextBaseY >> mip;
            if (fx > inW - w || fy > inH - h || nx > inW - w || ny > inH - h) return false;

            long inRowBytes = 4L * inW;
            if ((inW | inH) > 0x0FFFFFFF && inRowBytes > Long.MAX_VALUE / inH) return false;
            long inRequired = inRowBytes * inH;
            long inPtr = memory.pixels(input), inSize = memory.size(input);
            if (inPtr <= 0 || (inPtr & 3) != 0 || inSize < inRequired || inSize > Long.MAX_VALUE - inPtr) return false;

            long outRowBytes = 4L * outW;
            if ((outW | outH) > 0x0FFFFFFF && outRowBytes > Long.MAX_VALUE / outH) return false;
            long outRequired = outRowBytes * outH;
            long outPtr = memory.pixels(destination), outSize = memory.size(destination);
            if (outPtr <= 0 || (outPtr & 3) != 0 || outSize < outRequired || outSize > Long.MAX_VALUE - outPtr) return false;

            long inEnd = inPtr + inSize;
            long outEnd = outPtr + outSize;

            inPtrs[activeMips] = inPtr;
            inEnds[activeMips] = inEnd;
            outPtrs[activeMips] = outPtr;
            outEnds[activeMips] = outEnd;
            inWidths[activeMips] = inW;
            outWidths[activeMips] = outW;

            if (inPtr < minIn) minIn = inPtr;
            if (inEnd > maxIn) maxIn = inEnd;
            if (outPtr < minOut) minOut = outPtr;
            if (outEnd > maxOut) maxOut = outEnd;
            if (activeMips > 0) {
                if (outPtr < prevOutEnd) outAsc = false;
                if (outEnd > prevOutPtr) outDesc = false;
            }
            prevOutPtr = outPtr;
            prevOutEnd = outEnd;
            activeMips++;
        }

        if (activeMips == 0) {
            return true;
        }

        // Fast-path O(mips) non-overlap proofs; fall back to exact long comparisons only when ranges intersect.
        if (!outAsc && !outDesc) {
            for (int mip = 1; mip < activeMips; mip++) {
                long op = outPtrs[mip], oe = outEnds[mip];
                for (int other = 0; other < mip; other++) {
                    if (op < outEnds[other] && outPtrs[other] < oe) return false;
                }
            }
        }
        if (minOut < maxIn && minIn < maxOut) {
            for (int mip = 0; mip < activeMips; mip++) {
                long op = outPtrs[mip], oe = outEnds[mip];
                for (int other = 0; other < activeMips; other++) {
                    if (op < inEnds[other] && inPtrs[other] < oe) return false;
                }
            }
        }

        int mode = MODE_DOUBLE;
        int weight = 0;
        if (delta == 1.0) {
            mode = MODE_ONE;
        } else if (delta == 0.0) {
            mode = MODE_ZERO;
        } else if (delta == 0.5) {
            mode = MODE_HALF;
        } else if (delta > 0.0 && delta < 1.0) {
            double s8 = delta * 256.0;
            int w8 = (int) s8;
            if ((double) w8 == s8) {
                mode = MODE_DYADIC8;
                weight = w8;
            } else {
                double s16 = delta * 65536.0;
                int w16 = (int) s16;
                if ((double) w16 == s16) {
                    mode = MODE_DYADIC16;
                    weight = w16;
                }
            }
        }
        double inverse = 1.0 - delta;

        for (int mip = 0; mip < activeMips; mip++) {
            int w = width >> mip, h = height >> mip;
            int inW = inWidths[mip], outW = outWidths[mip];
            long pixels = inPtrs[mip];
            long firstRow = pixels + ((long) (firstBaseY >> mip) * inW + (firstBaseX >> mip)) * 4L;
            long nextRow = pixels + ((long) (nextBaseY >> mip) * inW + (nextBaseX >> mip)) * 4L;
            long outputRow = outPtrs[mip];

            if (inW == w && outW == w) {
                blendSpan(firstRow, nextRow, outputRow, (long) w * h, mode, weight, delta, inverse, scratch);
            } else {
                long inputStride = 4L * inW;
                long outputStride = 4L * outW;
                for (int y = 0; y < h; y++) {
                    blendSpan(firstRow, nextRow, outputRow, w, mode, weight, delta, inverse, scratch);
                    firstRow += inputStride;
                    nextRow += inputStride;
                    outputRow += outputStride;
                }
            }
        }
        return true;
    }

    private static void blendSpan(long firstAddr, long nextAddr, long outputAddr, long count,
                                  int mode, int weight, double delta, double inverse, Scratch scratch) {
        switch (mode) {
            case MODE_ONE -> MemoryUtil.memCopy(firstAddr, outputAddr, count * 4L);
            case MODE_ZERO -> blendZero(firstAddr, nextAddr, outputAddr, count, scratch);
            case MODE_HALF -> blendHalf(firstAddr, nextAddr, outputAddr, count, scratch);
            case MODE_DYADIC8 -> blendDyadic8(firstAddr, nextAddr, outputAddr, count, weight, scratch);
            case MODE_DYADIC16 -> blendDyadic16(firstAddr, nextAddr, outputAddr, count, weight, scratch);
            default -> blendDouble(firstAddr, nextAddr, outputAddr, count, delta, inverse, scratch);
        }
    }

    private static void blendZero(long firstAddr, long nextAddr, long outputAddr, long count, Scratch scratch) {
        if (count < BULK_THRESHOLD) {
            for (long i = 0; i < count; i++) {
                int first = MemoryUtil.memGetInt(firstAddr);
                int next = MemoryUtil.memGetInt(nextAddr);
                MemoryUtil.memPutInt(outputAddr, (first & 0xFF000000) | (next & 0x00FFFFFF));
                firstAddr += 4; nextAddr += 4; outputAddr += 4;
            }
            return;
        }
        int[] firstBuf = scratch.firstBuf, nextBuf = scratch.nextBuf, outBuf = scratch.outBuf;
        long remaining = count;
        while (remaining > 0) {
            int chunk = (int) Math.min(CHUNK_PIXELS, remaining);
            long bytes = (long) chunk << 2;
            VUtil.UNSAFE.copyMemory(null, firstAddr, firstBuf, INT_ARRAY_BASE_OFFSET, bytes);
            VUtil.UNSAFE.copyMemory(null, nextAddr, nextBuf, INT_ARRAY_BASE_OFFSET, bytes);
            for (int i = 0; i < chunk; i++) {
                outBuf[i] = (firstBuf[i] & 0xFF000000) | (nextBuf[i] & 0x00FFFFFF);
            }
            VUtil.UNSAFE.copyMemory(outBuf, INT_ARRAY_BASE_OFFSET, null, outputAddr, bytes);
            firstAddr += bytes; nextAddr += bytes; outputAddr += bytes;
            remaining -= chunk;
        }
    }

    private static void blendHalf(long firstAddr, long nextAddr, long outputAddr, long count, Scratch scratch) {
        if (count < BULK_THRESHOLD) {
            for (long i = 0; i < count; i++) {
                int first = MemoryUtil.memGetInt(firstAddr);
                int next = MemoryUtil.memGetInt(nextAddr);
                MemoryUtil.memPutInt(outputAddr,
                        (first & 0xFF000000) | ((first & next & 0x00FFFFFF) + (((first ^ next) & 0x00FEFEFE) >>> 1)));
                firstAddr += 4; nextAddr += 4; outputAddr += 4;
            }
            return;
        }
        int[] firstBuf = scratch.firstBuf, nextBuf = scratch.nextBuf, outBuf = scratch.outBuf;
        long remaining = count;
        while (remaining > 0) {
            int chunk = (int) Math.min(CHUNK_PIXELS, remaining);
            long bytes = (long) chunk << 2;
            VUtil.UNSAFE.copyMemory(null, firstAddr, firstBuf, INT_ARRAY_BASE_OFFSET, bytes);
            VUtil.UNSAFE.copyMemory(null, nextAddr, nextBuf, INT_ARRAY_BASE_OFFSET, bytes);
            for (int i = 0; i < chunk; i++) {
                int first = firstBuf[i], next = nextBuf[i];
                outBuf[i] = (first & 0xFF000000) | ((first & next & 0x00FFFFFF) + (((first ^ next) & 0x00FEFEFE) >>> 1));
            }
            VUtil.UNSAFE.copyMemory(outBuf, INT_ARRAY_BASE_OFFSET, null, outputAddr, bytes);
            firstAddr += bytes; nextAddr += bytes; outputAddr += bytes;
            remaining -= chunk;
        }
    }

    private static void blendDyadic8(long firstAddr, long nextAddr, long outputAddr, long count, int w, Scratch scratch) {
        int iw = 256 - w;
        if (count < BULK_THRESHOLD) {
            for (long i = 0; i < count; i++) {
                int first = MemoryUtil.memGetInt(firstAddr);
                int next = MemoryUtil.memGetInt(nextAddr);
                int rb = (((first & 0x00FF00FF) * w + (next & 0x00FF00FF) * iw) >>> 8) & 0x00FF00FF;
                int g = (((first >>> 8) & 0xFF) * w + ((next >>> 8) & 0xFF) * iw) & 0x0000FF00;
                MemoryUtil.memPutInt(outputAddr, (first & 0xFF000000) | rb | g);
                firstAddr += 4; nextAddr += 4; outputAddr += 4;
            }
            return;
        }
        int[] firstBuf = scratch.firstBuf, nextBuf = scratch.nextBuf, outBuf = scratch.outBuf;
        long remaining = count;
        while (remaining > 0) {
            int chunk = (int) Math.min(CHUNK_PIXELS, remaining);
            long bytes = (long) chunk << 2;
            VUtil.UNSAFE.copyMemory(null, firstAddr, firstBuf, INT_ARRAY_BASE_OFFSET, bytes);
            VUtil.UNSAFE.copyMemory(null, nextAddr, nextBuf, INT_ARRAY_BASE_OFFSET, bytes);
            for (int i = 0; i < chunk; i++) {
                int first = firstBuf[i], next = nextBuf[i];
                int rb = (((first & 0x00FF00FF) * w + (next & 0x00FF00FF) * iw) >>> 8) & 0x00FF00FF;
                int g = (((first >>> 8) & 0xFF) * w + ((next >>> 8) & 0xFF) * iw) & 0x0000FF00;
                outBuf[i] = (first & 0xFF000000) | rb | g;
            }
            VUtil.UNSAFE.copyMemory(outBuf, INT_ARRAY_BASE_OFFSET, null, outputAddr, bytes);
            firstAddr += bytes; nextAddr += bytes; outputAddr += bytes;
            remaining -= chunk;
        }
    }

    private static void blendDyadic16(long firstAddr, long nextAddr, long outputAddr, long count, int w, Scratch scratch) {
        int iw = 65536 - w;
        if (count < BULK_THRESHOLD) {
            for (long i = 0; i < count; i++) {
                int first = MemoryUtil.memGetInt(firstAddr);
                int next = MemoryUtil.memGetInt(nextAddr);
                int c16 = (((first >>> 16) & 255) * w + ((next >>> 16) & 255) * iw) >>> 16;
                int c8 = (((first >>> 8) & 255) * w + ((next >>> 8) & 255) * iw) >>> 16;
                int c0 = ((first & 255) * w + (next & 255) * iw) >>> 16;
                MemoryUtil.memPutInt(outputAddr, (first & 0xFF000000) | (c16 << 16) | (c8 << 8) | c0);
                firstAddr += 4; nextAddr += 4; outputAddr += 4;
            }
            return;
        }
        int[] firstBuf = scratch.firstBuf, nextBuf = scratch.nextBuf, outBuf = scratch.outBuf;
        long remaining = count;
        while (remaining > 0) {
            int chunk = (int) Math.min(CHUNK_PIXELS, remaining);
            long bytes = (long) chunk << 2;
            VUtil.UNSAFE.copyMemory(null, firstAddr, firstBuf, INT_ARRAY_BASE_OFFSET, bytes);
            VUtil.UNSAFE.copyMemory(null, nextAddr, nextBuf, INT_ARRAY_BASE_OFFSET, bytes);
            for (int i = 0; i < chunk; i++) {
                int first = firstBuf[i], next = nextBuf[i];
                int c16 = (((first >>> 16) & 255) * w + ((next >>> 16) & 255) * iw) >>> 16;
                int c8 = (((first >>> 8) & 255) * w + ((next >>> 8) & 255) * iw) >>> 16;
                int c0 = ((first & 255) * w + (next & 255) * iw) >>> 16;
                outBuf[i] = (first & 0xFF000000) | (c16 << 16) | (c8 << 8) | c0;
            }
            VUtil.UNSAFE.copyMemory(outBuf, INT_ARRAY_BASE_OFFSET, null, outputAddr, bytes);
            firstAddr += bytes; nextAddr += bytes; outputAddr += bytes;
            remaining -= chunk;
        }
    }

    private static void blendDouble(long firstAddr, long nextAddr, long outputAddr, long count,
                                    double delta, double inverse, Scratch scratch) {
        if (count < BULK_THRESHOLD) {
            for (long i = 0; i < count; i++) {
                int first = MemoryUtil.memGetInt(firstAddr);
                int next = MemoryUtil.memGetInt(nextAddr);
                int c16 = (int) (delta * (double) ((first >>> 16) & 255) + inverse * (double) ((next >>> 16) & 255));
                int c8 = (int) (delta * (double) ((first >>> 8) & 255) + inverse * (double) ((next >>> 8) & 255));
                int c0 = (int) (delta * (double) (first & 255) + inverse * (double) (next & 255));
                MemoryUtil.memPutInt(outputAddr, (first & 0xFF000000) | (c16 << 16) | (c8 << 8) | c0);
                firstAddr += 4; nextAddr += 4; outputAddr += 4;
            }
            return;
        }
        int[] firstBuf = scratch.firstBuf, nextBuf = scratch.nextBuf, outBuf = scratch.outBuf;
        double[] fa2 = scratch.fa2, na2 = scratch.na2;
        double[] fa1 = scratch.fa1, na1 = scratch.na1;
        double[] fa0 = scratch.fa0, na0 = scratch.na0;
        long remaining = count;
        while (remaining > 0) {
            int chunk = (int) Math.min(CHUNK_PIXELS, remaining);
            long bytes = (long) chunk << 2;
            VUtil.UNSAFE.copyMemory(null, firstAddr, firstBuf, INT_ARRAY_BASE_OFFSET, bytes);
            VUtil.UNSAFE.copyMemory(null, nextAddr, nextBuf, INT_ARRAY_BASE_OFFSET, bytes);
            for (int i = 0; i < chunk; i++) {
                int first = firstBuf[i], next = nextBuf[i];
                fa2[i] = (first >>> 16) & 255; na2[i] = (next >>> 16) & 255;
                fa1[i] = (first >>> 8) & 255;  na1[i] = (next >>> 8) & 255;
                fa0[i] = first & 255;          na0[i] = next & 255;
            }
            for (int i = 0; i < chunk; i++) {
                fa2[i] = delta * fa2[i] + inverse * na2[i];
                fa1[i] = delta * fa1[i] + inverse * na1[i];
                fa0[i] = delta * fa0[i] + inverse * na0[i];
            }
            for (int i = 0; i < chunk; i++) {
                outBuf[i] = (firstBuf[i] & 0xFF000000) | ((int) fa2[i] << 16) | ((int) fa1[i] << 8) | (int) fa0[i];
            }
            VUtil.UNSAFE.copyMemory(outBuf, INT_ARRAY_BASE_OFFSET, null, outputAddr, bytes);
            firstAddr += bytes; nextAddr += bytes; outputAddr += bytes;
            remaining -= chunk;
        }
    }

    private static boolean validOrigin(int frame, int extent) {
        return frame >= 0 && (long) frame * extent <= Integer.MAX_VALUE;
    }
}
