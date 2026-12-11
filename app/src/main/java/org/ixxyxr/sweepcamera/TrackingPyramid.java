package org.ixxyxr.sweepcamera;

import org.ixxyxr.sweepcamera.SweepTrajectory.Match;

/** The Laplacian image levels and symmetric-gradient solver used to refine feature matches. */
final class TrackingPyramid {
    private static final int LEVELS = 4;
    private static final int RADIUS = 3;
    private static final int MIN_COARSE_SIZE = 16;
    private static final int MAX_UPDATES = 6;
    private static final int MIN_SAMPLES = 24;
    private static final float MIN_DETERMINANT = .01f;
    private static final float MAX_STEP = 10;
    private static final float STOP_STEP = .05f;
    private static final float MAX_ERROR = 10;

    private final Level[] levels;

    TrackingPyramid(int width, int height, int[] luma) {
        int minimum = Math.min(width, height);
        int lowpassCount = Math.max(1, Integer.numberOfTrailingZeros(Integer.highestOneBit(minimum)) - 1);
        levels = new Level[Math.min(LEVELS, lowpassCount)];
        var current = new FixedImage(width, height, new int[luma.length]);
        for (int i = 0; i < luma.length; i++) current.values()[i] = luma[i] << 7;
        for (int i = 0; i < levels.length; i++) {
            if (i + 1 < lowpassCount) {
                FixedImage lowpass = current.reduce();
                current.subtractExpansion(lowpass);
                levels[i] = new Level(current);
                current = lowpass;
            } else {
                levels[i] = new Level(current);
            }
        }
    }

    Match refine(float x, float y, TrackingPyramid target, double seedX, double seedY) {
        int last = Math.min(levels.length, target.levels.length) - 1;
        // On small previews, a coarse patch can span most of the image and violate local translation.
        while (last > 0 && Math.min(levels[last].shortSide(), target.levels[last].shortSide()) < MIN_COARSE_SIZE) {
            last--;
        }
        float scale = 1f / (1 << last);
        float bx = (float) seedX * scale;
        float by = (float) seedY * scale;
        Match match = null;
        for (int i = last; i >= 0; i--) {
            match = levels[i].refine(x * scale, y * scale, target.levels[i], bx, by);
            if (match == null) return null;
            bx = (float) match.x() * 2;
            by = (float) match.y() * 2;
            scale *= 2;
        }
        return match;
    }

