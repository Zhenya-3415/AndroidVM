// Author: @Zhenya3415 (TG)
package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.system.exitProcess

enum class ModuleState {
    PENDING, STARTING, READY, DONE, RESTARTING, DEAD;

    companion object {
        fun of(name: String) = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PENDING
    }
}

data class ModuleStatus(
    val name: String,
    val state: ModuleState,
    val critical: Boolean,
    val restarts: Int,
    val error: String,
)

// Kotlin-сторона ядра: запуск, события модулей, аварийный выход. Логика живёт в C++
object Core {

    const val DEBUG = 0
    const val INFO = 1
    const val WARNING = 2
    const val ERROR = 3

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activities = CopyOnWriteArrayList<Activity>()
    @Volatile private var notifyScheduled = false
    private var initialized = false

    private lateinit var app: Application

    lateinit var dataDir: File
        private set

    // /sdcard/AVM: logs/ (сохранённые пользователем логи) и crash-reports/ (краш-отчёты). Нужен доступ ко всем файлам
    @Suppress("DEPRECATION")
    val externalDir: File by lazy { File(Environment.getExternalStorageDirectory(), "AVM") }
    val savedLogsDir: File get() = File(externalDir, "logs")

    // Сколько краш-отчётов и логов автоудаление стёрло при запуске; 0 — сообщать нечего или плашку уже закрыли
    @Volatile
    var autoDeleted: Int = 0

    fun init(app: Application) {
        if (initialized) return
        initialized = true
        this.app = app
        dataDir = app.dataDir
        val hadSettings = File(dataDir, "settings.json").exists()

        check(Native.nativeInit(dataDir.absolutePath, externalDir.absolutePath)) { "native core failed to start" }

        // Сколько файлов стёрло автоудаление при этом запуске (показывает главный экран, пока пользователь не закроет плашку)
        autoDeleted = Native.nativeTakeAutoDeleted()

        // То, что нативно узнать нельзя или ненадёжно, берётся у системы и передаётся ядру
        Native.nativeSetHint(
            "avf_feature",
            if (app.packageManager.hasSystemFeature(AVF_FEATURE)) "1" else "0",
        )
        Native.nativeSetHint("app_version", versionName(app))
        log(INFO, "app", "AVM ${versionName(app)}, Android SDK ${android.os.Build.VERSION.SDK_INT}")

        if (!hadSettings) {
            // Бета по умолчанию сидит на канале «Бета», иначе не увидит следующую бету
            if ("-b" in versionName(app)) Native.nativeSetString("update_channel", UpdateChannel.BETA.name)
            migrateOldPreferences(app)
        }
        installCrashHandler()
        trackActivities(app)

        Native.nativeSetCallback(object : Native.Callback {
            override fun onEvent(name: String, json: String) = scheduleNotify()
            override fun onFatal(archivePath: String) = exitApp(archivePath)
        })
    }

    private var modulesStarted = false
    private var freshStart = false

    // Только из Activity: фоновый запуск процесса (загрузка телефона, будильник) не должен вызывать su
    fun startModules() {
        if (modulesStarted) return
        modulesStarted = true
        freshStart = true
        lastRefresh = SystemClock.elapsedRealtime()
        publishPermissions()
        Native.nativeStart()
    }

    // Состояние разрешений нативно не узнать: ядро записывает его в снимок телефона и в bug-report
    private fun publishPermissions() {
        fun word(granted: Boolean) = if (granted) "granted" else "denied"
        val notifications = UpdateReminder.hasPermission(app) &&
            app.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() != false
        val battery = app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == true
        Native.nativeSetHint("perm_storage", word(Environment.isExternalStorageManager()))
        Native.nativeSetHint("perm_notifications", word(notifications))
        Native.nativeSetHint("perm_battery", word(battery))
    }

    // true один раз сразу после startModules: результаты и так свежие, повторная проверка не нужна
    fun consumeFreshStart(): Boolean = freshStart.also { freshStart = false }

    @Volatile private var lastRefresh = 0L

    // Пользователь вернулся в приложение: root мог быть выдан или отозван, пока он был в менеджере.
    // Проверка безопасности запускается заново, зависимые от неё (гипервизор, AVF, итог) — за ней.
    // Старые значения на экране остаются до прихода новых
    // Слишком частый вызов не отбрасывается, а откладывается: иначе root, выданный секунду назад,
    // остался бы «отсутствует» до следующего возврата в приложение
    @Volatile private var refreshPending = false

    fun refreshInfo() {
        val now = SystemClock.elapsedRealtime()
        val wait = 3000 - (now - lastRefresh)
        if (wait > 0) {
            if (!refreshPending) {
                refreshPending = true
                main.postDelayed({
                    refreshPending = false
                    refreshInfo()
                }, wait)
            }
            return
        }
        lastRefresh = now
        Native.nativeRerunModule("security")
    }

    fun log(level: Int, tag: String, message: String) = Native.nativeLog(level, tag, message)

    fun addListener(listener: () -> Unit) = listeners.add(listener)
    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    fun modules(): Map<String, ModuleStatus> = try {
        val array = JSONArray(Native.nativeModulesJson())
        (0 until array.length()).map { array.getJSONObject(it) }.associate {
            it.getString("name") to ModuleStatus(
                name = it.getString("name"),
                state = ModuleState.of(it.getString("state")),
                critical = it.optBoolean("critical"),
                restarts = it.optInt("restarts"),
                error = it.optString("error"),
            )
        }
    } catch (e: Exception) {
        emptyMap()
    }

    // Результат модуля: пары ключ/значение с кодами. Пусто, пока модуль не отработал или мёртв
    fun result(name: String): Map<String, String> = try {
        val json = JSONObject(Native.nativeModuleResult(name))
        json.keys().asSequence().associateWith { json.optString(it) }
    } catch (e: Exception) {
        emptyMap()
    }

    // Один вызов слушателей на пачку событий, всегда в главном потоке
    private fun scheduleNotify() {
        if (notifyScheduled) return
        notifyScheduled = true
        main.post {
            notifyScheduled = false
            listeners.forEach { it() }
        }
    }

    private fun versionName(app: Application): String =
        app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()

    // Один раз переносит настройки из прежних SharedPreferences в settings.json
    private fun migrateOldPreferences(app: Application) {
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.all.isEmpty()) return
        for ((key, value) in prefs.all) {
            when (value) {
                is Boolean -> Native.nativeSetBool(key, value)
                is String -> Native.nativeSetString(key, value)
            }
        }
        prefs.edit().clear().apply()
        log(INFO, "app", "settings migrated from SharedPreferences to settings.json")
    }

    // Необработанное исключение: пишем стек в latest.log, собираем краш-отчёт и отдаём системе
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val reason = "unhandled exception in thread ${thread.name}\n${Log.getStackTraceString(error)}"
                Native.nativeCrash(reason)
            } catch (ignored: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun trackActivities(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, s: Bundle?) { activities.add(a) }
            override fun onActivityDestroyed(a: Activity) { activities.remove(a) }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) { Native.nativeFlush() }
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
        })
    }

    // Корректный выход после критичного сбоя: сообщение, закрытие окон, завершение процесса
    private fun exitApp(archivePath: String) {
        main.post {
            activities.firstOrNull()?.let {
                Toast.makeText(it, it.getString(R.string.fatal_exit, File(archivePath).name), Toast.LENGTH_LONG).show()
            }
            activities.forEach { it.finishAffinity() }
        }
        main.postDelayed({
            Process.killProcess(Process.myPid())
            exitProcess(10)
        }, 2000)
    }

    private const val AVF_FEATURE = "android.software.virtualization_framework"
}
