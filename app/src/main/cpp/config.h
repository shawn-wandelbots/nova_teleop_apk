// App configuration: defaults < setup-screen settings file < adb config file < intent extras.
// Plain C++17, host-testable.
#pragma once
#include <string>
#include <vector>

struct Config {
    std::string robot_ip;                // empty = not configured = never send
    int robot_port = 39500;              // WIRE_FORMAT.md default
    double rate_hz = 100.0;              // datagrams per second, 1..500
    std::string passthrough = "auto";    // auto | alpha_blend | fb | off
    bool keep_running_unworn = true;     // keep sending while the headset is not on the face
    double stale_ms = 100.0;             // go silent when the newest sample is older than this
    std::string pose_time = "now";       // now | display (predicted display time)
    bool body_require_tracked = false;   // additionally require allJointPosesTracked for body data
    std::string reference_space = "auto"; // auto (LOCAL_FLOOR > STAGE > LOCAL) | local_floor | stage | local
    int discovery_port = 39501;          // NTD1 discovery port; used by the setup screen only, never by the sender
};

// Applies one key/value pair. Unknown key or bad value: returns false and sets *err.
bool config_set(Config& c, const std::string& key, const std::string& value, std::string* err);

// Parses "key = value" lines ('#' and ';' start comments). Appends one message per problem.
void config_parse_text(Config& c, const std::string& text, std::vector<std::string>* errors);

// Cross-field checks (IPv4 syntax, forbidden ports). True if sending with this config is allowed
// once robot_ip is non-empty.
bool config_validate(const Config& c, std::string* err);

bool is_ipv4_literal(const std::string& s);

std::string config_describe(const Config& c);
