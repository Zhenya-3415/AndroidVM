package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

// Меню «Данные и кэш»: сброс настроек и очистка логов. Каждое действие переспрашивается
object DataDialog {

    // onSettingsReset: настройки изменились (язык и тема могли поменяться), экран нужно пересоздать
    fun show(activity: Activity, onSettingsReset: () -> Unit) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        // Лист действий iOS: группа с заголовком и действиями, ниже отдельной плашкой «Отмена»
        val group = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.getDrawable(R.drawable.dialog_background)
            clipToOutline = true
        }
        group.addView(
            TextView(activity).apply {
                setText(R.string.settings_data)
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(activity.getColor(R.color.dock_inactive))
                setPadding(activity.dp(20), activity.dp(16), activity.dp(20), activity.dp(14))
            }
        )
        group.addView(IosDialog.hairline(activity))
        group.addView(action(activity, R.string.data_reset, R.color.danger) {
            dialog.dismiss()
            ConfirmDialog.show(activity) { resetSettings(activity, onSettingsReset) }
        })
        group.addView(IosDialog.hairline(activity))
        group.addView(action(activity, R.string.data_clear, R.color.dock_active) {
            dialog.dismiss()
            ConfirmDialog.show(activity, R.string.confirm_clear_warning) { clearCache(activity) }
        })

        // Плашка «Отмена»: скруглённая карточка, внутри обычное действие с подсветкой нажатия
        val cancel = LinearLayout(activity).apply {
            background = activity.getDrawable(R.drawable.dialog_background)
            clipToOutline = true
            addView(
                action(activity, android.R.string.cancel, R.color.dock_active, bold = true) { dialog.dismiss() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(12), 0, activity.dp(12), activity.dp(12))
        }
        root.addView(group, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(
            cancel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(56)).apply { topMargin = activity.dp(8) }
        )

        dialog.setContentView(root)
        IosDialog.style(dialog, sheet = true)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    // Заводские значения всех настроек, включая «первоначальная настройка пройдена»: после пересоздания
    // экрана MainActivity снова откроет настройку. Скачанное обновление не затрагивается
    private fun resetSettings(activity: Activity, onSettingsReset: () -> Unit) {
        Native.nativeResetSettings()
        Native.nativeFlush()
        Toast.makeText(activity, R.string.data_reset_done, Toast.LENGTH_SHORT).show()
        onSettingsReset()
    }

    // Журналы, записи logcat, краш-архивы, улики и временные файлы. Настройки и скачанное обновление не трогаются
    private fun clearCache(activity: Activity) {
        thread {
            var freed = Native.nativeClearCache()
            for (name in listOf("shared", "bugreport")) freed += wipe(File(activity.cacheDir, name))
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                val text = Formatter.formatShortFileSize(activity, freed)
                Toast.makeText(activity, activity.getString(R.string.data_clear_done, text), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun wipe(dir: File): Long {
        if (!dir.exists()) return 0L
        val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        dir.deleteRecursively()
        return size
    }

    // Действие листа: текст по центру, 20sp, как в iOS
    private fun action(activity: Activity, label: Int, color: Int, bold: Boolean = false, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            setText(label)
            gravity = Gravity.CENTER
            textSize = 19f
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            setTextColor(activity.getColor(color))
            minimumHeight = activity.dp(56)
            background = activity.getDrawable(R.drawable.pref_row_background)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
