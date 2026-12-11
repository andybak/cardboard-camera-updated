package org.ixxyxr.sweepcamera;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.vr.sdk.base.Eye;
import com.google.vr.sdk.base.GvrActivity;
import com.google.vr.sdk.base.GvrView;
import com.google.vr.sdk.base.HeadTransform;
import com.google.vr.sdk.base.Viewport;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.microedition.khronos.egl.EGLConfig;

public final class CardboardActivity extends GvrActivity {
    static final String HEADING = "heading";
    static final String HANDHELD = "handheld";

    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final CardboardPicker picker = new CardboardPicker();
    private StereoRenderer renderer;
    private TextView opening;
    private boolean handheld;
    private List<Uri> library = List.of();
    private CardboardPicker.Page thumbnails;
    private int page;
    private float pickerHeading;
    private boolean loading;
    private boolean browsing;
    private MediaPlayer audio;
    private boolean audioReady;
    private boolean transitionDone;
    private boolean resumed;

    static boolean isSupported() {
        return switch (Build.SUPPORTED_ABIS[0]) {
            case "arm64-v8a", "armeabi-v7a", "x86" -> true;
            default -> false;
        };
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        var uri = getIntent().getData();
        if (uri == null || !isSupported()) {
            finish();
            return;
        }

        handheld = getIntent().getBooleanExtra(HANDHELD, false);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        GvrView view;
        try {
            view = new GvrView(this);
        } catch (LinkageError | RuntimeException unavailable) {
            if (handheld) {
                switchViewer(PanoramaActivity.class, uri);
            } else {
                Toast.makeText(this, "Cardboard mode could not start.", Toast.LENGTH_SHORT).show();
                finish();
            }
            return;
        }
        renderer = new StereoRenderer(picker, handheld);
        view.setEGLConfigChooser(8, 8, 8, 8, 16, 8);
        if (handheld) {
            view.setStereoModeEnabled(false);
            view.setTransitionViewEnabled(false);
            view.setRenderer(renderer);
            setHandheldContent(view, uri);
            setGvrView(view, false);
            transitionDone = true;
        } else {
            configureStereoView(view);
            loadLibrary(uri);
        }
        openPhoto(uri, getIntent().getFloatExtra(HEADING, Float.NaN), true);
    }

    private void configureStereoView(GvrView view) {
        view.setTransitionViewEnabled(true);
        if (view.setAsyncReprojectionEnabled(true)) getWindow().setSustainedPerformanceMode(true);
        view.setOnCloseButtonListener(this::finish);
        view.setOnCardboardBackListener(this::finish);
        view.setOnTransitionViewDoneListener(() -> {
            transitionDone = true;
            playAudio();
        });
        view.setRenderer(renderer);
        setContentView(view);
    }

