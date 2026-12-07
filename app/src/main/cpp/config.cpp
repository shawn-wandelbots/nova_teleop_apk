#include "config.h"

#include <cerrno>
#include <cmath>
#include <cstdlib>
#include <sstream>

#include "wire.h"

namespace {

std::string trim(const std::string& s) {
    size_t a = s.find_first_not_of(" \t\r\n");
    if (a == std::string::npos) return "";
    size_t b = s.find_last_not_of(" \t\r\n");
    return s.substr(a, b - a + 1);
}

std::string unquote(const std::string& s) {
    if (s.size() >= 2 && ((s.front() == '"' && s.back() == '"') || (s.front() == '\'' && s.back() == '\'')))
        return s.substr(1, s.size() - 2);
    return s;
}

bool parse_int(const std::string& s, long* out) {
    if (s.empty()) return false;
    errno = 0;
    char* end = nullptr;
    long v = std::strtol(s.c_str(), &end, 10);
    if (errno != 0 || end == s.c_str() || *end != '\0') return false;
    *out = v;
    return true;
}

bool parse_double(const std::string& s, double* out) {
    if (s.empty()) return false;
    errno = 0;
    char* end = nullptr;
    double v = std::strtod(s.c_str(), &end);
    if (errno != 0 || end == s.c_str() || *end != '\0' || !std::isfinite(v)) return false;
    *out = v;
    return true;
}

bool parse_bool(const std::string& s, bool* out) {
    if (s == "1" || s == "true" || s == "yes" || s == "on") {
        *out = true;
        return true;
    }
    if (s == "0" || s == "false" || s == "no" || s == "off") {
        *out = false;
        return true;
    }
    return false;
}

bool fail(std::string* err, const std::string& msg) {
    if (err) *err = msg;
    return false;
}

}  // namespace

bool is_ipv4_literal(const std::string& s) {
    int parts = 0;
    size_t i = 0;
    while (true) {
        size_t start = i;
        int v = 0;
        while (i < s.size() && s[i] >= '0' && s[i] <= '9') {
            v = v * 10 + (s[i] - '0');
            if (v > 255) return false;
            ++i;
        }
        if (i == start || i - start > 3) return false;
        ++parts;
        if (i == s.size()) break;
        if (s[i] != '.' || parts == 4) return false;
        ++i;
    }
    return parts == 4;
}

bool config_set(Config& c, const std::string& key, const std::string& raw, std::string* err) {
    const std::string value = unquote(trim(raw));
    if (key == "robot_ip") {
        if (!value.empty() && !is_ipv4_literal(value)) return fail(err, "robot_ip is not an IPv4 address: " + value);
        c.robot_ip = value;
    } else if (key == "robot_port") {
        long v;
        if (!parse_int(value, &v) || v < 1 || v > 65535) return fail(err, "robot_port must be 1..65535: " + value);
        if (ntb::port_forbidden(static_cast<int>(v)))
            return fail(err, "robot_port " + value + " belongs to the robot's own teleop stack");
        c.robot_port = static_cast<int>(v);
    } else if (key == "rate_hz") {
        double v;
        if (!parse_double(value, &v) || v < 1.0 || v > 500.0) return fail(err, "rate_hz must be 1..500: " + value);
        c.rate_hz = v;
    } else if (key == "passthrough") {
        if (value != "auto" && value != "alpha_blend" && value != "fb" && value != "off")
            return fail(err, "passthrough must be auto|alpha_blend|fb|off: " + value);
        c.passthrough = value;
    } else if (key == "keep_running_unworn") {
        if (!parse_bool(value, &c.keep_running_unworn)) return fail(err, "keep_running_unworn must be true|false: " + value);
    } else if (key == "stale_ms") {
        double v;
        if (!parse_double(value, &v) || v < 20.0 || v > 1000.0) return fail(err, "stale_ms must be 20..1000: " + value);
        c.stale_ms = v;
    } else if (key == "pose_time") {
        if (value != "now" && value != "display") return fail(err, "pose_time must be now|display: " + value);
        c.pose_time = value;
    } else if (key == "body_require_tracked") {
        if (!parse_bool(value, &c.body_require_tracked)) return fail(err, "body_require_tracked must be true|false: " + value);
    } else if (key == "reference_space") {
        if (value != "auto" && value != "local_floor" && value != "stage" && value != "local")
            return fail(err, "reference_space must be auto|local_floor|stage|local: " + value);
        c.reference_space = value;
    } else if (key == "discovery_port") {
        // Stored by the setup screen in the shared settings file; the native side only validates it.
        long v;
        if (!parse_int(value, &v) || v < 1024 || v > 65535 || ntb::port_forbidden(static_cast<int>(v)))
            return fail(err, "discovery_port must be 1024..65535 and not a robot teleop port: " + value);
        c.discovery_port = static_cast<int>(v);
    } else if (key == "head_control") {
        // Used by the setup screen only (sent to the robot in the session hello).
        if (value != "operator" && value != "hands" && value != "locked")
            return fail(err, "head_control must be operator, hands or locked: " + value);
    } else if (key == "no_sensors") {
        // Used by the setup screen only (sent to the robot in the session options).
        if (value != "true" && value != "false" && value != "1" && value != "0" && value != "yes" && value != "no" &&
            value != "on" && value != "off")
            return fail(err, "no_sensors must be true or false: " + value);
    } else if (key == "head_tilt") {
        // Used by the setup screen only: the tilt (degrees) of the robot's head in "set position" mode.
        long v;
        if (!parse_int(value, &v) || v < -30 || v > 60) return fail(err, "head_tilt must be -30..60: " + value);
    } else {
        return fail(err, "unknown key: " + key);
    }
    return true;
}

void config_parse_text(Config& c, const std::string& text, std::vector<std::string>* errors) {
    std::istringstream in(text);
    std::string line;
    int n = 0;
    while (std::getline(in, line)) {
        ++n;
        size_t hash = line.find_first_of("#;");
        if (hash != std::string::npos) line.erase(hash);
        line = trim(line);
        if (line.empty() || line.front() == '[') continue;  // blank, comment or INI section header
        size_t eq = line.find('=');
        std::string err;
        if (eq == std::string::npos) {
            err = "missing '='";
        } else {
            config_set(c, trim(line.substr(0, eq)), line.substr(eq + 1), &err);
        }
        if (!err.empty() && errors) errors->push_back("line " + std::to_string(n) + ": " + err);
    }
}

bool config_validate(const Config& c, std::string* err) {
    if (!c.robot_ip.empty() && !is_ipv4_literal(c.robot_ip)) return fail(err, "robot_ip is not an IPv4 address");
    if (c.robot_port < 1 || c.robot_port > 65535 || ntb::port_forbidden(c.robot_port))
        return fail(err, "robot_port not allowed");
    if (!(c.rate_hz >= 1.0 && c.rate_hz <= 500.0)) return fail(err, "rate_hz out of range");
    return true;
}

std::string config_describe(const Config& c) {
    std::ostringstream o;
    o << "robot_ip=" << (c.robot_ip.empty() ? "(unset)" : c.robot_ip) << " robot_port=" << c.robot_port
      << " rate_hz=" << c.rate_hz << " passthrough=" << c.passthrough
      << " keep_running_unworn=" << (c.keep_running_unworn ? "true" : "false") << " stale_ms=" << c.stale_ms
      << " pose_time=" << c.pose_time << " body_require_tracked=" << (c.body_require_tracked ? "true" : "false")
      << " reference_space=" << c.reference_space;
    return o.str();
}
