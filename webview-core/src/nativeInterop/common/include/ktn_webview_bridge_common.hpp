#ifndef KTNATIVE_WEBVIEW_BRIDGE_COMMON_HPP
#define KTNATIVE_WEBVIEW_BRIDGE_COMMON_HPP

#include <algorithm>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <string>
#include <string_view>

namespace ktn::webview_bridge {

constexpr int kNavigationAllow = 0;
constexpr int kNavigationCancel = 1;
constexpr int kNavigationOpenExternal = 2;

constexpr int kProfileModeDefault = 0;
constexpr int kProfileModeEphemeral = 1;
constexpr int kProfileModePersistent = 2;

constexpr unsigned int kMouseButtonLeft = 1;
constexpr unsigned int kMouseButtonMiddle = 2;
constexpr unsigned int kMouseButtonRight = 3;

namespace compose_key {
constexpr long long kKeyV = 9;
constexpr long long kReturn = 36;
constexpr long long kTab = 48;
constexpr long long kSpace = 49;
constexpr long long kBackspace = 51;
constexpr long long kEscape = 53;
constexpr long long kMetaRight = 54;
constexpr long long kMetaLeft = 55;
constexpr long long kShiftLeft = 56;
constexpr long long kAltLeft = 58;
constexpr long long kControlLeft = 59;
constexpr long long kShiftRight = 60;
constexpr long long kAltRight = 61;
constexpr long long kControlRight = 62;
constexpr long long kHome = 115;
constexpr long long kPageUp = 116;
constexpr long long kDelete = 117;
constexpr long long kEnd = 119;
constexpr long long kPageDown = 121;
constexpr long long kArrowLeft = 123;
constexpr long long kArrowRight = 124;
constexpr long long kArrowDown = 125;
constexpr long long kArrowUp = 126;
} // namespace compose_key

inline char compose_key_to_ascii_lower(long long key) {
    switch (key) {
        case 0: return 'a'; case 11: return 'b'; case 8: return 'c'; case 2: return 'd';
        case 14: return 'e'; case 3: return 'f'; case 5: return 'g'; case 4: return 'h';
        case 34: return 'i'; case 38: return 'j'; case 40: return 'k'; case 37: return 'l';
        case 46: return 'm'; case 45: return 'n'; case 31: return 'o'; case 35: return 'p';
        case 12: return 'q'; case 15: return 'r'; case 1: return 's'; case 17: return 't';
        case 32: return 'u'; case 9: return 'v'; case 13: return 'w'; case 7: return 'x';
        case 16: return 'y'; case 6: return 'z';
        case 29: return '0'; case 18: return '1'; case 19: return '2'; case 20: return '3';
        case 21: return '4'; case 23: return '5'; case 22: return '6'; case 26: return '7';
        case 28: return '8'; case 25: return '9';
        case compose_key::kSpace: return ' ';
        default: return 0;
    }
}

inline void append_json_string(std::string &output, std::string_view value) {
    output.push_back('"');
    for (const char raw : value) {
        const auto ch = static_cast<unsigned char>(raw);
        switch (ch) {
            case '\\': output += "\\\\"; break;
            case '"': output += "\\\""; break;
            case '\b': output += "\\b"; break;
            case '\f': output += "\\f"; break;
            case '\n': output += "\\n"; break;
            case '\r': output += "\\r"; break;
            case '\t': output += "\\t"; break;
            default:
                if (ch < 0x20) {
                    char escaped[7]{};
                    std::snprintf(escaped, sizeof(escaped), "\\u%04x", ch);
                    output += escaped;
                } else {
                    output.push_back(raw);
                }
                break;
        }
    }
    output.push_back('"');
}

inline void append_json_string_or_null(std::string &output, const char *value) {
    if (!value) {
        output += "null";
        return;
    }
    append_json_string(output, std::string_view(value));
}

class JsonObjectBuilder {
public:
    JsonObjectBuilder() : json_("{") {}

    void add_string(std::string_view key, std::string_view value) {
        if (key.empty()) return;
        if (!first_) json_.push_back(',');
        first_ = false;
        append_json_string(json_, key);
        json_.push_back(':');
        append_json_string(json_, value);
    }

    std::string finish() {
        json_.push_back('}');
        return std::move(json_);
    }

private:
    std::string json_;
    bool first_ = true;
};

struct CookieJsonEntry {
    const char *name = nullptr;
    const char *value = nullptr;
    const char *domain = nullptr;
    const char *path = nullptr;
    long long expires_at_millis = -1;
    bool secure = false;
    bool http_only = false;
    int same_site = 0;
};

inline void append_cookie_json(
    std::string &json,
    bool &first,
    const CookieJsonEntry &cookie
) {
    if (!first) json.push_back(',');
    first = false;
    json += "{\"name\":";
    append_json_string_or_null(json, cookie.name);
    json += ",\"value\":";
    append_json_string_or_null(json, cookie.value);
    json += ",\"domain\":";
    append_json_string_or_null(json, cookie.domain);
    json += ",\"path\":";
    append_json_string_or_null(json, cookie.path);
    json += ",\"expiresAtMillis\":";
    json += std::to_string(cookie.expires_at_millis);
    json += ",\"secure\":";
    json += cookie.secure ? "true" : "false";
    json += ",\"httpOnly\":";
    json += cookie.http_only ? "true" : "false";
    json += ",\"sameSite\":";
    json += std::to_string(cookie.same_site);
    json.push_back('}');
}

inline void copy_rgba32_rows(
    const unsigned char *src,
    std::size_t src_stride,
    unsigned char *dst,
    std::size_t dst_stride,
    int width,
    int height
) {
    const std::size_t row_bytes = static_cast<std::size_t>(width) * 4;
    for (int row = 0; row < height; ++row) {
        std::memcpy(
            dst + static_cast<std::size_t>(row) * dst_stride,
            src + static_cast<std::size_t>(row) * src_stride,
            row_bytes
        );
    }
}

inline void resample_rgba32_rows(
    const unsigned char *src,
    int src_width,
    int src_height,
    std::size_t src_stride,
    unsigned char *dst,
    int dst_width,
    int dst_height,
    std::size_t dst_stride
) {
    for (int row = 0; row < dst_height; ++row) {
        const int src_y = std::min(src_height - 1, row * src_height / dst_height);
        const auto *src_row = src + static_cast<std::size_t>(src_y) * src_stride;
        auto *dst_row = dst + static_cast<std::size_t>(row) * dst_stride;
        for (int col = 0; col < dst_width; ++col) {
            const int src_x = std::min(src_width - 1, col * src_width / dst_width);
            std::memcpy(
                dst_row + static_cast<std::size_t>(col) * 4,
                src_row + static_cast<std::size_t>(src_x) * 4,
                4
            );
        }
    }
}

inline void blit_rgba32_pixels(
    const unsigned char *src,
    int src_width,
    int src_height,
    std::size_t src_stride,
    unsigned char *dst,
    int dst_width,
    int dst_height,
    std::size_t dst_stride
) {
    if (src_width == dst_width && src_height == dst_height) {
        copy_rgba32_rows(src, src_stride, dst, dst_stride, dst_width, dst_height);
        return;
    }
    resample_rgba32_rows(
        src, src_width, src_height, src_stride,
        dst, dst_width, dst_height, dst_stride
    );
}

} // namespace ktn::webview_bridge

#endif
