package ru.zhenya3415.androidvm

import android.app.Activity
import android.widget.Toast

// Общая логика root для онбординга, баннера на главной и экрана «Разрешения».
// Root необязателен: без него приложение работает в ограниченном режиме
object RootAccess {

    fun state(): String = Core.result("security")["root"].orEmpty()

    fun isGranted(): Boolean = state() == "granted"

    // Модуль security ещё работает
    fun isChecking(): Boolean {
        val s = Core.modules()["security"]?.state
        return s != ModuleState.DONE && s != ModuleState.DEAD
    }

    // Что делать пользователю, пока root не выдан (null — ничего: root выдан)
    fun hintRes(state: String = state()): Int? = when (state) {
        "granted" -> null
        "missing" -> R.string.perm_hint_missing
        "denied" -> R.string.perm_hint_denied
        "nosu" -> R.string.perm_hint_nosu
        "unsupported" -> R.string.perm_hint_unsupported
        else -> R.string.perm_hint_unknown
    }

    // Старый Magisk: повторный вызов su показывает окно. Остальные: открываем менеджер, проверка — по возвращении.
    // Менеджера нет — просто проверяем заново и говорим об этом
    fun request(activity: Activity) {
        val security = Core.result("security")
        val solution = RootSolution.detect(activity, security)
        val manager = solution?.takeIf { !it.prompts && security["root"] != "granted" }
            ?.managerPackage?.let(activity.packageManager::getLaunchIntentForPackage)
        if (manager != null) {
            activity.startActivity(manager)
        } else {
            if (state() != "granted" && state() != "unsupported") {
                Toast.makeText(activity, R.string.perm_no_manager, Toast.LENGTH_SHORT).show()
            }
            Core.refreshInfo()
        }
    }

    // Есть ли менеджер, который можно открыть по нажатию
    fun canOpenManager(activity: Activity): Boolean {
        val security = Core.result("security")
        val solution = RootSolution.detect(activity, security) ?: return false
        return !solution.prompts && solution.managerPackage != null
    }
}
