package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

import org.ixxyxr.sweepcamera.SweepTrajectory.GrayImage;

/** Fits linear exposure multipliers to common image intensities and neighboring frame means. */
final class ExposureAlignment {
    private static final int NEIGHBORS = 30;
    private static final int PAIR_LIMIT = 70;
    private static final double UNIT_PRIOR = .005;
    private static final double MEAN_SMOOTHING = 10;
    private static final double LOOP_WEIGHT = 25;
    private static final double TARGET_MEAN = .25;
    private static final double MAX_GLOBAL_LIFT = 2;
    private static final int COLUMNS = 18;
    private static final int ROWS = 14;
    private static final double MAX_RATIO_CHANGE = Math.exp(.11);

    record Observation(int from, int to, double aa, double ab, double bb, int count, boolean wraps) {}
    private record Coupling(int from, int to, double product) {}

    private ExposureAlignment() {}

    static double[] solve(List<SweepStitcher.Frame> views, SweepStitcher.Calibration camera,
                          boolean full, SweepStitcher.FrameReader reader, IntConsumer progress)
            throws IOException {
        int count = views.size();
        var recent = new SweepStitcher.Raster[NEIGHBORS + 1];
        var initial = new SweepStitcher.Raster[full ? Math.min(count, NEIGHBORS) : 0];
        double[] means = new double[count];
        List<Observation> observations = new ArrayList<>();
        var sampler = new Sampler(views, camera);
        var tracks = new TrackedSamples(camera);
        for (int i = 0; i < count; i++) {
            var image = reader.decode(views.get(i).image());
            if (image == null || image.width() < 8 || image.height() < 8
                    || image.pixels().length != image.width() * image.height()) {
                throw new IOException("A frame needed to balance the sweep could not be read.");
            }
            if (i < initial.length) initial[i] = image;
            recent[i % recent.length] = image;
            means[i] = mean(image);
            tracks.advance(i, views.get(i), image);
            for (int from = Math.max(0, i - NEIGHBORS); from < i; from++) {
                Observation tracked = tracks.observation(from, i);
                if (tracked != null) {
                    observations.add(tracked);
                } else {
                    sampler.add(observations, from, recent[from % recent.length], i, image, false);
                }
            }
            if ((i & 15) == 0) progress.accept(i * 100 / count);
        }
        for (int to = 0; to < initial.length; to++) {
            int continuedIndex = count + to;
            int start = Math.max(continuedIndex - NEIGHBORS, to + NEIGHBORS + 1);
            if (start >= count) break;
            tracks.advance(continuedIndex, views.get(to), initial[to]);
            for (int from = start; from < count; from++) {
                Observation tracked = tracks.observation(from, continuedIndex);
                if (tracked != null) {
                    observations.add(new Observation(from, to, tracked.aa(), tracked.ab(), tracked.bb(),
                            tracked.count(), true));
                } else {
                    sampler.add(observations, from, recent[from % recent.length], to, initial[to], true);
                }
            }
        }
        double[] gains = fit(means, observations);
        progress.accept(100);
        return gains;
    }

    static double[] fit(double[] means, List<Observation> observations) {
        int count = means.length;
        if (count == 0) return new double[0];
        double[] support = new double[count];
        for (Observation observation : observations) {
            double weight = observation.count() * (observation.wraps() ? LOOP_WEIGHT : 1);
            support[observation.from()] += weight;
            support[observation.to()] += weight;
        }

        double totalWeight = 0;
        double[] diagonal = new double[count];
        List<Coupling> couplings = new ArrayList<>(observations.size() + count);
        for (Observation observation : observations) {
            double weight = (observation.wraps() ? LOOP_WEIGHT : 1)
                    / (.5 * (support[observation.from()] + support[observation.to()]));
            int from = observation.from();
            int to = observation.to();
            diagonal[from] += weight * observation.aa();
            diagonal[to] += weight * observation.bb();
            couplings.add(new Coupling(from, to, weight * observation.ab()));
            totalWeight += weight * observation.count();
        }

        if (totalWeight == 0) totalWeight = 1;
        double prior = UNIT_PRIOR * totalWeight / count;
        double smooth = MEAN_SMOOTHING * totalWeight / Math.max(1, count - 1);
        for (int i = 0; i < count; i++) diagonal[i] += prior;
        for (int i = 1; i < count; i++) {
            double previous = means[i - 1];
            double current = means[i];
            diagonal[i - 1] += smooth * previous * previous;
            diagonal[i] += smooth * current * current;
            couplings.add(new Coupling(i - 1, i, smooth * previous * current));
        }
        double[] scales = solveLinear(diagonal, couplings, prior);
        normalize(scales, means);
        return scales;
    }

