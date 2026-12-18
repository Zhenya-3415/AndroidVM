package ru.zhenya3415.androidvm

import android.content.Context

// Точное название решения root: семейство и версия от модуля security, форк — по установленному менеджеру
data class RootSolution(
    val title: String,
    val managerPackage: String?,
    // Старый Magisk (до 31.1) сам показывает окно запроса, остальные выдают root заранее в менеджере
    val prompts: Boolean,
) {
    companion object {
        private const val MAGISK_NO_PROMPT = 31100

        private data class Manager(val family: String, val title: String)

        private val managers = mapOf(
            "com.topjohnwu.magisk" to Manager("magisk", "Magisk"),
            "me.weishu.kernelsu" to Manager("kernelsu", "KernelSU"),
            "com.rifsxd.ksunext" to Manager("kernelsu", "KernelSU Next"),
            "com.sukisu.nova" to Manager("kernelsu", "SukiSU Nova"),
            "com.sukisu.nova.pr" to Manager("kernelsu", "SukiSU Nova"),
            "com.sukisu.ultra" to Manager("kernelsu", "SukiSU Ultra"),
            "com.sukisu.ultra.pr" to Manager("kernelsu", "SukiSU Ultra"),
            "me.bmax.apatch" to Manager("apatch", "APatch"),
        )

        // null: ни su, ни установленный менеджер не говорят однозначно, что это за решение
        fun detect(context: Context, security: Map<String, String>): RootSolution? {
            val family = security["root_manager"].orEmpty()
            val found = managers.filter { (name, manager) ->
                (family.isEmpty() || manager.family == family) &&
                    context.packageManager.getLaunchIntentForPackage(name) != null
            }
            // Несколько разных менеджеров одного семейства: форк по ним не определить
            val single = found.entries.distinctBy { it.value }.singleOrNull()
            val base = single?.value?.title
                ?: managers.values.firstOrNull { it.family == family }?.title
                ?: return null
            val code = security["root_version"]?.toIntOrNull()
            val title = if (code != null) "$base ${code / 1000}.${code % 1000 / 100}" else base
            val magisk = family == "magisk" || single?.value?.family == "magisk"
            return RootSolution(title, single?.key, magisk && code != null && code < MAGISK_NO_PROMPT)
        }
    }
}
