cmake_minimum_required(VERSION 3.22)
project(SweepJpeg LANGUAGES CXX)

set(sjpeg_dir "${CMAKE_CURRENT_SOURCE_DIR}/third_party/sjpeg/src")
add_library(sweepjpeg SHARED
    SweepJpeg.cpp
    "${sjpeg_dir}/bit_writer.cc"
    "${sjpeg_dir}/colors_rgb.cc"
    "${sjpeg_dir}/enc.cc"
    "${sjpeg_dir}/fdct.cc"
    "${sjpeg_dir}/jpeg_tools.cc"
    "${sjpeg_dir}/score_7.cc"
    "${sjpeg_dir}/yuv_convert.cc")
target_include_directories(sweepjpeg PRIVATE "${sjpeg_dir}")
target_compile_features(sweepjpeg PRIVATE cxx_std_11)
set_target_properties(sweepjpeg PROPERTIES CXX_VISIBILITY_PRESET hidden)

if(ANDROID)
    target_link_options(sweepjpeg PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
    target_sources(sweepjpeg PRIVATE SweepGles.cpp)
    target_link_libraries(sweepjpeg PRIVATE EGL GLESv2)

    if(OPENXR_ANDROID_AAR_DIR)
        add_library(OpenXR::openxr_loader SHARED IMPORTED)
        set_target_properties(OpenXR::openxr_loader PROPERTIES
            IMPORTED_LOCATION "${OPENXR_ANDROID_AAR_DIR}/jni/${ANDROID_ABI}/libopenxr_loader.so"
            INTERFACE_INCLUDE_DIRECTORIES "${OPENXR_ANDROID_AAR_DIR}/prefab/modules/headers/include")
    else()
        find_package(OpenXR REQUIRED CONFIG)
    endif()
    add_library(panorama_openxr SHARED PanoramaOpenXr.cpp)
    target_compile_features(panorama_openxr PRIVATE cxx_std_17)
    target_link_options(panorama_openxr PRIVATE -Wl,-z,max-page-size=16384)
    set_target_properties(panorama_openxr PROPERTIES CXX_VISIBILITY_PRESET hidden)
    target_link_libraries(panorama_openxr PRIVATE OpenXR::openxr_loader EGL GLESv3 jnigraphics log)
else()
    find_package(JNI REQUIRED COMPONENTS JVM)
    target_include_directories(sweepjpeg PRIVATE ${JNI_INCLUDE_DIRS})
    if(SWEEP_EGL_LIBRARY AND SWEEP_GLES_LIBRARY AND SWEEP_GLES_HEADERS)
        target_sources(sweepjpeg PRIVATE SweepGles.cpp)
        target_include_directories(sweepjpeg PRIVATE "${SWEEP_GLES_HEADERS}")
        target_link_libraries(sweepjpeg PRIVATE "${SWEEP_EGL_LIBRARY}" "${SWEEP_GLES_LIBRARY}")
    endif()
endif()
