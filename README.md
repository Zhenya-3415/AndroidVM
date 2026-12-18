**Русский** | [English](#english)

# AndroidVM (AVM)

Менеджер виртуальных машин для Android на базе AVF. Пока это диагностика: приложение проверяет, умеет ли устройство запускать ВМ (гипервизор, AVF, root), и собирает логи. Вкладки «Машины» и «Проводник» пока заглушки.

## Возможности
- Итог поддержки с причиной и подсказкой, что делать; справка по терминам (AVF, pKVM, гипервизор) и копирование отчёта.
- Root необязателен: без него проверка неполная, на главной об этом честно сказано.
- Логи: «Отправить» или «Сохранить» (`AVM_<дата>.tar.gz`), перед отправкой показано, что внутри.
- Обновления с GitHub: меню с размером и списком изменений, загрузка с прогрессом, «Напомнить позже» (1–30 дней).

## Сборка
Нужны Android SDK, NDK и CMake 3.22.1: `./gradlew assembleDebug`.
Тесты ядра на компьютере: см. `docs/ARCHITECTURE.md`.

Архитектура: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Автор: @Zhenya3415 (TG).

---

# English

Virtual machine manager for Android built on AVF. For now it is a diagnostic tool: it checks whether the device can run VMs (hypervisor, AVF, root) and collects logs. The “Machines” and “Explorer” tabs are placeholders.

Root is optional (the check is incomplete without it). Updates come from GitHub releases with a changelog, progress and a configurable reminder (1–30 days).

Build: Android SDK, NDK and CMake 3.22.1 are required, then `./gradlew assembleDebug`. Architecture: [docs/ARCHITECTURE.en.md](docs/ARCHITECTURE.en.md).
