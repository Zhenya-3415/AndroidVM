// Author: @Zhenya3415 (TG)
#pragma once
#include <string>
#include <utility>
#include <vector>

namespace avm {

// Небольшой JSON для settings.json, machine-settings.json и ответов модулей.
// Порядок ключей объекта сохраняется.
class Json {
public:
    enum class Type { Null, Bool, Number, String, Array, Object };

    Json() = default;
    static Json null() { return Json(); }
    static Json boolean(bool v);
    static Json number(double v);
    static Json string(const std::string& v);
    static Json array();
    static Json object();

    Type type() const { return type_; }
    bool isNull() const { return type_ == Type::Null; }
    bool isBool() const { return type_ == Type::Bool; }
    bool isNumber() const { return type_ == Type::Number; }
    bool isString() const { return type_ == Type::String; }
    bool isArray() const { return type_ == Type::Array; }
    bool isObject() const { return type_ == Type::Object; }

    bool asBool(bool def = false) const { return isBool() ? bool_ : def; }
    double asNumber(double def = 0) const { return isNumber() ? num_ : def; }
    const std::string& asString() const;

    // Объект
    const Json* find(const std::string& key) const;
    Json& set(const std::string& key, Json value);  // добавляет или заменяет
    bool erase(const std::string& key);
    const std::vector<std::pair<std::string, Json>>& items() const { return obj_; }

    // Массив
    void push(Json value);
    const std::vector<Json>& elems() const { return arr_; }

    // indent < 0 — в одну строку
    std::string dump(int indent = 2) const;
    static bool parse(const std::string& text, Json* out, std::string* error);

private:
    void dumpTo(std::string* out, int indent, int level) const;

    Type type_ = Type::Null;
    bool bool_ = false;
    double num_ = 0;
    std::string str_;
    std::vector<Json> arr_;
    std::vector<std::pair<std::string, Json>> obj_;
};

}  // namespace avm
