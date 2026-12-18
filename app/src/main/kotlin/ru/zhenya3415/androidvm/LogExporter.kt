package ru.zhenya3415.androidvm

import android.content.Context
import java.io.File
import java.util.Collections
import kotlin.concurrent.thread

// Сбор логов в архив logs-гггг-мм-дд-чч-мм.tar.gz (при повторе в ту же минуту -2, -3). Всё блокирующее: вызывать не из главного потока.
//
// Принцип: архив только УПАКОВЫВАЕТ то, что приложение записало само (журналы AVM, settings.json, улики
// вокруг сбоев проверок из evidence/) и добавляет короткие снимки состояния (свойства, хвост logcat, dmesg).
// Весь системный журнал «с момента загрузки» не выгружается: буфер перезаписывается, а чтение его целиком
// на части телефонов занимает минуты. Поэтому всё, что важно, снимается в момент события (см. evidence в ядре).
//
// Всё, что не получилось, не теряется молча: collection-report.txt перечисляет каждый шаг с временем
// и статусом (ok / timeout / failed / skipped), так что по архиву видно, чего в нём нет и почему.
object LogExporter {

    private const val DUMP_TIMEOUT_MS = 15_000
    private const val LOGCAT_TIMEOUT_MS = 30_000
    // Хвост журнала: цена logcat растёт с числом строк (на Redmi 13C ~0,35 мс/строка), 6000 строк ≈ 2 с
    private const val LOGCAT_TAIL_LINES = 6_000
    private const val EVIDENCE_KEEP = 5

    // Грубый предфильтр на стороне системы (только с root, где есть shell-конвейер). Это фиксированные
    // строки (grep -F), а не регэксп с -i: регэксп без учёта регистра на сотнях тысяч строк занимает минуты.
    // Точный отбор делают LOG_KEEP / LOG_DROP ниже
    private val LOGCAT_PREFILTER = arrayOf(
        "avc:", "irtualizationService", "irtualizationservice", "virtmgr", "crosvm", "androidvm", "zhenya3415",
    )

    // Итог одного шага сбора. status: ok / timeout / failed / skipped
    private class Step(val name: String, val status: String, val ms: Long, val note: String = "")

    // Один сбор за раз: второй запуск (например, после поворота экрана) стёр бы рабочий каталог первого.
    // Второй вызов дожидается первого и собирает архив заново
    @Synchronized
    fun build(context: Context): File = buildLocked(context)

