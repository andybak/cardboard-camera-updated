package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/** Projects two sets of tangent rays from a sequence of outward-facing camera views. */
final class SweepStitcher {
    static final double TURN = Math.PI * 2;
    static final double LOOP_GAP_WITH_MATCHES = Math.PI / 2;
    static final double CAMERA_ORBIT_METERS = 0.60;
    static final double EYE_SEPARATION_METERS = 0.060;
    private static final double HIGHLIGHT_RAMP_START = .8;
    static final int LEGACY_MAX_PANORAMA_WIDTH = 32_768;
    private static final double MAX_VERTICAL_TRIM_DEGREES = 8;
    private static final double MAX_EYE_SWEEP = Math.toRadians(359);
    static final double MIN_SWEEP = Math.toRadians(30);
    static final double MAX_FRAME_GAP = Math.toRadians(8);

    record Calibration(int width, int height, double fx, double fy, double cx, double cy) {}
    record Vector(double x, double y, double z) {
        double horizontalDot(double sin, double cos) {
            return x * sin + y * cos;
        }

        Vector plus(Vector other) {
            return new Vector(x + other.x, y + other.y, z + other.z);
        }

        Vector minus(Vector other) {
            return new Vector(x - other.x, y - other.y, z - other.z);
        }

        Vector scaled(double factor) {
            return new Vector(x * factor, y * factor, z * factor);
        }

        double dot(Vector other) {
            return x * other.x + y * other.y + z * other.z;
        }

        Vector cross(Vector other) {
            return new Vector(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x);
        }

        double length() {
            return Math.sqrt(dot(this));
        }
    }
    record Rotation(Vector axis, double sin, double cos) {
        static Rotation of(Vector rotation, double fraction) {
            double angle = rotation.length();
            if (angle == 0) return new Rotation(rotation, 0, 1);
            return new Rotation(rotation.scaled(1 / angle), Math.sin(angle * fraction), Math.cos(angle * fraction));
        }

        Vector apply(Vector vector) {
            return vector.scaled(cos).plus(axis.cross(vector).scaled(sin))
                    .plus(axis.scaled(axis.dot(vector) * (1 - cos)));
        }

        Frame apply(Frame frame) {
            Vector forward = apply(frame.forward());
            double deltaYaw = Math.IEEEremainder(Math.atan2(forward.x(), forward.y()) - frame.yaw(), TURN);
            var center = frame.cameraCenter() == null ? null : apply(frame.cameraCenter());
            return new Frame(frame.image(), frame.yaw() + deltaYaw, apply(frame.right()), apply(frame.down()), forward, center);
        }
    }
    record Frame(Path image, double yaw, Vector right, Vector down, Vector forward, Vector cameraCenter) {
        Frame(Path image, double yaw, Vector right, Vector down, Vector forward) {
            this(image, yaw, right, down, forward, null);
        }

        Vector ray(double u, double v) {
            return forward.plus(right.scaled(u)).plus(down.scaled(v));
        }

        Vector nominalCenter() {
            return cameraCenter == null ? forward.scaled(CAMERA_ORBIT_METERS) : cameraCenter;
        }
    }
    record Raster(int width, int height, int[] pixels) {}
    record Crop(int fullWidth, int left, int top, int width, int height) {
        int fullHeight() {
            return fullWidth / 2;
        }

        int initialHeadingDegrees() {
            return (left + width / 2) * 360 / fullWidth;
        }
    }

    interface FrameReader {
        Raster decode(Path file) throws IOException;
    }

    private record Sample(int first, int second, int firstWeight, int secondWeight) {
        private static final Sample UNCOVERED = new Sample(0, 0, 0, 0);
    }
    private record Column(double sin, double cos, Sample sample) {}
    private record RaySource(int index, double angle) {}
    private record EyeOffsets(double left, double right, double limit) {}

    private final List<Frame> frames;
    private final Calibration camera;
    private final boolean full;
    private final Column[] left;
    private final Column[] right;
    private final Crop crop;
    private final double startYaw;
    private final double radiansPerPixel;
    private final double panoramaBasisYaw;
    private final double panoramaLeftTurns;

    SweepStitcher(List<Frame> input, Calibration camera, int maximumWidth) throws IOException {
        this(input, camera, maximumWidth, Collections.emptyMap());
    }

    SweepStitcher(List<Frame> input, Calibration camera, int maximumWidth,
                  Map<Path, Vector> cameraCenters) throws IOException {
        this(input, camera, maximumWidth, cameraCenters, false);
    }

