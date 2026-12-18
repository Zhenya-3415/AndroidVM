// Author: @Zhenya3415 (TG)
#include "json.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>

#include "common.h"

namespace avm {

Json Json::boolean(bool v) {
    Json j;
    j.type_ = Type::Bool;
    j.bool_ = v;
    return j;
}
Json Json::number(double v) {
    Json j;
    j.type_ = Type::Number;
    j.num_ = v;
    return j;
}
Json Json::string(const std::string& v) {
    Json j;
    j.type_ = Type::String;
    j.str_ = v;
    return j;
}
Json Json::array() {
    Json j;
    j.type_ = Type::Array;
    return j;
}
Json Json::object() {
    Json j;
    j.type_ = Type::Object;
    return j;
}

const std::string& Json::asString() const {
    static const std::string kEmpty;
    return isString() ? str_ : kEmpty;
}

const Json* Json::find(const std::string& key) const {
    if (!isObject()) return nullptr;
    for (const auto& kv : obj_) {
        if (kv.first == key) return &kv.second;
    }
    return nullptr;
}

Json& Json::set(const std::string& key, Json value) {
    if (!isObject()) {
        *this = Json::object();
    }
    for (auto& kv : obj_) {
        if (kv.first == key) {
            kv.second = std::move(value);
            return kv.second;
        }
    }
    obj_.emplace_back(key, std::move(value));
    return obj_.back().second;
}

bool Json::erase(const std::string& key) {
    for (auto it = obj_.begin(); it != obj_.end(); ++it) {
        if (it->first == key) {
            obj_.erase(it);
            return true;
        }
    }
    return false;
}

void Json::push(Json value) {
    if (!isArray()) *this = Json::array();
    arr_.push_back(std::move(value));
}

// ---- Запись ----

namespace {
void escapeTo(const std::string& s, std::string* out) {
    out->push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': *out += "\\\""; break;
            case '\\': *out += "\\\\"; break;
            case '\n': *out += "\\n"; break;
            case '\r': *out += "\\r"; break;
            case '\t': *out += "\\t"; break;
            case '\b': *out += "\\b"; break;
            case '\f': *out += "\\f"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof buf, "\\u%04x", c);
                    *out += buf;
                } else {
                    out->push_back(static_cast<char>(c));
                }
        }
    }
    out->push_back('"');
}
}  // namespace

void Json::dumpTo(std::string* out, int indent, int level) const {
    auto newline = [&](int lv) {
        if (indent < 0) return;
        out->push_back('\n');
        out->append(static_cast<size_t>(indent * lv), ' ');
    };
    switch (type_) {
        case Type::Null: *out += "null"; break;
        case Type::Bool: *out += bool_ ? "true" : "false"; break;
        case Type::Number: {
            char buf[40];
            if (std::isfinite(num_) && num_ == std::floor(num_) && std::fabs(num_) < 1e15) {
                snprintf(buf, sizeof buf, "%lld", static_cast<long long>(num_));
            } else if (std::isfinite(num_)) {
                snprintf(buf, sizeof buf, "%.17g", num_);
            } else {
                snprintf(buf, sizeof buf, "null");
            }
            *out += buf;
            break;
        }
        case Type::String: escapeTo(str_, out); break;
        case Type::Array:
            if (arr_.empty()) {
                *out += "[]";
                break;
            }
            out->push_back('[');
            for (size_t i = 0; i < arr_.size(); i++) {
                if (i) out->push_back(',');
                newline(level + 1);
                arr_[i].dumpTo(out, indent, level + 1);
            }
            newline(level);
            out->push_back(']');
            break;
        case Type::Object:
            if (obj_.empty()) {
                *out += "{}";
                break;
            }
            out->push_back('{');
            for (size_t i = 0; i < obj_.size(); i++) {
                if (i) out->push_back(',');
                newline(level + 1);
                escapeTo(obj_[i].first, out);
                *out += indent < 0 ? ":" : ": ";
                obj_[i].second.dumpTo(out, indent, level + 1);
            }
            newline(level);
            out->push_back('}');
            break;
    }
}

std::string Json::dump(int indent) const {
    std::string out;
    dumpTo(&out, indent, 0);
    if (indent >= 0) out.push_back('\n');
    return out;
}

// ---- Разбор ----

