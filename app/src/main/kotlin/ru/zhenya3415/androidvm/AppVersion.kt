package ru.zhenya3415.androidvm

import android.content.Context

// Версия вида «1.0.0-b1»: целевая версия, b/r (бета или релиз), номер.
// Для показа превращается в «1.0.0 • Beta №1». Без зависимостей от UI
object AppVersion {

    private val PATTERN = Regex("""(\d+(?:\.\d+)*)-([br])(\d+)""")

    fun display(context: Context, versionName: String): String {
        val match = PATTERN.matchEntire(versionName) ?: return versionName
        val (target, kind, number) = match.destructured
        val format = if (kind == "b") R.string.version_beta else R.string.version_release
        return context.getString(format, target, number.toInt())
    }
}
