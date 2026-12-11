package org.ixxyxr.sweepcamera;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Stores top-down GPU readback without changing the RGB samples. */
final class RgbFrame {
    private static final int BUFFER_BYTES = 32 * 1024;

    private RgbFrame() {}

    static void write(Path path, ByteBuffer rgba, byte[] rgbaRow) throws IOException {
        int width = rgbaRow.length / 4;
        byte[] previous = new byte[width * 3];
        byte[] differences = new byte[previous.length];
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (var output = new DeflaterOutputStream(Files.newOutputStream(path), deflater, BUFFER_BYTES)) {
            while (rgba.hasRemaining()) {
                rgba.get(rgbaRow);
                for (int x = 0; x < width; x++) {
                    byte green = rgbaRow[x * 4 + 1];
                    writeDifference(previous, differences, x, green);
                    writeDifference(previous, differences, width + x, (byte) (rgbaRow[x * 4] - green));
                    writeDifference(previous, differences, 2 * width + x, (byte) (rgbaRow[x * 4 + 2] - green));
                }
                output.write(differences);
            }
        } finally {
            deflater.end();
        }
    }

    // Each row stores the vertical differences of G, R-G and B-G in separate runs.
    private static void writeDifference(byte[] previous, byte[] differences, int index, byte value) {
        differences[index] = (byte) (value - previous[index]);
        previous[index] = value;
    }

    static SweepStitcher.Raster read(Path path, int width, int height, int sample) throws IOException {
        int w = (width + sample - 1) / sample;
        int h = (height + sample - 1) / sample;
        int[] pixels = new int[Math.multiplyExact(w, h)];
        byte[] row = new byte[w * 3];
        byte[] differences = new byte[width * 3];
        Inflater inflater = new Inflater();
        try (var input = new DataInputStream(new InflaterInputStream(Files.newInputStream(path), inflater, BUFFER_BYTES))) {
            int targetY = 0;
            for (int y = 0; y < height; y++) {
                input.readFully(differences);
                boolean keepRow = targetY < h && y == Math.min(height - 1, targetY * sample + sample / 2);
                for (int column = 0; column < w; column++) {
                    int x = Math.min(width - 1, column * sample + sample / 2);
                    row[column] += differences[x];
                    row[w + column] += differences[width + x];
                    row[2 * w + column] += differences[2 * width + x];
                    if (keepRow) {
                        int green = row[column] & 255;
                        int red = (green + row[w + column]) & 255;
                        int blue = (green + row[2 * w + column]) & 255;
                        pixels[targetY * w + column] = 0xff000000 | red << 16 | green << 8 | blue;
                    }
                }
                if (keepRow) targetY++;
            }
        } finally {
            inflater.end();
        }
        return new SweepStitcher.Raster(w, h, pixels);
    }
}