namespace {

void appendUtf8(std::string* out, uint32_t cp) {
    if (cp < 0x80) {
        out->push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
        out->push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out->push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out->push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

struct Parser {
    const std::string& s;
    size_t i = 0;
    int depth = 0;
    std::string err;

    explicit Parser(const std::string& text) : s(text) {}

    bool fail(const char* msg) {
        if (err.empty()) err = format("%s at offset %zu", msg, i);
        return false;
    }
    void ws() {
        while (i < s.size() && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++;
    }
    bool literal(const char* word, Json v, Json* out) {
        size_t n = std::char_traits<char>::length(word);
        if (s.compare(i, n, word) != 0) return fail("invalid literal");
        i += n;
        *out = std::move(v);
        return true;
    }
    bool hex4(uint32_t* v) {
        if (i + 4 > s.size()) return fail("bad \\u escape");
        uint32_t r = 0;
        for (int k = 0; k < 4; k++) {
            char c = s[i + k];
            r <<= 4;
            if (c >= '0' && c <= '9') r |= static_cast<uint32_t>(c - '0');
            else if (c >= 'a' && c <= 'f') r |= static_cast<uint32_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') r |= static_cast<uint32_t>(c - 'A' + 10);
            else return fail("bad \\u escape");
        }
        i += 4;
        *v = r;
        return true;
    }
    bool str(std::string* out) {
        i++;  // "
        for (;;) {
            if (i >= s.size()) return fail("unterminated string");
            unsigned char c = static_cast<unsigned char>(s[i++]);
            if (c == '"') return true;
            if (c < 0x20) return fail("control character in string");
            if (c != '\\') {
                out->push_back(static_cast<char>(c));
                continue;
            }
            if (i >= s.size()) return fail("bad escape");
            char e = s[i++];
            switch (e) {
                case '"': out->push_back('"'); break;
                case '\\': out->push_back('\\'); break;
                case '/': out->push_back('/'); break;
                case 'b': out->push_back('\b'); break;
                case 'f': out->push_back('\f'); break;
                case 'n': out->push_back('\n'); break;
                case 'r': out->push_back('\r'); break;
                case 't': out->push_back('\t'); break;
                case 'u': {
                    uint32_t cp;
                    if (!hex4(&cp)) return false;
                    if (cp >= 0xD800 && cp <= 0xDBFF) {
                        if (s.compare(i, 2, "\\u") != 0) return fail("lone surrogate");
                        i += 2;
                        uint32_t lo;
                        if (!hex4(&lo)) return false;
                        if (lo < 0xDC00 || lo > 0xDFFF) return fail("bad surrogate pair");
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                    } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
                        return fail("lone surrogate");
                    }
                    appendUtf8(out, cp);
                    break;
                }
                default: return fail("bad escape");
            }
        }
    }
    bool number(Json* out) {
        size_t start = i;
        if (s[i] == '-') i++;
        if (i >= s.size() || !(s[i] >= '0' && s[i] <= '9')) return fail("bad number");
        if (s[i] == '0') {
            i++;
        } else {
            while (i < s.size() && s[i] >= '0' && s[i] <= '9') i++;
        }
        if (i < s.size() && s[i] == '.') {
            i++;
            if (i >= s.size() || !(s[i] >= '0' && s[i] <= '9')) return fail("bad number");
            while (i < s.size() && s[i] >= '0' && s[i] <= '9') i++;
        }
        if (i < s.size() && (s[i] == 'e' || s[i] == 'E')) {
            i++;
            if (i < s.size() && (s[i] == '+' || s[i] == '-')) i++;
            if (i >= s.size() || !(s[i] >= '0' && s[i] <= '9')) return fail("bad number");
            while (i < s.size() && s[i] >= '0' && s[i] <= '9') i++;
        }
        *out = Json::number(strtod(s.substr(start, i - start).c_str(), nullptr));
        return true;
    }
    bool value(Json* out) {
        ws();
        if (i >= s.size()) return fail("unexpected end");
        if (++depth > 64) return fail("nesting too deep");
        bool ok = valueInner(out);
        depth--;
        return ok;
    }
    bool valueInner(Json* out) {
        char c = s[i];
        if (c == '{') {
            i++;
            *out = Json::object();
            ws();
            if (i < s.size() && s[i] == '}') {
                i++;
                return true;
            }
            for (;;) {
                ws();
                if (i >= s.size() || s[i] != '"') return fail("expected key");
                std::string key;
                if (!str(&key)) return false;
                ws();
                if (i >= s.size() || s[i] != ':') return fail("expected ':'");
                i++;
                Json v;
                if (!value(&v)) return false;
                out->set(key, std::move(v));
                ws();
                if (i >= s.size()) return fail("unterminated object");
                if (s[i] == ',') {
                    i++;
                    continue;
                }
                if (s[i] == '}') {
                    i++;
                    return true;
                }
                return fail("expected ',' or '}'");
            }
        }
        if (c == '[') {
            i++;
            *out = Json::array();
            ws();
            if (i < s.size() && s[i] == ']') {
                i++;
                return true;
            }
            for (;;) {
                Json v;
                if (!value(&v)) return false;
                out->push(std::move(v));
                ws();
                if (i >= s.size()) return fail("unterminated array");
                if (s[i] == ',') {
                    i++;
                    continue;
                }
                if (s[i] == ']') {
                    i++;
                    return true;
                }
                return fail("expected ',' or ']'");
            }
        }
        if (c == '"') {
            std::string str_;
            if (!str(&str_)) return false;
            *out = Json::string(str_);
            return true;
        }
        if (c == 't') return literal("true", Json::boolean(true), out);
        if (c == 'f') return literal("false", Json::boolean(false), out);
        if (c == 'n') return literal("null", Json::null(), out);
        if (c == '-' || (c >= '0' && c <= '9')) return number(out);
        return fail("unexpected character");
    }
};

}  // namespace

bool Json::parse(const std::string& text, Json* out, std::string* error) {
    Parser p(text);
    Json result;
    bool ok = p.value(&result);
    if (ok) {
        p.ws();
        if (p.i != text.size()) ok = p.fail("trailing data");
    }
    if (!ok) {
        if (error) *error = p.err;
        return false;
    }
    *out = std::move(result);
    return true;
}

}  // namespace avm