    SweepStitcher(List<Frame> input, Calibration camera, int maximumWidth,
                  Map<Path, Vector> cameraCenters, boolean loopMatched) throws IOException {
        this.camera = camera;
        if (camera.width() < 2 || camera.height() < 2 || maximumWidth < 16
                || !(camera.fx() > 0) || !(camera.fy() > 0)) {
            throw new IllegalArgumentException("Invalid camera calibration or output width");
        }
        if (input.size() < 5) {
            throw new IOException("Sweep farther before finishing the photo.");
        }
        List<Frame> ordered = new ArrayList<>(input);
        ordered.sort(Comparator.comparingDouble(Frame::yaw));
        double first = ordered.get(0).yaw();
        double last = ordered.get(ordered.size() - 1).yaw();
        double sweep = last - first;
        if (sweep < MIN_SWEEP) {
            throw new IOException("Sweep at least 30 degrees before finishing the photo.");
        }
        double previousYaw = first;
        int distinctViews = 1;
        for (Frame frame : ordered) {
            double gap = frame.yaw() - previousYaw;
            if (gap < 0.0001) continue;
            if (gap > MAX_FRAME_GAP) {
                throw new IOException("Some angles were missed. Try a slower, steadier sweep.");
            }
            previousYaw = frame.yaw();
            distinctViews++;
        }
        if (distinctViews < 5) {
            throw new IOException("There are too few distinct views to stitch this sweep.");
        }
        frames = List.copyOf(input);
        Vector capturedForward = frames.get(0).forward();
        // The original normalizes the first camera to a canvas bearing of 270 degrees.
        panoramaBasisYaw = Math.atan2(capturedForward.x(), capturedForward.y()) + Math.PI / 2;

        boolean headset = frames.get(0).cameraCenter() != null;
        EyeOffsets offsets = headset ? headsetOffsets() : null;
        List<RaySource> leftRays = headset ? headsetRays(offsets.left()) : rays(cameraCenters, false);
        List<RaySource> rightRays = headset ? headsetRays(offsets.right()) : rays(cameraCenters, true);
        if (leftRays.size() < 2 || rightRays.size() < 2) {
            throw new IOException("Too few views cover the horizon in both eyes.");
        }
        if (!cameraCenters.isEmpty()) {
            requireCoverage(leftRays);
            requireCoverage(rightRays);
        }
        if (!headset) {
            List<RaySource> leftWithEdges = extendEndViews(leftRays);
            List<RaySource> rightWithEdges = extendEndViews(rightRays);
            if (span(leftWithEdges) < TURN && span(rightWithEdges) < TURN) {
                leftRays = leftWithEdges;
                rightRays = rightWithEdges;
            }
        }
        full = headset ? TURN - Math.min(span(leftRays), span(rightRays)) <= MAX_FRAME_GAP
                : coversFullCircle(leftRays, rightRays, loopMatched);
        if (headset && !full) {
            List<RaySource> leftWithEdges = extendHeadsetEndViews(leftRays, offsets.limit());
            List<RaySource> rightWithEdges = extendHeadsetEndViews(rightRays, offsets.limit());
            if (span(leftWithEdges) < TURN && span(rightWithEdges) < TURN) {
                leftRays = leftWithEdges;
                rightRays = rightWithEdges;
            }
        }
        int fullWidth = panoramaWidth(camera, maximumWidth);
        radiansPerPixel = TURN / fullWidth;
        int cropLeft;
        int width;
        if (full) {
            // Center the first full-sweep column on the lower left-eye bearing.
            startYaw = leftRays.get(0).angle() - .5 * radiansPerPixel;
            panoramaLeftTurns = positiveAngle(startYaw - panoramaBasisYaw) / TURN;
            cropLeft = 0;
            width = fullWidth;
        } else {
            double start = Math.max(leftRays.get(0).angle(), rightRays.get(0).angle());
            double end = Math.min(leftRays.get(leftRays.size() - 1).angle(), rightRays.get(rightRays.size() - 1).angle());
            double relativeStart = positiveAngle(start - panoramaBasisYaw);
            int firstColumn = (int) Math.ceil(relativeStart * fullWidth / TURN);
            int endColumn = (int) Math.floor((relativeStart + Math.min(end - start, TURN)) * fullWidth / TURN);
            width = Math.min(fullWidth, Math.max(0, endColumn - firstColumn) & ~1);
            double cropOffset = firstColumn / (double) fullWidth;
            startYaw = start + (cropOffset * TURN - relativeStart);
            panoramaLeftTurns = cropOffset;
            cropLeft = (int) (cropOffset * fullWidth);
            if (cropLeft + width > fullWidth) cropLeft = 0;
        }
        if (width < 4) {
            throw new IOException("The sweep did not cover enough angles for two eyes.");
        }

        left = new Column[width];
        right = new Column[width];
        for (int x = 0; x < width; x++) {
            double yaw = columnYaw(x);
            double sin = Math.sin(yaw);
            double cos = Math.cos(yaw);
            left[x] = new Column(sin, cos, sample(yaw, sin, cos, leftRays));
            right[x] = new Column(sin, cos, sample(yaw, sin, cos, rightRays));
        }
        if (headset) {
            crop = headsetCrop(fullWidth, cropLeft, width);
            return;
        }
        boolean[] visible = new boolean[frames.size()];
        leftRays.forEach(ray -> visible[ray.index()] = true);
        rightRays.forEach(ray -> visible[ray.index()] = true);
        List<Frame> cropViews = new ArrayList<>();
        for (int i = 0; i < visible.length; i++) {
            if (visible[i]) {
                cropViews.add(frames.get(i));
            }
        }
        cropViews.sort(Comparator.comparingDouble(frame -> frame.forward().z()));
        int discard = (int) Math.round(cropViews.size() * .05);
        crop = verticalCrop(cropViews.subList(discard, cropViews.size() - discard), fullWidth, cropLeft, width);
    }

