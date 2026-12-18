package ru.zhenya3415.androidvm

import android.content.Context

// Причина итога «поддерживается / частично / нет» и что делать. Только текст: логика итога живёт в ядре
data class Verdict(val reason: String, val hint: String?) {

    companion object {

        fun of(
            context: Context,
            support: Map<String, String>,
            virt: Map<String, String>,
            device: Map<String, String>,
            security: Map<String, String>,
        ): Verdict {
            fun s(res: Int, vararg args: Any) = context.getString(res, *args)
            val status = support["status"].orEmpty()
            if (status.isEmpty()) return Verdict(s(R.string.verdict_unknown), s(R.string.verdict_unknown_hint))

            // Не arm64: AVF здесь не работает вообще
            fun foreign(value: String?) =
                !value.isNullOrBlank() && !value.contains("arm64", true) && !value.contains("aarch64", true)
            if (foreign(device["cpu"]) || foreign(device["abi"])) {
                val which = if (foreign(device["cpu"])) device["cpu"] else device["abi"]
                return Verdict(s(R.string.verdict_arch, which.orEmpty()), s(R.string.verdict_arch_hint))
            }
            val sdk = device["sdk"]?.toIntOrNull()
            if (sdk != null && sdk < 33 && status != "full") {
                return Verdict(s(R.string.verdict_old, device["android"].orEmpty()), s(R.string.verdict_old_hint))
            }
            val root = security["root"] == "granted"
            return when (status) {
                "full" -> Verdict(
                    s(R.string.verdict_full),
                    if (virt["protected_vm"] != "true") s(R.string.verdict_full_nopvm) else null,
                )
                "partial" ->
                    if (virt["avf"] == "none" && virt["hv_node"] == "true")
                        Verdict(s(R.string.verdict_partial_noavf), s(R.string.verdict_partial_noavf_hint))
                    else Verdict(s(R.string.verdict_partial), s(R.string.verdict_partial_hint))
                "unverified", "unknown" ->
                    if (!root) Verdict(s(R.string.verdict_unverified_noroot), s(R.string.verdict_unverified_noroot_hint))
                    else Verdict(s(R.string.verdict_unverified), s(R.string.verdict_unverified_hint))
                "none" ->
                    if (virt["hv_node"] == "false") Verdict(s(R.string.verdict_none_node), s(R.string.verdict_none_node_hint))
                    else Verdict(s(R.string.verdict_none), s(R.string.verdict_none_hint))
                else -> Verdict(s(R.string.verdict_unknown), s(R.string.verdict_unknown_hint))
            }
        }

        fun current(context: Context): Verdict = of(
            context, Core.result("support"), Core.result("virt"), Core.result("device"), Core.result("security"),
        )
    }
}