    private static double[] solveLinear(double[] diagonal, List<Coupling> couplings, double prior) {
        int count = diagonal.length;
        double[] gains = new double[count];
        double[] residual = new double[count];
        double[] product = new double[count];
        double[] direction = new double[count];
        Arrays.fill(gains, 1);
        multiply(diagonal, couplings, gains, product);
        double energy = 0;
        for (int i = 0; i < count; i++) {
            residual[i] = prior - product[i];
            direction[i] = residual[i] / diagonal[i];
            energy += residual[i] * direction[i];
        }
        double tolerance = Math.max(1e-26, 1e-17 * energy);
        for (int step = 0; step < count * 2 && energy > tolerance; step++) {
            multiply(diagonal, couplings, direction, product);
            double divisor = 0;
            for (int i = 0; i < count; i++) divisor += direction[i] * product[i];
            double alpha = energy / divisor;
            double nextEnergy = 0;
            for (int i = 0; i < count; i++) {
                gains[i] += alpha * direction[i];
                residual[i] -= alpha * product[i];
                nextEnergy += residual[i] * residual[i] / diagonal[i];
            }
            double beta = nextEnergy / energy;
            for (int i = 0; i < count; i++) {
                direction[i] = residual[i] / diagonal[i] + beta * direction[i];
            }
            energy = nextEnergy;
        }
        return gains;
    }

    private static void multiply(double[] diagonal, List<Coupling> couplings, double[] input, double[] product) {
        for (int i = 0; i < diagonal.length; i++) product[i] = diagonal[i] * input[i];
        for (Coupling edge : couplings) {
            product[edge.from()] -= edge.product() * input[edge.to()];
            product[edge.to()] -= edge.product() * input[edge.from()];
        }
    }

    private static void normalize(double[] gains, double[] means) {
        double logSum = 0;
        double mean = 0;
        for (int i = 0; i < gains.length; i++) {
            if (gains[i] <= 0 || !Double.isFinite(gains[i])) {
                Arrays.fill(gains, 1);
                return;
            }
            logSum += Math.log(gains[i]);
            mean += means[i] * gains[i];
        }
        double geometricMean = Math.exp(logSum / gains.length);
        mean /= gains.length * geometricMean;
        double lift = mean > 0 && mean < TARGET_MEAN ? Math.min(MAX_GLOBAL_LIFT, TARGET_MEAN / mean) : 1;
        for (int i = 0; i < gains.length; i++) gains[i] *= lift / geometricMean;
    }

    /** Keeps the intensity history of features that survive successive frames. */
    static final class TrackedSamples {
        private static final int MIN_TRACK_SAMPLES = 8;

        private final SweepTracks tracks;
        private final PairSamples[] samples = new PairSamples[NEIGHBORS + 1];
        private Map<Integer, IntensityHistory> histories = new HashMap<>();

        TrackedSamples(SweepStitcher.Calibration camera) {
            tracks = new SweepTracks(camera);
            for (int i = 1; i < samples.length; i++) samples[i] = new PairSamples(PAIR_LIMIT);
        }

        void advance(int index, SweepStitcher.Frame pose, SweepStitcher.Raster raster) throws IOException {
            for (int i = 1; i < samples.length; i++) samples[i].clear();
            Map<Integer, IntensityHistory> next = new HashMap<>();
            for (var feature : tracks.advance(pose, new GrayImage(raster))) {
                IntensityHistory history = histories.get(feature.id());
                if (history == null) history = new IntensityHistory(index, new double[samples.length]);
                double intensity = bilinearIntensity(raster, feature.x(), feature.y());
                for (int from = Math.max(history.first(), index - NEIGHBORS); from < index; from++) {
                    samples[index - from].add(history.values()[from % samples.length], intensity);
                }
                history.values()[index % samples.length] = intensity;
                next.put(feature.id(), history);
            }
            histories = next;
        }

        Observation observation(int from, int to) {
            Observation result = samples[to - from].finish(from, to, false, MIN_TRACK_SAMPLES);
            return result != null && result.count() >= MIN_TRACK_SAMPLES ? result : null;
        }

        private record IntensityHistory(int first, double[] values) {}
    }

    private static final class Sampler {
        private final List<SweepStitcher.Frame> views;
        private final SweepStitcher.Calibration camera;
        private final PairSamples samples = new PairSamples(COLUMNS * ROWS);

        Sampler(List<SweepStitcher.Frame> views, SweepStitcher.Calibration camera) {
            this.views = views;
            this.camera = camera;
        }