    private Crop headsetCrop(int fullWidth, int cropLeft, int width) throws IOException {
        // Keep the rows seen by every contributing source in both eyes, including the seam.
        ElevationBounds bounds = new ElevationBounds();
        for (Column[] eye : new Column[][]{left, right}) {
            for (Column column : eye) {
                Sample sample = column.sample();
                if (sample == Sample.UNCOVERED) {
                    throw new IOException("Some angles were missed. Try a slower, steadier sweep.");
                }
                bounds.include(frames.get(sample.first()), column);
                if (sample.secondWeight() != 0) bounds.include(frames.get(sample.second()), column);
            }
        }
        double margin = Math.toRadians(1);
        int height = fullWidth / 2;
        int top = Math.max(0, (int) Math.ceil((.5 - (Math.atan(bounds.upper) - margin) / Math.PI) * height));
        int bottom = Math.min(height, (int) Math.floor((.5 - (Math.atan(bounds.lower) + margin) / Math.PI) * height));
        if (bottom - top < Math.max(8, height / 36)) {
            throw new IOException("Too little of the scene was visible in both eyes. Keep your head level during the sweep.");
        }
        return new Crop(fullWidth, cropLeft, top, width, bottom - top);
    }

    private final class ElevationBounds {
        private double lower = Double.NEGATIVE_INFINITY;
        private double upper = Double.POSITIVE_INFINITY;

        void include(Frame frame, Column column) {
            Vector r = frame.right(), d = frame.down(), f = frame.forward();
            double x = r.horizontalDot(column.sin(), column.cos()) * camera.fx();
            double y = d.horizontalDot(column.sin(), column.cos()) * camera.fy();
            double z = f.horizontalDot(column.sin(), column.cos());
            double dx = r.z() * camera.fx(), dy = d.z() * camera.fy(), dz = f.z();
            double cx = camera.cx() + .5, cy = camera.cy() + .5;
            constrain(z, dz);
            constrain(x + cx * z, dx + cx * dz);
            constrain((camera.width() - cx) * z - x, (camera.width() - cx) * dz - dx);
            constrain(y + cy * z, dy + cy * dz);
            constrain((camera.height() - cy) * z - y, (camera.height() - cy) * dz - dy);
        }

        private void constrain(double constant, double slope) {
            if (slope > 1e-10) lower = Math.max(lower, -constant / slope);
            else if (slope < -1e-10) upper = Math.min(upper, -constant / slope);
            else if (constant < 0) lower = Double.POSITIVE_INFINITY;
        }
    }

    private Crop verticalCrop(List<Frame> views, int fullWidth, int left, int width) throws IOException {
        int fullHeight = fullWidth / 2;
        int top = fullHeight;
        int bottom = -1;
        double centerSum = 0;
        double leftEdge = -camera.cx() / camera.fx();
        double rightEdge = (camera.width() - 1 - camera.cx()) / camera.fx();
        double topEdge = -camera.cy() / camera.fy();
        double bottomEdge = (camera.height() - 1 - camera.cy()) / camera.fy();
        for (Frame frame : views) {
            double a = panoramaRow(frame.ray(0, topEdge), fullHeight);
            double b = panoramaRow(frame.ray(0, bottomEdge), fullHeight);
            double c = panoramaRow(frame.ray(leftEdge, 0), fullHeight);
            double d = panoramaRow(frame.ray(rightEdge, 0), fullHeight);
            int first = Math.max(0, (int) Math.floor(Math.min(Math.min(a, b), Math.min(c, d))));
            int last = Math.min(fullHeight - 1, (int) Math.ceil(Math.max(Math.max(a, b), Math.max(c, d))));
            top = Math.min(top, first);
            bottom = Math.max(bottom, last);
            centerSum += (first + last) * .5;
        }
        if (bottom <= top) {
            throw new IOException("The selected views did not cover a panorama.");
        }
        Frame reference = views.get(views.size() - 1);
        boolean sideways = Math.abs(reference.right().z()) > Math.abs(reference.down().z());
        double aspect = (sideways ? camera.width() : camera.height()) / camera.fx();
        return trimVerticalCrop(new Crop(fullWidth, left, top, width, bottom - top + 1), centerSum / views.size(), aspect);
    }

