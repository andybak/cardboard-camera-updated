package org.ixxyxr.sweepcamera;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

final class VrPhotoWriter {
    private static final byte[] STANDARD = ascii("http://ns.adobe.com/xap/1.0/\0");
    private static final byte[] EXTENDED = ascii("http://ns.adobe.com/xmp/extension/\0");
    private static final int CHUNK_BYTES = 65_458 - EXTENDED.length - 40;
    private static final String RDF_OPEN = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.0-jc003">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
            """;
    private static final String IMAGE_NAMESPACE = "        xmlns:GImage=\"http://ns.google.com/photos/1.0/image/\"\n";
    private static final String AUDIO_NAMESPACE = "        xmlns:GAudio=\"http://ns.google.com/photos/1.0/audio/\"\n";
    private static final String RDF_CLOSE = """
            />
              </rdf:RDF>
            </x:xmpmeta>
            """;

    private VrPhotoWriter() {}

    static void write(OutputStream destination, Path leftJpeg, Path rightJpeg,
                      Path audio, SweepStitcher.Crop crop, Path scratch) throws IOException {
        Path extended = Files.createTempFile(scratch, "extended-xmp-", ".xml");
        try {
            byte[] id = writeExtended(extended, rightJpeg, audio);
            byte[] standard = standardMetadata(crop, id, audio != null);
            try (InputStream image = new BufferedInputStream(Files.newInputStream(leftJpeg));
                 DataInputStream metadata = new DataInputStream(new BufferedInputStream(Files.newInputStream(extended)))) {
                if (image.read() != 0xff || image.read() != 0xd8) {
                    throw new IOException("The left panorama is not a JPEG");
                }
                DataOutputStream output = new DataOutputStream(new BufferedOutputStream(destination));
                output.writeShort(0xffd8);
                segment(output, STANDARD.length + standard.length);
                output.write(STANDARD);
                output.write(standard);

                int size = Math.toIntExact(Files.size(extended));
                byte[] chunk = new byte[CHUNK_BYTES];
                int offset = 0;
                while (offset < size) {
                    int length = Math.min(chunk.length, size - offset);
                    metadata.readFully(chunk, 0, length);
                    segment(output, EXTENDED.length + 40 + length);
                    output.write(EXTENDED);
                    output.write(id);
                    output.writeInt(size);
                    output.writeInt(offset);
                    output.write(chunk, 0, length);
                    offset += length;
                }
                transfer(image, output);
                output.flush();
            }
        } finally {
            Files.deleteIfExists(extended);
        }
    }

    private static byte[] writeExtended(Path extended, Path rightJpeg, Path audio) throws IOException {
        MessageDigest md5;
        try {
            md5 = MessageDigest.getInstance("MD5"); // Adobe Extended XMP identifier
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        try (OutputStream output = new DigestOutputStream(
                new BufferedOutputStream(Files.newOutputStream(extended)), md5)) {
            output.write(ascii(RDF_OPEN));
            output.write(ascii(IMAGE_NAMESPACE));
            if (audio != null) {
                output.write(ascii(AUDIO_NAMESPACE));
            }
            writePayload(output, "GImage", rightJpeg);
            if (audio != null) {
                output.write('\n');
                writePayload(output, "GAudio", audio);
            }
            output.write(ascii(RDF_CLOSE));
        }
        byte[] digest = md5.digest();
        byte[] id = new byte[32];
        byte[] hex = ascii("0123456789ABCDEF");
        for (int i = 0; i < digest.length; i++) {
            id[i * 2] = hex[(digest[i] & 0xff) >>> 4];
            id[i * 2 + 1] = hex[digest[i] & 0xf];
        }
        return id;
    }

    private static void writePayload(OutputStream output, String namespace, Path file) throws IOException {
        output.write(ascii("      " + namespace + ":Data=\""));
        try (InputStream source = new BufferedInputStream(Files.newInputStream(file));
             OutputStream base64 = Base64.getEncoder().wrap(new FilterOutputStream(output) {
                 @Override public void close() {}
             })) {
            transfer(source, base64);
        }
        output.write('"');
    }

    private static byte[] standardMetadata(SweepStitcher.Crop crop, byte[] id, boolean hasAudio) {
        StringBuilder xml = new StringBuilder(RDF_OPEN);
        xml.append("        xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\"\n");
        xml.append(IMAGE_NAMESPACE);
        if (hasAudio) {
            xml.append(AUDIO_NAMESPACE);
        }
        xml.append("        xmlns:xmpNote=\"http://ns.adobe.com/xmp/note/\"\n");
        attribute(xml, "CroppedAreaLeftPixels", crop.left());
        attribute(xml, "CroppedAreaTopPixels", crop.top());
        attribute(xml, "CroppedAreaImageWidthPixels", crop.width());
        attribute(xml, "CroppedAreaImageHeightPixels", crop.height());
        attribute(xml, "FullPanoWidthPixels", crop.fullWidth());
        attribute(xml, "FullPanoHeightPixels", crop.fullHeight());
        attribute(xml, "InitialViewHeadingDegrees", crop.initialHeadingDegrees());
        xml.append("      GImage:Mime=\"image/jpeg\"\n");
        if (hasAudio) {
            xml.append("      GAudio:Mime=\"audio/mp4a-latm\"\n");
        }
        xml.append("      xmpNote:HasExtendedXMP=\"").append(new String(id, StandardCharsets.US_ASCII)).append('"');
        xml.append(RDF_CLOSE);
        return ascii(xml.toString());
    }

    private static void attribute(StringBuilder xml, String name, int value) {
        xml.append("      GPano:").append(name).append("=\"").append(value).append("\"\n");
    }

    private static void segment(DataOutputStream output, int bytes) throws IOException {
        output.writeShort(0xffe1);
        output.writeShort(bytes + 2);
    }

    private static void transfer(InputStream source, OutputStream sink) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        for (int length; (length = source.read(buffer)) != -1; ) {
            sink.write(buffer, 0, length);
        }
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
