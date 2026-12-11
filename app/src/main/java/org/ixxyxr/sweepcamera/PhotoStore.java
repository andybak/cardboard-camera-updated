package org.ixxyxr.sweepcamera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.function.IntConsumer;

final class PhotoStore {
    static final String CAPTURE_FOLDER = "Cardboard Camera";
    private interface Writer {
        void write(OutputStream output) throws IOException;
    }

    private PhotoStore() {}

    static Uri save(Context context, SweepSession.Result sweep, IntConsumer progress) throws IOException {
        return save(context, sweep, progress, CAPTURE_FOLDER, "IMG_");
    }

    static Uri save(Context context, SweepSession.Result sweep, IntConsumer progress, String folder,
                    String filePrefix) throws IOException {
        Path scratch = sweep.directory();
        try {
            Date time = captureTime(sweep);
            boolean gpuFrames = sweep.video() != null
                    && SweepVideo.decode(sweep.video(), sweep.frames(), sweep.frameTimesNanos(), sweep.camera(),
                            p -> progress.accept(p * 10 / 100));
            if (sweep.video() != null) Log.i("SweepCamera", gpuFrames ? "Decoded AVC through OpenGL." : "Decoded planar AVC.");
            SweepStitcher.FrameReader fullFrames = path -> decode(sweep, path, 1, gpuFrames);
            SweepStitcher stitcher = SweepPipeline.prepare(sweep.frames(), sweep.camera(),
                    SweepStitcher.LEGACY_MAX_PANORAMA_WIDTH,
                    path -> decode(sweep, path, 4, gpuFrames), p -> progress.accept(10 + p * 12 / 100));
            Path left = scratch.resolve("left.jpg");
            Path right = scratch.resolve("right.jpg");
            double[] gains = sweep.exposureLocked() ? null : stitcher.alignExposure(
                    path -> decode(sweep, path, 8, gpuFrames), p -> progress.accept(22 + p * 10 / 100));
            PanoramaStorage pixels = new PanoramaStorage(scratch, stitcher.crop());
            render(stitcher, false, fullFrames, gains, pixels, left, p -> progress.accept(32 + p * 32 / 100));
            render(stitcher, true, fullFrames, gains, pixels, right, p -> progress.accept(64 + p * 32 / 100));
            releaseFrames(sweep);

            writeExif(left, time);

            ContentValues item = new ContentValues();
            item.put(MediaStore.Images.Media.DISPLAY_NAME,
                    filePrefix + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(time) + ".vr.jpg");
            item.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            item.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + folder);
            item.put(MediaStore.Images.Media.DATE_TAKEN, time.getTime());
            item.put(MediaStore.Images.Media.WIDTH, stitcher.crop().width());
            item.put(MediaStore.Images.Media.HEIGHT, stitcher.crop().height());
            Uri result = publish(context.getContentResolver(), MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item,
                    output -> VrPhotoWriter.write(output, left, right, sweep.audio(), stitcher.crop(), scratch));
            progress.accept(100);
            return result;
        } catch (OutOfMemoryError exhausted) {
            throw new IOException("This device ran out of memory stitching the panorama.", exhausted);
        } finally {
            SweepSession.deleteScratch(scratch);
        }
    }

    private static Date captureTime(SweepSession.Result sweep) {
        Path source = sweep.video();
        if (source == null && !sweep.frames().isEmpty()) {
            source = sweep.frames().get(sweep.frames().size() - 1).image();
        }
        if (source != null) {
            try {
                return new Date(Files.getLastModifiedTime(source).toMillis());
            } catch (IOException failure) {
                Log.w("SweepCamera", "Could not read the recording timestamp.", failure);
            }
        }
        return new Date();
    }

    private static void writeExif(Path image, Date time) {
        try {
            ExifInterface exif = new ExifInterface(image.toString());
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER);
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL);
            exif.setAttribute(ExifInterface.TAG_DATETIME,
                    new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(time));
            SimpleDateFormat utc = new SimpleDateFormat("yyyy:MM:dd", Locale.US);
            utc.setTimeZone(TimeZone.getTimeZone("UTC"));
            exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, utc.format(time));
            utc.applyPattern("HH:mm:ss");
            exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, utc.format(time));
            exif.saveAttributes();
        } catch (IOException failure) {
            Log.w("SweepCamera", "Could not write the panorama timestamps.", failure);
        }
    }

    private static void releaseFrames(SweepSession.Result sweep) {
        for (var frame : sweep.frames()) {
            try {
                Files.deleteIfExists(frame.image());
            } catch (IOException failure) {
                Log.w("SweepCamera", "Could not release a staged frame before publishing the photo.", failure);
            }
        }
    }

    private static void render(SweepStitcher stitcher, boolean right, SweepStitcher.FrameReader frames,
                               double[] gains, PanoramaStorage pixels, Path output, IntConsumer progress) throws IOException {
        if (!stitcher.renderGles(right, frames, gains, pixels, progress)) {
            Log.i("SweepCamera", "Rendering the " + (right ? "right" : "left") + " eye on the CPU.");
            stitcher.render(right, frames, gains, pixels, progress);
        }
        LegacyJpeg.write(pixels.pixels(), stitcher.crop().width(), stitcher.crop().height(), output);
    }

    static void saveCaptureArchive(Context context, SweepSession.Result sweep) throws IOException {
        ContentValues item = new ContentValues();
        item.put(MediaStore.MediaColumns.DISPLAY_NAME, "SWEEP_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".zip");
        item.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        item.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + CAPTURE_FOLDER);
        publish(context.getContentResolver(), MediaStore.Downloads.EXTERNAL_CONTENT_URI, item,
                output -> CaptureArchive.write(output, sweep.frames(), sweep.frameTimesNanos(),
                        sweep.camera(), sweep.exposureLocked(), sweep.audio(), sweep.video()));
    }

    private static Uri publish(ContentResolver files, Uri collection, ContentValues item, Writer writer) throws IOException {
        item.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = files.insert(collection, item);
        if (uri == null) {
            throw new IOException("Android could not create the output file.");
        }
        boolean published = false;
        try {
            try (OutputStream output = files.openOutputStream(uri, "w")) {
                if (output == null) {
                    throw new IOException("Android could not open the output file.");
                }
                writer.write(output);
            }
            ContentValues complete = new ContentValues();
            complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (files.update(uri, complete, null, null) != 1) {
                throw new IOException("Android could not publish the output file.");
            }
            published = true;
            return uri;
        } finally {
            if (!published) {
                files.delete(uri, null, null);
            }
        }
    }

    private static SweepStitcher.Raster decode(SweepSession.Result sweep, Path path, int sample, boolean gpuFrames)
            throws IOException {
        if (sweep.video() == null) return decode(path, sample);
        int width = sweep.camera().width();
        int height = sweep.camera().height();
        return gpuFrames ? RgbFrame.read(path, width, height, sample) : YuvFrame.read(path, width, height, sample);
    }

    private static SweepStitcher.Raster decode(Path path, int sample) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap image = BitmapFactory.decodeFile(path.toString(), options);
        if (image == null) {
            throw new IOException("A sweep frame is damaged.");
        }
        try {
            int width = image.getWidth();
            int height = image.getHeight();
            int[] pixels = new int[Math.multiplyExact(width, height)];
            image.getPixels(pixels, 0, width, 0, 0, width, height);
            return new SweepStitcher.Raster(width, height, pixels);
        } finally {
            image.recycle();
        }
    }
}
