package org.ixxyxr.sweepcamera;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.net.Uri;
import android.opengl.GLES20;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.List;

final class CardboardPicker {
    static final int PAGE_SIZE = 4;
    static final int NONE = -1;
    static final int PREVIOUS = PAGE_SIZE;
    static final int NEXT = PAGE_SIZE + 1;

    record Thumbnail(Uri uri, Bitmap image) {}
    record Page(List<Thumbnail> photos, boolean previous, boolean next) {}

    private static final String VERTEX = """
            attribute vec2 uv;
            uniform mat4 clipFromTile;
            varying vec2 textureCoordinates;
            void main() {
                textureCoordinates = uv;
                gl_Position = clipFromTile * vec4(uv, 1.0, 1.0);
            }
            """;
    private static final String FRAGMENT = """
            precision mediump float;
            uniform sampler2D image;
            uniform float highlight;
            varying vec2 textureCoordinates;
            void main() {
                vec4 pixel = texture2D(image, textureCoordinates);
                gl_FragColor = vec4(pixel.rgb * highlight, pixel.a);
            }
            """;

    private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] plane = new float[16];
    private final float[] tile = new float[16];
    private final float[] clip = new float[16];
    private final int[] textures = new int[PAGE_SIZE + 2];
    private final float[] yawTransform = new float[16];
    private final float[] look = new float[4];
    private final float[] localLook = new float[4];

    private volatile Page page;
    private volatile int highlighted = NONE;
    private float orientation;
    private Page uploaded;
    private boolean arrowsUploaded;
    private int shader;
    private int matrix;
    private int brightness;

    CardboardPicker() {
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).flip();
    }

    void show(Page nextPage, float heading) {
        orientation = heading;
        highlighted = NONE;
        page = nextPage;
    }

    void hide() {
        page = null;
    }

    boolean visible() {
        return page != null;
    }

    int highlighted() {
        return highlighted;
    }

    void update(float[] headView) {
        Page current = page;
        if (current == null) return;
        Matrix.setIdentityM(yawTransform, 0);
        Matrix.rotateM(yawTransform, 0, 10, 1, 0, 0);
        Matrix.rotateM(yawTransform, 0, -orientation, 0, 1, 0);
        look[0] = -headView[2];
        look[1] = -headView[6];
        look[2] = -headView[10];
        Matrix.multiplyMV(localLook, 0, yawTransform, 0, look, 0);
        int selected = NONE;
        if (localLook[2] < -.05f) {
            float x = localLook[0] / -localLook[2];
            float y = localLook[1] / -localLook[2];
            for (int slot = 0; slot < current.photos().size(); slot++) {
                var item = current.photos().get(slot);
                if (item.image() == null) continue;
                if (intersects(x, y, width(item), top(slot), .2f)) selected = slot;
            }
            if (current.previous() && intersects(x, y, .2f, .73f, .2f)) selected = PREVIOUS;
            if (current.next() && intersects(x, y, .2f, -.53f, .2f)) selected = NEXT;
        }
        if (current == page) highlighted = selected;
    }

    void create() {
        uploaded = null;
        arrowsUploaded = false;
        shader = CardboardActivity.linkProgram(VERTEX, FRAGMENT, "uv");
        matrix = GLES20.glGetUniformLocation(shader, "clipFromTile");
        brightness = GLES20.glGetUniformLocation(shader, "highlight");
        GLES20.glUseProgram(shader);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(shader, "image"), 0);
        GLES20.glGenTextures(textures.length, textures, 0);
    }

    void draw(float[] clipFromWorld) {
        Page current = page;
        if (current == null || shader == 0) return;
        GLES20.glUseProgram(shader);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if (uploaded != current) {
            for (int slot = 0; slot < current.photos().size(); slot++) {
                var item = current.photos().get(slot);
                if (item.image() != null) CardboardActivity.uploadTexture(textures[slot], item.image());
            }
            uploaded = current;
        }
        if (!arrowsUploaded) {
            uploadArrow(PREVIOUS, true);
            uploadArrow(NEXT, false);
            arrowsUploaded = true;
        }
        Matrix.setIdentityM(plane, 0);
        Matrix.rotateM(plane, 0, orientation, 0, 1, 0);
        Matrix.rotateM(plane, 0, -10, 1, 0, 0);
        Matrix.scaleM(plane, 0, 1, -1, -1);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
        for (int slot = 0; slot < current.photos().size(); slot++) {
            var item = current.photos().get(slot);
            if (item.image() != null) drawTile(clipFromWorld, slot, width(item), top(slot), .2f);
        }
        if (current.previous()) drawTile(clipFromWorld, PREVIOUS, .2f, .73f, .2f);
        if (current.next()) drawTile(clipFromWorld, NEXT, .2f, -.53f, .2f);
        GLES20.glDisableVertexAttribArray(0);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    void release() {
        GLES20.glDeleteTextures(textures.length, textures, 0);
        GLES20.glDeleteProgram(shader);
        shader = 0;
    }

    private void drawTile(float[] clipFromWorld, int slot, float width, float top, float height) {
        System.arraycopy(plane, 0, tile, 0, plane.length);
        Matrix.translateM(tile, 0, -width / 2, -top, slot == highlighted ? -.0625f : 0);
        Matrix.scaleM(tile, 0, width, height, 1);
        Matrix.multiplyMM(clip, 0, clipFromWorld, 0, tile, 0);
        GLES20.glUniformMatrix4fv(matrix, 1, false, clip, 0);
        GLES20.glUniform1f(brightness, slot == highlighted ? 1 : .82f);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[slot]);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void uploadArrow(int index, boolean up) {
        Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        if (!up) canvas.rotate(180, 32, 32);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xfff5f5f5);
        var arrow = new Path();
        arrow.moveTo(8, 43);
        arrow.lineTo(32, 17);
        arrow.lineTo(56, 43);
        arrow.close();
        canvas.drawPath(arrow, paint);
        CardboardActivity.uploadTexture(textures[index], bitmap);
        bitmap.recycle();
    }

    private static float width(Thumbnail item) {
        return .2f * item.image().getWidth() / item.image().getHeight();
    }

    private static float top(int slot) {
        return .446875f - .23125f * slot;
    }

    private static boolean intersects(float x, float y, float width, float top, float height) {
        return Math.abs(x) <= width / 2 && y <= top && y >= top - height;
    }
}