    // Архив кладётся в каталог LogProvider, чтобы его можно было и сохранить, и отправить
    private fun buildLocked(context: Context): File {
        val outDir = LogProvider.dir(context).apply { deleteRecursively(); mkdirs() }
        val work = File(context.cacheDir, "bugreport").apply { deleteRecursively(); mkdirs() }
        val startedAt = System.currentTimeMillis()
        val steps = Collections.synchronizedList(mutableListOf<Step>())
        try {
            Native.nativeFlush()
            // С root видно логи всей системы, без него — только самого приложения
            val security = Core.result("security")
            val root = security["root"] == "granted"
            // Тот su, которым подтверждён root: в PATH его может не быть
            val su = security["su"].orEmpty().ifEmpty { "su" }
            val rootSu = su.takeIf { root }

            // logcat самый медленный шаг: запускаем его параллельно с остальными
            val logcatJob = thread(name = "avm-logcat-dump") {
                val buffers = if (root) arrayOf("-b", "main,system,crash") else emptyArray()
                val tail = arrayOf("-t", LOGCAT_TAIL_LINES.toString())
                // Конвейер возможен только внутри su -c; без root предфильтра нет
                val prefilter = if (root) {
                    arrayOf("|", "grep", "-a", "-F") + LOGCAT_PREFILTER.flatMap { listOf("-e", "'$it'") }
                } else emptyArray()
                steps += dumpFiltered(
                    "logcat", File(work, "logcat.txt"), work, rootSu, LOG_KEEP, LOG_DROP, 3000,
                    "logcat", *buffers, "-v", "uid", "-d", *tail, *prefilter,
                )
            }

            steps += timed("basic info") {
                File(work, "basic.txt").writeText(basicInfo(context, root, fingerprint = true))
                File(work, "modules-state.txt").writeText(moduleStates())
            }
            steps += timed("app logs") {
                copyIfExists(File(Core.dataDir, "logs/latest.log"), File(work, "avm-latest.log"))
                copyIfExists(File(Core.dataDir, "logs/modules.log"), File(work, "avm-modules.log"))
                // .1 — более старая часть текущего запуска, если он не уместился в лимит
                copyIfExists(File(Core.dataDir, "logs/latest.log.1"), File(work, "avm-latest.1.log"))
                copyIfExists(File(Core.dataDir, "logs/modules.log.1"), File(work, "avm-modules.1.log"))
                // Прошлый запуск приложения
                copyIfExists(File(Core.dataDir, "logs/latest.log.prev"), File(work, "avm-latest.prev.log"))
                copyIfExists(File(Core.dataDir, "logs/modules.log.prev"), File(work, "avm-modules.prev.log"))
                copyIfExists(File(Core.dataDir, "settings.json"), File(work, "settings.json"))
            }
            steps += collectEvidence(work)
            steps += collectSession(work)
            steps += dumpFiltered("props", File(work, "props.txt"), work, null, PROP_KEEP, PROP_DROP, 200, "getprop")
            steps += if (root) {
                dumpFiltered("dmesg", File(work, "dmesg.txt"), work, su, HYPERVISOR, null, 300, "dmesg")
            } else {
                Step("dmesg", "skipped", 0, "no root")
            }

            logcatJob.join()
            if (!root) steps += Step("system logs", "skipped", 0, "no root: only the app's own logs are available")
            File(work, "collection-report.txt").writeText(collectionReport(root, startedAt, steps))

            val archive = File(outDir, Native.nativeArchiveName(outDir.absolutePath, "logs"))
            check(Native.nativeTarGz(work.absolutePath, archive.absolutePath) && archive.length() > 0) {
                "failed to create the archive"
            }
            return archive
        } finally {
            work.deleteRecursively()
        }
    }

    private inline fun timed(name: String, block: () -> Unit): Step {
        val t0 = System.currentTimeMillis()
        return try {
            block()
            Step(name, "ok", System.currentTimeMillis() - t0)
        } catch (e: Exception) {
            Step(name, "failed", System.currentTimeMillis() - t0, e.message.orEmpty())
        }
    }

    // Улики, которые ядро снимает в момент сбоя проверки (каталог evidence/). Берём последние файлы как есть
    private fun collectEvidence(work: File): Step {
        val t0 = System.currentTimeMillis()
        return try {
            val dir = File(Core.dataDir, "evidence")
            val files = dir.listFiles { f -> f.isFile }?.sortedBy { it.name }?.takeLast(EVIDENCE_KEEP).orEmpty()
            if (files.isEmpty()) {
                Step("evidence", "ok", System.currentTimeMillis() - t0, "no failures recorded")
            } else {
                val out = File(work, "evidence").apply { mkdirs() }
                files.forEach { it.copyTo(File(out, it.name), overwrite = true) }
                Step("evidence", "ok", System.currentTimeMillis() - t0, "${files.size} file(s)")
            }
        } catch (e: Exception) {
            Step("evidence", "failed", System.currentTimeMillis() - t0, e.message.orEmpty())
        }
    }

