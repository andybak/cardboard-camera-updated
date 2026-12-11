# Cardboard Camera Updated

An unofficial Android app that captures stereoscopic panoramas with optional sound in the Cardboard Camera `.vr.jpg` format. On phones, panoramas open in a handheld gyro viewer with flat and stereo Cardboard modes. On compatible OpenXR headsets, the gallery opens as an Android panel and tapping a panorama enters the immersive viewer. On Quest, move either thumbstick left or right to turn, and press B or Y to return to the gallery.

On Quest 3 and 3S with passthrough camera access, select **New panorama**, then press A or X to start a sweep. Turn slowly while keeping your head level and press A or X again to save. B or Y cancels the sweep. Captures appear in the same gallery as phone panoramas.

## Build a debug APK

Install JDK 17 and the Android SDK command-line tools. Set `JAVA_HOME` and `ANDROID_HOME` to those installations, accept the Android SDK licences, and install the build components.

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;27.2.12479018" "cmake;3.22.1"
./gradlew :app:assembleDebug
```

The Windows wrapper is `gradlew.bat`. Android Studio can also open the repository root and build the `app` module. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk` and supports Android 10 and later.

Gradle downloads Google VR SDK 1.190.0 from the pinned upstream revision. The native JPEG encoder sources and third-party notices are included in the repository. The original Cardboard Camera APK is only needed for optional reference comparisons. [Google VR SDK release](https://github.com/googlevr/gvr-android-sdk/releases/tag/v1.190.0)

### Build without Gradle

The shell build runs on macOS or Linux with Bash, CMake, a C++ build tool, curl, and the Android components listed above.

```sh
./scripts/build-apk.sh
```

The script verifies the Google VR and Khronos OpenXR archives before using them and writes a signed debug APK to `build/cardboard-camera-debug.apk`. Set `ANDROID_NDK_HOME` if the NDK is installed separately from the Android SDK.

## Google Photos on devices without Play Services

**Cloud photos** uses Android’s Photo Picker when the Google Photos cloud provider and Play Services are available. Otherwise the page in `docs/google-photos` handles authorization and returns a short-lived token to the app. The app holds the token in memory, opens Google’s picker, and downloads the selected JPEG directly from Google after the user confirms the selection.

To configure the browser picker, publish `docs` over HTTPS, enable the Google Photos Picker API in a Google Cloud project, and create an OAuth Web application client with the site’s origin. Set the public client ID in `docs/google-photos/config.js`. For a fork, also update the page URL in `GooglePhotosPicker.java`. [Google Photos API setup](https://developers.google.com/photos/overview/configure-your-app)

## Optional capture checks

The `scripts`, `checks`, `replay`, and `reference` directories contain the capture replay and comparison tools. The scripts below also require Python 3 and FFmpeg. Use a Cardboard Camera photo with audio as the check fixture and supply your own copy of the original APK to build the ARMv7 reference harness.

```sh
./scripts/check-capture.sh /path/to/reference.vr.jpg
./scripts/build-apk.sh replay
./scripts/build-apk.sh reference /path/to/original-cardboard-camera.apk
```

Use `./scripts/make-replay-fixture.sh recording.zip` to generate a synthetic recording and `./scripts/replay-capture.sh recording.zip output.vr.jpg` to process a recording on the host.
