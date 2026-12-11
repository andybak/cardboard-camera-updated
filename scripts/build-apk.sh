#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
sources_root="$root/app/src/main"
manifest="$sources_root/AndroidManifest.xml"
package_name=org.ixxyxr.sweepcamera
apk_name=cardboard-camera-debug.apk
min_sdk=29
target_sdk=36
original=''
if [[ "${1:-}" == reference ]]; then
    sources_root="$root/reference/src/main"
    manifest="$sources_root/AndroidManifest.xml"
    package_name=org.ixxyxr.sweepreference
    apk_name=sweep-reference-armv7.apk
    min_sdk=26
    target_sdk=28
    if [[ $# -gt 2 ]]; then
        echo "Usage: build-apk.sh [replay | reference [original-cardboard-camera.apk]]" >&2
        exit 1
    fi
    original="${2:-}"
    if [[ -z "$original" ]]; then
        shopt -s nullglob
        matches=("$root"/com.google.vr.cyclops_*.apk)
        if [[ ${#matches[@]} != 1 ]]; then
            echo "Pass the original Cardboard Camera APK as the second argument." >&2
            exit 1
        fi
        original="${matches[0]}"
    fi
elif [[ "${1:-}" == replay && $# -eq 1 ]]; then
    manifest="$root/replay/src/main/AndroidManifest.xml"
    package_name=org.ixxyxr.sweepreplay
    apk_name=sweep-replay-debug.apk
elif [[ $# -ne 0 ]]; then
    echo "Usage: build-apk.sh [replay | reference [original-cardboard-camera.apk]]" >&2
    exit 1
fi

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [[ -z "$sdk" || ! -f "$sdk/platforms/android-36/android.jar" ]]; then
    echo "Set ANDROID_HOME to an Android SDK containing platform 36." >&2
    exit 1
fi
toolchain="$sdk/build-tools/36.0.0"
if [[ ! -x "$toolchain/d8" || ! -x "$toolchain/apksigner" ]]; then
    echo "Install Android build-tools 36.0.0 in the selected SDK." >&2
    exit 1
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

platform="$sdk/platforms/android-36/android.jar"
link_options=(-I "$platform")
if [[ -d "$sources_root/assets" ]]; then
    link_options+=(-A "$sources_root/assets")
fi
out="$root/build"
mkdir -p "$out"
temporary=$(mktemp -d "$out/.build.XXXXXX")
trap 'rm -rf "$temporary"' EXIT
mkdir "$temporary/classes" "$temporary/dex"

sed "s/<manifest xmlns:/<manifest package=\"$package_name\" xmlns:/" \
    "$manifest" > "$temporary/AndroidManifest.xml"
classpath="$platform"
if [[ -z "$original" ]]; then
    gvr="$temporary/gvr"
    gvr_aar=$("$root/scripts/fetch-gvr-sdk.sh")
    mkdir "$gvr" "$temporary/resources"
    unzip -q "$gvr_aar" 'res/*' 'classes.jar' 'jni/*/libgvr.so' -d "$gvr"
    "$toolchain/aapt2" compile --dir "$gvr/res" -o "$gvr/resources.zip"
    link_options+=(-R "$gvr/resources.zip" --auto-add-overlay --java "$temporary/resources"
        --extra-packages com.google.vr.cardboard)
    classpath="$classpath:$gvr/classes.jar"
fi
"$toolchain/aapt2" link "${link_options[@]}" --manifest "$temporary/AndroidManifest.xml" \
    --min-sdk-version "$min_sdk" --target-sdk-version "$target_sdk" --version-code 1 --version-name 0.1.0 \
    -o "$temporary/unsigned.apk"

sources=()
while IFS= read -r -d '' source; do
    sources+=("$source")
done < <(find "$sources_root/java" -name '*.java' -print0)
if [[ -z "$original" ]]; then
    while IFS= read -r -d '' source; do
        sources+=("$source")
    done < <(find "$temporary/resources" -name '*.java' -print0)
fi
if [[ "${1:-}" == replay || "${1:-}" == reference ]]; then
    sources+=("$root/checks/android/org/ixxyxr/sweepcheck/ReplayMedia.java")
fi
if [[ "${1:-}" == replay ]]; then
    sources+=("$root/checks/ReplayPoses.java")
    while IFS= read -r -d '' source; do
        sources+=("$source")
    done < <(find "$root/replay/src/main/java" -name '*.java' -print0)
fi

javac --release 17 -encoding UTF-8 -cp "$classpath" -d "$temporary/classes" "${sources[@]}"
jar --create --file "$temporary/app.jar" -C "$temporary/classes" .
dex_inputs=("$temporary/app.jar")
if [[ -z "$original" ]]; then
    dex_inputs+=("$gvr/classes.jar")
fi
"$toolchain/d8" --release --lib "$platform" --min-api "$min_sdk" --output "$temporary/dex" "${dex_inputs[@]}"
(
    cd "$temporary/dex"
    zip -q "$temporary/unsigned.apk" classes*.dex
)
if [[ -n "$original" ]]; then
    lib='lib/armeabi-v7a/libcyclops.so'
    mkdir -p "$temporary/dex/lib/armeabi-v7a"
    unzip -p "$original" "$lib" > "$temporary/dex/$lib"
    (
        cd "$temporary/dex"
        zip -0q "$temporary/unsigned.apk" "$lib"
    )
else
    openxr="$temporary/openxr"
    mkdir "$openxr"
    openxr_aar=$("$root/scripts/fetch-openxr-sdk.sh")
    unzip -q "$openxr_aar" 'prefab/modules/headers/include/*' 'jni/*/libopenxr_loader.so' -d "$openxr"
    ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
    if [[ -z "$ndk" ]]; then
        for candidate in "$sdk"/ndk/* "$sdk/../NDK"; do
            if [[ -f "$candidate/build/cmake/android.toolchain.cmake" ]]; then
                ndk="$candidate"
            fi
        done
    fi
    if [[ ! -f "$ndk/build/cmake/android.toolchain.cmake" ]]; then
        echo "Set ANDROID_NDK_HOME to an installed Android NDK." >&2
        exit 1
    fi
    mkdir "$temporary/native"
    for abi in arm64-v8a armeabi-v7a x86_64 x86; do
        native_build="$temporary/native/$abi"
        if ! {
            cmake -S "$sources_root/cpp" -B "$native_build" -DCMAKE_BUILD_TYPE=Release \
                -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
                -DOPENXR_ANDROID_AAR_DIR="$openxr" \
                -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$min_sdk" -DANDROID_STL=c++_static \
                && cmake --build "$native_build" --parallel 4
        } > "$native_build.log" 2>&1; then
            cat "$native_build.log" >&2
            exit 1
        fi
        mkdir -p "$temporary/dex/lib/$abi"
        cp "$native_build/libsweepjpeg.so" "$temporary/dex/lib/$abi/libsweepjpeg.so"
        cp "$native_build/libpanorama_openxr.so" "$temporary/dex/lib/$abi/"
        cp "$openxr/jni/$abi/libopenxr_loader.so" "$temporary/dex/lib/$abi/"
        if [[ -f "$gvr/jni/$abi/libgvr.so" ]]; then
            cp "$gvr/jni/$abi/libgvr.so" "$temporary/dex/lib/$abi/libgvr.so"
        fi
    done
    (
        cd "$temporary/dex"
        zip -0qr "$temporary/unsigned.apk" lib
    )
fi
"$toolchain/zipalign" -P 16 4 "$temporary/unsigned.apk" "$temporary/aligned.apk"

key="$out/sweep-debug.keystore"
if [[ ! -f "$key" ]]; then
    keytool -genkeypair -keystore "$key" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname 'CN=Sweep Camera Development' -noprompt
fi
"$toolchain/apksigner" sign --ks "$key" --ks-pass pass:android \
    --ks-key-alias androiddebugkey --out "$temporary/$apk_name" "$temporary/aligned.apk"
"$toolchain/apksigner" verify "$temporary/$apk_name"
mv "$temporary/$apk_name" "$out/$apk_name"
echo "$out/$apk_name"
