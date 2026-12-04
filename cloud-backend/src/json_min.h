#pragma once

#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <string>
#include <string_view>
#include <vector>

namespace cyime_json {

struct Value {
    enum Type { Null, Bool, Number, String, Array, Object } type = Null;
    bool b = false;
    double num = 0.0;
    std::string str;
    std::vector<Value> arr;
    std::map<std::string, Value> obj;

    bool is_null() const { return type == Null; }
    bool is_bool() const { return type == Bool; }
    bool is_num() const { return type == Number; }
    bool is_str() const { return type == String; }
    bool is_arr() const { return type == Array; }
    bool is_obj() const { return type == Object; }

    const Value* get(const std::string& k) const {
        if (type != Object) return nullptr;
        auto it = obj.find(k);
        return it == obj.end() ? nullptr : &it->second;
    }

    std::string get_str(const std::string& k, const std::string& def = "") const {
        const Value* v = get(k);
        return (v && v->type == String) ? v->str : def;
    }

    int64_t get_int(const std::string& k, int64_t def = 0) const {
        const Value* v = get(k);
        return (v && v->type == Number) ? static_cast<int64_t>(v->num) : def;
    }

    bool get_bool(const std::string& k, bool def = false) const {
        const Value* v = get(k);
        return (v && v->type == Bool) ? v->b : def;
    }
};

struct Cursor {
    const char* p;
    const char* end;

    void skip_ws() {
        while (p < end && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) ++p;
    }

    bool consume(char c) {
        skip_ws();
        if (p < end && *p == c) {
            ++p;
            return true;
        }
        return false;
    }

    static void append_utf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0x10FFFF) {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    static int hex_val(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    bool parse_hex4(uint32_t& out) {
        if (p + 4 > end) return false;
        uint32_t v = 0;
        for (int i = 0; i < 4; ++i) {
            int h = hex_val(p[i]);
            if (h < 0) return false;
            v = (v << 4) | static_cast<uint32_t>(h);
        }
        p += 4;
        out = v;
        return true;
    }

    bool parse_string(std::string& out) {
        skip_ws();
        if (p >= end || *p != '"') return false;
        ++p;
        out.clear();
        while (p < end) {
            char c = *p++;
            if (c == '"') return true;
            if (c == '\\') {
                if (p >= end) return false;
                char e = *p++;
                switch (e) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        uint32_t cp = 0;
                        if (!parse_hex4(cp)) return false;
                        if (cp >= 0xD800 && cp <= 0xDBFF && p + 6 <= end && p[0] == '\\' && p[1] == 'u') {
                            p += 2;
                            uint32_t low = 0;
                            if (!parse_hex4(low)) return false;
                            if (low >= 0xDC00 && low <= 0xDFFF) {
                                cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
                            }
                        }
                        append_utf8(out, cp);
                        break;
                    }
                    default: return false;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    bool parse_number(double& out) {
        skip_ws();
        if (p >= end) return false;
        const char* start = p;
        if (*p == '-') ++p;
        if (p >= end || !std::isdigit(static_cast<unsigned char>(*p))) return false;
        while (p < end && std::isdigit(static_cast<unsigned char>(*p))) ++p;
        if (p < end && *p == '.') {
            ++p;
            while (p < end && std::isdigit(static_cast<unsigned char>(*p))) ++p;
        }
        if (p < end && (*p == 'e' || *p == 'E')) {
            ++p;
            if (p < end && (*p == '+' || *p == '-')) ++p;
            while (p < end && std::isdigit(static_cast<unsigned char>(*p))) ++p;
        }
        std::string tmp(start, static_cast<size_t>(p - start));
        char* ep = nullptr;
        out = std::strtod(tmp.c_str(), &ep);
        return ep && *ep == '\0';
    }

    bool parse_uint64(uint64_t& out) {
        skip_ws();
        if (p >= end || !std::isdigit(static_cast<unsigned char>(*p))) return false;
        uint64_t v = 0;
        while (p < end && std::isdigit(static_cast<unsigned char>(*p))) {
            v = v * 10 + static_cast<uint64_t>(*p - '0');
            ++p;
        }
        out = v;
        return true;
    }

    bool skip_value() {
        skip_ws();
        if (p >= end) return false;
        char c = *p;
        if (c == '"') {
            std::string dummy;
            return parse_string(dummy);
        }
        if (c == '{') {
            ++p;
            skip_ws();
            if (p < end && *p == '}') { ++p; return true; }
            std::string k;
            while (true) {
                if (!parse_string(k)) return false;
                if (!consume(':')) return false;
                if (!skip_value()) return false;
                if (consume(',')) continue;
                return consume('}');
            }
        }
        if (c == '[') {
            ++p;
            skip_ws();
            if (p < end && *p == ']') { ++p; return true; }
            while (true) {
                if (!skip_value()) return false;
                if (consume(',')) continue;
                return consume(']');
            }
        }
        if (c == 't' && p + 4 <= end && std::memcmp(p, "true", 4) == 0) { p += 4; return true; }
        if (c == 'f' && p + 5 <= end && std::memcmp(p, "false", 5) == 0) { p += 5; return true; }
        if (c == 'n' && p + 4 <= end && std::memcmp(p, "null", 4) == 0) { p += 4; return true; }
        double num = 0;
        return parse_number(num);
    }

    bool parse_value(Value& v) {
        skip_ws();
        if (p >= end) return false;
        char c = *p;
        if (c == '"') {
            v.type = Value::String;
            return parse_string(v.str);
        }
        if (c == '{') {
            v.type = Value::Object;
            ++p;
            skip_ws();
            if (p < end && *p == '}') { ++p; return true; }
            std::string key;
            while (true) {
                if (!parse_string(key)) return false;
                if (!consume(':')) return false;
                Value val;
                if (!parse_value(val)) return false;
                v.obj[std::move(key)] = std::move(val);
                if (consume(',')) continue;
                return consume('}');
            }
        }
        if (c == '[') {
            v.type = Value::Array;
            ++p;
            skip_ws();
            if (p < end && *p == ']') { ++p; return true; }
            while (true) {
                Value elem;
                if (!parse_value(elem)) return false;
                v.arr.push_back(std::move(elem));
                if (consume(',')) continue;
                return consume(']');
            }
        }
        if (c == 't' && p + 4 <= end && std::memcmp(p, "true", 4) == 0) {
            v.type = Value::Bool; v.b = true; p += 4; return true;
        }
        if (c == 'f' && p + 5 <= end && std::memcmp(p, "false", 5) == 0) {
            v.type = Value::Bool; v.b = false; p += 5; return true;
        }
        if (c == 'n' && p + 4 <= end && std::memcmp(p, "null", 4) == 0) {
            v.type = Value::Null; p += 4; return true;
        }
        v.type = Value::Number;
        return parse_number(v.num);
    }
};

inline bool parse(std::string_view text, Value& out) {
    Cursor cur{text.data(), text.data() + text.size()};
    if (!cur.parse_value(out)) return false;
    cur.skip_ws();
    return cur.p == cur.end;
}

inline std::string quote(std::string_view s) {
    std::string out;
    out.reserve(s.size() + 2);
    out.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    out.push_back('"');
    return out;
}

}  // namespace cyime_json
