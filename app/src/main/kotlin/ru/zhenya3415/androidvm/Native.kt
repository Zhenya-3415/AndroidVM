// Author: @Zhenya3415 (TG)
package ru.zhenya3415.androidvm

// Мост к нативному ядру libavmcore (C++). Вся логика, настройки, журналы и модули — там
object Native {

    interface Callback {
        // Модуль сменил состояние: json вида {"name","state","restarts","error",...}
        fun onEvent(name: String, json: String)

        // Критичный модуль не поднялся. Нужно завершить программу; архив краш-лога уже записан
        fun onFatal(archivePath: String)
    }

    init {
        System.loadLibrary("avmcore")
    }

    // externalDir — /sdcard/AVM: сохранённые логи (logs/) и краш-отчёты (crash-reports/)
    @JvmStatic external fun nativeInit(dataDir: String, externalDir: String): Boolean
    @JvmStatic external fun nativeSetHint(key: String, value: String)
    @JvmStatic external fun nativeSetCallback(callback: Callback?)
    @JvmStatic external fun nativeStart()
    @JvmStatic external fun nativeGetString(key: String): String
    @JvmStatic external fun nativeGetBool(key: String): Boolean
    @JvmStatic external fun nativeSetString(key: String, value: String): Boolean
    @JvmStatic external fun nativeSetBool(key: String, value: Boolean): Boolean
    @JvmStatic external fun nativeFlush()

    // Заводские настройки, включая setup_done (приложение снова проведёт через первоначальную настройку). Возвращает число изменённых значений
    @JvmStatic external fun nativeResetSettings(): Int

    // Стирает журналы и временные файлы: все краш-отчёты и сохранённые логи в /sdcard/AVM, записи logcat, улики. updater/ не трогает. Возвращает освобождённые байты
    @JvmStatic external fun nativeClearCache(): Long

    // Сколько краш-отчётов и логов стёрло автоудаление при запуске. Возвращает число один раз и обнуляет счётчик
    @JvmStatic external fun nativeTakeAutoDeleted(): Int

    // Повторный запуск разовой проверки (и зависимых от неё): данные могли устареть
    @JvmStatic external fun nativeRerunModule(name: String): Boolean
    @JvmStatic external fun nativeModulesJson(): String
    @JvmStatic external fun nativeModuleResult(name: String): String
    @JvmStatic external fun nativeWaitModule(name: String, timeoutMs: Int): Boolean

    // level: 0 Debug, 1 Info, 2 Warning, 3 Error. Пишется в latest.log
    @JvmStatic external fun nativeLog(level: Int, tag: String, msg: String)

    // Краш-отчёт без завершения процесса. Возвращает путь к архиву или ""
    @JvmStatic external fun nativeCrash(reason: String): String

    // Запуск программы с выводом в файл. >=0 код выхода, -1 не запустилась, -2 таймаут, -3 убита сигналом
    @JvmStatic external fun nativeExecToFile(argv: Array<String>, timeoutMs: Int, outPath: String): Int

    @JvmStatic external fun nativeTarGz(srcDir: String, outPath: String): Boolean

    // Свободное имя архива в каталоге: "<prefix>-гггг-мм-дд-чч-мм.tar.gz", а если занято, то с суффиксом -2, -3…
    @JvmStatic external fun nativeArchiveName(dir: String, prefix: String): String
}
