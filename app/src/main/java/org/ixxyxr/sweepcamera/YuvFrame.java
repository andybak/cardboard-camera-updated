package org.ixxyxr.sweepcamera;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Stores a decoded frame losslessly as planar 4:2:0 for the stitcher's random reads. */
final class YuvFrame {
    private static final int BUFFER_BYTES = 32 * 1024;

    private YuvFrame() {}

    static int byteCount(int width, int height) {
        int pixels = Math.multiplyExact(width, height);
        return Math.addExact(pixels, pixels / 2);
    }

    static void write(Path path, byte[] planes, int width, int height, boolean fullRange, boolean bt709) throws IOException {
        int luma = width * height;
        byte[] differences = new byte[width];
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (var output = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(path), deflater, BUFFER_BYTES))) {
            output.writeBoolean(fullRange);
            output.writeBoolean(bt709);
            writePlane(output, planes, 0, width, luma, differences);
            writePlane(output, planes, luma, width / 2, luma / 4, differences);
            writePlane(output, planes, luma + luma / 4, width / 2, luma / 4, differences);
        } finally {
            deflater.end();
        }
    }

    private static void writePlane(DataOutputStream output, byte[] planes, int start, int width, int count,
                                   byte[] differences) throws IOException {
        output.write(planes, start, width);
        for (int row = start + width; row < start + count; row += width) {
            for (int x = 0; x < width; x++) {
                differences[x] = (byte) (planes[row + x] - planes[row - width + x]);
            }
            output.write(differences, 0, width);
        }
    }

    static SweepStitcher.Raster read(Path path, int width, int height, int sample) throws IOException {
        byte[] planes = new byte[byteCount(width, height)];
        Inflater inflater = new Inflater();
        try (var input = new DataInputStream(new InflaterInputStream(Files.newInputStream(path), inflater, BUFFER_BYTES))) {
            boolean fullRange = input.readBoolean();
            boolean bt709 = input.readBoolean();
            input.readFully(planes);
            int luma = width * height;
            restorePlane(planes, 0, width, luma);
            restorePlane(planes, luma, width / 2, luma / 4);
            restorePlane(planes, luma + luma / 4, width / 2, luma / 4);
            return raster(planes, width, height, sample, fullRange, bt709);
        } finally {
            inflater.end();
        }
    }

    private static void restorePlane(byte[] planes, int start, int width, int count) {
        for (int i = start + width; i < start + count; i++) {
            planes[i] += planes[i - width];
        }
    }

    static SweepStitcher.Raster raster(byte[] yuv, int width, int height, int sample, boolean fullRange, boolean bt709) {
        int w = (width + sample - 1) / sample;
        int h = (height + sample - 1) / sample;
        int uStart = width * height;
        int vStart = uStart + uStart / 4;
        int lumaScale = fullRange ? 256 : 298;
        int lumaOffset = fullRange ? 0 : 16;
        int redV = bt709 ? (fullRange ? 403 : 459) : (fullRange ? 359 : 409);
        int greenU = bt709 ? (fullRange ? 48 : 55) : (fullRange ? 88 : 100);
        int greenV = bt709 ? (fullRange ? 120 : 136) : (fullRange ? 183 : 208);
        int blueU = bt709 ? (fullRange ? 475 : 541) : (fullRange ? 454 : 516);
        int[] argb = new int[w * h];
        for (int y = 0; y < h; y++) {
            int sourceY = Math.min(height - 1, y * sample + sample / 2);
            int row = sourceY * width;
            int chroma = sourceY / 2 * (width / 2);
            for (int x = 0; x < w; x++) {
                int sourceX = Math.min(width - 1, x * sample + sample / 2);
                int luma = ((yuv[row + sourceX] & 255) - lumaOffset) * lumaScale;
                int u = (yuv[uStart + chroma + sourceX / 2] & 255) - 128;
                int v = (yuv[vStart + chroma + sourceX / 2] & 255) - 128;
                int r = channel(luma + redV * v);
                int g = channel(luma - greenU * u - greenV * v);
                int b = channel(luma + blueU * u);
                argb[y * w + x] = 0xff000000 | r << 16 | g << 8 | b;
            }
        }
        return new SweepStitcher.Raster(w, h, argb);
    }

    private static int channel(int value) {
        return Math.max(0, Math.min(255, (value + 128) >> 8));
    }
}