    static Crop trimVerticalCrop(Crop coverage, double center, double aspect) throws IOException {
        int top = coverage.top();
        int bottom = top + coverage.height() - 1;
        int fullHeight = coverage.fullHeight();
        double nominal = Math.toDegrees(2 * Math.atan(aspect / 2));
        double degreesPerRow = 180.0 / fullHeight;
        double extra = (bottom - top) * degreesPerRow - nominal;
        if (extra > 0) {
            double trimTop = extra;
            double trimBottom = extra;
            if (extra * 2 >= MAX_VERTICAL_TRIM_DEGREES) {
                double upper = Math.max(0, (center - top) * degreesPerRow - nominal / 2);
                double lower = Math.max(0, (bottom - center) * degreesPerRow - nominal / 2);
                trimTop = MAX_VERTICAL_TRIM_DEGREES * upper / (upper + lower);
                trimBottom = MAX_VERTICAL_TRIM_DEGREES * lower / (upper + lower);
            }
            top += (int) Math.round(trimTop / degreesPerRow);
            bottom -= (int) Math.round(trimBottom / degreesPerRow);
        }
        if (bottom - top + 1 < Math.max(8, fullHeight / 36)) {
            throw new IOException("The sweep tilted too far. Keep the phone upright and level.");
        }
        return new Crop(coverage.fullWidth(), coverage.left(), top, coverage.width(), bottom - top + 1);
    }

    private static double panoramaRow(Vector ray, int height) {
        double horizon = Math.sqrt(ray.x() * ray.x() + ray.y() * ray.y());
        double elevation = Math.atan(ray.z() / horizon);
        return (.5 - elevation * (1 / Math.PI)) * height - .5;
    }

    static int panoramaWidth(Calibration camera, int maximumWidth) {
        int limit = Math.min(maximumWidth, LEGACY_MAX_PANORAMA_WIDTH) & ~1;
        int halfWidth = (int) Math.min(limit / 2, Math.floor(Math.PI * camera.fx()));
        return Math.max(16, 2 * halfWidth);
    }

    Crop crop() {
        return crop;
    }

    double columnYaw(int column) {
        return startYaw + (column + .5) * radiansPerPixel;
    }

    double[] alignExposure(FrameReader previews, IntConsumer progress) throws IOException {
        return ExposureAlignment.solve(frames, camera, full, previews, progress);
    }

    Raster render(boolean rightEye, FrameReader reader, IntConsumer progress) throws IOException {
        return render(rightEye, reader, null, progress);
    }

    boolean renderGles(boolean rightEye, FrameReader reader, double[] gains, PanoramaStorage output,
                       IntConsumer progress) throws IOException {
        if (gains != null && gains.length != frames.size()) {
            throw new IllegalArgumentException("Exposure gains must match the number of frames");
        }
        long handle;
        try {
            handle = GlesPanorama.open(crop.width(), crop.height(), crop.fullWidth());
        } catch (LinkageError absent) {
            return false;
        }
        if (handle == 0) {
            return false;
        }
        try {
            Column[] columns = rightEye ? right : left;
            byte[][] byFrame = new byte[frames.size()][];
            for (int x = 0; x < columns.length; x++) {
                Sample sample = columns[x].sample();
                if (sample == Sample.UNCOVERED) continue;
                setWeight(byFrame, sample.first(), x, sample.firstWeight());
                if (sample.secondWeight() != 0) {
                    setWeight(byFrame, sample.second(), x, sample.secondWeight());
                }
            }
            float leftAngle = (float) (panoramaLeftTurns * TURN);
            float topAngle = (float) ((crop.top() / (double) crop.fullHeight() - .5) * Math.PI);
            double sin = Math.sin(panoramaBasisYaw);
            double cos = Math.cos(panoramaBasisYaw);
            Vector panoramaX = new Vector(sin, cos, 0);
            Vector panoramaZ = new Vector(-cos, sin, 0);
            float[] calibration = {(float) (camera.fx() / camera.width()), (float) (camera.fy() / camera.height()),
                    (float) ((camera.cx() + .5) / camera.width()), (float) ((camera.cy() + .5) / camera.height())};
            for (int i = 0; i < frames.size(); i++) {
                if (byFrame[i] != null) {
                    Frame frame = frames.get(i);
                    Vector r = frame.right();
                    Vector d = frame.down();
                    Vector f = frame.forward();
                    float[] orientation = {(float) r.dot(panoramaX), (float) d.dot(panoramaX), (float) f.dot(panoramaX),
                            (float) -r.z(), (float) -d.z(), (float) -f.z(),
                            (float) r.dot(panoramaZ), (float) d.dot(panoramaZ), (float) f.dot(panoramaZ)};
                    Raster raster = readFrame(i, reader);
                    float gain = gains == null ? 1 : (float) gains[i];
                    if (!GlesPanorama.draw(handle, raster.pixels(), raster.width(), raster.height(),
                            orientation, calibration, leftAngle, topAngle, byFrame[i], gain)) {
                        return false;
                    }
                }
                progress.accept(i * 98 / frames.size());
            }
            if (!GlesPanorama.read(handle, output.pixels())) return false;
        } finally {
            GlesPanorama.close(handle);
        }
        PanoramaEdges.finish(output.pixels().asIntBuffer(), crop.width(), crop.height(), full, output);
        progress.accept(100);
        return true;
    }

