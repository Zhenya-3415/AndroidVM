// Author: @Zhenya3415 (TG)
#pragma once
#include "../core/fs.h"
#include "../core/supervisor.h"

namespace avm {

// Модули сбора информации для вкладки «Главная». Результаты — пары ключ/значение с КОДАМИ
// (не текстом для пользователя): локализация и оформление остаются на стороне интерфейса.
//
// device  — модель, Android, ядро, архитектура
// security — SELinux, root, менеджер root
// virt    — гипервизор и AVF            (зависит от security: root уточняет поиск /dev/kvm и др.)
// support — итоговый статус поддержки   (зависит от device и virt)
bool deviceModule(ModuleContext& ctx);
bool securityModule(ModuleContext& ctx);
bool virtModule(ModuleContext& ctx);
bool supportModule(ModuleContext& ctx);

// Чистая логика для virt: ответ «vm info» и итог по AVF
struct VmInfo {
    bool known = false;         // удалось разобрать ответ
    bool nonProtected = false;  // обычные ВМ
    bool protectedVm = false;   // защищённые ВМ
};
VmInfo parseVmInfo(const std::string& output);

// Каждое утверждение — Yes/No/Unknown. «Нет» разрешено только при реальной проверке (ENOENT, ответ AVF,
// корневой обход /dev), «не смог проверить» — всегда Unknown
struct AvfEvidence {
    Tri feature = Tri::Unknown;  // системная функция virtualization_framework
    Tri apex = Tri::Unknown;     // APEX com.android.virt
    bool vmTool = false;         // утилита vm ответила
    Tri vm = Tri::Unknown;       // обычные ВМ: ПОДТВЕРЖДЕНО (vm info или узел в /dev + свойство) или опровергнуто
    bool claimed = false;        // система лишь заявляет поддержку (свойства), подтвердить не удалось
    bool protectedVm = false;    // защищённые ВМ подтверждены
};
// full / partial / unverified / none / unknown
std::string computeAvf(const AvfEvidence& e);

// Чистая логика для support (без Android), вынесена для тестов
enum class Arch { Arm64, Other, Unknown };
Arch classifyArch(const std::string& value);
// hvNode: «true» узел гипервизора есть, «false» проверено с root и узла нет, «unknown» проверить не смогли.
// Итог: full / partial / unverified / none / unknown
std::string computeSupport(const std::string& hvNode, const std::string& avf, Arch cpu, Arch system);

}  // namespace avm
