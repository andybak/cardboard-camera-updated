package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

public final class EncodeJpegFixture {
    public static void main(String[] args) throws IOException {
        byte[] rgb = Files.readAllBytes(Path.of(args[0]));
        int width = Integer.parseInt(args[1]);
        int height = Integer.parseInt(args[2]);
        int count = Math.multiplyExact(width, height);
        if (rgb.length != Math.multiplyExact(count, 3)) {
            throw new IOException("The RGB byte count does not match the fixture dimensions.");
        }
        ByteBuffer bytes = ByteBuffer.allocateDirect(Math.multiplyExact(count, Integer.BYTES)).order(ByteOrder.nativeOrder());
        var pixels = bytes.asIntBuffer();
        for (int i = 0, j = 0; i < count; i++, j += 3) {
            pixels.put(i, 0xff000000 | (rgb[j] & 255) << 16 | (rgb[j + 1] & 255) << 8 | (rgb[j + 2] & 255));
        }
        LegacyJpeg.write(bytes, width, height, Path.of(args[3]));
    }
}