    private void setHandheldContent(GvrView view, Uri uri) {
        FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));
        View viewerSurface = new View(this);
        viewerSurface.setContentDescription("Toggle viewer controls");
        root.addView(viewerSurface, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setBackgroundColor(0x80000000);
        controls.addView(viewerButton("Library", this::finish));
        controls.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        controls.addView(viewerButton("Flat view", () -> switchViewer(PanoramaActivity.class, uri)));
        controls.addView(viewerButton("Cardboard", () -> switchViewer(CardboardActivity.class, uri)));
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.displayCutout() | WindowInsets.Type.systemBars());
                controls.setPadding(safe.left, safe.top, safe.right, 0);
            }
            return insets;
        });

        opening = new TextView(this);
        opening.setText("Opening panorama…");
        opening.setTextColor(0xffffffff);
        opening.setTextSize(16);
        opening.setGravity(Gravity.CENTER);
        root.addView(opening, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        viewerSurface.setOnClickListener(v -> controls.setVisibility(
                controls.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        setContentView(root);
    }

    private Button viewerButton(String label, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void switchViewer(Class<? extends Activity> viewer, Uri uri) {
        startActivity(new Intent(this, viewer).setData(uri)
                .addFlags(getIntent().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(PanoramaActivity.FROM_PHOTO_PICKER,
                        getIntent().getBooleanExtra(PanoramaActivity.FROM_PHOTO_PICKER, false)));
        finish();
    }

    private void loadLibrary(Uri uri) {
        loader.execute(() -> {
            try {
                List<Uri> entries = new ArrayList<>();
                for (var photo : LibraryActivity.readLibrary(this)) entries.add(photo.uri());
                int index = entries.indexOf(uri);
                if (index < 0) entries.add(0, uri);
                runOnUiThread(() -> {
                    library = entries;
                    page = Math.max(0, index) / CardboardPicker.PAGE_SIZE;
                });
            } catch (SecurityException inaccessible) {
                runOnUiThread(() -> library = List.of(uri));
            }
        });
    }

    @Override public void onCardboardTrigger() {
        if (handheld || loading || !transitionDone || renderer.photo == null || library.isEmpty()) return;
        if (!browsing) {
            browsing = true;
            pickerHeading = renderer.viewHeading;
            if (audioReady && audio.isPlaying()) audio.pause();
            loadPage();
            return;
        }
        int selection = picker.highlighted();
        if (selection == CardboardPicker.PREVIOUS) {
            page--;
            loadPage();
        } else if (selection == CardboardPicker.NEXT) {
            page++;
            loadPage();
        } else {
            browsing = false;
            picker.hide();
            if (selection != CardboardPicker.NONE && thumbnails != null) {
                openPhoto(thumbnails.photos().get(selection).uri(), -renderer.viewHeading, false);
            } else {
                playAudio();
            }
        }
    }

    private void loadPage() {
        loading = true;
        int start = page * CardboardPicker.PAGE_SIZE;
        int end = Math.min(start + CardboardPicker.PAGE_SIZE, library.size());
        loader.execute(() -> {
            List<CardboardPicker.Thumbnail> items = new ArrayList<>();
            for (Uri uri : library.subList(start, end)) {
                Bitmap bitmap = null;
                try {
                    bitmap = getContentResolver().loadThumbnail(uri, new Size(512, 180), null);
                } catch (IOException | SecurityException ignored) {
                    // The media item may have been removed since the picker opened.
                }
                items.add(new CardboardPicker.Thumbnail(uri, bitmap));
            }
            var loaded = new CardboardPicker.Page(items, start > 0, end < library.size());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                thumbnails = loaded;
                picker.show(loaded, pickerHeading);
                loading = false;
            });
        });
    }

    private void openPhoto(Uri uri, float heading, boolean initial) {
        loading = true;
        loader.execute(() -> {
            try {
                var mode = handheld ? PanoramaPhoto.ViewMode.HANDHELD : PanoramaPhoto.ViewMode.STEREO;
                PanoramaPhoto.Media media = PanoramaPhoto.load(this, uri, mode);
                PanoramaPhoto geometry = media.geometry();
                float offset = initial && !Float.isNaN(heading) ? heading
                        : geometry.heading() + (initial ? 0 : heading);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        media.left().recycle();
                        if (media.right() != media.left()) media.right().recycle();
                        return;
                    }
                    renderer.photo = new StereoRenderer.Photo(geometry, media.left(), media.right(), offset);
                    if (opening != null) opening.setVisibility(View.GONE);
                    openAudio(media.audio());
                    loading = false;
                });
            } catch (IOException | RuntimeException invalid) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, "This panorama could not be opened.", Toast.LENGTH_SHORT).show();
                    loading = false;
                    if (initial) finish();
                    else playAudio();
                });
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        playAudio();
    }

    @Override protected void onPause() {
        resumed = false;
        if (audioReady && audio.isPlaying()) audio.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        loader.shutdownNow();
        if (audio != null) audio.release();
        audio = null;
        super.onDestroy();
    }

    private void openAudio(byte[] bytes) {
        if (audio != null) audio.release();
        audio = null;
        audioReady = false;
        if (bytes == null || bytes.length == 0) return;
        try {
            var file = Files.createTempFile(getCacheDir().toPath(), "panorama-", ".m4a");
            try {
                Files.write(file, bytes);
                audio = new MediaPlayer();
                audio.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
                try (var source = new FileInputStream(file.toFile())) {
                    audio.setDataSource(source.getFD());
                }
                audio.setOnPreparedListener(player -> {
                    if (player != audio) return;
                    audioReady = true;
                    player.setLooping(true);
                    playAudio();
                });
                audio.setOnErrorListener((player, what, extra) -> {
                    if (player == audio) audioReady = false;
                    return true;
                });
                audio.prepareAsync();
            } finally {
                Files.deleteIfExists(file);
            }
        } catch (IOException | RuntimeException failure) {
            if (audio != null) audio.release();
            audio = null;
        }
    }

    private void playAudio() {
        if (resumed && transitionDone && !browsing && audioReady && !audio.isPlaying()) audio.start();
    }

    private static final class StereoRenderer implements GvrView.StereoRenderer {
        private static final String VERTEX = """
                attribute vec2 position;
                varying vec2 clip;
                void main() {
                    clip = position;
                    gl_Position = vec4(position, 0.0, 1.0);
                }
                """;
        private static final String FRAGMENT = """
                #ifdef GL_FRAGMENT_PRECISION_HIGH
                precision highp float;
                #else
                precision mediump float;
                #endif
                varying vec2 clip;
                uniform mat4 modelFromClip;
                uniform vec4 crop;
                uniform float startHeading;
                uniform float browsing;
                uniform sampler2D photo;
                void main() {
                    const float PI = 3.14159265359;
                    vec3 point = normalize((modelFromClip * vec4(clip, -1.0, 1.0)).xyz);
                    float horizontal = length(point.xz);
                    float heading = horizontal > 0.00001 ? atan(point.x, -point.z) : 0.0;
                    float x = mod(heading / (2.0 * PI) + startHeading - crop.x, 1.0);
                    float y = atan(horizontal, point.y) / PI - crop.y;
                    vec2 uv = vec2(x, y) / crop.zw;
                    if (uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    } else {
                        vec3 color = texture2D(photo, uv).rgb;
                        vec3 gray = vec3(dot(color, vec3(.3, .6, .1)));
                        color = mix(color, mix(gray, color, .4) * .4, browsing);
                        gl_FragColor = vec4(color, 1.0);
                    }
                }
                """;

        record Photo(PanoramaPhoto geometry, Bitmap left, Bitmap right, float heading) {}

        private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        private final float[] angles = new float[3];
        private final float[] headView = new float[16];
        private final float[] view = new float[16];
        private final float[] clipFromModel = new float[16];
        private final float[] modelFromClip = new float[16];
        private final float[] handheldProjection = new float[16];
        private final int[] textures = new int[2];
        private final CardboardPicker picker;
        private final boolean handheld;
        private volatile Photo photo;
        private volatile float viewHeading;
        private Photo uploaded;
        private boolean haveHeading;
        private float headingOffset;
        private int program;
        private int transform;
        private int crop;
        private int heading;
        private int browsing;

        StereoRenderer(CardboardPicker picker, boolean handheld) {
            this.picker = picker;
            this.handheld = handheld;
            quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).flip();
        }

        @Override public void onNewFrame(HeadTransform head) {
            head.getEulerAngles(angles, 0);
            float yaw = (float) Math.toDegrees(angles[1]);
            if (handheld) {
                head.getHeadView(headView, 0);
                if (photo != null && !haveHeading) {
                    // Recenter around gravity so the opening pose cannot tilt the panorama's horizon.
                    headingOffset = yaw;
                    haveHeading = true;
                }
                return;
            }
            if (!haveHeading && (angles[0] != 0 || angles[1] != 0 || angles[2] != 0)) {
                headingOffset = yaw;
                haveHeading = true;
            }
            viewHeading = headingOffset - yaw;
            if (picker.visible()) {
                head.getHeadView(headView, 0);
                Matrix.rotateM(headView, 0, headingOffset, 0, 1, 0);
                picker.update(headView);
            }
        }

        @Override public void onDrawEye(Eye eye) {
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            Photo current = photo;
            if (current == null || program == 0 || (handheld && !haveHeading)) return;
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            if (uploaded != current) {
                uploadTexture(textures[0], current.left());
                if (current.right() != current.left()) uploadTexture(textures[1], current.right());
                uploaded = current;
            }
            PanoramaPhoto geometry = current.geometry();
            GLES20.glUniform4f(crop, geometry.left() / (float) geometry.fullWidth(),
                    geometry.top() / (float) geometry.fullHeight(), geometry.width() / (float) geometry.fullWidth(),
                    geometry.height() / (float) geometry.fullHeight());
            GLES20.glUniform1f(heading, current.heading() / 360);
            boolean showPicker = !handheld && picker.visible();
            GLES20.glUniform1f(browsing, showPicker ? 1 : 0);
            float[] eyeView = eye.getEyeView();
            float[] projection;
            if (handheld) {
                projection = handheldProjection;
                setHandheldProjection(eye.getViewport(), geometry);
                System.arraycopy(headView, 0, view, 0, 16);
            } else {
                projection = eye.getPerspective(.0625f, 16);
                System.arraycopy(eyeView, 0, view, 0, 16);
            }
            Matrix.rotateM(view, 0, headingOffset, 0, 1, 0);
            // The original TileShader drops translation for spherical photo tiles.
            view[12] = view[13] = view[14] = 0;
            Matrix.multiplyMM(clipFromModel, 0, projection, 0, view, 0);
            if (!Matrix.invertM(modelFromClip, 0, clipFromModel, 0)) return;
            GLES20.glUniformMatrix4fv(transform, 1, false, modelFromClip, 0);
            int index = eye.getType() == Eye.Type.RIGHT && current.right() != current.left() ? 1 : 0;
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index]);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(0);
            if (showPicker) {
                System.arraycopy(eyeView, 12, view, 12, 3);
                Matrix.multiplyMM(clipFromModel, 0, projection, 0, view, 0);
                picker.draw(clipFromModel);
            }
        }

        private void setHandheldProjection(Viewport viewport, PanoramaPhoto geometry) {
            float aspect = Math.max(1, viewport.width) / (float) Math.max(1, viewport.height);
            double horizontal = Math.min(75, 342.0 * geometry.width() / geometry.fullWidth());
            double vertical = Math.toDegrees(2 * Math.atan(Math.tan(Math.toRadians(horizontal / 2)) / aspect));
            float cropVerticalField = 162f * geometry.height() / geometry.fullHeight();
            Matrix.perspectiveM(handheldProjection, 0, (float) Math.min(vertical, cropVerticalField),
                    aspect, .0625f, 16);
        }

        @Override public void onSurfaceCreated(EGLConfig config) {
            uploaded = null;
            program = linkProgram(VERTEX, FRAGMENT, "position");
            GLES20.glUseProgram(program);
            transform = GLES20.glGetUniformLocation(program, "modelFromClip");
            crop = GLES20.glGetUniformLocation(program, "crop");
            heading = GLES20.glGetUniformLocation(program, "startHeading");
            browsing = GLES20.glGetUniformLocation(program, "browsing");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "photo"), 0);
            GLES20.glGenTextures(textures.length, textures, 0);
            if (!handheld) picker.create();
        }

        @Override public void onSurfaceChanged(int width, int height) {}
        @Override public void onFinishFrame(Viewport viewport) {}

        @Override public void onRendererShutdown() {
            GLES20.glDeleteTextures(textures.length, textures, 0);
            GLES20.glDeleteProgram(program);
            if (!handheld) picker.release();
            program = 0;
        }
    }

    static void uploadTexture(int texture, Bitmap image) {
        int[] limit = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, limit, 0);
        int longest = Math.max(image.getWidth(), image.getHeight());
        var pixels = image;
        if (longest > limit[0] && limit[0] > 0) {
            float ratio = limit[0] / (float) longest;
            pixels = Bitmap.createScaledBitmap(image,
                    Math.max(1, Math.round(image.getWidth() * ratio)),
                    Math.max(1, Math.round(image.getHeight() * ratio)), true);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, pixels, 0);
        if (pixels != image) pixels.recycle();
    }

    static int linkProgram(String vertexSource, String fragmentSource, String attribute) {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glBindAttribLocation(program, 0, attribute);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            android.util.Log.e("CardboardCamera", GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        return shader;
    }
}