    private record FixedImage(int width, int height, int[] values) {
        FixedImage reduce() {
            int halfWidth = width / 2 + 1;
            int halfHeight = height / 2 + 1;
            int[] rows = new int[halfWidth * height];
            int[] result = new int[halfWidth * halfHeight];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < halfWidth; x++) {
                    rows[y * halfWidth + x] = downsample(values, y * width, 1, width, 2 * x);
                }
            }
            for (int y = 0; y < halfHeight; y++) {
                for (int x = 0; x < halfWidth; x++) {
                    result[y * halfWidth + x] = downsample(rows, x, halfWidth, height, 2 * y);
                }
            }
            return new FixedImage(halfWidth, halfHeight, result);
        }

        void subtractExpansion(FixedImage lowpass) {
            int[] rows = new int[width * lowpass.height()];
            for (int y = 0; y < lowpass.height(); y++) {
                for (int x = 0; x < width; x++) {
                    rows[y * width + x] = expand(lowpass.values(), y * lowpass.width(), 1, lowpass.width(), x);
                }
            }
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    values[y * width + x] -= expand(rows, x, width, lowpass.height(), y);
                }
            }
        }

        private static int downsample(int[] input, int offset, int stride, int length, int center) {
            int sum = sample(input, offset, stride, length, center - 2)
                    + 4 * sample(input, offset, stride, length, center - 1)
                    + 6 * sample(input, offset, stride, length, center)
                    + 4 * sample(input, offset, stride, length, center + 1)
                    + sample(input, offset, stride, length, center + 2);
            return (sum + 8) >> 4;
        }

        private static int expand(int[] input, int offset, int stride, int length, int at) {
            int from = at / 2;
            int center = input[offset + from * stride];
            int next = sample(input, offset, stride, length, from + 1);
            if ((at & 1) != 0) return (center + next + 1) >> 1;
            int previous = sample(input, offset, stride, length, from - 1);
            return (0x6666 * center + 0x0ccd * (previous + next) + 0x4000) >> 15;
        }

        private static int sample(int[] input, int offset, int stride, int length, int at) {
            return input[offset + Math.min(length - 1, Math.max(0, at)) * stride];
        }
    }

    private static final class Level {
        private final int width;
        private final int height;
        private final float[] values;
        private final float[] dx;
        private final float[] dy;

        Level(FixedImage band) {
            width = band.width();
            height = band.height();
            values = new float[band.values().length];
            dx = new float[values.length];
            dy = new float[values.length];
            for (int i = 0; i < values.length; i++) values[i] = (band.values()[i] >> 8) + 128;
            for (int y = 0; y < height; y++) {
                int above = Math.max(0, y - 1);
                int below = Math.min(height - 1, y + 1);
                for (int x = 0; x < width; x++) {
                    int before = Math.max(0, x - 1);
                    int after = Math.min(width - 1, x + 1);
                    int index = y * width + x;
                    dx[index] = (values[y * width + after] - values[y * width + before]) / (after - before);
                    dy[index] = (values[below * width + x] - values[above * width + x]) / (below - above);
                }
            }
        }

        int shortSide() {
            return Math.min(width, height);
        }

        Match refine(float x, float y, Level target, float bx, float by) {
            for (int step = 0; step < MAX_UPDATES; step++) {
                Window window = overlap(x, y, target, bx, by);
                if (window.count() < MIN_SAMPLES) return null;
                float xx = 0, xy = 0, yy = 0, ex = 0, ey = 0;
                for (int dy = window.top(); dy <= window.bottom(); dy++) {
                    for (int dx = window.left(); dx <= window.right(); dx++) {
                        float ax = x + dx, ay = y + dy;
                        float tx = bx + dx, ty = by + dy;
                        float horizontal = sample(this.dx, ax, ay) + target.sample(target.dx, tx, ty);
                        float vertical = sample(this.dy, ax, ay) + target.sample(target.dy, tx, ty);
                        float residual = sample(values, ax, ay) - target.sample(target.values, tx, ty);
                        xx += horizontal * horizontal;
                        xy += horizontal * vertical;
                        yy += vertical * vertical;
                        ex += horizontal * residual;
                        ey += vertical * residual;
                    }
                }
                float determinant = xx * yy - xy * xy;
                if (determinant < MIN_DETERMINANT) return null;
                float moveX = (yy * ex - xy * ey) / determinant;
                float moveY = (xx * ey - xy * ex) / determinant;
                float move = Math.max(Math.abs(moveX), Math.abs(moveY));
                if (move > MAX_STEP) return null;
                bx += moveX;
                by += moveY;
                if (move < STOP_STEP) return closeEnough(x, y, target, bx, by) ? new Match(bx, by) : null;
            }
            return null;
        }

        private boolean closeEnough(float x, float y, Level target, float bx, float by) {
            Window window = overlap(x, y, target, bx, by);
            if (window.count() < MIN_SAMPLES) return false;
            float error = 0;
            for (int dy = window.top(); dy <= window.bottom(); dy++) {
                for (int dx = window.left(); dx <= window.right(); dx++) {
                    error += Math.abs(sample(values, x + dx, y + dy) - target.sample(target.values, bx + dx, by + dy));
                }
            }
            return error <= MAX_ERROR * window.count();
        }

        private float sample(float[] image, float x, float y) {
            int col = Math.min((int) x, width - 2);
            int row = Math.min((int) y, height - 2);
            int top = row * width + col;
            int bottom = top + width;
            float u = x - col;
            float v = y - row;
            return ((1 - u) * image[top] + u * image[top + 1]) * (1 - v)
                    + ((1 - u) * image[bottom] + u * image[bottom + 1]) * v;
        }

        private Window overlap(float x, float y, Level target, float bx, float by) {
            int left = (int) Math.ceil(Math.max(-RADIUS, Math.max(-x, -bx)));
            int top = (int) Math.ceil(Math.max(-RADIUS, Math.max(-y, -by)));
            int right = (int) Math.floor(Math.min(RADIUS, Math.min(width - 1 - x, target.width - 1 - bx)));
            int bottom = (int) Math.floor(Math.min(RADIUS, Math.min(height - 1 - y, target.height - 1 - by)));
            return new Window(left, top, right, bottom);
        }
    }

    private record Window(int left, int top, int right, int bottom) {
        int count() {
            return Math.max(0, right - left + 1) * Math.max(0, bottom - top + 1);
        }
    }
}
