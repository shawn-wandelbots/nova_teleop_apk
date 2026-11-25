cmake_minimum_required(VERSION 3.22.1)
project(nova_teleop LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Khronos OpenXR loader + headers, from the openxr_loader_for_android AAR (prefab).
find_package(OpenXR REQUIRED CONFIG)

add_library(native_app_glue STATIC
    ${ANDROID_NDK}/sources/android/native_app_glue/android_native_app_glue.c)
target_include_directories(native_app_glue PUBLIC ${ANDROID_NDK}/sources/android/native_app_glue)

add_library(nova_teleop SHARED
    main.cpp
    android_util.cpp
    sender.cpp
    config.cpp
    wire.cpp)
target_compile_options(nova_teleop PRIVATE -Wall -Wextra -Wno-missing-field-initializers -Werror=return-type)
target_link_libraries(nova_teleop PRIVATE
    native_app_glue OpenXR::openxr_loader android log EGL GLESv3)
# NativeActivity looks this symbol up by name; keep it although nothing references it.
target_link_options(nova_teleop PRIVATE -u ANativeActivity_onCreate)
