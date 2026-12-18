package ru.zhenya3415.androidvm

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// Всё, что обновление хранит на телефоне, лежит в <данные приложения>/updater/:
//   latest_apk.apk       скачанный APK
//   latest_apk.apk.part  недокачанный файл (становится latest_apk.apk только после проверки размера и SHA-256)
//   meta-data.json       метаданные: version, channel, sha256, changelog
// и ещё отложенное напоминание. Если от установки отказались, APK остаётся лежать и при
// следующей проверке берётся отсюда, если он не устарел и не повреждён
object UpdateStore {

    private const val PREFS = "updates"
    private const val KEY_REMIND_UNTIL = "remind_until"
    private const val KEY_REMIND_TAG = "remind_tag"
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private fun dir(context: Context) = File(context.dataDir, "updater").apply { mkdirs() }
    fun apk(context: Context) = File(dir(context), "latest_apk.apk")
    fun part(context: Context) = File(dir(context), "latest_apk.apk.part")
    private fun meta(context: Context) = File(dir(context), "meta-data.json")

    private data class Meta(val version: String, val sha256: String)

    private fun readMeta(context: Context): Meta? = try {
        val json = JSONObject(meta(context).readText())
        Meta(json.getString("version"), json.optString("sha256"))
    } catch (e: Exception) {
        null
    }

    // version — тег релиза, channel — канал сборки (BETA / RELEASES, как в настройке «Канал обновлений»),
    // sha256 — хеш скачанного файла (считается по самому файлу, а не берётся из ответа GitHub), changelog — текст изменений
    fun writeMeta(context: Context, info: UpdateInfo) {
        val json = JSONObject()
            .put("version", info.tag)
            .put("channel", UpdateChecker.channelOf(info.tag).name)
            .put("sha256", sha256(apk(context)))
            .put("changelog", info.changelog)
        val target = meta(context)
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(json.toString(2))
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw java.io.IOException("failed to save meta-data.json")
        }
    }

    fun clear(context: Context) {
        apk(context).delete()
        part(context).delete()
        meta(context).delete()
    }

    // Сохранённый APK подходит, только если это именно последняя версия и файл целый:
    // размер и SHA-256 как у релиза на GitHub, пакет наш, версия та же, подпись как у установленного приложения.
    // Устаревший или битый файл удаляется. Блокирующая проверка: вызывать из фонового потока
    fun validLocal(context: Context, info: UpdateInfo): File? {
        val file = apk(context)
        val meta = readMeta(context)
        if (!file.isFile || meta == null) {
            if (file.exists() || meta != null) clear(context)
            return null
        }
        val hash = sha256(file)
        val ok = meta.version == info.tag &&
            (info.size <= 0 || file.length() == info.size) &&
            (info.sha256.isEmpty() || hash.equals(info.sha256, ignoreCase = true)) &&
            // Хеш, записанный при скачивании: ловит порчу файла, даже когда GitHub хеш не сообщил
            (meta.sha256.isEmpty() || hash.equals(meta.sha256, ignoreCase = true)) &&
            isOurUpdate(context, file, info.tag)
        if (!ok) {
            // Устарел (на телефоне 1.2.2, на GitHub 1.5.1) или повреждён: удаляем, свежий скачается заново
            Core.log(Core.INFO, "update", "saved APK ${meta.version} is stale or broken (latest is ${info.tag}), removing")
            clear(context)
            return null
        }
        return file
    }

    @Suppress("DEPRECATION")
    private fun isOurUpdate(context: Context, file: File, tag: String): Boolean = try {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
        val installed = pm.getPackageInfo(context.packageName, flags)
        val a = archive?.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val b = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        archive != null &&
            archive.packageName == context.packageName &&
            archive.versionName == tag.removePrefix("v") &&
            a.isNotEmpty() && a == b
    } catch (e: Exception) {
        false
    }

    // При запуске: если сохранённый APK уже установлен (или это не новее установленного), он больше не нужен
    fun cleanupInstalled(context: Context) {
        val meta = readMeta(context)
        val current = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        // Идущую загрузку не трогаем
        if (UpdateDownload.current == null) {
            if (meta == null || !UpdateChecker.isNewer(meta.version, current)) clear(context)
            part(context).delete()
        }
        // Отсрочка нужна, пока отложенная версия новее установленной; иначе напоминать не о чем
        val snoozed = remindTag(context)
        if (snoozed != null && !UpdateChecker.isNewer(snoozed, current)) {
            clearSnooze(context)
            UpdateReminder.cancel(context)
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // «Напомнить позже»: до этого момента автопроверка не показывает плашку для этой версии.
    // Более новая версия сбрасывает отсрочку
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun snooze(context: Context, tag: String, days: Int) {
        prefs(context).edit()
            .putString(KEY_REMIND_TAG, tag)
            .putLong(KEY_REMIND_UNTIL, System.currentTimeMillis() + days * DAY_MS)
            .apply()
    }

    fun remindTag(context: Context): String? = prefs(context).getString(KEY_REMIND_TAG, null)
    fun remindAt(context: Context): Long = prefs(context).getLong(KEY_REMIND_UNTIL, 0L)

    fun clearSnooze(context: Context) {
        prefs(context).edit().remove(KEY_REMIND_TAG).remove(KEY_REMIND_UNTIL).apply()
    }

    fun isSnoozed(context: Context, tag: String): Boolean {
        val p = prefs(context)
        return p.getString(KEY_REMIND_TAG, null) == tag && System.currentTimeMillis() < p.getLong(KEY_REMIND_UNTIL, 0L)
    }
}
