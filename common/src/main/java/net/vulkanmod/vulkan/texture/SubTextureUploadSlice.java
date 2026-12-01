package net.vulkanmod.vulkan.texture;

public record SubTextureUploadSlice(
        boolean packSubRegion,
        long srcByteOffset,
        int rowBytes,
        long srcRowStride,
        int rowCount,
        long uploadBytes,
        int bufferRowLength,
        long fallbackCopyOffset
) {
    public static SubTextureUploadSlice resolve(
            int width,
            int height,
            int unpackSkipRows,
            int unpackSkipPixels,
            int unpackRowLength,
            int formatSize,
            int availableBytes
    ) {
        if (width <= 0 || height <= 0) {
            return null;
        }

        if (availableBytes < 0) {
            throw new IllegalArgumentException("Available source bytes must be non-negative: " + availableBytes);
        }

        if (formatSize > 0 && unpackSkipRows >= 0 && unpackSkipPixels >= 0) {
            int effectiveRowLength = unpackRowLength > 0 ? unpackRowLength : width;
            if (effectiveRowLength >= width) {
                long rowBytesLong = (long) width * formatSize;
                long rowStrideLong = (long) effectiveRowLength * formatSize;
                long srcStart = ((long) unpackSkipRows * effectiveRowLength + unpackSkipPixels) * formatSize;
                long requiredEnd = srcStart + (long) (height - 1) * rowStrideLong + rowBytesLong;
                long uploadBytes = rowBytesLong * height;

                if (srcStart >= 0L
                        && requiredEnd >= srcStart
                        && requiredEnd <= availableBytes
                        && rowBytesLong <= Integer.MAX_VALUE
                        && uploadBytes <= Integer.MAX_VALUE) {
                    return new SubTextureUploadSlice(
                            true,
                            srcStart,
                            (int) rowBytesLong,
                            rowStrideLong,
                            height,
                            uploadBytes,
                            width,
                            0L
                    );
                }
            }
        }

        long fallbackOffset = ((long) unpackRowLength * unpackSkipRows + unpackSkipPixels) * formatSize;
        return new SubTextureUploadSlice(
                false,
                0L,
                availableBytes,
                availableBytes,
                1,
                availableBytes,
                unpackRowLength,
                fallbackOffset
        );
    }
}
