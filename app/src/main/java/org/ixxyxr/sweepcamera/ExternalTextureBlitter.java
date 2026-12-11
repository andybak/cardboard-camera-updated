package org.ixxyxr.sweepcamera;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Draws a camera or decoder texture into the current EGL surface or framebuffer. */
final class ExternalTextureBlitter {
    private static final int EXTERNAL = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
    private static final String VERTEX = """
            attribute vec2 position;
            uniform mat4 transform;
            uniform float verticalScale;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                vec2 source = position * vec2(0.5, verticalScale) + vec2(0.5);
                uv = (transform * vec4(source, 0.0, 1.0)).xy;
            }
            """;
    private static final String FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 uv;
            uniform samplerExternalOES frame;
            void main() {
                gl_FragColor = texture2D(frame, uv);
            }
            """;

    private final FloatBuffer quad;
    private final float[] transform = new float[16];
    private final int textureId;
    private final int program;
    private final int position;
    private final int matrixLocation;
    private final int verticalScaleLocation;

    ExternalTextureBlitter() throws IOException {
        int[] name = new int[1];
        GLES20.glGenTextures(1, name, 0);
        textureId = name[0];
        GLES20.glBindTexture(EXTERNAL, textureId);
        GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        int vertex = shader(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fragment = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, name, 0);
        if (name[0] == 0) {
            throw new IOException("Could not link the video shader. " + GLES20.glGetProgramInfoLog(program));
        }
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glUseProgram(program);
        matrixLocation = GLES20.glGetUniformLocation(program, "transform");
        verticalScaleLocation = GLES20.glGetUniformLocation(program, "verticalScale");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "frame"), 0);
        position = GLES20.glGetAttribLocation(program, "position");
        quad = ByteBuffer.allocateDirect(8 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).flip();
        GLES20.glDisable(GLES20.GL_DITHER);
        checkGl("Could not initialize the video shader");
    }

    int textureId() { return textureId; }

    void draw(SurfaceTexture source, int width, int height, boolean topDownReadback) throws IOException {
        source.getTransformMatrix(transform);
        draw(width, height, topDownReadback);
    }

    void drawSensorFrame(SurfaceTexture source, int width, int height) throws IOException {
        source.getTransformMatrix(transform);
        CaptureVideoFormat.useSensorAxes(transform);
        draw(width, height, false);
    }

    private void draw(int width, int height, boolean topDownReadback) throws IOException {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(EXTERNAL, textureId);
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, transform, 0);
        // glReadPixels starts at the bottom, so readback draws the source's top row there.
        GLES20.glUniform1f(verticalScaleLocation, topDownReadback ? -.5f : .5f);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        checkGl("Could not draw the video texture");
    }

    private static int shader(int type, String source) throws IOException {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            throw new IOException("Could not compile the video shader. " + GLES20.glGetShaderInfoLog(shader));
        }
        return shader;
    }

    static void checkGl(String message) throws IOException {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) {
            throw new IOException(message + " (OpenGL error 0x" + Integer.toHexString(error) + ").");
        }
    }
}