    private void setWeight(byte[][] byFrame, int frame, int column, int weight) {
        if (byFrame[frame] == null) {
            byFrame[frame] = new byte[crop.width()];
        }
        byFrame[frame][column] = (byte) weight;
    }

    Raster render(boolean rightEye, FrameReader reader, double[] gains, IntConsumer progress) throws IOException {
        int[] pixels = new int[Math.multiplyExact(crop.width(), crop.height())];
        render(rightEye, reader, gains, IntBuffer.wrap(pixels), null, progress);
        return new Raster(crop.width(), crop.height(), pixels);
    }

    void render(boolean rightEye, FrameReader reader, double[] gains, PanoramaStorage output,
                IntConsumer progress) throws IOException {
        render(rightEye, reader, gains, output.pixels().asIntBuffer(), output, progress);
    }

    private void render(boolean rightEye, FrameReader reader, double[] gains, IntBuffer output, PanoramaStorage scratch,
                IntConsumer progress) throws IOException {
        if (gains != null && gains.length != frames.size()) {
            throw new IllegalArgumentException("Exposure gains must match the number of frames");
        }
        Column[] columns = rightEye ? right : left;
        double[] elevation = new double[crop.height()];
        for (int y = 0; y < elevation.length; y++) {
            elevation[y] = Math.tan((crop.fullHeight() / 2.0 - crop.top() - y - 0.5) * radiansPerPixel);
        }
        LinkedHashMap<Integer, Raster> recent = new LinkedHashMap<>(8, .75f, true);
        for (int x = 0; x < columns.length; x++) {
            Column column = columns[x];
            Sample sample = column.sample();
            if (sample == Sample.UNCOVERED) {
                for (int at = x; at < output.limit(); at += crop.width()) output.put(at, 0);
                continue;
            }
            Projection p = new Projection(frames.get(sample.first()), column,
                    read(sample.first(), reader, recent), gains == null ? 1 : gains[sample.first()]);
            Projection q = sample.first() == sample.second() ? p :
                    new Projection(frames.get(sample.second()), column, read(sample.second(), reader, recent),
                            gains == null ? 1 : gains[sample.second()]);
            for (int y = 0, at = x; y < elevation.length; y++, at += crop.width()) {
                int color = p.color(elevation[y]);
                output.put(at, p == q ? color : combine(color, q.color(elevation[y]), sample.firstWeight(), sample.secondWeight()));
            }
            if ((x & 63) == 0) {
                progress.accept(x * 100 / columns.length);
            }
        }
        PanoramaEdges.finish(output, crop.width(), crop.height(), full, scratch);
        progress.accept(100);
    }

    private Raster read(int index, FrameReader reader, LinkedHashMap<Integer, Raster> recent) throws IOException {
        Raster pixels = recent.get(index);
        if (pixels == null) {
            pixels = readFrame(index, reader);
            recent.put(index, pixels);
            if (recent.size() > 3) {
                recent.remove(recent.keySet().iterator().next());
            }
        }
        return pixels;
    }

    private Raster readFrame(int index, FrameReader reader) throws IOException {
        Raster pixels = reader.decode(frames.get(index).image());
        if (pixels == null || pixels.width() != camera.width() || pixels.height() != camera.height()
                || pixels.pixels().length != camera.width() * camera.height()) {
            throw new IOException("A frame in the sweep could not be decoded.");
        }
        return pixels;
    }

    private List<RaySource> rays(Map<Path, Vector> centers, boolean rightEye) {
        List<RaySource> sources = new ArrayList<>(frames.size());
        double halfBaseline = EYE_SEPARATION_METERS / 2;
        for (int i = 0; i < frames.size(); i++) {
            Frame frame = frames.get(i);
            Vector center = centers.getOrDefault(frame.image(), frame.nominalCenter());
            double bearing = frame.yaw();
            double radius = CAMERA_ORBIT_METERS;
            double measured = Math.hypot(center.x(), center.y());
            if (Double.isFinite(measured) && measured > 0) {
                radius = measured;
                bearing += Math.IEEEremainder(Math.atan2(center.x(), center.y()) - bearing, TURN);
            }
            double tangent = Math.asin(halfBaseline / Math.max(halfBaseline, radius));
            double ray = bearing + (rightEye ? -tangent : tangent);
            if (seesBearing(frame, camera, Math.sin(ray), Math.cos(ray))) {
                sources.add(new RaySource(i, ray));
            }
        }
        return selectEyeSweep(sources, panoramaBasisYaw);
    }

