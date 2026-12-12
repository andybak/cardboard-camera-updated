#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <new>
#include <vector>

namespace {

constexpr int kTileLimit = 512;
constexpr double kMeshDegrees = 8;
constexpr double kPi = 3.141592653589793;

const char* kVertex = R"glsl(
attribute vec2 position;
uniform vec4 tileTransform;
uniform vec4 projection;
uniform mat3 orientation;
uniform vec4 calibration;
varying vec2 tileUv;
varying vec3 imageUv;

void main() {
    gl_Position = vec4(position, 0.0, 1.0);
    tileUv = (position + 1.0) * 0.5;
    vec2 panoramaUv = tileTransform.xy * tileUv + tileTransform.zw;
    vec2 angles = panoramaUv * projection.xy + projection.zw;
    vec3 view = orientation * vec3(cos(angles.x), tan(angles.y), -sin(angles.x));
    imageUv = vec3(calibration.xy * view.xy + calibration.zw * view.z, view.z);
}
)glsl";

const char* kFragment = R"glsl(
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D image;
uniform sampler2D weights;
uniform float gain;
uniform float rampStart;
varying vec2 tileUv;
varying vec3 imageUv;

void main() {
    if (imageUv.z <= 0.0) {
        gl_FragColor = vec4(0.0);
        return;
    }
    vec2 uv = imageUv.xy / imageUv.z;
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        gl_FragColor = vec4(0.0);
        return;
    }
    vec3 color = texture2D(image, uv).rgb;
    float ramp = max(0.0, ((color.r + color.g + color.b) / 3.0 - rampStart) / (1.0 - rampStart));
    float scale = min(mix(gain, 1.0, ramp), 1.0 / max(color.r, max(color.g, color.b)));
    gl_FragColor = vec4(color * scale, texture2D(weights, vec2(tileUv.x, 0.5)).r);
}
)glsl";