        void add(List<Observation> observations, int from, SweepStitcher.Raster a, int to, SweepStitcher.Raster b,
                 boolean wraps) {
            SweepStitcher.Frame firstView = views.get(from);
            SweepStitcher.Frame secondView = views.get(to);
            double rightU = secondView.right().dot(firstView.right());
            double rightV = secondView.right().dot(firstView.down());
            double rightOrigin = secondView.right().dot(firstView.forward());
            double downU = secondView.down().dot(firstView.right());
            double downV = secondView.down().dot(firstView.down());
            double downOrigin = secondView.down().dot(firstView.forward());
            double depthU = secondView.forward().dot(firstView.right());
            double depthV = secondView.forward().dot(firstView.down());
            double depthOrigin = secondView.forward().dot(firstView.forward());
            samples.clear();
            for (int row = 0; row < ROWS; row++) {
                int y = (int) ((.19 + .62 * row / (ROWS - 1)) * a.height());
                double v = ((y + .5) * camera.height() / a.height() - .5 - camera.cy()) / camera.fy();
                for (int col = 0; col < COLUMNS; col++) {
                    int x = (int) ((.19 + .62 * col / (COLUMNS - 1)) * a.width());
                    double u = ((x + .5) * camera.width() / a.width() - .5 - camera.cx()) / camera.fx();
                    double depth = depthOrigin + u * depthU + v * depthV;
                    if (depth <= 0) continue;
                    double bx = (camera.cx() + .5 + camera.fx() * (rightOrigin + u * rightU + v * rightV) / depth)
                            * b.width() / camera.width() - .5;
                    double by = (camera.cy() + .5 + camera.fy() * (downOrigin + u * downU + v * downV) / depth)
                            * b.height() / camera.height() - .5;
                    if (bx < 0 || bx >= b.width() - 1 || by < 0 || by >= b.height() - 1) continue;
                    samples.add(intensity(a.pixels()[y * a.width() + x]), bilinearIntensity(b, bx, by));
                }
            }
            Observation fallback = samples.finish(from, to, wraps, 36);
            if (fallback != null) observations.add(fallback);
        }
    }

    private static final class PairSamples {
        private final double[] first;
        private final double[] second;
        private final double[] ratios;
        private int used;

        PairSamples(int capacity) {
            first = new double[capacity];
            second = new double[capacity];
            ratios = new double[capacity];
        }

        void clear() {
            used = 0;
        }

        void add(double a, double b) {
            if (a >= 22 && a <= 218 && b >= 22 && b <= 218) {
                first[used] = a / 255;
                second[used] = b / 255;
                ratios[used++] = a / b;
            }
        }

        Observation finish(int from, int to, boolean wraps, int minimum) {
            if (used < minimum) return null;
            Arrays.sort(ratios, 0, used);
            double median = ratios[used / 2];
            double lower = median / MAX_RATIO_CHANGE;
            double upper = median * MAX_RATIO_CHANGE;
            int agree = 0;
            double aa = 0, ab = 0, bb = 0;
            for (int i = 0; i < used; i++) {
                double ratio = first[i] / second[i];
                if (ratio > lower && ratio < upper) {
                    aa += first[i] * first[i];
                    ab += first[i] * second[i];
                    bb += second[i] * second[i];
                    agree++;
                }
            }
            if (agree * 100 >= used * 65) {
                int count = Math.min(PAIR_LIMIT, agree);
                double factor = (double) count / agree;
                return new Observation(from, to, aa * factor, ab * factor, bb * factor, count, wraps);
            }
            return null;
        }
    }

    private static double mean(SweepStitcher.Raster image) {
        double sum = 0;
        for (int pixel : image.pixels()) sum += intensity(pixel);
        return sum / (255 * (double) image.pixels().length);
    }

    private static double intensity(int pixel) {
        return (((pixel >>> 16) & 255) + ((pixel >>> 8) & 255) + (pixel & 255)) / 3.0;
    }

    private static double bilinearIntensity(SweepStitcher.Raster image, double x, double y) {
        int ix = (int) x;
        int iy = (int) y;
        int i = iy * image.width() + ix;
        int[] pixels = image.pixels();
        double upper = intensity(pixels[i]) * (1 - x + ix) + intensity(pixels[i + 1]) * (x - ix);
        i += image.width();
        double lower = intensity(pixels[i]) * (1 - x + ix) + intensity(pixels[i + 1]) * (x - ix);
        return upper * (1 - y + iy) + lower * (y - iy);
    }
}
