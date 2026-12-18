package ru.zhenya3415.androidvm

import android.app.Activity
import android.os.Bundle
import android.view.View

// Экран «Настройки»: блоки-карточки в стиле KernelSU
class SettingsPage(
    private val activity: Activity,
    private val settings: AppSettings,
    private val onLanguageChanged: () -> Unit,
    private val onOpenAbout: () -> Unit,
    private val onOpenTheme: () -> Unit,
    private val onOpenPermissions: () -> Unit,
    private val onOpenDeveloper: () -> Unit,
    private val onCheckUpdates: () -> Unit,
) {
    private var updatesExpanded = false

    fun setup(savedState: Bundle?) {
        updatesExpanded = savedState?.getBoolean(KEY_UPDATES_EXPANDED) ?: false

        setupUpdatesRow()

        bindChannelRow(activity, settings)
        setupRemindRow()
        DropdownPopup.bind(
            activity = activity,
            rowId = R.id.row_autodelete,
            valueId = R.id.autodelete_value,
            options = listOf(
                0 to R.string.autodelete_off,
                1 to R.string.remind_1d,
                3 to R.string.remind_3d,
                7 to R.string.remind_7d,
                14 to R.string.remind_14d,
                30 to R.string.remind_30d,
                90 to R.string.autodelete_90d,
            ),
            current = { settings.autoDeleteDays },
            onPick = { settings.autoDeleteDays = it },
        )
        bindLanguageRow(activity, settings, onLanguageChanged)

        activity.findViewById<View>(R.id.row_developer).setOnClickListener { onOpenDeveloper() }
        refreshDeveloper()
        activity.findViewById<View>(R.id.row_style_theme).setOnClickListener { onOpenTheme() }
        activity.findViewById<View>(R.id.row_permissions).setOnClickListener { onOpenPermissions() }
        activity.findViewById<View>(R.id.row_send_logs).setOnClickListener { LogActions.send(activity) }
        activity.findViewById<View>(R.id.row_data).setOnClickListener { DataDialog.show(activity, onLanguageChanged) }
        activity.findViewById<View>(R.id.row_about).setOnClickListener { onOpenAbout() }
        activity.findViewById<View>(R.id.row_check_updates_now).setOnClickListener { onCheckUpdates() }
    }

    // «Параметры разработчика» видны только после включения в «О приложении»
    fun refreshDeveloper() {
        activity.findViewById<View>(R.id.row_developer).visibility = if (settings.developerMode) View.VISIBLE else View.GONE
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean(KEY_UPDATES_EXPANDED, updatesExpanded)
    }

    // «Проверять наличие обновлений»: нажатие на строку раскрывает описание, тумблер — включает
    private fun setupUpdatesRow() {
        val row = activity.findViewById<View>(R.id.row_check_updates)
        val summary = activity.findViewById<View>(R.id.check_updates_summary)
        val arrow = activity.findViewById<View>(R.id.check_updates_arrow)
        val toggle = activity.findViewById<IosSwitch>(R.id.check_updates_switch)

        toggle.isChecked = settings.checkUpdates
        toggle.setOnCheckedChangeListener { _, checked -> settings.checkUpdates = checked }

        val collapsible = Collapsible(summary, arrow)
        collapsible.set(updatesExpanded, animate = false)
        row.setOnClickListener {
            updatesExpanded = !updatesExpanded
            collapsible.set(updatesExpanded, animate = true)
        }
    }

    // Интервал напоминания об отложенном обновлении: список из пяти значений
    private fun setupRemindRow() {
        DropdownPopup.bind(
            activity = activity,
            rowId = R.id.row_remind,
            valueId = R.id.remind_value,
            options = listOf(
                1 to R.string.remind_1d,
                3 to R.string.remind_3d,
                7 to R.string.remind_7d,
                14 to R.string.remind_14d,
                30 to R.string.remind_30d,
            ),
            current = { settings.remindDays },
            onPick = { settings.remindDays = it },
        )
    }

    private companion object {
        const val KEY_UPDATES_EXPANDED = "settings_updates_expanded"
    }
}
