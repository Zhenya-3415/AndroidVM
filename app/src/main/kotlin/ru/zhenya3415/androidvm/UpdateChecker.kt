package ru.zhenya3415.androidvm

import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

// Найденное обновление: тег релиза («1.0.0-b2»), страница релиза, прямая ссылка на APK (пусто, если APK в релизе нет),
// его размер в байтах, SHA-256 (если GitHub её сообщил) и список изменений из описания релиза
data class UpdateInfo(
    val tag: String,
    val url: String,
    val apkUrl: String = "",
    val size: Long = 0,
    val sha256: String = "",
    val changelog: String = "",
)

private data class Asset(val url: String, val size: Long, val sha256: String)

// Проверка новой версии через GitHub Releases. Канал «Релизы» игнорирует пре-релизы,
// канал «Бета» учитывает все. Вызывать только из фонового потока
object UpdateChecker {

    private const val API = "https://api.github.com/repos/Zhenya-3415/AndroidVM/releases"
    // Ссылки из ответа API открываются и скачиваются только из репозиториев автора на GitHub
    private const val TRUSTED_PREFIX = "https://github.com/Zhenya-3415/"
    private const val KIND_INDEX = 5  // место b/r в ключе сравнения (после пяти чисел версии)
    private val PATTERN = Regex("""v?(\d+(?:\.\d+)*)-([br])(\d+)""")

    // Success(null) — новее ничего нет; Failure — нет сети или ответ не разобрать
    fun check(currentVersion: String, channel: UpdateChannel): Result<UpdateInfo?> = runCatching {
        val list = JSONArray(download())
        var best: UpdateInfo? = null
        var bestKey: List<Int>? = null
        for (i in 0 until list.length()) {
            val release = list.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val tag = release.optString("tag_name")
            val key = key(tag) ?: continue
            // «Релизы»: только теги -r и без флага pre-release. Бета, выложенная без галочки на GitHub, сюда не попадёт
            if (channel == UpdateChannel.RELEASES && (release.optBoolean("prerelease") || key[KIND_INDEX] != 1)) continue
            val top = bestKey
            if (top == null || compare(key, top) > 0) {
                val apk = pickApk(release.optJSONArray("assets"))
                best = UpdateInfo(
                    tag, trusted(release.optString("html_url")), apk?.url.orEmpty(), apk?.size ?: 0,
                    apk?.sha256.orEmpty(), plainText(release.optString("body")),
                )
                bestKey = key
            }
        }
        val current = key(currentVersion)
        val top = bestKey
        if (best != null && current != null && top != null && compare(top, current) > 0) best else null
    }

    // Нужный APK релиза: для arm64 предпочитаем файл с «arm64» в имени, иначе любой .apk
    private fun pickApk(assets: JSONArray?): Asset? {
        if (assets == null) return null
        var any: Asset? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name").lowercase()
            if (!name.endsWith(".apk")) continue
            val url = trusted(a.optString("browser_download_url"))
            if (url.isEmpty()) continue
            val asset = Asset(url, a.optLong("size"), a.optString("digest").removePrefix("sha256:").takeIf { it.length == 64 }.orEmpty())
            if (name.contains("arm64")) return asset
            if (any == null) any = asset
        }
        return any
    }

    // Описание релиза пишется в Markdown, а показывается простым текстом
    private fun plainText(markdown: String): String {
        var t = markdown.replace("\r", "")
        t = t.replace(Regex("(?m)^#{1,6}\\s*"), "")
        t = t.replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        t = t.replace(Regex("(?m)^\\s*[-*]\\s+"), "• ")
        t = t.replace("**", "").replace("__", "").replace("`", "")
        t = t.replace(Regex("\\n{3,}"), "\n\n").trim()
        return if (t.length > 2000) t.take(2000).trimEnd() + "…" else t
    }

    // Канал, к которому относится сборка: «-b» — бета, остальное — релиз
    fun channelOf(tag: String): UpdateChannel =
        if (PATTERN.matchEntire(tag.trim())?.groupValues?.get(2) == "b") UpdateChannel.BETA else UpdateChannel.RELEASES

    // Новее ли тег, чем установленная версия (непонятные версии новее не считаются)
    fun isNewer(tag: String, current: String): Boolean {
        val a = key(tag) ?: return false
        val b = key(current) ?: return false
        return compare(a, b) > 0
    }

    private fun trusted(url: String) = if (url.startsWith(TRUSTED_PREFIX, ignoreCase = true)) url else ""

    // Ключ сравнения: числа версии (до 5 штук), затем b=0 / r=1, затем номер сборки
    private fun key(version: String): List<Int>? {
        val (target, kind, number) = PATTERN.matchEntire(version.trim())?.destructured ?: return null
        // Слишком большие числа в теге (не влезают в Int) — тег не версия, а не причина падения
        val parts = target.split('.').map { it.toIntOrNull() ?: return null }.take(5)
        val build = number.toIntOrNull() ?: return null
        return parts + List(5 - parts.size) { 0 } + (if (kind == "b") 0 else 1) + build
    }

    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in a.indices) {
            if (a[i] != b[i]) return a[i].compareTo(b[i])
        }
        return 0
    }

    private fun download(): String {
        val connection = URL(API).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "AndroidVM")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${connection.responseCode}")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
