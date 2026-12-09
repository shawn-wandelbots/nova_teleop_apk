// Nova Teleop: OpenXR tracking front end (head, controllers, body) -> NTB1 UDP datagrams.
// The app is a sensor only. It renders nothing but a small head-locked status square over passthrough.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/native_activity.h>
#include <android/window.h>
#include <android_native_app_glue.h>
#include <jni.h>
#include <time.h>
#include <unistd.h>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#define XR_USE_TIMESPEC
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include <array>
#include <chrono>
#include <mutex>
#include "android_util.h"
#include "config.h"
#include "log.h"
#include "sender.h"
#include "wire.h"

namespace {

constexpr int kLeft = 0, kRight = 1;
const char* const kHandName[2] = {"left", "right"};

// Head-locked status square: centre in VIEW space (metres) and half edge length.
constexpr float kIndicatorPos[3] = {0.0f, -0.20f, -1.0f};
constexpr float kIndicatorHalf = 0.012f;
constexpr float kRayLength = 1.5f;      // m, a controller ray that hits no panel
// The eye buffers only carry a transparent clear and the square: half resolution is plenty.
constexpr float kRenderScale = 0.5f;

enum class Passthrough { Off, AlphaBlend, Fb };

// ---- In-headset panels -----------------------------------------------------------------------
// The Java side (TeleopActivity / PanelRenderer) draws each panel into a bitmap and hands the pixels
// over with nativeSetPanel(). This side shows them as OpenXR quad layers (head-locked, so they are
// readable in passthrough) and reports where the controller ray hits a panel (nativeSetPanel's
// geometry is the single source of truth for that). Nothing here ever sends anything to the robot.
constexpr int kMaxPanels = 8;
constexpr float kGripReleased = 0.15f;  // same limit as PanelLogic.GRIP_RELEASED

struct PanelSlot {
    bool visible = false;
    bool pointer = false;       // the ray may hit this panel
    bool dirty = false;
    int w = 0, h = 0;
    float x = 0, y = 0, z = -1.2f, width = 0.4f;   // centre in VIEW space, width in metres
    std::vector<uint8_t> px;    // RGBA, premultiplied, top row first
};
std::mutex g_panel_mu;
PanelSlot g_panels[kMaxPanels];

struct PanelSwap {
    XrSwapchain handle = XR_NULL_HANDLE;
    int w = 0, h = 0;
    std::vector<XrSwapchainImageOpenGLESKHR> images;
};

const char* state_name(XrSessionState s) {
    switch (s) {
        case XR_SESSION_STATE_IDLE: return "IDLE";
        case XR_SESSION_STATE_READY: return "READY";
        case XR_SESSION_STATE_SYNCHRONIZED: return "SYNCHRONIZED";
        case XR_SESSION_STATE_VISIBLE: return "VISIBLE";
        case XR_SESSION_STATE_FOCUSED: return "FOCUSED";
        case XR_SESSION_STATE_STOPPING: return "STOPPING";
        case XR_SESSION_STATE_LOSS_PENDING: return "LOSS_PENDING";
        case XR_SESSION_STATE_EXITING: return "EXITING";
        default: return "UNKNOWN";
    }
}

const char* blend_name(XrEnvironmentBlendMode m) {
    switch (m) {
        case XR_ENVIRONMENT_BLEND_MODE_OPAQUE: return "OPAQUE";
        case XR_ENVIRONMENT_BLEND_MODE_ADDITIVE: return "ADDITIVE";
        case XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND: return "ALPHA_BLEND";
        default: return "?";
    }
}

const char* space_name(XrReferenceSpaceType t) {
    switch (t) {
        case XR_REFERENCE_SPACE_TYPE_VIEW: return "VIEW";
        case XR_REFERENCE_SPACE_TYPE_LOCAL: return "LOCAL";
        case XR_REFERENCE_SPACE_TYPE_STAGE: return "STAGE";
        case XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT: return "LOCAL_FLOOR";
        default: return "other";
    }
}

struct EyeSwapchain {
    XrSwapchain handle = XR_NULL_HANDLE;
    int32_t width = 0, height = 0;
    std::vector<XrSwapchainImageOpenGLESKHR> images;
};

struct HandSample {
    bool pose_ok = false;     // grip pose valid and tracked
    bool inputs_ok = false;   // every analogue/digital input wired into the datagram is active
    bool menu = false;        // logged only: NTB1 has no field for it
    ntb::Pose pose;
    ntb::Controller in;
};

class App {
   public:
    explicit App(android_app* app) : app_(app) {}
    void run();

    bool resumed = false;

   private:
    // --- setup ---
    void load_config();
    bool init_xr();
    bool init_egl();
    bool create_session();
    bool create_spaces();
    bool create_actions();
    bool create_swapchains();
    bool create_fb_passthrough();
    void try_create_body_tracker();
    void start_sender();
    void shutdown();

    // --- per frame ---
    void poll_xr_events();
    void handle_state(XrSessionState s);
    void frame();
    void sample(XrTime display_time);
    void sample_hand(int h, XrTime t, HandSample* out);
    bool sample_body(XrTime t, ntb::Frame* f);
    bool render_eyes(XrTime display_time, XrCompositionLayerProjectionView views_out[2]);
    int render_panels(XrCompositionLayerQuad out[kMaxPanels]);
    void update_pointer(XrTime t);
    void report_stats();
    void log_profiles();
    void log_stats();
    void update_gate();
    void indicator_color(float rgba[4]);

    // Latches the error state: sending stops and the indicator turns red until the app is restarted.
    void fatal(const char* what, XrResult r);
    bool ok(XrResult r, const char* what) {
        if (XR_FAILED(r)) {
            fatal(what, r);
            return false;
        }
        return true;
    }
    bool has_ext(const char* name) const {
        return std::find(enabled_exts_.begin(), enabled_exts_.end(), std::string(name)) != enabled_exts_.end();
    }
    XrPath path(const char* s) {
        XrPath p = XR_NULL_PATH;
        xrStringToPath(instance_, s, &p);
        return p;
    }

    android_app* app_;
    Config cfg_;
    bool cfg_ok_ = true;
    Sender sender_;

    // EGL
    EGLDisplay egl_display_ = EGL_NO_DISPLAY;
    EGLConfig egl_config_ = nullptr;
    EGLContext egl_context_ = EGL_NO_CONTEXT;
    EGLSurface egl_surface_ = EGL_NO_SURFACE;
    GLuint fbo_ = 0;