GLuint compile(GLenum type, const char* source) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (!compiled) {
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

int divideRoundUp(int a, int b) {
    return (a + b - 1) / b;
}

void textureParameters(GLint filter) {
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
}

struct Tile {
    GLuint framebuffer = 0;
    GLuint texture = 0;
    int x = 0;
    int y = 0;
};

class Renderer {
public:
    Renderer(int width, int height, int fullWidth)
        : width_(width), height_(height), widthTurns_(width / static_cast<double>(fullWidth)),
          heightHalfTurns_(height / static_cast<double>(fullWidth / 2)) {}

    ~Renderer() {
        if (current_) {
            // Releasing the context also releases its private GL objects.
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        }
        if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
        if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
        if (initialized_) eglTerminate(display_);
    }

    bool initialize() {
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display_ == EGL_NO_DISPLAY || !eglInitialize(display_, nullptr, nullptr)) return false;
        initialized_ = true;
        if (!eglBindAPI(EGL_OPENGL_ES_API)) return false;
        const EGLint configAttributes[] = {
            EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLConfig config;
        EGLint count;
        if (!eglChooseConfig(display_, configAttributes, &config, 1, &count) || count == 0) return false;
        const EGLint surfaceAttributes[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        surface_ = eglCreatePbufferSurface(display_, config, surfaceAttributes);
        const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
        context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, contextAttributes);
        if (surface_ == EGL_NO_SURFACE || context_ == EGL_NO_CONTEXT
                || !eglMakeCurrent(display_, surface_, surface_, context_)) return false;
        current_ = true;

        GLuint vertex = compile(GL_VERTEX_SHADER, kVertex);
        GLuint fragment = compile(GL_FRAGMENT_SHADER, kFragment);
        if (!vertex || !fragment) return false;
        program_ = glCreateProgram();
        glAttachShader(program_, vertex);
        glAttachShader(program_, fragment);
        glBindAttribLocation(program_, 0, "position");
        glLinkProgram(program_);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        GLint linked = GL_FALSE;
        glGetProgramiv(program_, GL_LINK_STATUS, &linked);
        if (!linked) return false;

        glUseProgram(program_);
        glUniform1i(glGetUniformLocation(program_, "image"), 0);
        glUniform1i(glGetUniformLocation(program_, "weights"), 1);
        tileTransform_ = glGetUniformLocation(program_, "tileTransform");
        projection_ = glGetUniformLocation(program_, "projection");
        orientation_ = glGetUniformLocation(program_, "orientation");
        calibration_ = glGetUniformLocation(program_, "calibration");
        gain_ = glGetUniformLocation(program_, "gain");
        glUniform1f(glGetUniformLocation(program_, "rampStart"), .8f);
        glGenTextures(1, &image_);
        glGenTextures(1, &weights_);
        glGenBuffers(1, &vertices_);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);

        GLint maxTexture;
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTexture);
        if (maxTexture <= 0) return false;
        int tileLimit = std::min(maxTexture, kTileLimit);
        tileWidth_ = divideRoundUp(width_, divideRoundUp(width_, tileLimit));
        tileHeight_ = divideRoundUp(height_, divideRoundUp(height_, tileLimit));
        tileScaleX_ = tileWidth_ / static_cast<float>(width_);
        tileScaleY_ = tileHeight_ / static_cast<float>(height_);
        int horizontalDivisions = std::max(1, static_cast<int>(
                std::ceil(widthTurns_ * tileScaleX_ * 360 / kMeshDegrees)));
        stripWidth_ = std::max(1, tileWidth_ / horizontalDivisions);
        meshRows_ = std::max(1, static_cast<int>(
                std::ceil(heightHalfTurns_ * tileScaleY_ * 180 / kMeshDegrees)));
        glActiveTexture(GL_TEXTURE0);
        glClearColor(0, 0, 0, 0);
        for (int y = 0; y < height_; y += tileHeight_) {
            for (int x = 0; x < width_; x += tileWidth_) {
                Tile tile;
                tile.x = x;
                tile.y = y;
                glGenTextures(1, &tile.texture);
                glBindTexture(GL_TEXTURE_2D, tile.texture);
                textureParameters(GL_NEAREST);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, tileWidth_, tileHeight_, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
                glGenFramebuffers(1, &tile.framebuffer);
                glBindFramebuffer(GL_FRAMEBUFFER, tile.framebuffer);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tile.texture, 0);
                if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return false;
                glClear(GL_COLOR_BUFFER_BIT);
                tiles_.push_back(tile);
            }
        }
        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE, GL_ONE, GL_ONE);
        return glGetError() == GL_NO_ERROR;
    }

    bool draw(JNIEnv* env, jintArray pixels, int imageWidth, int imageHeight, const float* orientation,
              const float* calibration, float leftAngle, float topAngle, const jbyte* weights, float gain) {
        int count = imageWidth * imageHeight;
        argb_.resize(count);
        env->GetIntArrayRegion(pixels, 0, count, argb_.data());
        if (env->ExceptionCheck()) return false;
        rgba_.resize(4 * count);
        for (int i = 0; i < count; i++) {
            uint32_t pixel = static_cast<uint32_t>(argb_[i]);
            rgba_[i * 4] = pixel >> 16;
            rgba_[i * 4 + 1] = pixel >> 8;
            rgba_[i * 4 + 2] = pixel;
            rgba_[i * 4 + 3] = pixel >> 24;
        }
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, image_);
        textureParameters(GL_LINEAR);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, imageWidth, imageHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba_.data());
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, weights_);
        textureParameters(GL_NEAREST);
        glUniformMatrix3fv(orientation_, 1, GL_FALSE, orientation);
        glUniform4fv(calibration_, 1, calibration);
        glUniform4f(projection_, static_cast<float>(2 * kPi * widthTurns_),
                    static_cast<float>(kPi * heightHalfTurns_), leftAngle, topAngle);
        glUniform1f(gain_, gain);
        glBindBuffer(GL_ARRAY_BUFFER, vertices_);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);

        column_.resize(tileWidth_);
        for (const Tile& tile : tiles_) {
            int tileColumns = std::min(tileWidth_, width_ - tile.x);
            mesh_.clear();
            int start = -1;
            int previous = -1;
            std::fill(column_.begin(), column_.end(), 0);
            for (int x = 0; x < tileColumns; x++) {
                auto weight = static_cast<uint8_t>(weights[tile.x + x]);
                column_[x] = weight;
                if (!weight) continue;
                if (start >= 0 && (x - start >= stripWidth_ || x - previous >= 2)) {
                    meshStrip(start, previous);
                    start = -1;
                }
                if (start < 0) start = x;
                previous = x;
            }
            if (start < 0) continue;
            meshStrip(start, previous);
            glBindFramebuffer(GL_FRAMEBUFFER, tile.framebuffer);
            glViewport(0, 0, tileWidth_, tileHeight_);
            glUniform4f(tileTransform_, tileScaleX_, tileScaleY_,
                        tileScaleX_ * (tile.x / tileWidth_), tileScaleY_ * (tile.y / tileHeight_));
            glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, tileWidth_, 1, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, column_.data());
            glBufferData(GL_ARRAY_BUFFER, mesh_.size() * sizeof(float), mesh_.data(), GL_STREAM_DRAW);
            glDrawArrays(GL_TRIANGLES, 0, static_cast<GLsizei>(mesh_.size() / 2));
        }
        glDisableVertexAttribArray(0);
        return glGetError() == GL_NO_ERROR;
    }

    bool read(uint32_t* pixels, jlong capacity) {
        if (!pixels || capacity != static_cast<jlong>(width_) * height_ * sizeof(uint32_t)) return false;
        rgba_.resize(4 * tileWidth_ * tileHeight_);
        for (const Tile& tile : tiles_) {
            glBindFramebuffer(GL_FRAMEBUFFER, tile.framebuffer);
            glReadPixels(0, 0, tileWidth_, tileHeight_, GL_RGBA, GL_UNSIGNED_BYTE, rgba_.data());
            if (glGetError() != GL_NO_ERROR) return false;
            int columns = std::min(tileWidth_, width_ - tile.x);
            int rows = std::min(tileHeight_, height_ - tile.y);
            for (int y = 0; y < rows; y++) {
                const uint8_t* src = &rgba_[y * tileWidth_ * 4];
                uint32_t* row = pixels + (tile.y + y) * width_ + tile.x;
                for (int x = 0; x < columns; x++, src += 4) {
                    row[x] = (static_cast<uint32_t>(src[3]) << 24) | (src[0] << 16) | (src[1] << 8) | src[2];
                }
            }
        }
        return true;
    }