    private EyeOffsets headsetOffsets() {
        // Fit one camera orbit to the tracked centers. A fixed angle per eye avoids jumps when
        // the head translates or the camera briefly passes close to the estimated pivot.
        double meanX = 0, meanY = 0, meanSin = 0, meanCos = 0;
        for (Frame frame : frames) {
            Vector point = frame.nominalCenter();
            meanX += point.x();
            meanY += point.y();
            meanSin += Math.sin(frame.yaw());
            meanCos += Math.cos(frame.yaw());
        }
        meanX /= frames.size();
        meanY /= frames.size();
        meanSin /= frames.size();
        meanCos /= frames.size();
        double forward = 0, lateral = 0, weight = 0;
        for (Frame frame : frames) {
            Vector point = frame.nominalCenter();
            double x = point.x() - meanX;
            double y = point.y() - meanY;
            double sin = Math.sin(frame.yaw()) - meanSin;
            double cos = Math.cos(frame.yaw()) - meanCos;
            forward += x * sin + y * cos;
            lateral += x * cos - y * sin;
            weight += sin * sin + cos * cos;
        }
        double radius = weight > 1e-8 ? Math.hypot(forward, lateral) / weight : 0;
        double offset = forward > 0 ? Math.atan2(lateral, forward) : 0;
        double halfWidth = Math.min(camera.cx() + .5, camera.width() - camera.cx() - .5);
        double maxOffset = .65 * Math.atan(halfWidth / camera.fx());
        double halfBaseline = EYE_SEPARATION_METERS / 2;
        double tangent = Math.min(maxOffset, Math.asin(halfBaseline / Math.max(halfBaseline, radius)));
        offset = Math.max(tangent - maxOffset, Math.min(maxOffset - tangent, offset));
        return new EyeOffsets(offset + tangent, offset - tangent, maxOffset);
    }

    private List<RaySource> headsetRays(double offset) {
        List<RaySource> sources = new ArrayList<>(frames.size());
        for (int i = 0; i < frames.size(); i++) {
            Frame frame = frames.get(i);
            double angle = frame.yaw() + offset;
            if (seesBearing(frame, camera, Math.sin(angle), Math.cos(angle))) sources.add(new RaySource(i, angle));
        }
        return selectEyeSweep(sources, panoramaBasisYaw);
    }

    private List<RaySource> extendHeadsetEndViews(List<RaySource> rays, double limit) {
        RaySource first = rays.get(0);
        RaySource last = rays.get(rays.size() - 1);
        double low = unwrapBearing(frames.get(first.index()).forward(), first.angle()) - limit;
        double high = unwrapBearing(frames.get(last.index()).forward(), last.angle()) + limit;
        List<RaySource> extended = new ArrayList<>(rays.size() + 2);
        if (low < first.angle()) extended.add(new RaySource(first.index(), low));
        extended.addAll(rays);
        if (high > last.angle()) extended.add(new RaySource(last.index(), high));
        return extended;
    }

    private static List<RaySource> selectEyeSweep(List<RaySource> sources, double panoramaBasisYaw) {
        if (sources.size() < 2) return sources;

        // The original votes on direction before unwrapping the visible eye bearings.
        double previous = positiveAngle(sources.get(0).angle() - panoramaBasisYaw);
        int directionVotes = 0;
        for (int i = 1; i < sources.size(); i++) {
            double bearing = positiveAngle(sources.get(i).angle() - panoramaBasisYaw);
            directionVotes += bearing > previous ? 1 : -1;
            previous = bearing;
        }
        boolean increasing = directionVotes > 0;
        double start = sources.get(0).angle();
        previous = start;
        List<RaySource> retained = new ArrayList<>(sources.size());
        retained.add(sources.get(0));
        for (int i = 1; i < sources.size(); i++) {
            RaySource next = sources.get(i);
            double angle = next.angle() + TURN * Math.rint((previous - next.angle()) / TURN);
            if (angle - previous <= -Math.PI) angle += TURN;
            if (increasing ? angle <= previous : angle >= previous) continue;
            if (Math.abs(angle - start) > MAX_EYE_SWEEP) break;
            retained.add(new RaySource(next.index(), angle));
            previous = angle;
        }
        if (!increasing) Collections.reverse(retained);
        return retained;
    }

