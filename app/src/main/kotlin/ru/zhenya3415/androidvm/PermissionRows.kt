package ru.zhenya3415.androidvm

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.TextView

// Строки разрешений (разметка view_permission_rows): общие для первоначальной настройки и экрана «Разрешения».
// Обязателен только доступ ко всем файлам (проверяется в SetupActivity и MainActivity), остальные необязательны. Статус виден всегда, выдать или перевыдать можно в любой момент
class PermissionRows(private val activity: Activity) {

    fun bind() {
        activity.findViewById<View>(R.id.row_root).setOnClickListener { RootAccess.request(activity) }
        activity.findViewById<View>(R.id.row_notifications).setOnClickListener { openNotifications() }
        activity.findViewById<View>(R.id.row_battery).setOnClickListener { openBattery() }
        activity.findViewById<View>(R.id.row_storage).setOnClickListener {
            openSettings(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
        }
        activity.findViewById<View>(R.id.row_install).setOnClickListener {
            openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
        }
    }

    fun render() {
        renderGrant(R.id.storage_value, Environment.isExternalStorageManager())
        renderGrant(R.id.install_value, UpdateInstaller.canInstall(activity))
        renderGrant(R.id.battery_value, isBatteryUnrestricted(activity))
        renderGrant(
            R.id.notifications_value,
            UpdateReminder.hasPermission(activity) &&
                activity.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() != false,
        )

        val state = RootAccess.state()
        val checking = RootAccess.isChecking()
        activity.findViewById<TextView>(R.id.root_value).setText(
            if (checking) R.string.info_loading else when (state) {
                "granted" -> R.string.root_granted
                "denied" -> R.string.root_denied
                "missing" -> R.string.root_missing
                "nosu" -> R.string.root_nosu
                "unsupported" -> R.string.root_unsupported
                else -> R.string.info_unknown
            }
        )
        // Подсказка про менеджер: чтобы новичок на KernelSU/APatch знал, где выдать root
        val hint = activity.findViewById<TextView>(R.id.perm_root_hint)
        val res = if (checking) null else RootAccess.hintRes(state)
        if (res == null) {
            hint.visibility = View.GONE
        } else {
            hint.setText(res)
            hint.visibility = View.VISIBLE
        }
    }

    private fun renderGrant(valueId: Int, granted: Boolean) {
        activity.findViewById<TextView>(valueId)
            .setText(if (granted) R.string.setup_granted else R.string.setup_allow)
    }

    private fun openSettings(action: String) =
        activity.startActivity(Intent(action, Uri.parse("package:${activity.packageName}")))

    // Первый раз система покажет окно запроса, дальше (или после отказа) выдать можно только в настройках
    private fun openNotifications() {
        if (!UpdateReminder.hasPermission(activity) && !askedBefore()) {
            markAsked()
            UpdateReminder.requestPermission(activity)
            return
        }
        activity.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
        )
    }

    private fun askedBefore() = activity.getSharedPreferences("updates", 0).getBoolean("asked_notifications", false)
    private fun markAsked() = activity.getSharedPreferences("updates", 0).edit().putBoolean("asked_notifications", true).apply()

    // «Неограниченная» батарея = исключение из оптимизации: система не останавливает менеджер в фоне
    private fun openBattery() {
        if (isBatteryUnrestricted(activity)) {
            // Снять ограничение можно только в системных настройках
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            return
        }
        try {
            activity.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}")),
            )
        } catch (e: ActivityNotFoundException) {
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    companion object {
        fun isBatteryUnrestricted(activity: Activity): Boolean =
            activity.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(activity.packageName) == true
    }
}
