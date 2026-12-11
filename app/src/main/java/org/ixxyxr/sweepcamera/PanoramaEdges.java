package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/** Extends low-coverage pixels in the top and bottom bands from their covered neighbors. */
final class PanoramaEdges {
    private static final int MIN_ALPHA = 51;
    private static final long CHANNEL_MASK = 0x3fff3fff3fff3fffL;

    private PanoramaEdges() {}

    static void finish(IntBuffer rgba, int width, int height, boolean wrap, PanoramaStorage scratch) throws IOException {
        int band = (int) (.2f * height);
        int padding = wrap ? Math.min(1024, (int) (.3f * width)) : 0;
        fillBand(rgba, width, band, 0, padding, scratch);
        fillBand(rgba, width, band, height - band, padding, scratch);
        for (int i = band * width, end = (height - band) * width; i < end; i++) {
            int pixel = rgba.get(i);
            int alpha = pixel >>> 24;
            if (alpha < 255) {
                int scale = 0x7f808000 / ((alpha << 15) | 1);
                rgba.put(i, 0xff000000 | ((scale * (pixel >>> 16 & 255) >> 8) << 16)
                        | ((scale * (pixel >>> 8 & 255) >> 8) << 8) | (scale * (pixel & 255) >> 8));
            }
        }
    }

    private static void fillBand(IntBuffer rgba, int width, int height, int row, int padding,
                                 PanoramaStorage scratch) throws IOException {
        int start = row * width;
        int count = width * height;
        int pixel = 0;
        while (pixel < count && (rgba.get(start + pixel) >>> 24) >= MIN_ALPHA) {
            pixel++;
        }
        int half = padding / 2;
        if (pixel == count) {
            normalizeCoveredBand(rgba, width, height, start, half);
            return;
        }

        int paddedWidth = width + 2 * padding;
        int cells = pyramidCells(paddedWidth, height);
        LongBuffer band = scratch == null ? LongBuffer.allocate(cells) : scratch.edgePixels(cells);
        for (int y = 0; y < height; y++) {
            int source = start + y * width;
            int target = y * paddedWidth;
            for (int x = 0; x < paddedWidth; x++) {
                int argb = rgba.get(source + Math.floorMod(x - padding, width));
                band.put(target + x, (argb >>> 24) >= MIN_ALPHA ? toFixed(argb) : 0);
            }
        }
        fill(band, 0, paddedWidth, height);
        for (int y = 0; y < height; y++) {
            int first = y * paddedWidth + padding;
            int second = first + width;
            // The two copies of the seam can acquire different colors during the pyramid pass.
            // Crossfade the overlapping columns before removing the padding.
            for (int offset = -half; offset < half; offset++) {
                int target = (offset < 0 ? second : first) + offset;
                band.put(target, seamBlend(band.get(second + offset), band.get(first + offset), offset, half));
            }
            for (int x = 0; x < width; x++) {
                rgba.put(start + y * width + x, normalizeFixed(band.get(first + x)));
            }
        }
    }

    private static void normalizeCoveredBand(IntBuffer rgba, int width, int height, int start, int half) {
        for (int y = 0; y < height; y++) {
            int row = start + y * width;
            for (int x = 0; x < width; x++) {
                int pixel = rgba.get(row + x);
                int offset = x < half ? x : x - width;
                if (offset >= -half && offset < half) {
                    long fixed = toFixed(pixel);
                    rgba.put(row + x, normalizeFixed(seamBlend(fixed, fixed, offset, half)));
                } else if ((pixel >>> 24) < 255) {
                    rgba.put(row + x, normalizeFixed(toFixed(pixel)));
                }
            }
        }
    }

    private static long toFixed(int pixel) {
        return (pixel & 255L) << 6 | (pixel >>> 8 & 255L) << 22
                | (pixel >>> 16 & 255L) << 38 | (pixel >>> 24) * (1L << 54);
    }

    private static int normalizeFixed(long color) {
        int alpha = (int) (color >>> 48);
        if (alpha == 0) {
            return 0xff000000;
        }
        int r = (int) (color >>> 32 & 0xffff) * 255 / alpha;
        int g = (int) (color >>> 16 & 0xffff) * 255 / alpha;
        int b = (int) (color & 0xffff) * 255 / alpha;
        return 0xff000000 | r << 16 | g << 8 | b;
    }

    private static long seamBlend(long before, long after, int offset, int half) {
        float shift = (offset + .5f) * .5f / half;
        float a = .5f - shift;
        float b = .5f + shift;
        long color = 0;
        for (int lane = 0; lane < 64; lane += 16) {
            color |= (long) (a * (before >>> lane & 0xffff) + b * (after >>> lane & 0xffff)) << lane;
        }
        return color;
    }

    private static int pyramidCells(int width, int height) {
        int cells = width * height;
        while (width > 1 || height > 1) {
            width = (width + 1) / 2;
            height = (height + 1) / 2;
            cells += width * height;
        }
        return cells;
    }

    private static void fill(LongBuffer pixels, int offset, int width, int height) {
        if (width == 1 && height == 1) {
            return;
        }
        int halfWidth = (width + 1) / 2;
        int halfHeight = (height + 1) / 2;
        int coarse = offset + width * height;
        for (int y = 0; y < halfHeight; y++) {
            int a = offset + 2 * y * width;
            int b = offset + Math.min(2 * y + 1, height - 1) * width;
            for (int x = 0; x < halfWidth; x++) {
                int i = 2 * x;
                int j = Math.min(i + 1, width - 1);
                long sum = pixels.get(a + i) + pixels.get(a + j) + pixels.get(b + i) + pixels.get(b + j);
                pixels.put(coarse + y * halfWidth + x, (sum >>> 2) & CHANNEL_MASK);
            }
        }
        fill(pixels, coarse, halfWidth, halfHeight);
        for (int y = 0; y < height; y++) {
            int a = coarse + y / 2 * halfWidth;
            int neighbor = y / 2 + (y % 2 == 0 ? -1 : 1);
            int b = coarse + Math.max(0, Math.min(halfHeight - 1, neighbor)) * halfWidth;
            for (int x = 0; x < width; x++) {
                int at = offset + y * width + x;
                if (pixels.get(at) == 0) {
                    int i = x / 2;
                    int j = Math.max(0, Math.min(halfWidth - 1, i + (x % 2 == 0 ? -1 : 1)));
                    pixels.put(at, interpolate(pixels.get(a + i), pixels.get(a + j),
                            pixels.get(b + i), pixels.get(b + j)));
                }
            }
        }
    }

    private static long interpolate(long center, long x, long y, long diagonal) {
        long color = 0;
        for (int shift = 0; shift < 64; shift += 16) {
            long value = (9 * (center >>> shift & 0xffff) + 3 * (x >>> shift & 0xffff)
                    + 3 * (y >>> shift & 0xffff) + (diagonal >>> shift & 0xffff)) >>> 4;
            color |= value << shift;
        }
        return color;
    }

}