    private List<RaySource> extendEndViews(List<RaySource> rays) {
        RaySource first = rays.get(0);
        RaySource last = rays.get(rays.size() - 1);
        double lower = endpointAngle(first, true);
        double upper = endpointAngle(last, false);
        List<RaySource> extended = new ArrayList<>(rays.size() + 2);
        if (lower < first.angle()) extended.add(new RaySource(first.index(), lower));
        extended.addAll(rays);
        if (upper > last.angle()) extended.add(new RaySource(last.index(), upper));
        return extended;
    }

    private double endpointAngle(RaySource source, boolean lower) {
        Frame frame = frames.get(source.index());
        double left = (-.5 - camera.cx()) / camera.fx();
        double right = (camera.width() - .5 - camera.cx()) / camera.fx();
        double top = (-.5 - camera.cy()) / camera.fy();
        double bottom = (camera.height() - .5 - camera.cy()) / camera.fy();
        Vector topLeft = frame.ray(left, top);
        Vector topRight = frame.ray(right, top);
        Vector bottomLeft = frame.ray(left, bottom);
        Vector bottomRight = frame.ray(right, bottom);
        double reference = source.angle();
        boolean sideways = Math.abs(frame.right().z()) > Math.abs(frame.down().z());
        double a = edgeBearing(topLeft, sideways ? topRight : bottomLeft, reference);
        double b = edgeBearing(sideways ? bottomLeft : topRight, bottomRight, reference);
        return lower ? Math.min(a, b) : Math.max(a, b);
    }

    private static double edgeBearing(Vector a, Vector b, double reference) {
        double start = unwrapBearing(a, reference);
        double end = unwrapBearing(b, reference);
        return Math.max(Math.min(start, end), Math.min(Math.max(start, end), reference));
    }

    private static double unwrapBearing(Vector ray, double reference) {
        double delta = Math.IEEEremainder(Math.atan2(ray.x(), ray.y()) - reference, TURN);
        return reference + (delta <= -Math.PI ? delta + TURN : delta);
    }

    private static double span(List<RaySource> rays) {
        return rays.get(rays.size() - 1).angle() - rays.get(0).angle();
    }

    private static boolean coversFullCircle(List<RaySource> left, List<RaySource> right, boolean loopMatched) {
        double leftSpan = span(left);
        double rightSpan = span(right);
        double startOffset = Math.abs(Math.IEEEremainder(left.get(0).angle() - right.get(0).angle(), TURN));
        double combined = startOffset + Math.min(leftSpan, rightSpan);
        double coverage = Math.min(TURN, Math.max(combined, Math.max(leftSpan, rightSpan)));
        return TURN - coverage <= (loopMatched ? LOOP_GAP_WITH_MATCHES : 0);
    }

    private static double positiveAngle(double angle) {
        double reduced = angle % TURN;
        return reduced < 0 ? reduced + TURN : reduced;
    }

    private void requireCoverage(List<RaySource> values) throws IOException {
        double maxGap = MAX_FRAME_GAP * 1.5;
        double first = values.get(0).angle();
        double previous = first;
        for (RaySource ray : values) {
            if (ray.angle() - previous > maxGap) {
                throw new IOException("The estimated camera path has a gap between views.");
            }
            previous = ray.angle();
        }
        if (full && first + TURN - previous > maxGap) {
            throw new IOException("The estimated camera path has a gap at the join.");
        }
    }

