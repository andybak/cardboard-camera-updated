#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>
#include <time.h>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#define XR_USE_TIMESPEC
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <initializer_list>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {

constexpr char tag[] = "PanoramaOpenXR";
constexpr float pi = 3.14159265358979323846f;

void check(XrResult result, const char* operation) {
    if (XR_FAILED(result)) {
        throw std::runtime_error(std::string(operation) + " failed (" + std::to_string(result) + ")");
    }
}

struct Graphics {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;

    void create() {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display == EGL_NO_DISPLAY || !eglInitialize(display, nullptr, nullptr) || !eglBindAPI(EGL_OPENGL_ES_API)) {
            throw std::runtime_error("Could not initialize EGL");
        }
        const EGLint configAttributes[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE
        };
        EGLint count = 0;
        if (!eglChooseConfig(display, configAttributes, &config, 1, &count) || count == 0) {
            throw std::runtime_error("Could not choose an OpenGL ES 3 config");
        }
        const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        const EGLint surfaceAttributes[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttributes);
        surface = eglCreatePbufferSurface(display, config, surfaceAttributes);
        if (context == EGL_NO_CONTEXT || surface == EGL_NO_SURFACE || !eglMakeCurrent(display, surface, surface, context)) {
            throw std::runtime_error("Could not make the OpenXR graphics context current");
        }
    }

    ~Graphics() {
        if (display == EGL_NO_DISPLAY) return;
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        eglTerminate(display);
    }
};

class BitmapPixels {
public:
    BitmapPixels(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {
        if (AndroidBitmap_getInfo(env_, bitmap_, &info) != ANDROID_BITMAP_RESULT_SUCCESS
                || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0
                || AndroidBitmap_lockPixels(env_, bitmap_, &pixels_) != ANDROID_BITMAP_RESULT_SUCCESS) {
            throw std::runtime_error("Could not read panorama bitmap pixels");
        }
    }

    ~BitmapPixels() { AndroidBitmap_unlockPixels(env_, bitmap_); }

    const uint8_t* row(uint32_t y) const {
        return static_cast<const uint8_t*>(pixels_) + static_cast<size_t>(y) * info.stride;
    }

    AndroidBitmapInfo info{};

private:
    JNIEnv* env_;
    jobject bitmap_;
    void* pixels_ = nullptr;
};

struct Angles {
    float width;
    float upper;
    float lower;
    float centerFromHeading;
};

class Viewer {
public:
    Viewer(JNIEnv* env, jobject activity, bool capture = false) : env_(env), activity_(activity), capture_(capture) {
        jclass type = env->GetObjectClass(activity);
        closeRequested_ = env->GetMethodID(type, "isCloseRequested", "()Z");
        focusChanged_ = env->GetMethodID(type, "onXrFocusChanged", "(Z)V");
        if (capture_) {
            captureAction_ = env->GetMethodID(type, "onXrCaptureAction", "(Z)V");
            headPose_ = env->GetMethodID(type, "onXrHeadPose", "(JFFFFFFF)V");
            takeHud_ = env->GetMethodID(type, "takeCaptureHud", "()Landroid/graphics/Bitmap;");
            jclass bitmap = env->FindClass("android/graphics/Bitmap");
            recycleBitmap_ = env->GetMethodID(bitmap, "recycle", "()V");
            env->DeleteLocalRef(bitmap);
        }
        env->DeleteLocalRef(type);
    }

    ~Viewer() {
        for (auto& layer : layers_) {
            if (layer.subImage.swapchain != XR_NULL_HANDLE) xrDestroySwapchain(layer.subImage.swapchain);
        }
        if (hud_.subImage.swapchain != XR_NULL_HANDLE) xrDestroySwapchain(hud_.subImage.swapchain);
        if (passthroughLayer_.layerHandle != XR_NULL_HANDLE) destroyPassthroughLayer_(passthroughLayer_.layerHandle);
        if (passthrough_ != XR_NULL_HANDLE) destroyPassthrough_(passthrough_);
        if (viewSpace_ != XR_NULL_HANDLE) xrDestroySpace(viewSpace_);
        if (localSpace_ != XR_NULL_HANDLE) xrDestroySpace(localSpace_);
        if (session_ != XR_NULL_HANDLE) xrDestroySession(session_);
        if (actionSet_ != XR_NULL_HANDLE) xrDestroyActionSet(actionSet_);
        if (instance_ != XR_NULL_HANDLE) xrDestroyInstance(instance_);
    }

