#pragma once
// Logging: Android logcat tag "nova_teleop" at INFO or above; stderr on the host (tests).
#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "nova_teleop", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "nova_teleop", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "nova_teleop", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) (std::fprintf(stderr, "I nova_teleop: " __VA_ARGS__), std::fputc('\n', stderr))
#define LOGW(...) (std::fprintf(stderr, "W nova_teleop: " __VA_ARGS__), std::fputc('\n', stderr))
#define LOGE(...) (std::fprintf(stderr, "E nova_teleop: " __VA_ARGS__), std::fputc('\n', stderr))
#endif
