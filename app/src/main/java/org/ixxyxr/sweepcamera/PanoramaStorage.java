package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Scratch buffers reused between eyes. Their files live with the capture's other temporary data. */
final class PanoramaStorage {
    private final ByteBuffer pixels;
    private final Path edgeFile;
    private LongBuffer edgePixels;

    PanoramaStorage(Path directory, SweepStitcher.Crop crop) throws IOException {
        pixels = map(directory.resolve("panorama.argb"), (long) crop.width() * crop.height() * Integer.BYTES);
        edgeFile = directory.resolve("panorama-edges.rgba64");
    }

    ByteBuffer pixels() { return pixels; }

    LongBuffer edgePixels(int count) throws IOException {
        if (edgePixels == null) {
            edgePixels = map(edgeFile, (long) count * Long.BYTES).asLongBuffer();
        }
        return edgePixels;
    }

    private static ByteBuffer map(Path path, long bytes) throws IOException {
        if (bytes > Integer.MAX_VALUE) throw new IOException("The panorama work buffer is too large.");
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            // Allocate backing storage before mapping so a full disk produces a write error.
            ByteBuffer zeros = ByteBuffer.allocate((int) Math.min(bytes, 1 << 20));
            for (long remaining = bytes; remaining > 0; remaining -= zeros.limit()) {
                zeros.clear();
                zeros.limit((int) Math.min(zeros.capacity(), remaining));
                while (zeros.hasRemaining()) file.write(zeros);
            }
            return file.map(FileChannel.MapMode.READ_WRITE, 0, bytes).order(ByteOrder.nativeOrder());
        }
    }
}
