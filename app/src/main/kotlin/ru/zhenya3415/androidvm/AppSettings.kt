package ru.zhenya3415.androidvm

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import java.util.Locale

enum class UpdateChannel { RELEASES, BETA }

// Пресеты графики: низкая — без эффектов; средняя — размытие; высокая — размытие и Liquid Glass; максимальная — ещё и физическое стекло
enum class GraphicsQuality { LOW, MEDIUM, HIGH, MAX, CUSTOM }

enum class LogLevel { OFF, INFO, WARNING, ERROR, DEBUG }

enum class AppLanguage(val tag: String?) {
    SYSTEM(null), RU("ru"), EN("en")
}

enum class AppTheme { SYSTEM, LIGHT, DARK }

// Настройки менеджера: тонкая обёртка над нативным хранилищем (settings.json).
// Значения проверяются и сохраняются в ядре; enum передаются по имени
class AppSettings(@Suppress("UNUSED_PARAMETER") context: Context) {

    // Первоначальная настройка пройдена
    var setupDone: Boolean
        get() = Native.nativeGetBool("setup_done")
        set(value) { Native.nativeSetBool("setup_done", value) }

    // Показываются ли «Параметры разработчика» в настройках
    var developerMode: Boolean
        get() = Native.nativeGetBool("developer_mode")
        set(value) { Native.nativeSetBool("developer_mode", value) }

    var checkUpdates: Boolean
        get() = Native.nativeGetBool("check_updates")
        set(value) { Native.nativeSetBool("check_updates", value) }

    var updateChannel: UpdateChannel
        get() = readEnum("update_channel", UpdateChannel.RELEASES)
        set(value) { Native.nativeSetString("update_channel", value.name) }

    var logLevel: LogLevel
        get() = readEnum("log_level", LogLevel.INFO)
        set(value) { Native.nativeSetString("log_level", value.name) }

    // Автоудаление краш-отчётов и сохранённых логов в /sdcard/AVM: хранить столько дней, 0 — по сроку не удалять.
    // Допустимо 0, 1, 3, 7, 14, 30 (по умолчанию), 90. Применяется при запуске
    var autoDeleteDays: Int
        get() = Native.nativeGetString("autodelete_days").toIntOrNull()?.takeIf { it in AUTODELETE_DAYS } ?: 30
        set(value) { Native.nativeSetString("autodelete_days", value.toString()) }

    var language: AppLanguage
        get() = readEnum("language", AppLanguage.SYSTEM)
        set(value) { Native.nativeSetString("language", value.name) }

    var theme: AppTheme
        get() = readEnum("theme", AppTheme.SYSTEM)
        set(value) { Native.nativeSetString("theme", value.name) }

    // Размытие под верхней панелью и нижним доком (когда он не плавающий)
    var blur: Boolean
        get() = Native.nativeGetBool("blur")
        set(value) { Native.nativeSetBool("blur", value) }

    // Liquid Glass: стекло с преломлением для плавающего дока
    var liquidGlass: Boolean
        get() = Native.nativeGetBool("liquid_glass")
        set(value) { Native.nativeSetBool("liquid_glass", value) }

    // Физическое стекло (трассировка луча, модуль glassphysics) вместо линзы KernelSU в плавающем доке
    var physicalGlass: Boolean
        get() = Native.nativeGetBool("physical_glass")
        set(value) { Native.nativeSetBool("physical_glass", value) }

    // Пресет «Графика интерфейса» — набор значений blur / Liquid Glass / физического стекла. Хранится не отдельным
    // ключом: пресет определяется по текущим значениям, а если они не совпадают ни с одним — это CUSTOM («Своя»)
    var graphicsQuality: GraphicsQuality
        get() = when {
            !blur && !liquidGlass && !physicalGlass -> GraphicsQuality.LOW
            blur && !liquidGlass && !physicalGlass -> GraphicsQuality.MEDIUM
            blur && floatingDock && liquidGlass && !physicalGlass -> GraphicsQuality.HIGH
            blur && floatingDock && liquidGlass && physicalGlass -> GraphicsQuality.MAX
            else -> GraphicsQuality.CUSTOM
        }
        set(value) {
            when (value) {
                GraphicsQuality.LOW -> { blur = false; liquidGlass = false; physicalGlass = false }
                GraphicsQuality.MEDIUM -> { blur = true; liquidGlass = false; physicalGlass = false }
                GraphicsQuality.HIGH -> { blur = true; floatingDock = true; liquidGlass = true; physicalGlass = false }
                GraphicsQuality.MAX -> { blur = true; floatingDock = true; liquidGlass = true; physicalGlass = true }
                GraphicsQuality.CUSTOM -> Unit
            }
        }

    // Плавающий док (по умолчанию включён)
    var floatingDock: Boolean
        get() = Native.nativeGetBool("floating_dock")
        set(value) { Native.nativeSetBool("floating_dock", value) }

    // Через сколько дней напомнить об отложенном обновлении: 1, 3, 7, 14 или 30 (в ядре хранится строкой-перечислением).
    // Значение, сохранённое прежней версией (1..30), округляется до ближайшего из списка
    var remindDays: Int
        get() {
            val stored = Native.nativeGetString("update_remind_days").toIntOrNull() ?: return 3
            return REMIND_DAYS.minByOrNull { kotlin.math.abs(it - stored) } ?: 3
        }
        set(value) { Native.nativeSetString("update_remind_days", value.coerceIn(1, 30).toString()) }

    // Прозрачность Liquid Glass, 0..10 (в ядре хранится строкой-перечислением)
    var glassClarity: Int
        get() = Native.nativeGetString("glass_clarity").toIntOrNull()?.coerceIn(0, 10) ?: 5
        set(value) { Native.nativeSetString("glass_clarity", value.coerceIn(0, 10).toString()) }

    private inline fun <reified T : Enum<T>> readEnum(key: String, default: T): T {
        val name = Native.nativeGetString(key)
        return enumValues<T>().firstOrNull { it.name == name } ?: default
    }

    companion object {

        val REMIND_DAYS = listOf(1, 3, 7, 14, 30)
        val AUTODELETE_DAYS = listOf(0, 1, 3, 7, 14, 30, 90)

        // Подмена языка и темы интерфейса. Вызывать из Activity.attachBaseContext
        fun wrap(base: Context): Context {
            val settings = AppSettings(base)
            val tag = settings.language.tag
            val night = when (settings.theme) {
                AppTheme.SYSTEM -> null
                AppTheme.LIGHT -> Configuration.UI_MODE_NIGHT_NO
                AppTheme.DARK -> Configuration.UI_MODE_NIGHT_YES
            }
            // После возврата на «Системный» форматирование чисел не должно остаться на прежнем языке
            if (tag == null) Locale.setDefault(Resources.getSystem().configuration.locales[0])
            if (tag == null && night == null) return base

            val config = Configuration(base.resources.configuration)
            if (tag != null) {
                val locale = Locale.forLanguageTag(tag)
                Locale.setDefault(locale)
                config.setLocales(LocaleList(locale))
            }
            if (night != null) {
                // Ресурсы values-night подхватываются по этому флагу
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            return base.createConfigurationContext(config)
        }
    }
}