private:
    void meshStrip(int first, int last) {
        float left = 2 * (first / static_cast<float>(tileWidth_)) - 1;
        float right = 2 * ((last + 1) / static_cast<float>(tileWidth_)) - 1;
        float step = 1.0f / meshRows_;
        for (float bottom = -1; bottom < 1 - .5f * step; bottom += step) {
            float top = bottom + step;
            const float vertices[] = {left, bottom, right, bottom, left, top, left, top, right, bottom, right, top};
            mesh_.insert(mesh_.end(), vertices, vertices + 12);
        }
    }

    int width_, height_, tileWidth_ = 0, tileHeight_ = 0;
    double widthTurns_, heightHalfTurns_;
    float tileScaleX_ = 0, tileScaleY_ = 0;
    int stripWidth_ = 0, meshRows_ = 0;
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLSurface surface_ = EGL_NO_SURFACE;
    EGLContext context_ = EGL_NO_CONTEXT;
    bool initialized_ = false, current_ = false;
    GLuint program_ = 0, image_ = 0, weights_ = 0, vertices_ = 0;
    GLint orientation_ = -1, calibration_ = -1, tileTransform_ = -1, projection_ = -1, gain_ = -1;
    std::vector<Tile> tiles_;
    std::vector<uint8_t> rgba_, column_;
    std::vector<jint> argb_;
    std::vector<float> mesh_;
};

Renderer* renderer(jlong handle) {
    return reinterpret_cast<Renderer*>(handle);
}

}

extern "C" JNIEXPORT jlong JNICALL
Java_org_ixxyxr_sweepcamera_GlesPanorama_open(JNIEnv*, jclass, jint width, jint height, jint fullWidth) {
    try {
        std::unique_ptr<Renderer> state(new Renderer(width, height, fullWidth));
        return state->initialize() ? reinterpret_cast<jlong>(state.release()) : 0;
    } catch (const std::bad_alloc&) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_ixxyxr_sweepcamera_GlesPanorama_draw(JNIEnv* env, jclass, jlong handle, jintArray pixels,
        jint width, jint height, jfloatArray rotation, jfloatArray lens, jfloat leftAngle, jfloat topAngle,
        jbyteArray columns, jfloat gain) {
    jfloat orientation[9], calibration[4];
    env->GetFloatArrayRegion(rotation, 0, 9, orientation);
    env->GetFloatArrayRegion(lens, 0, 4, calibration);
    jbyte* weights = env->GetByteArrayElements(columns, nullptr);
    if (!weights) return JNI_FALSE;
    bool success = false;
    try {
        success = renderer(handle)->draw(env, pixels, width, height, orientation, calibration, leftAngle, topAngle,
                                        weights, gain);
    } catch (const std::bad_alloc&) {
    }
    env->ReleaseByteArrayElements(columns, weights, JNI_ABORT);
    return success ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_ixxyxr_sweepcamera_GlesPanorama_read(JNIEnv* env, jclass, jlong handle, jobject pixels) {
    try {
        auto* address = static_cast<uint32_t*>(env->GetDirectBufferAddress(pixels));
        return renderer(handle)->read(address, env->GetDirectBufferCapacity(pixels)) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::bad_alloc&) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_ixxyxr_sweepcamera_GlesPanorama_close(JNIEnv*, jclass, jlong handle) {
    delete renderer(handle);
}
