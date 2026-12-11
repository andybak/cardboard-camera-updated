package org.ixxyxr.sweepcamera;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.ixxyxr.sweepcamera.SweepTrajectory.GrayImage;
import org.ixxyxr.sweepcamera.SweepTrajectory.Match;

/** Tracks the same scene point across successive camera views. */
final class SweepTracks {
    private static final int GRID_COLUMNS = 10;
    private static final int GRID_ROWS = 7;
    private static final int TRACK_MARGIN = 3;
    private static final int MIN_IMAGE_SIDE = 36;
    private static final double RETURN_TOLERANCE = .8;

    record Feature(int id, float x, float y) {}

    private final SweepStitcher.Calibration camera;
    private List<Feature> active = Collections.emptyList();
    private GrayImage previous;
    private SweepStitcher.Frame previousPose;
    private int nextId;

    SweepTracks(SweepStitcher.Calibration camera) {
        this.camera = camera;
    }

    List<Feature> advance(SweepStitcher.Frame pose, GrayImage current) {
        if (Math.min(current.width, current.height) < MIN_IMAGE_SIDE) {
            active = Collections.emptyList();
            previous = null;
            previousPose = null;
            return active;
        }
        List<Feature> next = new ArrayList<>(GRID_COLUMNS * GRID_ROWS);
        for (Feature feature : active) {
            Match match = match(feature, current, pose);
            if (match != null && inBounds(current, match.x(), match.y())) {
                next.add(new Feature(feature.id(), (float) match.x(), (float) match.y()));
            }
        }
        seed(next, current);
        active = next;
        previous = current;
        previousPose = pose;
        return active;
    }

    private Match match(Feature feature, GrayImage current, SweepStitcher.Frame pose) {
        var ray = SweepTrajectory.ray(previousPose, camera, previous, feature.x(), feature.y());
        double depth = pose.forward().dot(ray);
        if (depth <= 0) return null;
        double bx = SweepTrajectory.thumbnailCoordinate(camera.cx() + camera.fx() * pose.right().dot(ray) / depth,
                camera.width(), current.width);
        double by = SweepTrajectory.thumbnailCoordinate(camera.cy() + camera.fy() * pose.down().dot(ray) / depth,
                camera.height(), current.height);
        if (!inBounds(current, bx, by)) return null;
        Match next = previous.refine(feature.x(), feature.y(), current, bx, by);
        if (next == null) return null;
        Match back = current.refine((float) next.x(), (float) next.y(), previous, feature.x(), feature.y());
        return back != null && Math.hypot(back.x() - feature.x(), back.y() - feature.y()) <= RETURN_TOLERANCE
                ? next : null;
    }

    private static boolean inBounds(GrayImage image, double x, double y) {
        return x >= 0 && x < image.width - 1 && y >= 0 && y < image.height - 1;
    }

    private void seed(List<Feature> next, GrayImage current) {
        boolean[] occupied = new boolean[GRID_COLUMNS * GRID_ROWS];
        for (Feature feature : next) {
            int col = (int) (feature.x() * GRID_COLUMNS / current.width);
            int row = (int) (feature.y() * GRID_ROWS / current.height);
            occupied[row * GRID_COLUMNS + col] = true;
        }
        for (int cell = 0; cell < occupied.length && next.size() < occupied.length; cell++) {
            if (occupied[cell]) continue;
            int row = cell / GRID_COLUMNS;
            int col = cell % GRID_COLUMNS;
            int[] corner = current.corner(Math.max(TRACK_MARGIN, col * current.width / GRID_COLUMNS),
                    Math.min(current.width - TRACK_MARGIN, (col + 1) * current.width / GRID_COLUMNS),
                    Math.max(TRACK_MARGIN, row * current.height / GRID_ROWS),
                    Math.min(current.height - TRACK_MARGIN, (row + 1) * current.height / GRID_ROWS));
            if (corner != null) next.add(new Feature(nextId++, corner[0], corner[1]));
        }
    }
}
