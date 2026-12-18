package ru.zhenya3415.androidvm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.app.PendingIntent
import android.os.Build
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// Скачивание APK с GitHub и установка поверх текущей версии через PackageInstaller.
// Подпись нового APK должна совпадать с подписью установленного, тогда данные приложения сохраняются
object UpdateInstaller {

    private const val ACTION = "ru.zhenya3415.androidvm.UPDATE_STATUS"
    private var receiverRegistered = false

    // Статус принимается только с этим токеном: на API 31–32 ресивер открыт другим приложениям,
    // и без проверки они могли бы подсунуть свой EXTRA_INTENT
    private const val EXTRA_TOKEN = "token"
    private val token = UUID.randomUUID().toString()

    class DownloadCancelled : IOException("download cancelled")

    // Блокирующая загрузка: вызывать только из фонового потока. progress — проценты 0..100.
    // Файл ложится в <данные приложения>/updater/latest_apk.apk вместе с meta-data.json и остаётся там,
    // пока обновление не установлено. Размер и SHA-256 сверяются с релизом на GitHub
    fun download(context: Context, info: UpdateInfo, cancel: AtomicBoolean, progress: (Int) -> Unit): File {
        UpdateStore.clear(context)
        val target = UpdateStore.apk(context)
        val tmp = UpdateStore.part(context)
        val connection = URL(info.apkUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.setRequestProperty("User-Agent", "AndroidVM")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: info.size
            var done = 0L
            var last = -1
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancel.get()) throw DownloadCancelled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != last) {
                                last = percent
                                progress(percent)
                            }
                        }
                    }
                }
            }
            if (info.size > 0 && tmp.length() != info.size) throw IOException("size mismatch")
            if (info.sha256.isNotEmpty() && !UpdateStore.sha256(tmp).equals(info.sha256, ignoreCase = true)) {
                throw IOException("checksum mismatch")
            }
            if (!tmp.renameTo(target)) throw IOException("failed to save the file")
            UpdateStore.writeMeta(context, info)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            connection.disconnect()
        }
        return target
    }

    // Нужно ли сначала выдать разрешение «Установка неизвестных приложений»
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun install(context: Context, apk: File) {
        val app = context.applicationContext
        registerReceiver(app)
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        // Поставить можно только обновление самого приложения, не посторонний APK
        params.setAppPackageName(app.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("update.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val intent = Intent(ACTION).setPackage(app.packageName).putExtra(EXTRA_TOKEN, token)
                val pending = PendingIntent.getBroadcast(
                    app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    // Система присылает статус установки: либо просит подтверждение, либо сообщает результат
    @Suppress("DEPRECATION")
    private fun registerReceiver(app: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getStringExtra(EXTRA_TOKEN) != token) return
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (confirm != null) context.startActivity(confirm)
                    }
                    PackageInstaller.STATUS_SUCCESS -> Unit  // приложение перезапустит система
                    else -> {
                        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                        Core.log(Core.ERROR, "update", "installation failed: $message")
                        Toast.makeText(
                            context,
                            // Контекст приложения живёт на языке системы: берём выбранный в настройках
                            AppSettings.wrap(context).getString(R.string.update_install_failed, message),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }
}
