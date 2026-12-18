// Author: @Zhenya3415 (TG)
package ru.zhenya3415.androidvm

import android.app.Activity
import android.graphics.drawable.TransitionDrawable
import android.view.View
import android.widget.TextView
import android.widget.Toast

// Главная: только показывает результаты нативных модулей device, security, virt, support.
// Каждый блок обновляется независимо: зависший или упавший модуль не мешает остальным.
// Пока модуль работает — «Проверка…», если он отключён после сбоев — «неизвестно»
class HomePage(private val activity: Activity) {

    private val loading = activity.getString(R.string.info_loading)
    private val unknown = activity.getString(R.string.info_unknown)

    private val statusCard = activity.findViewById<View>(R.id.card_status)
    private val statusTitle = activity.findViewById<TextView>(R.id.status_title)
    private val modelView = activity.findViewById<TextView>(R.id.info_model_value)
    private val systemView = activity.findViewById<TextView>(R.id.info_system_value)
    private val archView = activity.findViewById<TextView>(R.id.info_arch_value)
    private val securityView = activity.findViewById<TextView>(R.id.info_security_value)
    private val hypervisorView = activity.findViewById<TextView>(R.id.info_hypervisor_value)
    private val avfView = activity.findViewById<TextView>(R.id.info_avf_value)
    private val reasonView = activity.findViewById<TextView>(R.id.status_reason)
    private val hintView = activity.findViewById<TextView>(R.id.status_hint)
    private val autoDeleteCard = activity.findViewById<TextView>(R.id.card_autodelete)
    private val rootCard = activity.findViewById<View>(R.id.card_root)
    private val rootTitle = activity.findViewById<TextView>(R.id.root_banner_title)
    private val rootText = activity.findViewById<TextView>(R.id.root_banner_text)

    private val listener: () -> Unit = ::render

    // Последние готовые результаты: при повторной проверке на экране остаются они, а не «Проверка…»
    private val lastData = HashMap<String, Map<String, String>>()
    private var statusBackground = 0

    init {
        // Две тихие кнопки в углу карточки статуса
        activity.findViewById<View>(R.id.status_refresh).setOnClickListener {
            Toast.makeText(activity, R.string.recheck_started, Toast.LENGTH_SHORT).show()
            Core.refreshInfo()
        }
        activity.findViewById<View>(R.id.status_help).setOnClickListener { DetailsDialog.show(activity) }
        rootCard.setOnClickListener { RootAccess.request(activity) }
        autoDeleteCard.setOnClickListener {
            Core.autoDeleted = 0
            autoDeleteCard.visibility = View.GONE
        }
    }

    fun attach() {
        Core.addListener(listener)
        render()
    }

    fun detach() {
        Core.removeListener(listener)
    }

    fun render() {
        val modules = Core.modules()
        renderDevice(data(modules, "device"))
        renderSecurity(data(modules, "security"))
        renderVirt(data(modules, "virt"))
        renderStatus(data(modules, "support"))
        renderVerdict()
        renderRootBanner()
        renderAutoDelete()
    }

