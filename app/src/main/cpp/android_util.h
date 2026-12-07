#pragma once
#include <string>
#include <utility>
#include <vector>

struct android_app;

// Intent extras of the launching intent for the given keys (any extra type, converted with toString()).
std::vector<std::pair<std::string, std::string>> read_intent_extras(android_app* app,
                                                                    const std::vector<std::string>& keys);

// getExternalFilesDir(null) (created if missing); empty on failure.
std::string external_files_dir(android_app* app);

// Calls a public "void name()" method of the activity (TeleopActivity). False if it failed.
bool call_activity_void(android_app* app, const char* name);

// Pointer ray on a panel: TeleopActivity.onPointer(int panel, float u, float v, boolean trigger, boolean interactive).
bool call_activity_pointer(android_app* app, int panel, float u, float v, bool trigger, bool interactive);
// TeleopActivity.onStats(float[] values)
bool call_activity_stats(android_app* app, const float* values, int count);
