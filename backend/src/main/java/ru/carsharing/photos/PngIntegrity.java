package ru.carsharing.photos;

import java.io.IOException;
import java.util.zip.CRC32;
import javax.imageio.stream.FileImageInputStream;

final class PngIntegrity {

    private static final long SIGNATURE = 0x89504E470D0A1A0AL;
    private static final int IHDR = 0x49484452;
    private static final int IDAT = 0x49444154;
    private static final int IEND = 0x49454E44;
    private static final int CHUNK_OVERHEAD = 3 * Integer.BYTES;

    private PngIntegrity() {
    }

    static boolean isValid(FileImageInputStream input) throws IOException {
        long fileLength = input.length();
        if (input.readLong() != SIGNATURE) {
            return false;
        }

        byte[] buffer = new byte[8192];
        var crc = new CRC32();
        int previousType = 0;
        boolean hasImageData = false;
        while (input.getStreamPosition() <= fileLength - CHUNK_OVERHEAD) {
            boolean firstChunk = input.getStreamPosition() == Long.BYTES;
            int length = input.readInt();
            int type = input.readInt();
            if (length < 0 || length > fileLength - input.getStreamPosition() - Integer.BYTES) {
                return false;
            }
            if (type == IHDR) {
                if (!firstChunk || length != 13) {
                    return false;
                }
            } else if (firstChunk) {
                return false;
            }
            if (type == IDAT) {
                if (hasImageData && previousType != IDAT) {
                    return false;
                }
                hasImageData = true;
            }
            if (!matchesCrc(input, length, type, buffer, crc)) {
                return false;
            }
            if (type == IEND) {
                return length == 0 && hasImageData && input.getStreamPosition() == fileLength;
            }
            previousType = type;
        }
        return false;
    }

    private static boolean matchesCrc(FileImageInputStream input, int length, int type, byte[] buffer, CRC32 crc)
            throws IOException {
        crc.reset();
        crc.update(type >>> 24);
        crc.update(type >>> 16);
        crc.update(type >>> 8);
        crc.update(type);
        int remaining = length;
        while (remaining > 0) {
            int size = Math.min(remaining, buffer.length);
            input.readFully(buffer, 0, size);
            crc.update(buffer, 0, size);
            remaining -= size;
        }
        return input.readInt() == (int) crc.getValue();
    }
}
