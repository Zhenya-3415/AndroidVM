package ru.zhenya3415.androidvm

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.app.Notification

// Напоминание об отложенном обновлении в уведомлениях. Будильник неточный (setAndAllowWhileIdle): точные
// будильники требуют отдельного разрешения, а для напоминания «через N дней» минута не важна.
// Нажатие на уведомление открывает приложение: автопроверка снова покажет плашку, потому что отсрочка кончилась
object UpdateReminder {

    private const val CHANNEL = "update"
    private const val ID = 1001
    private const val REQUEST_CODE = 7

    private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST_CODE,
        Intent(context, UpdateReminderReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    // Ставит будильник на конец отсрочки (после «Напомнить позже» и после перезагрузки телефона)
    fun schedule(context: Context) {
        val at = UpdateStore.remindAt(context)
        if (UpdateStore.remindTag(context) == null || at <= 0) return
        context.getSystemService(AlarmManager::class.java)
            ?.setAndAllowWhileIdle(AlarmManager.RTC, at, alarmIntent(context))
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(context))
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    // Android 13+: разрешение на уведомления спрашивается у пользователя
    fun requestPermission(activity: Activity) {
        if (!hasPermission(activity)) activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    // Срабатывание будильника: уведомляем, только если версия всё ещё новее установленной
    fun notifyDue(base: Context) {
        val context = AppSettings.wrap(base)
        val tag = UpdateStore.remindTag(context) ?: return
        val current = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        if (!UpdateChecker.isNewer(tag, current)) {
            UpdateStore.clearSnooze(context)
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return  // без уведомлений останется плашка на главной
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val version = AppVersion.display(context, tag.removePrefix("v"))
        manager.notify(
            ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(context.getString(R.string.notif_title))
                .setContentText(context.getString(R.string.notif_text, version))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}

class UpdateReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = UpdateReminder.notifyDue(context)
}

// Будильники сбрасываются при перезагрузке: возвращаем напоминание на место
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // Срок мог пройти, пока телефон был выключен: уведомляем сразу
        if (UpdateStore.remindTag(context) != null && System.currentTimeMillis() >= UpdateStore.remindAt(context)) {
            UpdateReminder.notifyDue(context)
        } else {
            UpdateReminder.schedule(context)
        }
    }
}