    private Sample sample(double yaw, double sin, double cos, List<RaySource> rays) {
        int lo = 0;
        int hi = rays.size() - 1;
        RaySource first = rays.get(lo);
        RaySource last = rays.get(hi);
        if (full) {
            yaw = first.angle() + positiveAngle(yaw - first.angle());
            if (yaw > last.angle()) {
                return blend(last.index(), first.index(),
                        (yaw - last.angle()) / (first.angle() + TURN - last.angle()), sin, cos);
            }
        }
        while (hi - lo > 1) {
            int mid = (lo + hi) / 2;
            if (rays.get(mid).angle() <= yaw) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        RaySource lower = rays.get(lo);
        RaySource upper = rays.get(hi);
        double weight = (yaw - lower.angle()) / (upper.angle() - lower.angle());
        return blend(lower.index(), upper.index(), weight, sin, cos);
    }

    private Sample blend(int lower, int upper, double weight, double sin, double cos) {
        boolean lowerVisible = seesBearing(frames.get(lower), camera, sin, cos);
        boolean upperVisible = seesBearing(frames.get(upper), camera, sin, cos);
        if (!lowerVisible && !upperVisible) {
            return Sample.UNCOVERED;
        }
        if (lower == upper) return new Sample(lower, lower, 255, 0);
        float upperWeight = lowerVisible ? (float) Math.max(0, Math.min(1, weight)) : 1;
        if (!upperVisible) {
            upperWeight = 0;
        }
        int a = columnWeight(1 - upperWeight);
        int b = columnWeight(upperWeight);
        if (b == 0) {
            return new Sample(lower, lower, 255, 0);
        }
        if (a == 0) {
            return new Sample(upper, upper, 255, 0);
        }
        return new Sample(lower, upper, a, b);
    }

    static boolean seesBearing(Frame frame, Calibration camera, double sin, double cos) {
        // Rotate the optical axis to this bearing while preserving its elevation.
        Vector forward = frame.forward();
        double horizontal = Math.sqrt(forward.x() * forward.x() + forward.y() * forward.y());
        Vector ray = new Vector(horizontal * sin, horizontal * cos, forward.z());
        double depth = forward.dot(ray);
        if (depth <= 0) return false;
        double u = (camera.cx() + .5) + camera.fx() * (frame.right().dot(ray) / depth);
        double v = (camera.cy() + .5) + camera.fy() * (frame.down().dot(ray) / depth);
        return u > 0 && u < camera.width() && v > 0 && v < camera.height();
    }

    static int columnWeight(float weight) {
        return Math.round(weight * 255);
    }

    private static int combine(int first, int second, int firstWeight, int secondWeight) {
        int a = first == 0 ? 0 : firstWeight;
        int b = second == 0 ? 0 : secondWeight;
        int alpha = Math.min(255, a + b);
        int red = blendChannel(first >>> 16, second >>> 16, a, b);
        int green = blendChannel(first >>> 8, second >>> 8, a, b);
        int blue = blendChannel(first, second, a, b);
        return alpha << 24 | red << 16 | green << 8 | blue;
    }

    private static int blendChannel(int first, int second, int firstWeight, int secondWeight) {
        int a = ((first & 255) * firstWeight + 127) / 255;
        int b = ((second & 255) * secondWeight + 127) / 255;
        return Math.min(255, a + b);
    }

    private final class Projection {
        private final double x;
        private final double y;
        private final double z;
        private final double dx;
        private final double dy;
        private final double dz;
        private final Raster raster;
        private final double exposure;

        Projection(Frame frame, Column column, Raster raster, double exposure) {
            x = frame.right().horizontalDot(column.sin(), column.cos()) * camera.fx();
            y = frame.down().horizontalDot(column.sin(), column.cos()) * camera.fy();
            z = frame.forward().horizontalDot(column.sin(), column.cos());
            dx = frame.right().z() * camera.fx();
            dy = frame.down().z() * camera.fy();
            dz = frame.forward().z();
            this.raster = raster;
            this.exposure = exposure;
        }

        int color(double elevation) {
            double depth = z + dz * elevation;
            if (depth <= 0) {
                return 0;
            }
            double inverseDepth = 1 / depth;
            double u = camera.cx() + (x + dx * elevation) * inverseDepth;
            double v = camera.cy() + (y + dy * elevation) * inverseDepth;
            if (u < -.5 || u > raster.width() - .5 || v < -.5 || v > raster.height() - .5) {
                return 0;
            }
            int ix = Math.max(0, Math.min(raster.width() - 2, (int) u));
            int iy = Math.max(0, Math.min(raster.height() - 2, (int) v));
            int i = iy * raster.width() + ix;
            int[] pixels = raster.pixels();
            double uFrac = Math.max(0, Math.min(1, u - ix));
            double vFrac = Math.max(0, Math.min(1, v - iy));
            int color = mix(mix(pixels[i], pixels[i + 1], uFrac),
                    mix(pixels[i + raster.width()], pixels[i + raster.width() + 1], uFrac), vFrac);
            return exposure == 1 ? color : balance(color, exposure);
        }
    }

    static int balance(int pixel, double gain) {
        int r = (pixel >>> 16) & 255;
        int g = (pixel >>> 8) & 255;
        int b = pixel & 255;
        double mean = (r + g + b) / 765.0;
        // Return towards unit gain in the highlights, like the Cyclops
        // column shader, and keep all three channels in gamut together.
        double highlight = Math.max(0, (mean - HIGHLIGHT_RAMP_START) / (1 - HIGHLIGHT_RAMP_START));
        double factor = gain + (1 - gain) * highlight;
        int maximum = Math.max(r, Math.max(g, b));
        if (maximum > 0) {
            factor = Math.min(factor, 255.0 / maximum);
        }
        return 0xff000000 | ((int) (r * factor + .5) << 16)
                | ((int) (g * factor + .5) << 8) | (int) (b * factor + .5);
    }

    private static int mix(int a, int b, double weight) {
        int amount = (int) (256 * weight + .5);
        int inverse = 256 - amount;
        int rb = ((a & 0xff00ff) * inverse + (b & 0xff00ff) * amount) >>> 8;
        int g = ((a & 0x00ff00) * inverse + (b & 0x00ff00) * amount) >>> 8;
        return 0xff000000 | (rb & 0xff00ff) | (g & 0x00ff00);
    }
}
