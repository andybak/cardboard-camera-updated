package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

final class LegacyJpeg {
    static { System.loadLibrary("sweepjpeg"); }

    private LegacyJpeg() {}

    static void write(ByteBuffer pixels, int width, int height, Path output) throws IOException {
        if (!encode(pixels, width, height, output.toAbsolutePath().toString())) {
            throw new IOException("The panorama could not be encoded as JPEG.");
        }
    }

    private static native boolean encode(ByteBuffer pixels, int width, int height, String output);
}