    // Сессионные файлы ядра (tmp/): снимок телефона и записи процесса-логгера. Копируются как есть,
    // сами они пишутся на диск по ходу работы, а не собираются здесь
    private fun collectSession(work: File): Step {
        val t0 = System.currentTimeMillis()
        return try {
            val files = File(Core.dataDir, "tmp").listFiles { f -> f.isFile && f.length() > 0 }.orEmpty()
            if (files.isEmpty()) {
                Step("session files", "ok", System.currentTimeMillis() - t0, "none")
            } else {
                val out = File(work, "session").apply { mkdirs() }
                files.forEach { it.copyTo(File(out, it.name), overwrite = true) }
                Step("session files", "ok", System.currentTimeMillis() - t0, files.joinToString { it.name })
            }
        } catch (e: Exception) {
            Step("session files", "failed", System.currentTimeMillis() - t0, e.message.orEmpty())
        }
    }

    private fun collectionReport(root: Boolean, startedAt: Long, steps: List<Step>): String = buildString {
        appendLine("AVM log collection report")
        appendLine("root: ${if (root) "yes" else "no"}, total: ${System.currentTimeMillis() - startedAt} ms")
        appendLine("logcat window: last $LOGCAT_TAIL_LINES lines of main,system,crash (not the whole boot)")
        appendLine()
        for (s in steps.sortedBy { it.name }) {
            append("${s.name}: ${s.status} (${s.ms} ms)")
            if (s.note.isNotEmpty()) append(" - ${s.note}")
            appendLine()
        }
    }

    private fun copyIfExists(from: File, to: File) {
        if (from.exists()) from.copyTo(to, overwrite = true)
    }

    private fun moduleStates(): String = buildString {
        for (m in Core.modules().values) {
            appendLine("${m.name}: ${m.state}${if (m.critical) " (critical)" else ""}, restarts=${m.restarts}" +
                if (m.error.isNotEmpty()) ", error=${m.error}" else "")
        }
    }

    // Короткий отчёт для буфера обмена: то же, что basic.txt, но без fingerprint сборки
    fun report(context: Context): String {
        val verdict = Verdict.current(context)
        return basicInfo(context, Core.result("security")["root"] == "granted", fingerprint = false) +
            context.getString(R.string.report_reason, verdict.reason) + "\n" +
            (verdict.hint?.let { context.getString(R.string.report_hint, it) + "\n" } ?: "")
    }

    private fun basicInfo(context: Context, root: Boolean, fingerprint: Boolean): String {
        val device = Core.result("device")
        val security = Core.result("security")
        val virt = Core.result("virt")
        val support = Core.result("support")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        return buildString {
            appendLine("App: $version")
            appendLine("Manufacturer: ${device["manufacturer"]}")
            appendLine("Market name: ${device["market_name"]}")
            appendLine("Model: ${device["model_code"]}")
            appendLine("Android: ${device["android"]} (SDK ${device["sdk"]})")
            appendLine("Kernel: ${device["kernel"]}")
            if (fingerprint) appendLine("Fingerprint: ${device["fingerprint"]}")
            appendLine("CPU: ${device["cpu"]}, ABI: ${device["abi"]}")
            appendLine("SELinux: ${security["selinux"]}")
            appendLine("Root: ${security["root"]} (${security["root_manager"]?.ifEmpty { "-" }})")
            appendLine("Hypervisor: ${virt["hypervisor"]}")
            appendLine("AVF: ${virt["avf"]} (feature: ${virt["avf_feature"]}, protected VM: ${virt["protected_vm"]})")
            appendLine("Support: ${support["status"]}")
        }
    }

