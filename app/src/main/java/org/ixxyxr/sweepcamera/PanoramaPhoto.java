package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.media.ExifInterface;
import android.net.Uri;
import android.util.Base64;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;

record PanoramaPhoto(int fullWidth, int fullHeight, int left, int top, int width, int height,
                     int heading, String extendedId) {
    private static final byte[] XMP = ascii("http://ns.adobe.com/xap/1.0/\0");
    private static final byte[] EXTENDED = ascii("http://ns.adobe.com/xmp/extension/\0");
    private static final byte[] NOTHING_PANORAMA = ascii("NTDebugStart,MODE:PANONTDebugEnd");
    private static final String GPANO = "http://ns.google.com/photos/1.0/panorama/";
    private static final String IMAGE = "http://ns.google.com/photos/1.0/image/";
    private static final String AUDIO = "http://ns.google.com/photos/1.0/audio/";
    private static final String NOTE = "http://ns.adobe.com/xmp/note/";
    private static final int MAX_XMP_BYTES = 64 * 1024 * 1024;

    enum ViewMode { FLAT, HANDHELD, STEREO }

    record Media(PanoramaPhoto geometry, Bitmap left, Bitmap right, byte[] audio) {}

    static InputStream open(Context context, Uri photo) throws IOException {
        InputStream source = context.getContentResolver().openInputStream(photo);
        if (source == null) throw new IOException("The panorama is unavailable.");
        return source;
    }

    static Bitmap decode(InputStream source, PanoramaPhoto info) throws IOException {
        try (source) {
            Bitmap image = BitmapFactory.decodeStream(source, null, options(info));
            if (image == null) throw new IOException("This panorama could not be decoded.");
            return image;
        }
    }

    static PanoramaPhoto read(InputStream source) throws IOException {
        try (var input = jpeg(source)) {
            for (int marker; (marker = nextMarker(input)) != 0xda && marker != 0xd9;) {
                int length = segmentLength(input);
                if (marker != 0xe1) {
                    skip(input, length);
                    continue;
                }
                byte[] segment = new byte[length];
                input.readFully(segment);
                if (startsWith(segment, XMP)) {
                    PanoramaPhoto photo = parse(segment);
                    if (photo != null) return photo;
                }
            }
        }
        throw new IOException("This photo has no panorama geometry.");
    }

    static Media load(Context context, Uri photo, ViewMode mode, boolean fromPicker) throws IOException {
        PanoramaPhoto geometry;
        try {
            geometry = read(open(context, photo));
        } catch (IOException invalid) {
            if (!fromPicker && !isNothingSweep(context, photo)) throw invalid;
            Bitmap image = decodeCameraSweep(context, photo);
            return new Media(estimateSweepGeometry(image.getWidth(), image.getHeight()), image, image, null);
        }
        if (mode == ViewMode.FLAT) {
            Bitmap image = decode(open(context, photo), geometry);
            return new Media(geometry, image, image, null);
        }
        return geometry.loadMedia(context, photo, mode == ViewMode.STEREO);
    }

    static boolean isNothingSweep(Context context, Uri photo) throws IOException {
        try (var input = open(context, photo)) {
            var exif = new ExifInterface(input);
            if (!"Nothing".equalsIgnoreCase(exif.getAttribute(ExifInterface.TAG_MAKE))) return false;
            byte[] note = exif.getAttributeBytes(ExifInterface.TAG_MAKER_NOTE);
            return note != null && startsWith(note, NOTHING_PANORAMA);
        }
    }

    private static Bitmap decodeCameraSweep(Context context, Uri photo) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.getContentResolver(), photo),
                (decoder, header, source) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    var size = header.getSize();
                    int sampleSize = 1;
                    while (Math.max(size.getWidth(), size.getHeight()) / sampleSize > 8192) sampleSize *= 2;
                    decoder.setTargetSampleSize(sampleSize);
                });
    }

    private static PanoramaPhoto estimateSweepGeometry(int width, int height) {
        // Assume the short side spans 30 degrees and center the image on the equator.
        int fullHeight = Math.max(6 * Math.min(width, height), Math.max(height + 2, width / 2 + 1));
        int fullWidth = 2 * fullHeight;
        return new PanoramaPhoto(fullWidth, fullHeight, (fullWidth - width) / 2, (fullHeight - height) / 2,
                width, height, 180, null);
    }

    private Media loadMedia(Context context, Uri uri, boolean stereo) throws IOException {
        try (InputStream source = open(context, uri)) {
            return loadMedia(source, decode(open(context, uri), this), stereo);
        }
    }

    private Media loadMedia(InputStream source, Bitmap leftImage, boolean stereo) throws IOException {
        try (var input = jpeg(source)) {
            byte[] extended = null;
            BitSet received = new BitSet();
            byte[] id = extendedId == null ? null : ascii(extendedId);
            byte[] rightImage = null;
            byte[] audio = null;
            for (int marker; (marker = nextMarker(input)) != 0xda && marker != 0xd9;) {
                int length = segmentLength(input);
                if (marker != 0xe1) {
                    skip(input, length);
                    continue;
                }
                byte[] segment = new byte[length];
                input.readFully(segment);
                if (startsWith(segment, XMP)) {
                    byte[][] payloads = payloads(segment, XMP.length, stereo);
                    if (payloads[0] != null) rightImage = payloads[0];
                    if (payloads[1] != null) audio = payloads[1];
                } else if (id != null && startsWith(segment, EXTENDED)) {
                    int header = EXTENDED.length;
                    if (length < header + 40 || id.length != 32
                            || !matches(segment, header, id)) continue;
                    try (var fields = new DataInputStream(new ByteArrayInputStream(segment, header + 32, length - header - 32))) {
                        int total = fields.readInt();
                        int offset = fields.readInt();
                        int bytes = length - header - 40;
                        if (total <= 0 || total > MAX_XMP_BYTES || offset < 0 || offset > total - bytes) continue;
                        if (extended == null) extended = new byte[total];
                        if (extended.length != total) continue;
                        fields.readFully(extended, offset, bytes);
                        received.set(offset, offset + bytes);
                    }
                }
            }
            if (extended != null && received.nextClearBit(0) == extended.length) {
                byte[][] payloads = payloads(extended, 0, stereo);
                if (payloads[0] != null) rightImage = payloads[0];
                if (payloads[1] != null) audio = payloads[1];
            }
            Bitmap right = rightImage == null ? null
                    : BitmapFactory.decodeByteArray(rightImage, 0, rightImage.length, options(this));
            return new Media(this, leftImage, right != null ? right : leftImage, audio);
        } catch (IOException | RuntimeException failure) {
            leftImage.recycle();
            throw failure;
        }
    }

    private static BitmapFactory.Options options(PanoramaPhoto info) {
        var options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inSampleSize = 1;
        while (Math.max(info.width, info.height) / options.inSampleSize > 8192) options.inSampleSize *= 2;
        return options;
    }

    private static DataInputStream jpeg(InputStream source) throws IOException {
        var input = new DataInputStream(new BufferedInputStream(source));
        try {
            if (input.readUnsignedShort() != 0xffd8) throw new IOException("This panorama is not a JPEG.");
            return input;
        } catch (IOException invalid) {
            input.close();
            throw invalid;
        }
    }

    private static int nextMarker(DataInputStream input) throws IOException {
        if (input.readUnsignedByte() != 0xff) throw new IOException("Invalid JPEG segment.");
        int marker;
        do { marker = input.readUnsignedByte(); } while (marker == 0xff);
        return marker;
    }

    private static int segmentLength(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort() - 2;
        if (length < 0) throw new IOException("Invalid panorama metadata.");
        return length;
    }

    private static void skip(DataInputStream input, int length) throws IOException {
        if (input.skipBytes(length) != length) throw new IOException("Incomplete JPEG segment.");
    }

    private static PanoramaPhoto parse(byte[] segment) throws IOException {
        try {
            XmlPullParser xml = parser(segment, XMP.length);
            for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
                if (event != XmlPullParser.START_TAG || xml.getAttributeValue(GPANO, "FullPanoWidthPixels") == null) {
                    continue;
                }
                int fullWidth = number(xml, "FullPanoWidthPixels");
                int fullHeight = number(xml, "FullPanoHeightPixels");
                int left = number(xml, "CroppedAreaLeftPixels");
                int top = number(xml, "CroppedAreaTopPixels");
                int width = number(xml, "CroppedAreaImageWidthPixels");
                int height = number(xml, "CroppedAreaImageHeightPixels");
                if (fullWidth <= 0 || fullHeight <= 0 || width <= 0 || height <= 0
                        || left < 0 || top < 0 || width > fullWidth || left >= fullWidth || top > fullHeight - height) {
                    throw new IOException("Invalid panorama geometry.");
                }
                String heading = xml.getAttributeValue(GPANO, "InitialViewHeadingDegrees");
                int center = heading == null ? (int) ((left + width / 2.0) * 360 / fullWidth) : Integer.parseInt(heading);
                return new PanoramaPhoto(fullWidth, fullHeight, left, top, width, height, Math.floorMod(center, 360),
                        xml.getAttributeValue(NOTE, "HasExtendedXMP"));
            }
            return null;
        } catch (XmlPullParserException | NumberFormatException invalid) {
            throw new IOException("Invalid panorama metadata.", invalid);
        }
    }

    private static byte[][] payloads(byte[] segment, int offset, boolean stereo) throws IOException {
        byte[][] result = new byte[2][];
        try {
            XmlPullParser xml = parser(segment, offset);
            for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
                if (event != XmlPullParser.START_TAG) continue;
                String image = stereo ? xml.getAttributeValue(IMAGE, "Data") : null;
                String audio = xml.getAttributeValue(AUDIO, "Data");
                if (image != null) result[0] = Base64.decode(image, Base64.DEFAULT);
                if (audio != null) result[1] = Base64.decode(audio, Base64.DEFAULT);
                if ("Data".equals(xml.getName())) {
                    if (stereo && IMAGE.equals(xml.getNamespace())) result[0] = Base64.decode(xml.nextText(), Base64.DEFAULT);
                    else if (AUDIO.equals(xml.getNamespace())) result[1] = Base64.decode(xml.nextText(), Base64.DEFAULT);
                }
            }
        } catch (XmlPullParserException | IllegalArgumentException invalid) {
            throw new IOException("Invalid panorama media.", invalid);
        }
        return result;
    }

    private static XmlPullParser parser(byte[] data, int offset) throws XmlPullParserException {
        XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        xml.setInput(new ByteArrayInputStream(data, offset, data.length - offset), "UTF-8");
        return xml;
    }

    private static int number(XmlPullParser xml, String name) {
        return Integer.parseInt(xml.getAttributeValue(GPANO, name));
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length && matches(data, 0, prefix);
    }

    private static boolean matches(byte[] data, int offset, byte[] expected) {
        for (byte value : expected) {
            if (data[offset++] != value) return false;
        }
        return true;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