    void initialize(jobject left, jobject right, const Angles& angles) {
        createInstance();
        createSession();
        createActions();
        layerCount_ = env_->IsSameObject(left, right) ? 1 : 2;
        configureLayer(0, left, layerCount_ == 1 ? XR_EYE_VISIBILITY_BOTH : XR_EYE_VISIBILITY_LEFT, angles);
        if (layerCount_ == 2) configureLayer(1, right, XR_EYE_VISIBILITY_RIGHT, angles);
        centerFromHeading_ = angles.centerFromHeading;
        __android_log_print(ANDROID_LOG_INFO, tag, "Prepared %u panorama layer(s), %.3f radians across",
                            layerCount_, angles.width);
    }

    void initializeCapture() {
        createInstance();
        createSession();
        createActions();
        auto createPassthrough = function<PFN_xrCreatePassthroughFB>("xrCreatePassthroughFB");
        auto createLayer = function<PFN_xrCreatePassthroughLayerFB>("xrCreatePassthroughLayerFB");
        destroyPassthrough_ = function<PFN_xrDestroyPassthroughFB>("xrDestroyPassthroughFB");
        destroyPassthroughLayer_ = function<PFN_xrDestroyPassthroughLayerFB>("xrDestroyPassthroughLayerFB");
        toXrTime_ = function<PFN_xrConvertTimespecTimeToTimeKHR>("xrConvertTimespecTimeToTimeKHR");

        XrPassthroughCreateInfoFB passthrough{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
        passthrough.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        check(createPassthrough(session_, &passthrough, &passthrough_), "Start camera passthrough");
        XrPassthroughLayerCreateInfoFB layer{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
        layer.passthrough = passthrough_;
        layer.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        layer.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
        check(createLayer(session_, &layer, &passthroughLayer_.layerHandle), "Create capture passthrough layer");
        passthroughLayer_.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;

        hud_.space = viewSpace_;
        hud_.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
        hud_.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        hud_.pose.orientation.w = 1;
        hud_.pose.position = {0, -.30f, -1.65f};
        hud_.size = {1.20f, .24f};
        layerHeaders_[0] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&passthroughLayer_);
        layerHeaders_[1] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&hud_);
    }

    void run() {
        while (pollEvents()) {
            if (env_->CallBooleanMethod(activity_, closeRequested_) || exitRequested_) {
                if (!running_) break;
                if (!exitRequested_) requestExit();
            }
            if (running_) {
                drawFrame(focused_ ? readActions() : 0.0f);
            } else {
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
            }
        }
        if (focused_) env_->CallVoidMethod(activity_, focusChanged_, JNI_FALSE);
    }

private:
    template<typename Function> Function function(const char* name) const {
        PFN_xrVoidFunction address = nullptr;
        check(xrGetInstanceProcAddr(instance_, name, &address), name);
        return reinterpret_cast<Function>(address);
    }