    // Вывод пишется прямо во временный файл: большой logcat не забьёт буфер канала и не повесит процесс.
    // Таймаут и уборку группы процессов делает нативный запуск. Дальше строки читаются потоком и в
    // итоговый файл попадают только подходящие: в памяти целый журнал не держится
    private fun dumpFiltered(
        step: String,
        target: File,
        tmpDir: File,
        su: String?,
        keep: Regex,
        drop: Regex?,
        maxLines: Int,
        vararg command: String,
    ): Step {
        val t0 = System.currentTimeMillis()
        val raw = File(tmpDir, "${target.name}.raw")
        val timeout = if (command.firstOrNull() == "logcat") LOGCAT_TIMEOUT_MS else DUMP_TIMEOUT_MS
        val code = dump(raw, su, timeout, *command)
        // grep без совпадений тоже даёт код 1: для конвейера это не ошибка
        val ok = code == 0 || (code == 1 && "|" in command)
        val failure = if (ok) "" else "Command failed: ${command.joinToString(" ")} (${describe(code, timeout)})\n"
        var note = if (ok) "" else describe(code, timeout)
        var status = if (ok) "ok" else if (code == -2) "timeout" else "failed"
        try {
            val kept = ArrayDeque<String>()
            raw.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!keep.containsMatchIn(line)) continue
                    if (drop != null && drop.containsMatchIn(line)) continue
                    kept.addLast(line)
                    // Хвост журнала важнее начала: при переполнении старые строки уходят
                    if (kept.size > maxLines) kept.removeFirst()
                }
            }
            target.writeText(failure + if (kept.isEmpty()) "No matching lines\n" else kept.joinToString("\n", postfix = "\n"))
            if (ok) note = "${kept.size} lines"
        } catch (e: Exception) {
            target.writeText(failure + "Failed to parse the output: ${e.message}\n")
            status = "failed"
            note = "parse error: ${e.message}"
        } finally {
            raw.delete()
        }
        return Step(step, status, System.currentTimeMillis() - t0, note)
    }

    private fun dump(file: File, su: String?, timeoutMs: Int, vararg command: String): Int {
        val full = if (su != null) arrayOf(su, "-c", command.joinToString(" ")) else arrayOf(*command)
        return Native.nativeExecToFile(full, timeoutMs, file.absolutePath)
    }

    private fun describe(code: Int, timeoutMs: Int): String = when (code) {
        -1 -> "failed to start"
        -2 -> "timed out after ${timeoutMs / 1000}s, output may be incomplete"
        -3 -> "killed by a signal"
        else -> "exit code $code"
    }

    private val IGNORE = setOf(RegexOption.IGNORE_CASE)

    // dmesg: только то, что говорит, поднялся ли гипервизор и есть ли его узел в /dev
    private val HYPERVISOR = Regex(
        "gzvm|geniezone|gunyah|\\bkvm\\b|pkvm|hypervisor|\\bhyp\\b|protected[ _]vm|virtualization",
        IGNORE,
    )

    // logcat: отказы SELinux по нашей теме, всё от самого приложения (в том числе его краши) и службы виртуализации.
    // Краши и логи чужих приложений не берём
    private val LOG_KEEP = Regex(
        "avc:\\s+denied.*(androidvm|zhenya3415|avmroot|virtualization|virtmgr|crosvm|\\bkvm\\b|gunyah|gzvm|geniezone)|" +
            "virtualizationservice|virtmgr|crosvm|" +
            "androidvm|zhenya3415",
        IGNORE,
    )

    // Шум системных служб, в строках которого просто упомянут пакет приложения
    private val LOG_DROP = Regex(
        "input_focus|input_interaction|ActivityTaskManager|RecentsTaskLoader|ActivityManagerWrapper|" +
            "WindowManager|MIUIInput|BufferQueueProducer|NotificationProvider",
        IGNORE,
    )

    // getprop: только свойства про гипервизор, виртуализацию, платформу и состояние загрузки
    private val PROP_KEEP = Regex(
        "hypervisor|virtualization|\\bavf\\b|microdroid|ro\\.product\\.cpu\\.abi|ro\\.soc\\.|ro\\.hardware|" +
            "ro\\.board\\.platform|ro\\.build\\.version\\.(release|sdk)\\]|ro\\.boot\\.(verifiedbootstate|flash\\.locked|vbmeta\\.device_state)",
        IGNORE,
    )

    // Идентификаторы устройства в архив не попадают, даже если случайно подошли под фильтр
    private val PROP_DROP = Regex("serial|imei|meid|\\bmac\\b|android_id|bt\\.addr|wifi\\.addr", IGNORE)
}