    // «Было выполнено авто удаление всех краш-репортов и логов за всё время.» со словом «авто удаление» красным
    // и строкой с числом файлов и сроком хранения из настройки
    private fun renderAutoDelete() {
        val count = Core.autoDeleted
        if (count <= 0) {
            autoDeleteCard.visibility = View.GONE
            return
        }
        val word = activity.getString(R.string.autodelete_word)
        val head = activity.getString(R.string.autodelete_notice, word)
        val days = AppSettings(activity).autoDeleteDays
        val period = activity.getString(
            when (days) {
                0 -> R.string.autodelete_off
                1 -> R.string.remind_1d
                3 -> R.string.remind_3d
                7 -> R.string.remind_7d
                14 -> R.string.remind_14d
                30 -> R.string.remind_30d
                else -> R.string.autodelete_90d
            }
        )
        val text = android.text.SpannableStringBuilder(head)
        val at = head.indexOf(word)
        if (at >= 0) {
            val red = android.text.style.ForegroundColorSpan(activity.getColor(R.color.danger))
            text.setSpan(red, at, at + word.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), at, at + word.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text.append('\n').append(activity.getString(R.string.autodelete_details, count, period))
        autoDeleteCard.text = text
        autoDeleteCard.visibility = View.VISIBLE
    }

    // Причина итога и что делать: коротко, под названием статуса
    private fun renderVerdict() {
        val support = lastData["support"] ?: return
        val v = Verdict.of(
            activity, support, lastData["virt"].orEmpty(), lastData["device"].orEmpty(), lastData["security"].orEmpty(),
        )
        reasonView.visibility = View.VISIBLE
        reasonView.setTextSmooth(v.reason)
        hintView.visibility = if (v.hint == null) View.GONE else View.VISIBLE
        v.hint?.let { hintView.setTextSmooth(it) }
    }

    // Root необязателен, но без него проверка неполная: говорим об этом прямо, а не прячем
    private fun renderRootBanner() {
        val security = lastData["security"] ?: return
        val state = security["root"].orEmpty()
        if (state == "granted") {
            rootCard.visibility = View.GONE
            return
        }
        rootTitle.setText(if (state == "unsupported") R.string.root_banner_unsupported else R.string.root_banner_title)
        rootText.setText(
            when {
                state == "unsupported" -> R.string.perm_hint_unsupported
                RootAccess.canOpenManager(activity) -> R.string.root_banner_open
                state == "nosu" -> R.string.perm_hint_nosu
                else -> R.string.root_banner_retry
            }
        )
        rootCard.visibility = View.VISIBLE
    }

    // null — модуль ещё работает; пустой результат — модуль мёртв
    private fun data(modules: Map<String, ModuleStatus>, name: String): Map<String, String>? {
        val fresh = when (modules[name]?.state) {
            ModuleState.DONE, ModuleState.READY -> Core.result(name)
            ModuleState.DEAD -> emptyMap()
            else -> null
        }
        if (fresh != null) lastData[name] = fresh
        return fresh ?: lastData[name]
    }

    private fun Map<String, String>.value(key: String): String? = this[key]?.takeIf { it.isNotEmpty() }

    private fun renderDevice(d: Map<String, String>?) {
        if (d == null) {
            modelView.setTextSmooth(loading)
            systemView.setTextSmooth(loading)
            archView.setTextSmooth(loading)
            return
        }
        val manufacturer = d.value("manufacturer")
        val market = d.value("market_name")
        val code = d.value("model_code")
        val name = market ?: code ?: unknown
        // Не повторяем производителя, если он уже есть в начале названия
        val fullName = when {
            manufacturer == null -> "$unknown $name"
            name.startsWith(manufacturer, ignoreCase = true) -> manufacturer + name.substring(manufacturer.length)
            else -> "$manufacturer $name"
        }
        // Если торгового названия нет, реальная модель уже стоит на его месте
        modelView.setTextSmooth(if (market != null) "$fullName (${code ?: unknown})" else fullName)
        systemView.setTextSmooth("Android ${d.value("android") ?: unknown} + ${d.value("kernel") ?: unknown}")
        archView.setTextSmooth(
            activity.getString(
                R.string.arch_format,
                d.value("cpu") ?: unknown,
                d.value("abi") ?: unknown,
            )
        )
    }

    private fun renderSecurity(d: Map<String, String>?) {
        if (d == null) {
            securityView.setTextSmooth(loading)
            return
        }
        val selinux = when (d["selinux"]) {
            "enforcing" -> "Enforcing"
            "permissive" -> "Permissive"
            else -> unknown
        }
        val root = when (d["root"]) {
            "granted" -> activity.getString(R.string.root_granted)
            "missing" -> activity.getString(R.string.root_missing)
            "nosu" -> activity.getString(R.string.root_nosu)
            "denied" -> activity.getString(R.string.root_denied)
            "unsupported" -> activity.getString(R.string.root_unsupported)
            else -> unknown
        }
        val manager = RootSolution.detect(activity, d)?.let { " (${it.title})" }.orEmpty()
        securityView.setTextSmooth("$selinux + $root$manager")
    }

    private fun renderVirt(d: Map<String, String>?) {
        if (d == null) {
            hypervisorView.setTextSmooth(loading)
            avfView.setTextSmooth(loading)
            return
        }
        val hv = when (d["hypervisor"]) {
            "pkvm" -> "pKVM"
            "kvm" -> "KVM"
            "gunyah" -> "Qualcomm Gunyah"
            "geniezone" -> "MediaTek GenieZone"
            "none" -> activity.getString(R.string.hv_none)
            else -> unknown
        }
        // Имя взято из свойства системы, а узла в /dev никто не подтвердил: показываем это, а не выдаём за факт
        val claimedOnly = hv != unknown && d["hypervisor"] != "none" && d["hypervisor_verified"] != "true"
        hypervisorView.setTextSmooth(if (claimedOnly) hv + activity.getString(R.string.hv_unverified_suffix) else hv)
        avfView.setTextSmooth(
            when (d["avf"]) {
                "full" -> activity.getString(R.string.avf_full)
                "partial" -> activity.getString(R.string.avf_partial)
                "unverified" -> activity.getString(R.string.avf_unverified)
                "none" -> activity.getString(R.string.avf_none)
                else -> unknown
            }
        )
    }

    private fun renderStatus(d: Map<String, String>?) {
        if (d == null) return  // остаётся нейтральная карточка «Проверка…»
        if (d["status"].isNullOrEmpty()) {
            // Модуль итога упал и результата нет: честно «неизвестно», а не «Не поддерживается»
            setStatusBackground(R.drawable.card_partial_background)
            statusTitle.setTextSmooth(unknown)
            return
        }
        val (background, title) = when (d["status"]) {
            "full" -> R.drawable.card_supported_background to R.string.status_supported
            "partial" -> R.drawable.card_partial_background to R.string.status_partial
            "unverified", "unknown" -> R.drawable.card_partial_background to R.string.status_unverified
            "none" -> R.drawable.card_unsupported_background to R.string.status_unsupported
            else -> R.drawable.card_partial_background to R.string.status_unverified
        }
        setStatusBackground(background)
        statusTitle.setTextSmooth(activity.getString(title))
    }

    // Цвет карточки статуса перетекает, а не щёлкает
    private fun setStatusBackground(res: Int) {
        if (res == statusBackground) return
        val next = activity.getDrawable(res) ?: return
        val old = statusCard.background
        if (old != null && statusCard.isShown && statusBackground != 0) {
            val fade = TransitionDrawable(arrayOf(old, next))
            statusCard.background = fade
            fade.startTransition(360)
        } else {
            statusCard.background = next
        }
        statusBackground = res
    }
}