    void createInstance() {
        JavaVM* vm = nullptr;
        if (env_->GetJavaVM(&vm) != JNI_OK) throw std::runtime_error("Could not get the Android Java VM");
        PFN_xrVoidFunction function = nullptr;
        check(xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", &function), "Find OpenXR loader initializer");
        auto initialize = reinterpret_cast<PFN_xrInitializeLoaderKHR>(function);
        XrLoaderInitInfoAndroidKHR loader{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        loader.applicationVM = vm;
        loader.applicationContext = activity_;
        check(initialize(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&loader)), "Initialize OpenXR loader");

        XrInstanceCreateInfoAndroidKHR android{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        android.applicationVM = vm;
        android.applicationActivity = activity_;
        std::vector<const char*> extensions{XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
                                            XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
        if (capture_) {
            extensions.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
            extensions.push_back(XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME);
        } else {
            extensions.push_back(XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME);
        }
        XrInstanceCreateInfo info{XR_TYPE_INSTANCE_CREATE_INFO};
        info.next = &android;
        info.enabledExtensionCount = extensions.size();
        info.enabledExtensionNames = extensions.data();
        std::strcpy(info.applicationInfo.applicationName, "Cardboard Camera");
        info.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 0);
        check(xrCreateInstance(&info, &instance_), "Create OpenXR instance");
    }

    void createSession() {
        XrSystemGetInfo systemInfo{XR_TYPE_SYSTEM_GET_INFO};
        systemInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        XrSystemId system = XR_NULL_SYSTEM_ID;
        check(xrGetSystem(instance_, &systemInfo, &system), "Find headset");
        XrSystemProperties properties{XR_TYPE_SYSTEM_PROPERTIES};
        check(xrGetSystemProperties(instance_, system, &properties), "Read headset limits");
        maxWidth_ = properties.graphicsProperties.maxSwapchainImageWidth;
        maxHeight_ = properties.graphicsProperties.maxSwapchainImageHeight;

        PFN_xrVoidFunction function = nullptr;
        check(xrGetInstanceProcAddr(instance_, "xrGetOpenGLESGraphicsRequirementsKHR", &function), "Find OpenGL ES requirements");
        auto getRequirements = reinterpret_cast<PFN_xrGetOpenGLESGraphicsRequirementsKHR>(function);
        XrGraphicsRequirementsOpenGLESKHR requirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        check(getRequirements(instance_, system, &requirements), "Get OpenGL ES requirements");
        graphics_.create();
        GLint maxTextureSize = 0;
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maxTextureSize);
        if (maxTextureSize <= 0 || maxWidth_ == 0 || maxHeight_ == 0) throw std::runtime_error("Invalid texture limits");
        maxWidth_ = std::min(maxWidth_, static_cast<uint32_t>(maxTextureSize));
        maxHeight_ = std::min(maxHeight_, static_cast<uint32_t>(maxTextureSize));

        XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
        binding.display = graphics_.display;
        binding.config = graphics_.config;
        binding.context = graphics_.context;
        XrSessionCreateInfo info{XR_TYPE_SESSION_CREATE_INFO};
        info.next = &binding;
        info.systemId = system;
        check(xrCreateSession(instance_, &info, &session_), "Create OpenXR session");

        uint32_t formatCount = 0;
        check(xrEnumerateSwapchainFormats(session_, 0, &formatCount, nullptr), "Count swapchain formats");
        std::vector<int64_t> formats(formatCount);
        check(xrEnumerateSwapchainFormats(session_, formatCount, &formatCount, formats.data()), "Read swapchain formats");
        for (int64_t format : {GL_SRGB8_ALPHA8, GL_RGBA8}) {
            if (std::find(formats.begin(), formats.end(), format) != formats.end()) {
                colorFormat_ = format;
                break;
            }
        }
        if (!colorFormat_) throw std::runtime_error("The headset has no supported color swapchain format");

        XrReferenceSpaceCreateInfo space{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
        space.poseInReferenceSpace.orientation.w = 1.0f;
        space.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        check(xrCreateReferenceSpace(session_, &space, &localSpace_), "Create local space");
        space.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
        check(xrCreateReferenceSpace(session_, &space, &viewSpace_), "Create view space");
        __android_log_print(ANDROID_LOG_INFO, tag, "OpenXR session created on %s", properties.systemName);
    }

    void configureLayer(uint32_t index, jobject bitmap, XrEyeVisibility eye, const Angles& angles) {
        auto& layer = layers_[index];
        layer.type = XR_TYPE_COMPOSITION_LAYER_EQUIRECT2_KHR;
        layer.space = localSpace_;
        layer.eyeVisibility = eye;
        layer.pose.orientation.w = 1.0f;
        layer.centralHorizontalAngle = angles.width;
        layer.upperVerticalAngle = angles.upper;
        layer.lowerVerticalAngle = angles.lower;

        BitmapPixels source(env_, bitmap);
        double scale = std::min({1.0, double(maxWidth_) / source.info.width, double(maxHeight_) / source.info.height});
        uint32_t width = std::max(1u, static_cast<uint32_t>(source.info.width * scale));
        uint32_t height = std::max(1u, static_cast<uint32_t>(source.info.height * scale));
        configureTexture(layer.subImage, width, height, true);
        uploadTexture(layer.subImage, source);
        layerHeaders_[index] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&layer);
    }

    void configureTexture(XrSwapchainSubImage& texture, uint32_t width, uint32_t height, bool staticImage) {
        XrSwapchainCreateInfo create{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        create.createFlags = staticImage ? XR_SWAPCHAIN_CREATE_STATIC_IMAGE_BIT : 0;
        create.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
        create.format = colorFormat_;
        create.sampleCount = 1;
        create.width = width;
        create.height = height;
        create.faceCount = 1;
        create.arraySize = 1;
        create.mipCount = 1;
        check(xrCreateSwapchain(session_, &create, &texture.swapchain), "Create OpenXR swapchain");
        texture.imageRect.extent = {static_cast<int32_t>(width), static_cast<int32_t>(height)};
    }

    void uploadTexture(const XrSwapchainSubImage& texture, const BitmapPixels& source) {
        XrSwapchain swapchain = texture.swapchain;
        uint32_t width = texture.imageRect.extent.width;
        uint32_t height = texture.imageRect.extent.height;
        uint32_t count = 0;
        check(xrEnumerateSwapchainImages(swapchain, 0, &count, nullptr), "Count panorama textures");
        std::vector<XrSwapchainImageOpenGLESKHR> textures(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        check(xrEnumerateSwapchainImages(swapchain, count, &count,
              reinterpret_cast<XrSwapchainImageBaseHeader*>(textures.data())), "Read panorama textures");
        XrSwapchainImageAcquireInfo acquire{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        uint32_t image = 0;
        check(xrAcquireSwapchainImage(swapchain, &acquire, &image), "Acquire panorama texture");
        XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wait.timeout = XR_INFINITE_DURATION;
        check(xrWaitSwapchainImage(swapchain, &wait), "Wait for panorama texture");

        std::vector<uint8_t> pixels(static_cast<size_t>(width) * height * 4);
        for (uint32_t y = 0; y < height; ++y) {
            // OpenGL swapchains start at the bottom-left. Android bitmaps start at the top-left.
            const auto* row = source.row((height - 1 - y) * source.info.height / height);
            auto* output = pixels.data() + static_cast<size_t>(y) * width * 4;
            if (width == source.info.width) {
                std::memcpy(output, row, static_cast<size_t>(width) * 4);
            } else {
                for (uint32_t x = 0; x < width; ++x) {
                    std::memcpy(output + x * 4, row + (x * source.info.width / width) * 4, 4);
                }
            }
        }
        glBindTexture(GL_TEXTURE_2D, textures.at(image).image);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        glBindTexture(GL_TEXTURE_2D, 0);
        glFinish();
        GLenum uploadError = glGetError();
        XrSwapchainImageReleaseInfo release{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
        check(xrReleaseSwapchainImage(swapchain, &release), "Release panorama texture");
        if (uploadError != GL_NO_ERROR) throw std::runtime_error("Could not upload panorama texture");
    }

    XrPath path(const char* name) const {
        XrPath value = XR_NULL_PATH;
        check(xrStringToPath(instance_, name, &value), "Resolve OpenXR input path");
        return value;
    }

    void suggestBindings(const char* profile, std::initializer_list<XrActionSuggestedBinding> bindings) const {
        XrInteractionProfileSuggestedBinding suggestion{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        suggestion.interactionProfile = path(profile);
        suggestion.countSuggestedBindings = bindings.size();
        suggestion.suggestedBindings = bindings.begin();
        XrResult result = xrSuggestInteractionProfileBindings(instance_, &suggestion);
        if (result != XR_ERROR_PATH_UNSUPPORTED) check(result, "Bind panorama actions");
    }

    void createActions() {
        XrActionSetCreateInfo set{XR_TYPE_ACTION_SET_CREATE_INFO};
        std::strcpy(set.actionSetName, "panorama");
        std::strcpy(set.localizedActionSetName, "Panorama");
        check(xrCreateActionSet(instance_, &set, &actionSet_), "Create panorama action set");
        XrActionCreateInfo action{XR_TYPE_ACTION_CREATE_INFO};
        action.actionType = XR_ACTION_TYPE_BOOLEAN_INPUT;
        std::strcpy(action.actionName, "close_panorama");
        std::strcpy(action.localizedActionName, "Close panorama");
        check(xrCreateAction(actionSet_, &action, &closeAction_), "Create close panorama action");
        if (capture_) {
            std::strcpy(action.actionName, "capture_panorama");
            std::strcpy(action.localizedActionName, "Start or finish capture");
            check(xrCreateAction(actionSet_, &action, &primaryAction_), "Create capture action");
            suggestBindings("/interaction_profiles/oculus/touch_controller", {
                {closeAction_, path("/user/hand/left/input/y/click")},
                {closeAction_, path("/user/hand/right/input/b/click")},
                {primaryAction_, path("/user/hand/left/input/x/click")},
                {primaryAction_, path("/user/hand/right/input/a/click")}
            });
        } else {
            action.actionType = XR_ACTION_TYPE_FLOAT_INPUT;
            std::strcpy(action.actionName, "turn_panorama");
            std::strcpy(action.localizedActionName, "Turn panorama");
            check(xrCreateAction(actionSet_, &action, &turnAction_), "Create turn panorama action");
            suggestBindings("/interaction_profiles/oculus/touch_controller", {
                {closeAction_, path("/user/hand/left/input/y/click")},
                {closeAction_, path("/user/hand/right/input/b/click")},
                {turnAction_, path("/user/hand/left/input/thumbstick/x")},
                {turnAction_, path("/user/hand/right/input/thumbstick/x")}
            });
        }
        suggestBindings("/interaction_profiles/khr/simple_controller", {
            {closeAction_, path("/user/hand/left/input/menu/click")},
            {closeAction_, path("/user/hand/right/input/menu/click")}
        });
        XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
        attach.countActionSets = 1;
        attach.actionSets = &actionSet_;
        check(xrAttachSessionActionSets(session_, &attach), "Attach panorama actions");
    }

    bool pollEvents() {
        for (;;) {
            XrEventDataBuffer event{XR_TYPE_EVENT_DATA_BUFFER};
            XrResult result = xrPollEvent(instance_, &event);
            if (result == XR_EVENT_UNAVAILABLE) return true;
            check(result, "Poll OpenXR events");
            if (event.type == XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING) return false;
            if (event.type != XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) continue;
            auto& changed = reinterpret_cast<const XrEventDataSessionStateChanged&>(event);
            __android_log_print(ANDROID_LOG_INFO, tag, "Session state %d", changed.state);
            bool focused = changed.state == XR_SESSION_STATE_FOCUSED;
            if (focused != focused_) {
                focused_ = focused;
                env_->CallVoidMethod(activity_, focusChanged_, focused ? JNI_TRUE : JNI_FALSE);
            }
            if (changed.state == XR_SESSION_STATE_READY) {
                XrSessionBeginInfo begin{XR_TYPE_SESSION_BEGIN_INFO};
                begin.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                check(xrBeginSession(session_, &begin), "Begin immersive session");
                running_ = true;
            } else if (changed.state == XR_SESSION_STATE_STOPPING) {
                check(xrEndSession(session_), "End immersive session");
                running_ = false;
            } else if (changed.state == XR_SESSION_STATE_EXITING || changed.state == XR_SESSION_STATE_LOSS_PENDING) {
                return false;
            }
        }
    }

    void requestExit() {
        check(xrRequestExitSession(session_), "Request session exit");
        exitRequested_ = true;
    }

    float readActions() {
        XrActiveActionSet active{actionSet_, XR_NULL_PATH};
        XrActionsSyncInfo sync{XR_TYPE_ACTIONS_SYNC_INFO};
        sync.countActiveActionSets = 1;
        sync.activeActionSets = &active;
        XrResult result = xrSyncActions(session_, &sync);
        if (result == XR_SESSION_NOT_FOCUSED) return 0.0f;
        check(result, "Update panorama actions");
        XrActionStateGetInfo info{XR_TYPE_ACTION_STATE_GET_INFO};
        info.action = closeAction_;
        XrActionStateBoolean state{XR_TYPE_ACTION_STATE_BOOLEAN};
        check(xrGetActionStateBoolean(session_, &info, &state), "Read close panorama action");
        if (state.isActive && state.changedSinceLastSync && state.currentState && !exitRequested_) {
            if (capture_) env_->CallVoidMethod(activity_, captureAction_, JNI_TRUE);
            else requestExit();
        }
        if (capture_) {
            info.action = primaryAction_;
            check(xrGetActionStateBoolean(session_, &info, &state), "Read capture action");
            if (state.isActive && state.changedSinceLastSync && state.currentState && !exitRequested_) {
                env_->CallVoidMethod(activity_, captureAction_, JNI_FALSE);
            }
            return 0.0f;
        }
        info.action = turnAction_;
        XrActionStateFloat turn{XR_TYPE_ACTION_STATE_FLOAT};
        check(xrGetActionStateFloat(session_, &info, &turn), "Read turn panorama action");
        return turn.isActive ? turn.currentState : 0.0f;
    }

    void centerHeading(XrTime time) {
        XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
        check(xrLocateSpace(viewSpace_, localSpace_, time, &location), "Read headset orientation");
        if (!(location.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) return;

        const auto& q = location.pose.orientation;
        float frontX = -2.0f * (q.x * q.z + q.w * q.y);
        float frontZ = 1.0f - 2.0f * (q.x * q.x + q.y * q.y);
        panoramaHeading_ = -std::atan2(frontX, frontZ) - centerFromHeading_;
        centered_ = true;
    }

    void turnPanorama(float thumbstick, XrDuration displayPeriod) {
        constexpr float deadZone = 0.2f;
        constexpr float turnSpeed = pi / 2.0f;
        float magnitude = std::abs(thumbstick);
        if (magnitude > deadZone) {
            float seconds = std::clamp(static_cast<float>(displayPeriod) * 1e-9f, 0.0f, 0.05f);
            float amount = (magnitude - deadZone) / (1.0f - deadZone);
            // Turning the view right moves the panorama to the left in the headset's local space.
            panoramaHeading_ = std::remainder(panoramaHeading_ + std::copysign(amount, thumbstick) * turnSpeed * seconds,
                                              2.0f * pi);
        }
        float halfAngle = 0.5f * panoramaHeading_;
        for (uint32_t i = 0; i < layerCount_; ++i) {
            layers_[i].pose.orientation = {0.0f, std::sin(halfAngle), 0.0f, std::cos(halfAngle)};
        }
    }

    void drawFrame(float thumbstick) {
        XrFrameWaitInfo wait{XR_TYPE_FRAME_WAIT_INFO};
        XrFrameState frame{XR_TYPE_FRAME_STATE};
        check(xrWaitFrame(session_, &wait, &frame), "Wait for OpenXR frame");
        XrFrameBeginInfo begin{XR_TYPE_FRAME_BEGIN_INFO};
        check(xrBeginFrame(session_, &begin), "Begin OpenXR frame");
        XrFrameEndInfo end{XR_TYPE_FRAME_END_INFO};
        end.displayTime = frame.predictedDisplayTime;
        end.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
        if (frame.shouldRender && capture_) {
            if (focused_) recordHeadPose();
            updateHud();
            end.layerCount = hud_.subImage.swapchain == XR_NULL_HANDLE ? 1 : 2;
            end.layers = layerHeaders_.data();
        } else if (frame.shouldRender) {
            if (!centered_) centerHeading(frame.predictedDisplayTime);
            if (centered_) {
                turnPanorama(thumbstick, frame.predictedDisplayPeriod);
                end.layerCount = layerCount_;
                end.layers = layerHeaders_.data();
            }
        }
        check(xrEndFrame(session_, &end), "Submit panorama frame");
        if (end.layerCount && !submitted_) {
            submitted_ = true;
            __android_log_print(ANDROID_LOG_INFO, tag, "%s", capture_ ? "Submitted the first headset capture frame"
                                                                      : "Submitted the first immersive panorama frame");
        }
    }

    void recordHeadPose() {
        timespec sampled{};
        if (clock_gettime(CLOCK_MONOTONIC, &sampled) != 0) return;
        XrTime time = 0;
        check(toXrTime_(instance_, &sampled, &time), "Convert headset pose time");
        XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
        check(xrLocateSpace(viewSpace_, localSpace_, time, &location), "Read capture head pose");
        constexpr auto valid = XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT | XR_SPACE_LOCATION_POSITION_TRACKED_BIT;
        if ((location.locationFlags & valid) != valid) return;
        const auto& q = location.pose.orientation;
        const auto& p = location.pose.position;
        jlong nanos = static_cast<jlong>(sampled.tv_sec) * 1000000000 + sampled.tv_nsec;
        env_->CallVoidMethod(activity_, headPose_, nanos, q.x, q.y, q.z, q.w, p.x, p.y, p.z);
    }

    void updateHud() {
        jobject bitmap = env_->CallObjectMethod(activity_, takeHud_);
        if (bitmap == nullptr) return;
        {
            BitmapPixels source(env_, bitmap);
            if (hud_.subImage.swapchain == XR_NULL_HANDLE) {
                configureTexture(hud_.subImage, source.info.width, source.info.height, false);
            }
            uploadTexture(hud_.subImage, source);
        }
        env_->CallVoidMethod(bitmap, recycleBitmap_);
        env_->DeleteLocalRef(bitmap);
    }

    JNIEnv* env_;
    jobject activity_;
    jmethodID closeRequested_ = nullptr;
    jmethodID focusChanged_ = nullptr;
    const bool capture_;
    jmethodID captureAction_ = nullptr;
    jmethodID headPose_ = nullptr;
    jmethodID takeHud_ = nullptr;
    jmethodID recycleBitmap_ = nullptr;
    PFN_xrConvertTimespecTimeToTimeKHR toXrTime_ = nullptr;
    PFN_xrDestroyPassthroughFB destroyPassthrough_ = nullptr;
    PFN_xrDestroyPassthroughLayerFB destroyPassthroughLayer_ = nullptr;
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrCompositionLayerPassthroughFB passthroughLayer_{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
    XrCompositionLayerQuad hud_{XR_TYPE_COMPOSITION_LAYER_QUAD};
    Graphics graphics_;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace localSpace_ = XR_NULL_HANDLE;
    XrSpace viewSpace_ = XR_NULL_HANDLE;
    XrActionSet actionSet_ = XR_NULL_HANDLE;
    XrAction closeAction_ = XR_NULL_HANDLE;
    XrAction turnAction_ = XR_NULL_HANDLE;
    XrAction primaryAction_ = XR_NULL_HANDLE;
    uint32_t maxWidth_ = 0;
    uint32_t maxHeight_ = 0;
    int64_t colorFormat_ = 0;
    std::array<XrCompositionLayerEquirect2KHR, 2> layers_{};
    std::array<const XrCompositionLayerBaseHeader*, 2> layerHeaders_{};
    uint32_t layerCount_ = 0;
    float centerFromHeading_ = 0;
    float panoramaHeading_ = 0;
    bool running_ = false;
    bool focused_ = false;
    bool centered_ = false;
    bool submitted_ = false;
    bool exitRequested_ = false;
};

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_ixxyxr_sweepcamera_OpenXrActivity_runOpenXr(JNIEnv* env, jobject activity, jobject left, jobject right,
        jfloat horizontal, jfloat upper, jfloat lower, jfloat centerFromHeading) {
    try {
        Viewer viewer(env, activity);
        if (env->ExceptionCheck()) return JNI_FALSE;
        viewer.initialize(left, right, Angles{horizontal, upper, lower, centerFromHeading});
        viewer.run();
        return JNI_TRUE;
    } catch (const std::exception& failure) {
        __android_log_print(ANDROID_LOG_ERROR, tag, "%s", failure.what());
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_ixxyxr_sweepcamera_OpenXrActivity_runOpenXrCapture(JNIEnv* env, jobject activity) {
    try {
        Viewer viewer(env, activity, true);
        if (env->ExceptionCheck()) return JNI_FALSE;
        viewer.initializeCapture();
        viewer.run();
        return JNI_TRUE;
    } catch (const std::exception& failure) {
        __android_log_print(ANDROID_LOG_ERROR, tag, "%s", failure.what());
        return JNI_FALSE;
    }
}