    // OpenXR
    std::vector<std::string> enabled_exts_;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId system_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSessionState state_ = XR_SESSION_STATE_UNKNOWN;
    bool session_running_ = false;
    bool exit_requested_ = false;
    bool fatal_ = false;
    XrSpace base_space_ = XR_NULL_HANDLE;
    XrSpace view_space_ = XR_NULL_HANDLE;
    XrReferenceSpaceType base_type_ = XR_REFERENCE_SPACE_TYPE_LOCAL;
    XrEnvironmentBlendMode blend_ = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    Passthrough passthrough_ = Passthrough::Off;
    bool alpha_blend_available_ = false;
    EyeSwapchain eyes_[2];
    int64_t swap_format_ = GL_RGBA8;
    PanelSwap panel_sc_[kMaxPanels];
    XrAction a_aim_pose_ = XR_NULL_HANDLE;
    XrSpace aim_space_[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    HandSample last_hand_[2];
    int ptr_panel_ = -2;
    int ptr_hand_ = -1;
    float ptr_u_ = -1, ptr_v_ = -1;
    bool ptr_trigger_ = false, ptr_interactive_ = true;
    // Visible controller rays (VIEW space), drawn into the eye layer so the panel buttons can be found.
    bool ray_on_[2] = {false, false};
    bool ray_hit_[2] = {false, false};
    float ray_a_[2][3] = {}, ray_b_[2][3] = {};
    GLuint ray_prog_ = 0;
    GLint ray_pos_loc_ = -1, ray_col_loc_ = -1;
    void init_ray_gl();
    void draw_rays(const XrView& view, int width, int height);
    uint64_t stats_ns_ = 0;
    uint64_t frames_total_ = 0;
    uint64_t fps_t_ns_ = 0;
    uint32_t fps_frames_ = 0;
    float fps_ = 0.f;

   public:
    bool request_robot(const std::string& ip, int port, std::string* err) { return sender_.retarget(ip, port, err); }
    void request_reopen() { sender_.request_reopen(); }
    int64_t swap_format() const { return swap_format_; }
   private:

    // XR_FB_passthrough
    XrPassthroughFB fb_passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB fb_layer_ = XR_NULL_HANDLE;
    PFN_xrCreatePassthroughFB xrCreatePassthroughFB_ = nullptr;
    PFN_xrDestroyPassthroughFB xrDestroyPassthroughFB_ = nullptr;
    PFN_xrPassthroughStartFB xrPassthroughStartFB_ = nullptr;
    PFN_xrCreatePassthroughLayerFB xrCreatePassthroughLayerFB_ = nullptr;
    PFN_xrDestroyPassthroughLayerFB xrDestroyPassthroughLayerFB_ = nullptr;
    PFN_xrPassthroughLayerResumeFB xrPassthroughLayerResumeFB_ = nullptr;

    // XR_BD_body_tracking
    bool body_ext_ = false;
    bool body_supported_ = false;
    XrBodyTrackerBD body_tracker_ = XR_NULL_HANDLE;
    uint64_t body_last_attempt_ns_ = 0;
    XrResult body_last_create_result_ = XR_SUCCESS;
    XrResult body_last_locate_result_ = XR_SUCCESS;
    // Frozen-body watch: the runtime sometimes keeps returning one old pose (seen after the
    // headset slept). A living body never repeats bit-identical joints for a whole second.
    XrPosef body_prev_[XR_BODY_JOINT_COUNT_BD] = {};
    uint32_t body_same_count_ = 0;
    uint32_t body_restarts_ = 0;
    PFN_xrCreateBodyTrackerBD xrCreateBodyTrackerBD_ = nullptr;
    PFN_xrDestroyBodyTrackerBD xrDestroyBodyTrackerBD_ = nullptr;
    PFN_xrLocateBodyJointsBD xrLocateBodyJointsBD_ = nullptr;

    PFN_xrConvertTimespecTimeToTimeKHR xrConvertTimespecTimeToTimeKHR_ = nullptr;

    // XR_EXT_user_presence: -1 unknown (no event yet / unsupported), 0 not worn, 1 worn
    int presence_ = -1;

    // Actions
    XrActionSet action_set_ = XR_NULL_HANDLE;
    XrPath hand_path_[2] = {XR_NULL_PATH, XR_NULL_PATH};
    XrSpace grip_space_[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
    XrAction a_grip_pose_ = XR_NULL_HANDLE, a_trigger_ = XR_NULL_HANDLE, a_squeeze_ = XR_NULL_HANDLE,
             a_stick_ = XR_NULL_HANDLE, a_stick_click_ = XR_NULL_HANDLE, a_key_one_ = XR_NULL_HANDLE,
             a_key_two_ = XR_NULL_HANDLE, a_menu_ = XR_NULL_HANDLE;

    // Statistics for the once-per-second log line
    uint64_t stat_t_ns_ = 0;
    uint64_t stat_sent_ = 0;
    uint32_t stat_frames_ = 0, stat_head_ = 0, stat_hand_[2] = {0, 0}, stat_body_ = 0, stat_body_all_tracked_ = 0,
             stat_body_invalid_joints_ = 0;
    bool last_menu_[2] = {false, false};
    std::chrono::steady_clock::time_point menu_down_since_{};
    int input_logged_[4] = {-1, -1, -1, -1};   // trigger/grip, in steps of 0.05, as last logged
    bool menu_hold_fired_ = false;
};

void App::fatal(const char* what, XrResult r) {
    char buf[XR_MAX_RESULT_STRING_SIZE] = "?";
    if (instance_ != XR_NULL_HANDLE) xrResultToString(instance_, r, buf);
    if (!fatal_) LOGE("ERROR: %s failed: %s (%d) -> sending stopped until the app is restarted", what, buf, (int)r);
    fatal_ = true;
    sender_.set_enabled(false);
}

// ---------------------------------------------------------------------------------------------
// Configuration, lowest to highest precedence:
//   built-in defaults
//   < <internal files dir>/nova_teleop_settings.conf   (written by the setup screen, TeleopSettings.java)
//   < <external files dir>/nova_teleop.conf            (pushed with adb)
//   < intent extras                                    (setup screen "Start teleop", or adb am start)
// ---------------------------------------------------------------------------------------------
void App::load_config() {
    std::vector<std::string> errors;
    if (app_->activity->internalDataPath) {
        const std::string stored = std::string(app_->activity->internalDataPath) + "/nova_teleop_settings.conf";
        std::ifstream in(stored);
        if (in) {
            std::stringstream ss;
            ss << in.rdbuf();
            std::vector<std::string> stored_errors;
            config_parse_text(cfg_, ss.str(), &stored_errors);
            for (const auto& e : stored_errors) errors.push_back("stored settings: " + e);
            LOGI("config: read stored settings %s", stored.c_str());
        } else {
            LOGI("config: no stored settings at %s", stored.c_str());
        }
    }
    std::string dir = external_files_dir(app_);
    std::string file = dir.empty() ? "" : dir + "/nova_teleop.conf";
    if (!file.empty()) {
        std::ifstream in(file);
        if (in) {
            std::stringstream ss;
            ss << in.rdbuf();
            config_parse_text(cfg_, ss.str(), &errors);
            LOGI("config: read %s", file.c_str());
        } else {
            LOGI("config: no adb config file at %s", file.c_str());
        }
    } else {
        LOGW("config: external files dir unavailable");
    }
    const std::vector<std::string> keys = {"robot_ip", "robot_port", "rate_hz", "passthrough",
                                           "keep_running_unworn", "stale_ms", "pose_time", "body_require_tracked",
                                           "reference_space"};
    for (const auto& kv : read_intent_extras(app_, keys)) {
        std::string err;
        if (config_set(cfg_, kv.first, kv.second, &err)) {
            LOGI("config: intent extra %s=%s", kv.first.c_str(), kv.second.c_str());
        } else {
            errors.push_back("intent extra: " + err);
        }
    }
    std::string err;
    if (!config_validate(cfg_, &err)) errors.push_back(err);
    for (const auto& e : errors) LOGE("config error: %s", e.c_str());
    // Any config error means "do not send": a half-understood configuration must not reach the robot.
    cfg_ok_ = errors.empty();
    LOGI("config: %s%s", config_describe(cfg_).c_str(), cfg_ok_ ? "" : "  [INVALID -> not sending]");
}

// ---------------------------------------------------------------------------------------------
// EGL / GLES
// ---------------------------------------------------------------------------------------------
bool App::init_egl() {
    egl_display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (egl_display_ == EGL_NO_DISPLAY || !eglInitialize(egl_display_, nullptr, nullptr)) {
        LOGE("eglInitialize failed");
        return false;
    }
    const EGLint cfg_attribs[] = {EGL_RENDERABLE_TYPE, 0x0040 /* EGL_OPENGL_ES3_BIT */, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                                  EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                                  EGL_DEPTH_SIZE, 0, EGL_NONE};
    EGLint n = 0;
    if (!eglChooseConfig(egl_display_, cfg_attribs, &egl_config_, 1, &n) || n < 1) {
        LOGE("eglChooseConfig failed");
        return false;
    }
    const EGLint ctx_attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    egl_context_ = eglCreateContext(egl_display_, egl_config_, EGL_NO_CONTEXT, ctx_attribs);
    const EGLint pb_attribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    egl_surface_ = eglCreatePbufferSurface(egl_display_, egl_config_, pb_attribs);
    if (egl_context_ == EGL_NO_CONTEXT || egl_surface_ == EGL_NO_SURFACE ||
        !eglMakeCurrent(egl_display_, egl_surface_, egl_surface_, egl_context_)) {
        LOGE("EGL context creation failed (0x%x)", eglGetError());
        return false;
    }
    glGenFramebuffers(1, &fbo_);
    init_ray_gl();
    LOGI("GL: %s / %s", (const char*)glGetString(GL_VERSION), (const char*)glGetString(GL_RENDERER));
    return true;
}

// ---------------------------------------------------------------------------------------------
// OpenXR instance / system
// ---------------------------------------------------------------------------------------------
bool App::init_xr() {
    // Loader initialisation (Android): must happen before any other OpenXR call.
    PFN_xrInitializeLoaderKHR init_loader = nullptr;
    if (XR_FAILED(xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction*)&init_loader)) ||
        !init_loader) {
        LOGE("xrInitializeLoaderKHR not found");
        return false;
    }
    XrLoaderInitInfoAndroidKHR li{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
    li.applicationVM = app_->activity->vm;
    li.applicationContext = app_->activity->clazz;
    XrResult r = init_loader((const XrLoaderInitInfoBaseHeaderKHR*)&li);
    if (XR_FAILED(r)) {
        LOGE("xrInitializeLoaderKHR failed (%d): no OpenXR runtime?", (int)r);
        return false;
    }

    uint32_t n = 0;
    xrEnumerateInstanceExtensionProperties(nullptr, 0, &n, nullptr);
    std::vector<XrExtensionProperties> props(n, {XR_TYPE_EXTENSION_PROPERTIES});
    if (XR_FAILED(xrEnumerateInstanceExtensionProperties(nullptr, n, &n, props.data()))) {
        LOGE("xrEnumerateInstanceExtensionProperties failed");
        return false;
    }
    LOGI("runtime offers %u extensions:", n);
    for (const auto& p : props) LOGI("  ext %s v%u", p.extensionName, p.extensionVersion);
    auto offered = [&](const char* name) {
        for (const auto& p : props)
            if (strcmp(p.extensionName, name) == 0) return true;
        return false;
    };

    for (const char* req : {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME}) {
        if (!offered(req)) {
            LOGE("required extension missing: %s", req);
            return false;
        }
        enabled_exts_.push_back(req);
    }
    std::vector<const char*> optional = {XR_EXT_LOCAL_FLOOR_EXTENSION_NAME,
                                         XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME,
                                         XR_BD_ULTRA_CONTROLLER_INTERACTION_EXTENSION_NAME,
                                         XR_BD_BODY_TRACKING_EXTENSION_NAME,
                                         XR_EXT_USER_PRESENCE_EXTENSION_NAME,
                                         XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME};
    // XR_FB_passthrough is only enabled when it may be used, so that "alpha_blend" is a clean comparison.
    if (cfg_.passthrough == "fb" || cfg_.passthrough == "auto") optional.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
    for (const char* opt : optional) {
        if (offered(opt)) {
            enabled_exts_.push_back(opt);
        } else {
            LOGI("optional extension not offered: %s", opt);
        }
    }
    std::vector<const char*> ext_ptrs;
    for (const auto& e : enabled_exts_) {
        ext_ptrs.push_back(e.c_str());
        LOGI("enabling %s", e.c_str());
    }

    XrInstanceCreateInfoAndroidKHR android_info{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    android_info.applicationVM = app_->activity->vm;
    android_info.applicationActivity = app_->activity->clazz;
    XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO};
    ci.next = &android_info;
    strncpy(ci.applicationInfo.applicationName, "Nova Teleop", XR_MAX_APPLICATION_NAME_SIZE - 1);
    ci.applicationInfo.applicationVersion = 1;
    strncpy(ci.applicationInfo.engineName, "none", XR_MAX_ENGINE_NAME_SIZE - 1);
    ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
    ci.enabledExtensionCount = (uint32_t)ext_ptrs.size();
    ci.enabledExtensionNames = ext_ptrs.data();
    r = xrCreateInstance(&ci, &instance_);
    if (XR_FAILED(r)) {
        LOGE("xrCreateInstance failed (%d)", (int)r);
        return false;
    }

    XrInstanceProperties ip{XR_TYPE_INSTANCE_PROPERTIES};
    if (!ok(xrGetInstanceProperties(instance_, &ip), "xrGetInstanceProperties")) return false;
    LOGI("runtime: %s, version %u.%u.%u", ip.runtimeName, XR_VERSION_MAJOR(ip.runtimeVersion),
         XR_VERSION_MINOR(ip.runtimeVersion), XR_VERSION_PATCH(ip.runtimeVersion));

    XrSystemGetInfo sgi{XR_TYPE_SYSTEM_GET_INFO};
    sgi.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    if (!ok(xrGetSystem(instance_, &sgi, &system_), "xrGetSystem")) return false;

    body_ext_ = has_ext(XR_BD_BODY_TRACKING_EXTENSION_NAME);
    XrSystemProperties sp{XR_TYPE_SYSTEM_PROPERTIES};
    XrSystemBodyTrackingPropertiesBD body_props{XR_TYPE_SYSTEM_BODY_TRACKING_PROPERTIES_BD};
    XrSystemUserPresencePropertiesEXT presence_props{XR_TYPE_SYSTEM_USER_PRESENCE_PROPERTIES_EXT};
    XrSystemPassthroughProperties2FB pt_props{XR_TYPE_SYSTEM_PASSTHROUGH_PROPERTIES2_FB};
    // Chain only the structs whose extension is enabled (unknown structs must not be passed).
    void* chain = nullptr;
    if (body_ext_) {
        body_props.next = chain;
        chain = &body_props;
    }
    if (has_ext(XR_EXT_USER_PRESENCE_EXTENSION_NAME)) {
        presence_props.next = chain;
        chain = &presence_props;
    }
    if (has_ext(XR_FB_PASSTHROUGH_EXTENSION_NAME)) {
        pt_props.next = chain;
        chain = &pt_props;
    }
    sp.next = chain;
    if (!ok(xrGetSystemProperties(instance_, system_, &sp), "xrGetSystemProperties")) return false;
    LOGI("system: %s (vendor 0x%x), orientation tracking %d, position tracking %d", sp.systemName, sp.vendorId,
         (int)sp.trackingProperties.orientationTracking, (int)sp.trackingProperties.positionTracking);
    body_supported_ = body_ext_ && body_props.supportsBodyTracking == XR_TRUE;
    LOGI("body tracking: extension XR_BD_body_tracking %s, system supportsBodyTracking=%s",
         body_ext_ ? "ENABLED" : "NOT offered by this runtime", body_ext_ ? (body_supported_ ? "true" : "false") : "n/a");
    if (has_ext(XR_EXT_USER_PRESENCE_EXTENSION_NAME)) {
        LOGI("user presence: extension enabled, supportsUserPresence=%d", (int)presence_props.supportsUserPresence);
    } else {
        LOGI("user presence: XR_EXT_user_presence not offered (presence will stay 'unknown')");
    }
    if (has_ext(XR_FB_PASSTHROUGH_EXTENSION_NAME)) LOGI("XR_FB_passthrough capabilities: 0x%x", (unsigned)pt_props.capabilities);

    uint32_t bn = 0;
    xrEnumerateEnvironmentBlendModes(instance_, system_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &bn, nullptr);
    std::vector<XrEnvironmentBlendMode> modes(bn);
    if (!ok(xrEnumerateEnvironmentBlendModes(instance_, system_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, bn, &bn,
                                             modes.data()),
            "xrEnumerateEnvironmentBlendModes"))
        return false;
    std::string ms;
    for (auto m : modes) {
        ms += std::string(blend_name(m)) + " ";
        if (m == XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND) alpha_blend_available_ = true;
    }
    LOGI("environment blend modes: %s", ms.c_str());

    // Resolve the passthrough mode.
    const bool fb_ok = has_ext(XR_FB_PASSTHROUGH_EXTENSION_NAME);
    std::string want = cfg_.passthrough;
    if (want == "auto") want = alpha_blend_available_ ? "alpha_blend" : (fb_ok ? "fb" : "off");
    if (want == "alpha_blend" && !alpha_blend_available_) {
        LOGW("passthrough=alpha_blend requested but ALPHA_BLEND is not offered; falling back");
        want = fb_ok ? "fb" : "off";
    }
    if (want == "fb" && !fb_ok) {
        LOGW("passthrough=fb requested but XR_FB_passthrough is not offered; falling back");
        want = alpha_blend_available_ ? "alpha_blend" : "off";
    }
    passthrough_ = want == "alpha_blend" ? Passthrough::AlphaBlend : (want == "fb" ? Passthrough::Fb : Passthrough::Off);
    blend_ = passthrough_ == Passthrough::AlphaBlend ? XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND
                                                     : XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    LOGI("passthrough: configured '%s' -> using '%s' (environment blend mode %s)", cfg_.passthrough.c_str(), want.c_str(),
         blend_name(blend_));
    if (passthrough_ == Passthrough::Off) LOGW("passthrough is OFF: the operator will see black");

#define LOAD_FN(name) xrGetInstanceProcAddr(instance_, #name, (PFN_xrVoidFunction*)&name##_)
    if (fb_ok) {
        LOAD_FN(xrCreatePassthroughFB);
        LOAD_FN(xrDestroyPassthroughFB);
        LOAD_FN(xrPassthroughStartFB);
        LOAD_FN(xrCreatePassthroughLayerFB);
        LOAD_FN(xrDestroyPassthroughLayerFB);
        LOAD_FN(xrPassthroughLayerResumeFB);
    }
    if (body_ext_) {
        LOAD_FN(xrCreateBodyTrackerBD);
        LOAD_FN(xrDestroyBodyTrackerBD);
        LOAD_FN(xrLocateBodyJointsBD);
        if (!xrCreateBodyTrackerBD_ || !xrDestroyBodyTrackerBD_ || !xrLocateBodyJointsBD_) {
            LOGW("XR_BD_body_tracking enabled but its functions could not be loaded; body tracking disabled");
            body_ext_ = body_supported_ = false;
        }
    }
    if (has_ext(XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME)) LOAD_FN(xrConvertTimespecTimeToTimeKHR);
#undef LOAD_FN
    return true;
}

bool App::create_session() {
    PFN_xrGetOpenGLESGraphicsRequirementsKHR get_req = nullptr;
    xrGetInstanceProcAddr(instance_, "xrGetOpenGLESGraphicsRequirementsKHR", (PFN_xrVoidFunction*)&get_req);
    XrGraphicsRequirementsOpenGLESKHR req{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    if (!get_req || !ok(get_req(instance_, system_, &req), "xrGetOpenGLESGraphicsRequirementsKHR")) return false;

    XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    binding.display = egl_display_;
    binding.config = egl_config_;
    binding.context = egl_context_;
    XrSessionCreateInfo sci{XR_TYPE_SESSION_CREATE_INFO};
    sci.next = &binding;
    sci.systemId = system_;
    return ok(xrCreateSession(instance_, &sci, &session_), "xrCreateSession");
}

bool App::create_spaces() {
    uint32_t n = 0;
    xrEnumerateReferenceSpaces(session_, 0, &n, nullptr);
    std::vector<XrReferenceSpaceType> types(n);
    if (!ok(xrEnumerateReferenceSpaces(session_, n, &n, types.data()), "xrEnumerateReferenceSpaces")) return false;
    std::string ts;
    for (auto t : types) ts += std::string(space_name(t)) + " ";
    LOGI("reference spaces offered: %s", ts.c_str());
    auto offered = [&](XrReferenceSpaceType t) { return std::find(types.begin(), types.end(), t) != types.end(); };

    // Preference: LOCAL_FLOOR (y = 0 on the floor, origin under the head at recentre) > STAGE > LOCAL.
    std::vector<XrReferenceSpaceType> order;
    if (cfg_.reference_space == "local") order.push_back(XR_REFERENCE_SPACE_TYPE_LOCAL);
    if (cfg_.reference_space == "stage") order.push_back(XR_REFERENCE_SPACE_TYPE_STAGE);
    if (has_ext(XR_EXT_LOCAL_FLOOR_EXTENSION_NAME)) order.push_back(XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT);
    order.push_back(XR_REFERENCE_SPACE_TYPE_STAGE);
    order.push_back(XR_REFERENCE_SPACE_TYPE_LOCAL);
    XrReferenceSpaceCreateInfo rci{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    rci.poseInReferenceSpace.orientation.w = 1.0f;
    for (auto t : order) {
        if (!offered(t)) continue;
        rci.referenceSpaceType = t;
        XrResult r = xrCreateReferenceSpace(session_, &rci, &base_space_);
        if (XR_SUCCEEDED(r)) {
            base_type_ = t;
            break;
        }
        LOGW("xrCreateReferenceSpace(%s) failed (%d), trying the next one", space_name(t), (int)r);
    }
    if (base_space_ == XR_NULL_HANDLE) {
        fatal("xrCreateReferenceSpace(base)", XR_ERROR_REFERENCE_SPACE_UNSUPPORTED);
        return false;
    }
    if ((cfg_.reference_space == "local" && base_type_ != XR_REFERENCE_SPACE_TYPE_LOCAL) ||
        (cfg_.reference_space == "stage" && base_type_ != XR_REFERENCE_SPACE_TYPE_STAGE) ||
        (cfg_.reference_space == "local_floor" && base_type_ != XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR_EXT))
        LOGW("configured reference space '%s' is not available, using %s instead", cfg_.reference_space.c_str(),
             space_name(base_type_));
    LOGI("reference space for all poses: %s (configured '%s'; right-handed, +X right, +Y up, -Z forward, metres)",
         space_name(base_type_), cfg_.reference_space.c_str());
    rci.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
    return ok(xrCreateReferenceSpace(session_, &rci, &view_space_), "xrCreateReferenceSpace(VIEW)");
}

bool App::create_actions() {
    XrActionSetCreateInfo asi{XR_TYPE_ACTION_SET_CREATE_INFO};
    strcpy(asi.actionSetName, "teleop");
    strcpy(asi.localizedActionSetName, "Teleop");
    if (!ok(xrCreateActionSet(instance_, &asi, &action_set_), "xrCreateActionSet")) return false;
    hand_path_[kLeft] = path("/user/hand/left");
    hand_path_[kRight] = path("/user/hand/right");

    auto make = [&](XrActionType type, const char* name, const char* localized, XrAction* out) {
        XrActionCreateInfo aci{XR_TYPE_ACTION_CREATE_INFO};
        aci.actionType = type;
        strcpy(aci.actionName, name);
        strcpy(aci.localizedActionName, localized);
        aci.countSubactionPaths = 2;
        aci.subactionPaths = hand_path_;
        return ok(xrCreateAction(action_set_, &aci, out), name);
    };
    if (!make(XR_ACTION_TYPE_POSE_INPUT, "grip_pose", "Grip pose", &a_grip_pose_) ||
        !make(XR_ACTION_TYPE_POSE_INPUT, "aim_pose", "Aim pose", &a_aim_pose_) ||
        !make(XR_ACTION_TYPE_FLOAT_INPUT, "trigger", "Trigger", &a_trigger_) ||
        !make(XR_ACTION_TYPE_FLOAT_INPUT, "squeeze", "Squeeze", &a_squeeze_) ||
        !make(XR_ACTION_TYPE_VECTOR2F_INPUT, "thumbstick", "Thumbstick", &a_stick_) ||
        !make(XR_ACTION_TYPE_BOOLEAN_INPUT, "thumbstick_click", "Thumbstick click", &a_stick_click_) ||
        !make(XR_ACTION_TYPE_BOOLEAN_INPUT, "key_one", "A / X", &a_key_one_) ||
        !make(XR_ACTION_TYPE_BOOLEAN_INPUT, "key_two", "B / Y", &a_key_two_) ||
        !make(XR_ACTION_TYPE_BOOLEAN_INPUT, "menu", "Menu", &a_menu_))
        return false;

    struct B {
        XrAction action;
        const char* path;
    };
    auto suggest = [&](const char* profile, const std::vector<B>& list) {
        std::vector<XrActionSuggestedBinding> b;
        for (const auto& e : list) b.push_back({e.action, path(e.path)});
        XrInteractionProfileSuggestedBinding s{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        s.interactionProfile = path(profile);
        s.suggestedBindings = b.data();
        s.countSuggestedBindings = (uint32_t)b.size();
        XrResult r = xrSuggestInteractionProfileBindings(instance_, &s);
        // A rejected profile is not an error for the app: another profile can still bind.
        LOGI("suggested bindings for %s: %s (%d)", profile, XR_SUCCEEDED(r) ? "accepted" : "REJECTED", (int)r);
    };

    // Full set shared by the PICO 4 / PICO 4 Ultra / Touch-style profiles.
    auto touch_style = [&](bool menu_right) {
        std::vector<B> v = {
            {a_grip_pose_, "/user/hand/left/input/grip/pose"},
            {a_grip_pose_, "/user/hand/right/input/grip/pose"},
            {a_aim_pose_, "/user/hand/left/input/aim/pose"},
            {a_aim_pose_, "/user/hand/right/input/aim/pose"},
            {a_trigger_, "/user/hand/left/input/trigger/value"},
            {a_trigger_, "/user/hand/right/input/trigger/value"},
            {a_squeeze_, "/user/hand/left/input/squeeze/value"},
            {a_squeeze_, "/user/hand/right/input/squeeze/value"},
            {a_stick_, "/user/hand/left/input/thumbstick"},
            {a_stick_, "/user/hand/right/input/thumbstick"},
            {a_stick_click_, "/user/hand/left/input/thumbstick/click"},
            {a_stick_click_, "/user/hand/right/input/thumbstick/click"},
            {a_key_one_, "/user/hand/left/input/x/click"},
            {a_key_one_, "/user/hand/right/input/a/click"},
            {a_key_two_, "/user/hand/left/input/y/click"},
            {a_key_two_, "/user/hand/right/input/b/click"},
            {a_menu_, "/user/hand/left/input/menu/click"},
        };
        if (menu_right) v.push_back({a_menu_, "/user/hand/right/input/menu/click"});
        return v;
    };
    if (has_ext(XR_BD_ULTRA_CONTROLLER_INTERACTION_EXTENSION_NAME))
        suggest("/interaction_profiles/bytedance/pico_ultra_controller_bd", touch_style(false));
    if (has_ext(XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME)) {
        suggest("/interaction_profiles/bytedance/pico4_controller", touch_style(false));
        suggest("/interaction_profiles/bytedance/pico_neo3_controller", touch_style(true));
    }
    suggest("/interaction_profiles/oculus/touch_controller", touch_style(false));
    // Fallback: pose and menu only. It has no analogue inputs, so controller flags stay clear with it.
    suggest("/interaction_profiles/khr/simple_controller", {{a_grip_pose_, "/user/hand/left/input/grip/pose"},
                                                            {a_grip_pose_, "/user/hand/right/input/grip/pose"},
                                                            {a_aim_pose_, "/user/hand/left/input/aim/pose"},
                                                            {a_aim_pose_, "/user/hand/right/input/aim/pose"},
                                                            {a_menu_, "/user/hand/left/input/menu/click"},
                                                            {a_menu_, "/user/hand/right/input/menu/click"}});

    for (int h = 0; h < 2; ++h) {
        XrActionSpaceCreateInfo sci{XR_TYPE_ACTION_SPACE_CREATE_INFO};
        sci.action = a_grip_pose_;
        sci.subactionPath = hand_path_[h];
        sci.poseInActionSpace.orientation.w = 1.0f;
        if (!ok(xrCreateActionSpace(session_, &sci, &grip_space_[h]), "xrCreateActionSpace")) return false;
        sci.action = a_aim_pose_;
        if (!ok(xrCreateActionSpace(session_, &sci, &aim_space_[h]), "xrCreateActionSpace(aim)")) return false;
    }
    XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attach.countActionSets = 1;
    attach.actionSets = &action_set_;
    return ok(xrAttachSessionActionSets(session_, &attach), "xrAttachSessionActionSets");
}

bool App::create_swapchains() {
    uint32_t vn = 0;
    xrEnumerateViewConfigurationViews(instance_, system_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, 0, &vn, nullptr);
    std::vector<XrViewConfigurationView> vcv(vn, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
    if (!ok(xrEnumerateViewConfigurationViews(instance_, system_, XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO, vn, &vn,
                                              vcv.data()),
            "xrEnumerateViewConfigurationViews"))
        return false;
    if (vn != 2) {
        LOGE("expected 2 views, runtime reports %u", vn);
        fatal("view count", XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED);
        return false;
    }
    uint32_t fn = 0;
    xrEnumerateSwapchainFormats(session_, 0, &fn, nullptr);
    std::vector<int64_t> formats(fn);
    if (!ok(xrEnumerateSwapchainFormats(session_, fn, &fn, formats.data()), "xrEnumerateSwapchainFormats")) return false;
    int64_t format = fn ? formats[0] : GL_RGBA8;
    for (int64_t want : {(int64_t)GL_SRGB8_ALPHA8, (int64_t)GL_RGBA8}) {  // an alpha channel is required
        if (std::find(formats.begin(), formats.end(), want) != formats.end()) {
            format = want;
            break;
        }
    }
    for (int e = 0; e < 2; ++e) {
        XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        sci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
        sci.format = format;
        sci.sampleCount = 1;
        sci.width = std::max(64u, (uint32_t)(vcv[e].recommendedImageRectWidth * kRenderScale));
        sci.height = std::max(64u, (uint32_t)(vcv[e].recommendedImageRectHeight * kRenderScale));
        sci.faceCount = 1;
        sci.arraySize = 1;
        sci.mipCount = 1;
        if (!ok(xrCreateSwapchain(session_, &sci, &eyes_[e].handle), "xrCreateSwapchain")) return false;
        eyes_[e].width = (int32_t)sci.width;
        eyes_[e].height = (int32_t)sci.height;
        uint32_t in = 0;
        xrEnumerateSwapchainImages(eyes_[e].handle, 0, &in, nullptr);
        eyes_[e].images.assign(in, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        if (!ok(xrEnumerateSwapchainImages(eyes_[e].handle, in, &in,
                                           (XrSwapchainImageBaseHeader*)eyes_[e].images.data()),
                "xrEnumerateSwapchainImages"))
            return false;
    }
    swap_format_ = format;
    LOGI("swapchains: 2 x %dx%d, GL format 0x%llx (recommended %ux%u, scale %.2f)", eyes_[0].width, eyes_[0].height,
         (long long)format, vcv[0].recommendedImageRectWidth, vcv[0].recommendedImageRectHeight, kRenderScale);
    return true;
}

// XR_FB_passthrough: a full-screen reconstruction layer submitted underneath the projection layer.
// Failure here is not a tracking error: the app falls back to ALPHA_BLEND (or black) and keeps streaming.
bool App::create_fb_passthrough() {
    if (!xrCreatePassthroughFB_ || !xrPassthroughStartFB_ || !xrCreatePassthroughLayerFB_ || !xrPassthroughLayerResumeFB_) {
        LOGW("XR_FB_passthrough functions missing");
        return false;
    }
    XrPassthroughCreateInfoFB pci{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
    XrResult r = xrCreatePassthroughFB_(session_, &pci, &fb_passthrough_);
    if (XR_SUCCEEDED(r)) r = xrPassthroughStartFB_(fb_passthrough_);
    if (XR_SUCCEEDED(r)) {
        XrPassthroughLayerCreateInfoFB lci{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
        lci.passthrough = fb_passthrough_;
        lci.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
        r = xrCreatePassthroughLayerFB_(session_, &lci, &fb_layer_);
    }
    if (XR_SUCCEEDED(r)) r = xrPassthroughLayerResumeFB_(fb_layer_);
    if (XR_FAILED(r)) {
        LOGW("XR_FB_passthrough setup failed (%d)", (int)r);
        return false;
    }
    LOGI("XR_FB_passthrough: passthrough started, reconstruction layer running");
    return true;
}

// Body tracker creation can fail while the motion trackers are not paired/calibrated, so it is retried.
void App::try_create_body_tracker() {
    if (!body_ext_ || !body_supported_ || body_tracker_ != XR_NULL_HANDLE) return;
    uint64_t now = mono_ns();
    if (body_last_attempt_ns_ != 0 && now - body_last_attempt_ns_ < 2000000000ull) return;
    const bool first = body_last_attempt_ns_ == 0;
    body_last_attempt_ns_ = now;
    XrBodyTrackerCreateInfoBD ci{XR_TYPE_BODY_TRACKER_CREATE_INFO_BD};
    ci.jointSet = XR_BODY_JOINT_SET_FULL_BODY_JOINTS_BD;
    XrResult r = xrCreateBodyTrackerBD_(session_, &ci, &body_tracker_);
    if (XR_SUCCEEDED(r)) {
        LOGI("body tracker created (joint set FULL_BODY_JOINTS, %d joints)", XR_BODY_JOINT_COUNT_BD);
    } else {
        body_tracker_ = XR_NULL_HANDLE;
        if (first || r != body_last_create_result_) LOGW("xrCreateBodyTrackerBD failed (%d); retrying every 2 s", (int)r);
    }
    body_last_create_result_ = r;
}

void App::start_sender() {
    if (!cfg_ok_) {
        LOGE("target: none (configuration invalid) -> NOT sending");
        return;
    }
    if (cfg_.robot_ip.empty()) {
        LOGW("target: robot_ip is not configured -> NOT sending (start from the setup screen, or set it in nova_teleop.conf or with --es robot_ip)");
        return;
    }
    std::string err;
    if (!sender_.start(cfg_.robot_ip, cfg_.robot_port, cfg_.rate_hz, cfg_.stale_ms, &err)) {
        LOGE("target: sender could not start: %s -> NOT sending", err.c_str());
        cfg_ok_ = false;
        return;
    }
    LOGI("target: udp://%s:%d at %.1f Hz, NTB1 v%d, session %08x, stale cut-off %.0f ms", cfg_.robot_ip.c_str(),
         cfg_.robot_port, cfg_.rate_hz, (int)ntb::kVersion, sender_.session(), cfg_.stale_ms);
}

// ---------------------------------------------------------------------------------------------
// Events / session state
// ---------------------------------------------------------------------------------------------
void App::log_profiles() {
    for (int h = 0; h < 2; ++h) {
        XrInteractionProfileState ps{XR_TYPE_INTERACTION_PROFILE_STATE};
        if (XR_FAILED(xrGetCurrentInteractionProfile(session_, hand_path_[h], &ps))) continue;
        char buf[XR_MAX_PATH_LENGTH] = "(none)";
        uint32_t len = 0;
        if (ps.interactionProfile != XR_NULL_PATH) xrPathToString(instance_, ps.interactionProfile, sizeof(buf), &len, buf);
        LOGI("active interaction profile, %s hand: %s", kHandName[h], buf);
    }
}

void App::handle_state(XrSessionState s) {
    LOGI("session state: %s -> %s", state_name(state_), state_name(s));
    state_ = s;
    switch (s) {
        case XR_SESSION_STATE_READY: {
            XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
            bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
            if (ok(xrBeginSession(session_, &bi), "xrBeginSession")) session_running_ = true;
            break;
        }
        case XR_SESSION_STATE_STOPPING:
            session_running_ = false;
            sender_.set_enabled(false);  // silence = loss of input on the robot side
            xrEndSession(session_);
            break;
        case XR_SESSION_STATE_LOSS_PENDING:
        case XR_SESSION_STATE_EXITING:
            session_running_ = false;
            sender_.set_enabled(false);
            exit_requested_ = true;
            break;
        case XR_SESSION_STATE_FOCUSED:
            log_profiles();
            break;
        default:
            break;
    }
}

void App::poll_xr_events() {
    while (true) {
        XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
        XrResult r = xrPollEvent(instance_, &ev);
        if (r != XR_SUCCESS) break;  // XR_EVENT_UNAVAILABLE or an error
        switch (ev.type) {
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                auto* e = (XrEventDataSessionStateChanged*)&ev;
                if (e->session == session_) handle_state(e->state);
                break;
            }
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING:
                fatal("instance loss pending", XR_ERROR_INSTANCE_LOST);
                session_running_ = false;
                exit_requested_ = true;
                break;
            case XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED:
                log_profiles();
                break;
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING: {
                auto* e = (XrEventDataReferenceSpaceChangePending*)&ev;
                LOGW("reference space %s is changing (recentre / new floor): poses will jump", space_name(e->referenceSpaceType));
                break;
            }
            case XR_TYPE_EVENT_DATA_USER_PRESENCE_CHANGED_EXT: {
                auto* e = (XrEventDataUserPresenceChangedEXT*)&ev;
                presence_ = e->isUserPresent ? 1 : 0;
                LOGI("user presence: headset %s", presence_ ? "WORN" : "NOT WORN");
                break;
            }
            case XR_TYPE_EVENT_DATA_EVENTS_LOST:
                LOGW("OpenXR events lost: %u", ((XrEventDataEventsLost*)&ev)->lostEventCount);
                break;
            default:
                break;
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Tracking
// ---------------------------------------------------------------------------------------------
void to_pose(const XrPosef& in, ntb::Pose* out) {
    out->v[0] = in.position.x;
    out->v[1] = in.position.y;
    out->v[2] = in.position.z;
    out->v[3] = in.orientation.x;
    out->v[4] = in.orientation.y;
    out->v[5] = in.orientation.z;
    out->v[6] = in.orientation.w;
}

constexpr XrSpaceLocationFlags kPoseValid = XR_SPACE_LOCATION_ORIENTATION_VALID_BIT | XR_SPACE_LOCATION_POSITION_VALID_BIT;
constexpr XrSpaceLocationFlags kPoseTracked =
    XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT | XR_SPACE_LOCATION_POSITION_TRACKED_BIT;

void App::sample_hand(int h, XrTime t, HandSample* out) {
    XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
    if (!ok(xrLocateSpace(grip_space_[h], base_space_, t, &loc), "xrLocateSpace(grip)")) return;
    // "Tracked" is required as well as "valid": a 3-DoF / inferred position must not move the robot.
    out->pose_ok = (loc.locationFlags & kPoseValid) == kPoseValid && (loc.locationFlags & kPoseTracked) == kPoseTracked;
    if (out->pose_ok) to_pose(loc.pose, &out->pose);

    XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
    gi.subactionPath = hand_path_[h];
    XrActionStateFloat trig{XR_TYPE_ACTION_STATE_FLOAT}, sq{XR_TYPE_ACTION_STATE_FLOAT};
    XrActionStateVector2f stick{XR_TYPE_ACTION_STATE_VECTOR2F};
    XrActionStateBoolean click{XR_TYPE_ACTION_STATE_BOOLEAN}, one{XR_TYPE_ACTION_STATE_BOOLEAN},
        two{XR_TYPE_ACTION_STATE_BOOLEAN}, menu{XR_TYPE_ACTION_STATE_BOOLEAN};
    gi.action = a_trigger_;
    if (!ok(xrGetActionStateFloat(session_, &gi, &trig), "xrGetActionStateFloat(trigger)")) return;
    gi.action = a_squeeze_;
    if (!ok(xrGetActionStateFloat(session_, &gi, &sq), "xrGetActionStateFloat(squeeze)")) return;
    gi.action = a_stick_;
    if (!ok(xrGetActionStateVector2f(session_, &gi, &stick), "xrGetActionStateVector2f")) return;
    gi.action = a_stick_click_;
    if (!ok(xrGetActionStateBoolean(session_, &gi, &click), "xrGetActionStateBoolean(stick)")) return;
    gi.action = a_key_one_;
    if (!ok(xrGetActionStateBoolean(session_, &gi, &one), "xrGetActionStateBoolean(key_one)")) return;
    gi.action = a_key_two_;
    if (!ok(xrGetActionStateBoolean(session_, &gi, &two), "xrGetActionStateBoolean(key_two)")) return;
    gi.action = a_menu_;
    if (!ok(xrGetActionStateBoolean(session_, &gi, &menu), "xrGetActionStateBoolean(menu)")) return;

    // Values are copied verbatim from the runtime. If any input is inactive (no controller, session not
    // focused, profile without that input) the whole controller is reported as "not valid" instead of
    // filling in zeros that would look like "released".
    out->inputs_ok = trig.isActive && sq.isActive && stick.isActive && click.isActive && one.isActive && two.isActive;
    if (out->inputs_ok) {
        out->in.trigger = trig.currentState;
        out->in.grip = sq.currentState;
        out->in.axis_x = stick.currentState.x;
        out->in.axis_y = stick.currentState.y;
        out->in.axis_click = click.currentState == XR_TRUE;
        out->in.key_one = one.currentState == XR_TRUE;
        out->in.key_two = two.currentState == XR_TRUE;
    }
    out->menu = menu.isActive && menu.currentState == XR_TRUE;
}

// Returns true and fills f->body only if all 24 joints are valid in this very frame.
bool App::sample_body(XrTime t, ntb::Frame* f) {
    try_create_body_tracker();
    if (body_tracker_ == XR_NULL_HANDLE) return false;
    XrBodyJointLocationBD joints[XR_BODY_JOINT_COUNT_BD];
    memset(joints, 0, sizeof(joints));
    XrBodyJointsLocateInfoBD li{XR_TYPE_BODY_JOINTS_LOCATE_INFO_BD};
    li.baseSpace = base_space_;
    li.time = t;
    XrBodyJointLocationsBD locs{XR_TYPE_BODY_JOINT_LOCATIONS_BD};
    locs.jointLocationCount = XR_BODY_JOINT_COUNT_BD;
    locs.jointLocations = joints;
    XrResult r = xrLocateBodyJointsBD_(body_tracker_, &li, &locs);
    if (XR_FAILED(r)) {
        // Body data is optional in NTB1: the frame goes out without the BODY flag (yellow indicator).
        if (r != body_last_locate_result_) LOGW("xrLocateBodyJointsBD failed (%d): sending without body", (int)r);
        body_last_locate_result_ = r;
        return false;
    }
    if (body_last_locate_result_ != r) LOGI("xrLocateBodyJointsBD ok");
    body_last_locate_result_ = r;
    if (locs.allJointPosesTracked) stat_body_all_tracked_++;
    int invalid = 0;
    for (int i = 0; i < XR_BODY_JOINT_COUNT_BD; ++i)
        if ((joints[i].locationFlags & kPoseValid) != kPoseValid) ++invalid;
    stat_body_invalid_joints_ += (uint32_t)invalid;
    // NTB1 has no per-joint validity: one invalid joint means no body block at all for this sample.
    if (invalid > 0) return false;
    if (cfg_.body_require_tracked && !locs.allJointPosesTracked) return false;
    XrPosef now_pose[XR_BODY_JOINT_COUNT_BD];
    for (int i = 0; i < XR_BODY_JOINT_COUNT_BD; ++i) now_pose[i] = joints[i].pose;
    if (memcmp(now_pose, body_prev_, sizeof(now_pose)) == 0) {
        if (++body_same_count_ >= 90) {  // about one second without any change
            body_same_count_ = 0;
            ++body_restarts_;
            LOGW("body tracking is frozen (same pose for 1 s): restarting the body tracker (restart #%u)",
                 body_restarts_);
            if (xrDestroyBodyTrackerBD_) xrDestroyBodyTrackerBD_(body_tracker_);
            body_tracker_ = XR_NULL_HANDLE;
            body_last_attempt_ns_ = mono_ns();  // try_create_body_tracker() makes a new one in 2 s
            return false;                       // meanwhile frames go out without body data
        }
    } else {
        memcpy(body_prev_, now_pose, sizeof(now_pose));
        body_same_count_ = 0;
    }
    // XrBodyJointBD index == NTB1 / XRoboToolkit joint index (0 pelvis ... 23 right hand).
    for (int i = 0; i < ntb::kBodyJoints; ++i) to_pose(joints[i].pose, &f->body[i]);
    return true;
}

void App::sample(XrTime display_time) {
    // Time for which poses are queried: "now" (no extrapolation) or the predicted display time.
    XrTime t = display_time;
    if (cfg_.pose_time == "now" && xrConvertTimespecTimeToTimeKHR_) {
        timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        XrTime now_xr = 0;
        if (XR_SUCCEEDED(xrConvertTimespecTimeToTimeKHR_(instance_, &ts, &now_xr)) && now_xr > 0) t = now_xr;
    }
    const uint64_t t_mono = mono_ns();
    const uint64_t t_wall = wall_ns();

    XrActiveActionSet active{action_set_, XR_NULL_PATH};
    XrActionsSyncInfo si{XR_TYPE_ACTIONS_SYNC_INFO};
    si.countActiveActionSets = 1;
    si.activeActionSets = &active;
    // XR_SESSION_NOT_FOCUSED is a success code: actions simply become inactive.
    if (!ok(xrSyncActions(session_, &si), "xrSyncActions")) return;

    ntb::Frame f;
    f.t_sdk_ns = t_wall;

    XrSpaceLocation head{XR_TYPE_SPACE_LOCATION};
    if (!ok(xrLocateSpace(view_space_, base_space_, t, &head), "xrLocateSpace(head)")) return;
    f.head_valid = (head.locationFlags & kPoseValid) == kPoseValid && (head.locationFlags & kPoseTracked) == kPoseTracked;
    if (f.head_valid) to_pose(head.pose, &f.head);

    HandSample hands[2];
    for (int h = 0; h < 2; ++h) {
        sample_hand(h, t, &hands[h]);
        if (fatal_) return;
        if (hands[h].menu != last_menu_[h]) {
            LOGI("menu button (%s) %s  [not in the datagram: NTB1 has no field for it]", kHandName[h],
                 hands[h].menu ? "pressed" : "released");
            last_menu_[h] = hands[h].menu;
            if (h == kLeft) {
                menu_down_since_ = std::chrono::steady_clock::now();
                menu_hold_fired_ = false;
            }
        }
        // Left menu button held for one second: ask the robot to return to its start position.
        if (h == kLeft && hands[h].menu && !menu_hold_fired_ &&
            std::chrono::steady_clock::now() - menu_down_since_ >= std::chrono::milliseconds(1000)) {
            menu_hold_fired_ = true;
            bool sent = call_activity_void(app_, "onReturnToStart");
            LOGI("menu button held: return to start %s", sent ? "requested" : "could not be requested");
        }
    }
    last_hand_[kLeft] = hands[kLeft];
    last_hand_[kRight] = hands[kRight];
    // Pointing at a panel with both grips released operates the panel, and must never close a robot hand:
    // the trigger of the pointing hand is sent as released for as long as the ray is on a panel.
    update_pointer(display_time);  // drawn for this display time, so located for it too
    if (ptr_panel_ >= 0 && ptr_interactive_ && ptr_hand_ >= 0 && ptr_hand_ < 2) hands[ptr_hand_].in.trigger = 0.f;
    f.left_valid = hands[kLeft].pose_ok && hands[kLeft].inputs_ok;
    f.right_valid = hands[kRight].pose_ok && hands[kRight].inputs_ok;
    if (f.left_valid) {
        f.left_pose = hands[kLeft].pose;
        f.left = hands[kLeft].in;
    }
    if (f.right_valid) {
        f.right_pose = hands[kRight].pose;
        f.right = hands[kRight].in;
    }
    f.has_body = sample_body(t, &f);
    if (fatal_) return;

    sender_.publish(f, t_mono);
    stat_frames_++;
    stat_head_ += f.head_valid;
    stat_hand_[kLeft] += f.left_valid;
    stat_hand_[kRight] += f.right_valid;
    stat_body_ += f.has_body;
}

void App::update_gate() {
    const bool worn_ok = cfg_.keep_running_unworn || presence_ != 0;
    sender_.set_enabled(cfg_ok_ && !fatal_ && session_running_ && worn_ok && sender_.started());
}

void App::log_stats() {
    uint64_t now = mono_ns();
    if (stat_t_ns_ == 0) {
        stat_t_ns_ = now;
        stat_sent_ = sender_.sent();
        return;
    }
    if (now - stat_t_ns_ < 1000000000ull) return;
    const double dt = (now - stat_t_ns_) / 1e9;
    const uint64_t sent = sender_.sent();
    LOGI("stat: send %.1f Hz (total %llu, repeats %llu, stale ticks %llu, nan %llu, errors %llu) | samples %.1f Hz | "
         "head %u/%u L %u/%u R %u/%u | body %s valid %u/%u (all-tracked %u, invalid joints %u) | presence %s | "
         "session %s%s",
         (sent - stat_sent_) / dt, (unsigned long long)sent, (unsigned long long)sender_.repeats(),
         (unsigned long long)sender_.stale_ticks(), (unsigned long long)sender_.nan_ticks(),
         (unsigned long long)sender_.send_errors(), stat_frames_ / dt, stat_head_, stat_frames_, stat_hand_[kLeft],
         stat_frames_, stat_hand_[kRight], stat_frames_,
         !body_ext_ ? "UNAVAILABLE(no extension)"
                    : (!body_supported_ ? "UNSUPPORTED" : (body_tracker_ == XR_NULL_HANDLE ? "NO-TRACKER" : "on")),
         stat_body_, stat_frames_, stat_body_all_tracked_, stat_body_invalid_joints_,
         presence_ < 0 ? "unknown" : (presence_ ? "worn" : "NOT-worn"), state_name(state_),
         fatal_ ? " | ERROR (latched)" : (!cfg_ok_ ? " | CONFIG ERROR" : (sender_.started() ? "" : " | no target")));
    stat_t_ns_ = now;
    stat_sent_ = sent;
    stat_frames_ = stat_head_ = stat_hand_[0] = stat_hand_[1] = stat_body_ = stat_body_all_tracked_ =
        stat_body_invalid_joints_ = 0;
}

// ---------------------------------------------------------------------------------------------
// Rendering: transparent eye buffers + one small head-locked square
// ---------------------------------------------------------------------------------------------
void App::indicator_color(float c[4]) {
    auto set = [&](float r, float g, float b) {
        c[0] = r;
        c[1] = g;
        c[2] = b;
        c[3] = 1.0f;
    };
    const uint64_t last = sender_.last_send_mono_ns();
    const bool sending = last != 0 && mono_ns() - last < 250000000ull;
    if (fatal_ || !cfg_ok_) {
        set(1.0f, 0.0f, 0.0f);  // red: error
    } else if (!sending) {
        set(0.5f, 0.5f, 0.5f);  // grey: not sending
    } else if (sender_.last_sent_had_body()) {
        set(0.0f, 0.9f, 0.0f);  // green: sending with body tracking
    } else {
        set(1.0f, 0.85f, 0.0f);  // yellow: sending without body tracking
    }
}

bool App::render_eyes(XrTime display_time, XrCompositionLayerProjectionView out[2]) {
    // Views are located in VIEW space and the projection layer is submitted in VIEW space: head-locked.
    XrViewLocateInfo vli{XR_TYPE_VIEW_LOCATE_INFO};
    vli.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    vli.displayTime = display_time;
    vli.space = view_space_;
    XrViewState vs{XR_TYPE_VIEW_STATE};
    XrView views[2] = {{XR_TYPE_VIEW}, {XR_TYPE_VIEW}};
    uint32_t n = 0;
    if (!ok(xrLocateViews(session_, &vli, &vs, 2, &n, views), "xrLocateViews")) return false;
    if (n != 2 || !(vs.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) ||
        !(vs.viewStateFlags & XR_VIEW_STATE_POSITION_VALID_BIT))
        return false;

    float color[4];
    indicator_color(color);
    for (int e = 0; e < 2; ++e) {
        EyeSwapchain& sc = eyes_[e];
        uint32_t idx = 0;
        XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
        if (!ok(xrAcquireSwapchainImage(sc.handle, &ai, &idx), "xrAcquireSwapchainImage")) return false;
        XrSwapchainImageWaitInfo wi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wi.timeout = XR_INFINITE_DURATION;
        if (!ok(xrWaitSwapchainImage(sc.handle, &wi), "xrWaitSwapchainImage")) return false;

        glBindFramebuffer(GL_FRAMEBUFFER, fbo_);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, sc.images[idx].image, 0);
        glViewport(0, 0, sc.width, sc.height);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(0.f, 0.f, 0.f, 0.f);  // alpha 0 everywhere: passthrough shows through
        glClear(GL_COLOR_BUFFER_BIT);

        // Project the square into this eye: p_eye = conj(q) * (P - eye_position).
        const XrQuaternionf& q = views[e].pose.orientation;
        const float d[3] = {kIndicatorPos[0] - views[e].pose.position.x, kIndicatorPos[1] - views[e].pose.position.y,
                            kIndicatorPos[2] - views[e].pose.position.z};
        const float qv[3] = {-q.x, -q.y, -q.z};
        const float cx[3] = {qv[1] * d[2] - qv[2] * d[1], qv[2] * d[0] - qv[0] * d[2], qv[0] * d[1] - qv[1] * d[0]};
        const float ccx[3] = {qv[1] * cx[2] - qv[2] * cx[1], qv[2] * cx[0] - qv[0] * cx[2], qv[0] * cx[1] - qv[1] * cx[0]};
        const float p[3] = {d[0] + 2.f * (q.w * cx[0] + ccx[0]), d[1] + 2.f * (q.w * cx[1] + ccx[1]),
                            d[2] + 2.f * (q.w * cx[2] + ccx[2])};
        if (p[2] < -0.05f) {
            const XrFovf& fov = views[e].fov;
            const float tl = tanf(fov.angleLeft), tr = tanf(fov.angleRight), tu = tanf(fov.angleUp), td = tanf(fov.angleDown);
            const float tx = p[0] / -p[2], ty = p[1] / -p[2], hs = kIndicatorHalf / -p[2];
            const float x0 = (tx - hs - tl) / (tr - tl) * sc.width, x1 = (tx + hs - tl) / (tr - tl) * sc.width;
            const float y0 = (ty - hs - td) / (tu - td) * sc.height, y1 = (ty + hs - td) / (tu - td) * sc.height;
            const int ix = (int)std::floor(x0), iy = (int)std::floor(y0);
            const int iw = std::max(2, (int)std::ceil(x1) - ix), ih = std::max(2, (int)std::ceil(y1) - iy);
            if (ix >= 0 && iy >= 0 && ix + iw <= sc.width && iy + ih <= sc.height) {
                glEnable(GL_SCISSOR_TEST);
                glScissor(ix, iy, iw, ih);
                glClearColor(color[0], color[1], color[2], color[3]);
                glClear(GL_COLOR_BUFFER_BIT);
                glDisable(GL_SCISSOR_TEST);
            }
        }
        draw_rays(views[e], sc.width, sc.height);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        XrSwapchainImageReleaseInfo ri{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
        if (!ok(xrReleaseSwapchainImage(sc.handle, &ri), "xrReleaseSwapchainImage")) return false;

        out[e] = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
        out[e].pose = views[e].pose;
        out[e].fov = views[e].fov;
        out[e].subImage.swapchain = sc.handle;
        out[e].subImage.imageRect.offset = {0, 0};
        out[e].subImage.imageRect.extent = {sc.width, sc.height};
    }
    return true;
}

// ---------------------------------------------------------------------------------------------
// Panels: quad layers + controller ray
// ---------------------------------------------------------------------------------------------
static void rotate_by(const XrQuaternionf& q, const float v[3], float out[3]) {
    // out = q * v * conj(q)
    const float tx = 2.f * (q.y * v[2] - q.z * v[1]);
    const float ty = 2.f * (q.z * v[0] - q.x * v[2]);
    const float tz = 2.f * (q.x * v[1] - q.y * v[0]);
    out[0] = v[0] + q.w * tx + (q.y * tz - q.z * ty);
    out[1] = v[1] + q.w * ty + (q.z * tx - q.x * tz);
    out[2] = v[2] + q.w * tz + (q.x * ty - q.y * tx);
}

int App::render_panels(XrCompositionLayerQuad out[kMaxPanels]) {
    int n = 0;
    std::lock_guard<std::mutex> lock(g_panel_mu);
    for (int i = 0; i < kMaxPanels; ++i) {
        PanelSlot& p = g_panels[i];
        PanelSwap& sc = panel_sc_[i];
        if (p.w <= 0 || p.h <= 0 || p.px.size() != (size_t)p.w * p.h * 4) continue;
        if (sc.handle != XR_NULL_HANDLE && (sc.w != p.w || sc.h != p.h)) {
            xrDestroySwapchain(sc.handle);
            sc = PanelSwap();
            p.dirty = true;
        }
        if (sc.handle == XR_NULL_HANDLE) {
            XrSwapchainCreateInfo sci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
            sci.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
            sci.format = swap_format_;
            sci.sampleCount = 1;
            sci.width = (uint32_t)p.w;
            sci.height = (uint32_t)p.h;
            sci.faceCount = 1;
            sci.arraySize = 1;
            sci.mipCount = 1;
            XrResult r = xrCreateSwapchain(session_, &sci, &sc.handle);
            if (XR_FAILED(r)) {
                LOGW("panel %d: swapchain %dx%d failed (%d)", i, p.w, p.h, (int)r);
                sc.handle = XR_NULL_HANDLE;
                p.w = 0;  // do not retry every frame
                continue;
            }
            sc.w = p.w;
            sc.h = p.h;
            uint32_t in = 0;
            xrEnumerateSwapchainImages(sc.handle, 0, &in, nullptr);
            sc.images.assign(in, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
            xrEnumerateSwapchainImages(sc.handle, in, &in, (XrSwapchainImageBaseHeader*)sc.images.data());
            p.dirty = true;
            LOGI("panel %d: swapchain %dx%d created", i, p.w, p.h);
        }
        if (p.dirty) {
            uint32_t idx = 0;
            XrSwapchainImageAcquireInfo ai{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
            XrSwapchainImageWaitInfo wi{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
            wi.timeout = XR_INFINITE_DURATION;
            if (XR_SUCCEEDED(xrAcquireSwapchainImage(sc.handle, &ai, &idx)) &&
                XR_SUCCEEDED(xrWaitSwapchainImage(sc.handle, &wi))) {
                // Android bitmaps start with the top row, GL textures with the bottom row: flip.
                std::vector<uint8_t> flipped((size_t)p.w * p.h * 4);
                const size_t row = (size_t)p.w * 4;
                for (int y = 0; y < p.h; ++y) memcpy(&flipped[(size_t)y * row], &p.px[(size_t)(p.h - 1 - y) * row], row);
                glBindTexture(GL_TEXTURE_2D, sc.images[idx].image);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, p.w, p.h, GL_RGBA, GL_UNSIGNED_BYTE, flipped.data());
                glBindTexture(GL_TEXTURE_2D, 0);
                glFlush();  // the runtime waits for the upload on release; glFinish stalled the frame loop
                XrSwapchainImageReleaseInfo ri{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
                xrReleaseSwapchainImage(sc.handle, &ri);
                p.dirty = false;
            }
        }
        if (!p.visible) continue;
        XrCompositionLayerQuad q{XR_TYPE_COMPOSITION_LAYER_QUAD};
        q.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        q.space = view_space_;
        q.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
        q.subImage.swapchain = sc.handle;
        q.subImage.imageRect.offset = {0, 0};
        q.subImage.imageRect.extent = {p.w, p.h};
        q.pose.orientation = {0.f, 0.f, 0.f, 1.f};
        q.pose.position = {p.x, p.y, p.z};
        q.size = {p.width, p.width * (float)p.h / (float)p.w};
        out[n++] = q;
    }
    return n;
}

// The controller rays: a thin line in each eye from the controller to the panel it hits (or 1.5 m).
void App::init_ray_gl() {
    // side runs -1..1 across the line: the edges fade out, so the thin line is smooth, not stepped.
    const char* vs = "#version 300 es\nin vec3 pos;\nout float side;\n"
                     "void main(){side=pos.z;gl_Position=vec4(pos.xy,0.0,1.0);}\n";
    const char* fs = "#version 300 es\nprecision mediump float;\nuniform vec4 col;\nin float side;\nout vec4 o;\n"
                     "void main(){o=col*(1.0-smoothstep(0.3,1.0,abs(side)));}\n";
    auto compile = [](GLenum type, const char* src) -> GLuint {
        GLuint sh = glCreateShader(type);
        glShaderSource(sh, 1, &src, nullptr);
        glCompileShader(sh);
        GLint okc = 0;
        glGetShaderiv(sh, GL_COMPILE_STATUS, &okc);
        if (!okc) {
            LOGE("ray shader did not compile");
            glDeleteShader(sh);
            return 0;
        }
        return sh;
    };
    GLuint v = compile(GL_VERTEX_SHADER, vs), f = compile(GL_FRAGMENT_SHADER, fs);
    if (!v || !f) return;
    GLuint prog = glCreateProgram();
    glAttachShader(prog, v);
    glAttachShader(prog, f);
    glBindAttribLocation(prog, 0, "pos");
    glLinkProgram(prog);
    glDeleteShader(v);
    glDeleteShader(f);
    GLint linked = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &linked);
    if (!linked) {
        LOGE("ray shader did not link: no controller rays");
        glDeleteProgram(prog);
        return;
    }
    ray_prog_ = prog;
    ray_pos_loc_ = 0;
    ray_col_loc_ = glGetUniformLocation(prog, "col");
}

void App::draw_rays(const XrView& view, int width, int height) {
    if (ray_prog_ == 0 || (!ray_on_[0] && !ray_on_[1])) return;
    const XrQuaternionf& q = view.pose.orientation;
    const XrQuaternionf qc{-q.x, -q.y, -q.z, q.w};
    const float tl = tanf(view.fov.angleLeft), tr = tanf(view.fov.angleRight);
    const float tu = tanf(view.fov.angleUp), td = tanf(view.fov.angleDown);
    // VIEW-space point -> this eye's normalised device coordinates; false if behind the near limit.
    auto to_ndc = [&](const float P[3], float out[2]) {
        const float d[3] = {P[0] - view.pose.position.x, P[1] - view.pose.position.y, P[2] - view.pose.position.z};
        float e[3];
        rotate_by(qc, d, e);
        if (e[2] > -0.05f) return false;
        const float tx = e[0] / -e[2], ty = e[1] / -e[2];
        out[0] = (tx - tl) / (tr - tl) * 2.f - 1.f;
        out[1] = (ty - td) / (tu - td) * 2.f - 1.f;
        return true;
    };
    glUseProgram(ray_prog_);
    glEnable(GL_BLEND);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);  // premultiplied, like the layer
    for (int h = 0; h < 2; ++h) {
        if (!ray_on_[h]) continue;
        float a[2], b[2];
        float A[3] = {ray_a_[h][0], ray_a_[h][1], ray_a_[h][2]}, B[3] = {ray_b_[h][0], ray_b_[h][1], ray_b_[h][2]};
        // Start the line a little in front of the controller so it does not cover it.
        const float L = sqrtf((B[0] - A[0]) * (B[0] - A[0]) + (B[1] - A[1]) * (B[1] - A[1]) + (B[2] - A[2]) * (B[2] - A[2]));
        if (L < 0.06f) continue;
        for (int k = 0; k < 3; ++k) A[k] += (B[k] - A[k]) * (0.04f / L);
        if (!to_ndc(A, a) || !to_ndc(B, b)) continue;
        // A thin quad across the line, its edges faded in the shader.
        float dx = (b[0] - a[0]) * width, dy = (b[1] - a[1]) * height;
        const float dl = sqrtf(dx * dx + dy * dy);
        if (dl < 1e-3f) continue;
        const float px = 1.2f;  // half-width in pixels of this eye image (the fade eats the outer part)
        const float nx = -dy / dl * 2.f * px / width, ny = dx / dl * 2.f * px / height;
        const float quad[12] = {a[0] + nx, a[1] + ny, 1.f, a[0] - nx, a[1] - ny, -1.f,
                                b[0] + nx, b[1] + ny, 1.f, b[0] - nx, b[1] - ny, -1.f};
        // NOVA accent (violet) when on a panel, light grey otherwise; premultiplied alpha.
        if (ray_hit_[h]) glUniform4f(ray_col_loc_, 0.55f * 0.9f, 0.45f * 0.9f, 1.0f * 0.9f, 0.9f);
        else glUniform4f(ray_col_loc_, 0.85f * 0.6f, 0.85f * 0.6f, 0.9f * 0.6f, 0.6f);
        glEnableVertexAttribArray(ray_pos_loc_);
        glVertexAttribPointer(ray_pos_loc_, 3, GL_FLOAT, GL_FALSE, 0, quad);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glDisableVertexAttribArray(ray_pos_loc_);
    }
    glDisable(GL_BLEND);
    glUseProgram(0);
}

// Where does a controller ray hit a panel? Only reported to Java; Java decides what it means.
void App::update_pointer(XrTime t) {
    const bool interactive = last_hand_[kLeft].in.grip < kGripReleased && last_hand_[kRight].in.grip < kGripReleased;
    int panel = -1;
    int ptr_hand_now = -1;
    float u = -1, v = -1;
    bool trigger = false;
    // The PICO runtime answers "aim relative to VIEW" with an identity pose (valid flags set), so
    // the aim and the head are both located in the base space and the aim is taken into VIEW here.
    XrSpaceLocation head{XR_TYPE_SPACE_LOCATION};
    const bool head_ok = XR_SUCCEEDED(xrLocateSpace(view_space_, base_space_, t, &head)) &&
                         (head.locationFlags & kPoseValid) == kPoseValid;
    const XrQuaternionf hq = head.pose.orientation;
    const XrQuaternionf hqc{-hq.x, -hq.y, -hq.z, hq.w};
    {
        std::lock_guard<std::mutex> lock(g_panel_mu);
        for (int hh = 0; hh < 2; ++hh) {
            const int h = hh == 0 ? kRight : kLeft;
            ray_on_[h] = false;
            ray_hit_[h] = false;
            if (aim_space_[h] == XR_NULL_HANDLE) continue;
            XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
            if (!head_ok || XR_FAILED(xrLocateSpace(aim_space_[h], base_space_, t, &loc))) continue;
            if ((loc.locationFlags & kPoseValid) != kPoseValid) continue;
            const float fwd[3] = {0.f, 0.f, -1.f};
            float dw[3], d[3];
            rotate_by(loc.pose.orientation, fwd, dw);
            rotate_by(hqc, dw, d);
            {
                const float rel[3] = {loc.pose.position.x - head.pose.position.x, loc.pose.position.y - head.pose.position.y,
                                      loc.pose.position.z - head.pose.position.z};
                float pv[3];
                rotate_by(hqc, rel, pv);
                loc.pose.position = {pv[0], pv[1], pv[2]};
            }
            // The ray shows while both grips are released (the panels can be used then).
            float len = kRayLength;
            ray_on_[h] = interactive;
            if (d[2] <= -1e-3f) {
                for (int i = 0; i < kMaxPanels; ++i) {
                    const PanelSlot& p = g_panels[i];
                    if (!p.visible || !p.pointer || p.w <= 0) continue;
                    const float tt = (p.z - loc.pose.position.z) / d[2];
                    if (tt <= 0.f) continue;
                    const float hx = loc.pose.position.x + tt * d[0] - p.x;
                    const float hy = loc.pose.position.y + tt * d[1] - p.y;
                    const float ph = p.width * (float)p.h / (float)p.w;
                    if (fabsf(hx) > p.width * 0.5f || fabsf(hy) > ph * 0.5f) continue;
                    len = tt;
                    ray_hit_[h] = true;
                    if (panel < 0) {
                        panel = i;
                        ptr_hand_now = h;
                        u = (hx + p.width * 0.5f) / p.width;
                        v = (ph * 0.5f - hy) / ph;
                        trigger = last_hand_[h].inputs_ok && last_hand_[h].in.trigger > 0.6f;
                    }
                    break;
                }
            }
            for (int k = 0; k < 3; ++k) {
                const float o = (&loc.pose.position.x)[k];
                ray_a_[h][k] = o;
                ray_b_[h][k] = o + len * d[k];
            }
        }
    }
    ptr_hand_ = ptr_hand_now;
    const bool changed = panel != ptr_panel_ || fabsf(u - ptr_u_) > 0.004f || fabsf(v - ptr_v_) > 0.004f ||
                         trigger != ptr_trigger_ || interactive != ptr_interactive_;
    if (!changed) return;
    ptr_panel_ = panel;
    ptr_u_ = u;
    ptr_v_ = v;
    ptr_trigger_ = trigger;
    ptr_interactive_ = interactive;
    call_activity_pointer(app_, panel, u, v, trigger, interactive);
}

// About ten times a second: what the app is sending, for the status panels in the headset.
void App::report_stats() {
    const uint64_t now = mono_ns();
    if (now - stats_ns_ < 100000000ull) return;
    stats_ns_ = now;
    const uint64_t last = sender_.last_send_mono_ns();
    const bool sending = last != 0 && now - last < 250000000ull;
    // 0 = no body data is being sent (placeholder), 1 = real, 2 = frozen (being restarted)
    float body = 0.f;
    if (body_tracker_ == XR_NULL_HANDLE && body_restarts_ > 0 && body_same_count_ == 0 && body_ext_ && body_supported_) body = 2.f;
    if (sending && sender_.last_sent_had_body()) body = 1.f;
    float buttons = 0.f;
    for (int h = 0; h < 2; ++h) {
        const HandSample& hs = last_hand_[h];
        if (hs.in.key_one) buttons += h == kLeft ? 1.f : 4.f;
        if (hs.in.key_two) buttons += h == kLeft ? 2.f : 8.f;
        if (hs.in.axis_click) buttons += h == kLeft ? 16.f : 32.f;
        if (hs.menu) buttons += h == kLeft ? 64.f : 128.f;
    }
    float v[16] = {fps_,
                   sending ? 1.f : 0.f,
                   body,
                   last_hand_[kLeft].in.trigger, last_hand_[kRight].in.trigger,
                   last_hand_[kLeft].in.grip, last_hand_[kRight].in.grip,
                   buttons,
                   last_hand_[kLeft].in.axis_x, last_hand_[kLeft].in.axis_y,
                   last_hand_[kRight].in.axis_x, last_hand_[kRight].in.axis_y,
                   (float)(sender_.sent() % 100000000ull),
                   (float)sender_.send_errors(),
                   fatal_ ? 1.f : (!cfg_ok_ ? 2.f : 0.f),
                   (float)sender_.reopens()};
    call_activity_stats(app_, v, 16);

    // Trigger and grip values, logged when one changes by a step of 0.05 (at most ten lines a
    // second, nothing while the controllers rest). Shows which physical button reaches which value
    // and whether a grip gets to the robot's 0.9 "held" level.
    int q[4];
    const float raw[4] = {last_hand_[kLeft].in.trigger, last_hand_[kLeft].in.grip,
                          last_hand_[kRight].in.trigger, last_hand_[kRight].in.grip};
    bool changed = false;
    for (int i = 0; i < 4; ++i) {
        q[i] = (int)(raw[i] * 20.f + 0.5f);
        if (q[i] != input_logged_[i]) changed = true;
    }
    if (changed) {
        for (int i = 0; i < 4; ++i) input_logged_[i] = q[i];
        LOGI("input: left trigger %.2f grip %.2f | right trigger %.2f grip %.2f", raw[0], raw[1], raw[2], raw[3]);
    }
}

void App::frame() {
    XrFrameState fs{XR_TYPE_FRAME_STATE};
    XrFrameWaitInfo fwi{XR_TYPE_FRAME_WAIT_INFO};
    XrResult r = xrWaitFrame(session_, &fwi, &fs);
    XrFrameBeginInfo fbi{XR_TYPE_FRAME_BEGIN_INFO};
    if (XR_SUCCEEDED(r)) r = xrBeginFrame(session_, &fbi);
    if (XR_FAILED(r)) {
        fatal("xrWaitFrame/xrBeginFrame", r);
        usleep(100000);  // no frame pacing without a working frame loop: do not spin
        return;
    }

    // Tracking is read on every frame of a running session, whether or not anything is displayed
    // (shouldRender is false e.g. while the headset is off the face).
    if (!fatal_) sample(fs.predictedDisplayTime);
    update_gate();
    {
        const uint64_t nn = mono_ns();
        ++fps_frames_;
        if (fps_t_ns_ == 0) fps_t_ns_ = nn;
        if (nn - fps_t_ns_ >= 1000000000ull) {
            fps_ = fps_frames_ * 1e9f / (float)(nn - fps_t_ns_);
            fps_frames_ = 0;
            fps_t_ns_ = nn;
        }
    }
    report_stats();

    XrCompositionLayerProjectionView pviews[2];
    XrCompositionLayerProjection proj{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    XrCompositionLayerPassthroughFB pt{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
    XrCompositionLayerQuad quads[kMaxPanels];
    int quad_count = 0;
    std::vector<const XrCompositionLayerBaseHeader*> layers;
    if (fs.shouldRender) {
        if (passthrough_ == Passthrough::Fb && fb_layer_ != XR_NULL_HANDLE) {
            pt.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
            pt.space = XR_NULL_HANDLE;
            pt.layerHandle = fb_layer_;
            layers.push_back((const XrCompositionLayerBaseHeader*)&pt);
        }
        if (render_eyes(fs.predictedDisplayTime, pviews)) {
            // Source alpha is honoured (premultiplied): alpha 0 = real world, the square is opaque.
            proj.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
            proj.space = view_space_;
            proj.viewCount = 2;
            proj.views = pviews;
            layers.push_back((const XrCompositionLayerBaseHeader*)&proj);
        }
        quad_count = render_panels(quads);
        for (int i = 0; i < quad_count; ++i) layers.push_back((const XrCompositionLayerBaseHeader*)&quads[i]);
    }
    XrFrameEndInfo fei{XR_TYPE_FRAME_END_INFO};
    fei.displayTime = fs.predictedDisplayTime;
    fei.environmentBlendMode = blend_;
    fei.layerCount = (uint32_t)layers.size();
    fei.layers = layers.empty() ? nullptr : layers.data();
    r = xrEndFrame(session_, &fei);
    if (XR_FAILED(r)) fatal("xrEndFrame", r);
    update_gate();
    log_stats();
}

// ---------------------------------------------------------------------------------------------
// Main loop
// ---------------------------------------------------------------------------------------------
void App::shutdown() {
    sender_.set_enabled(false);
    sender_.stop();
    if (body_tracker_ != XR_NULL_HANDLE && xrDestroyBodyTrackerBD_) xrDestroyBodyTrackerBD_(body_tracker_);
    if (fb_layer_ != XR_NULL_HANDLE && xrDestroyPassthroughLayerFB_) xrDestroyPassthroughLayerFB_(fb_layer_);
    if (fb_passthrough_ != XR_NULL_HANDLE && xrDestroyPassthroughFB_) xrDestroyPassthroughFB_(fb_passthrough_);
    for (auto& p : panel_sc_)
        if (p.handle != XR_NULL_HANDLE) xrDestroySwapchain(p.handle);
    for (auto& e : eyes_)
        if (e.handle != XR_NULL_HANDLE) xrDestroySwapchain(e.handle);
    if (session_ != XR_NULL_HANDLE) xrDestroySession(session_);  // destroys spaces and action spaces too
    if (instance_ != XR_NULL_HANDLE) xrDestroyInstance(instance_);
    if (egl_display_ != EGL_NO_DISPLAY) {
        eglMakeCurrent(egl_display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (egl_surface_ != EGL_NO_SURFACE) eglDestroySurface(egl_display_, egl_surface_);
        if (egl_context_ != EGL_NO_CONTEXT) eglDestroyContext(egl_display_, egl_context_);
        eglTerminate(egl_display_);
    }
    LOGI("shut down");
}

void App::run() {
    LOGI("Nova Teleop starting (NTB1 v%d sender, sensor only)", (int)ntb::kVersion);
    load_config();
    // Keep the display (and with it the XR session) from timing out.
    ANativeActivity_setWindowFlags(app_->activity, AWINDOW_FLAG_KEEP_SCREEN_ON, 0);

    bool up = init_xr() && init_egl() && create_session() && create_spaces() && create_actions() && create_swapchains();
    if (up) {
        if (passthrough_ == Passthrough::Fb && !create_fb_passthrough()) {
            passthrough_ = alpha_blend_available_ ? Passthrough::AlphaBlend : Passthrough::Off;
            blend_ = alpha_blend_available_ ? XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND : XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
            LOGW("passthrough: falling back to environment blend mode %s", blend_name(blend_));
        }
        try_create_body_tracker();
        start_sender();
    } else {
        LOGE("initialisation failed: nothing will be sent");
        fatal_ = true;
    }

    while (!app_->destroyRequested) {
        // Block in the looper only when there is nothing to drive (paused and no running session).
        while (true) {
            const int timeout = (!resumed && !session_running_ && !app_->destroyRequested && !exit_requested_) ? 250 : 0;
            android_poll_source* source = nullptr;
            int events = 0;
            if (ALooper_pollOnce(timeout, nullptr, &events, (void**)&source) < 0) break;
            if (source) source->process(app_, source);
            if (app_->destroyRequested) break;
        }
        if (app_->destroyRequested) break;
        if (!up) {
            usleep(100000);
            continue;
        }
        poll_xr_events();
        if (exit_requested_) {
            exit_requested_ = false;
            LOGI("session ended by the runtime: finishing the activity");
            ANativeActivity_finish(app_->activity);
            continue;
        }
        if (session_running_) {
            frame();
        } else {
            update_gate();
            usleep(20000);
        }
    }
    shutdown();
}

void on_app_cmd(android_app* a, int32_t cmd) {
    App* self = (App*)a->userData;
    switch (cmd) {
        case APP_CMD_RESUME:
            LOGI("activity: resumed");
            self->resumed = true;
            break;
        case APP_CMD_PAUSE:
            LOGI("activity: paused (sending continues only while the runtime keeps the session running)");
            self->resumed = false;
            break;
        case APP_CMD_DESTROY:
            LOGI("activity: destroy");
            break;
        default:
            break;
    }
}

}  // namespace

// ---- Java -> native -----------------------------------------------------------------------------
static App* g_app = nullptr;

extern "C" {
// A panel's pixels (RGBA, premultiplied, top row first) and where it hangs in the head's view.
JNIEXPORT void JNICALL Java_com_novateleop_app_TeleopActivity_nativeSetPanel(JNIEnv* env, jclass, jint id, jint w, jint h,
                                                                           jobject buf, jfloat x, jfloat y, jfloat z,
                                                                           jfloat width, jboolean visible,
                                                                           jboolean pointer) {
    if (id < 0 || id >= kMaxPanels || w < 16 || h < 16 || w > 2048 || h > 2048) return;
    std::lock_guard<std::mutex> lock(g_panel_mu);
    PanelSlot& p = g_panels[id];
    p.visible = visible == JNI_TRUE;
    p.pointer = pointer == JNI_TRUE;
    p.x = x;
    p.y = y;
    p.z = z;
    p.width = width;
    if (buf) {
        const jlong cap = env->GetDirectBufferCapacity(buf);
        const uint8_t* src = (const uint8_t*)env->GetDirectBufferAddress(buf);
        const size_t n = (size_t)w * h * 4;
        // Java pushes every visible panel on each redraw; only a panel whose pixels changed is
        // uploaded again (an upload costs the frame loop time, and the frame rate is the ray's lag).
        if (src && cap >= (jlong)n &&
            (p.w != w || p.h != h || p.px.size() != n || memcmp(p.px.data(), src, n) != 0)) {
            p.w = w;
            p.h = h;
            p.px.assign(src, src + n);
            p.dirty = true;
        }
    }
}

// The same robot now answers from another address, or the operator's network changed.
JNIEXPORT jboolean JNICALL Java_com_novateleop_app_TeleopActivity_nativeSetRobot(JNIEnv* env, jclass, jstring ip, jint port) {
    if (!g_app || !ip) return JNI_FALSE;
    const char* c = env->GetStringUTFChars(ip, nullptr);
    std::string s = c ? c : "";
    if (c) env->ReleaseStringUTFChars(ip, c);
    std::string err;
    const bool ok = g_app->request_robot(s, port, &err);
    if (!ok) LOGW("nativeSetRobot: %s", err.c_str());
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_novateleop_app_TeleopActivity_nativeReopen(JNIEnv*, jclass) {
    if (g_app) g_app->request_reopen();
}
}

void android_main(android_app* app) {
    JNIEnv* env = nullptr;
    app->activity->vm->AttachCurrentThread(&env, nullptr);
    App self(app);
    g_app = &self;
    app->userData = &self;
    app->onAppCmd = on_app_cmd;
    self.run();
    g_app = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_panel_mu);
        for (auto& p : g_panels) p = PanelSlot();
    }
    app->activity->vm->DetachCurrentThread();
}
