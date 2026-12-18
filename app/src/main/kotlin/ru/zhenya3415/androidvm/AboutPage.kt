package ru.zhenya3415.androidvm

import android.app.Activity
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.os.SystemClock
import android.widget.TextView
import android.widget.Toast

// Экран «О приложении» в стиле KernelSU: значок, название, версия и ссылки
class AboutPage(
    private val activity: Activity,
    private val host: SubPageHost,
    private val settings: AppSettings,
    private val onDeveloperEnabled: () -> Unit,
) {
    private var taps = 0
    private var lastTap = 0L
    private var toast: Toast? = null

    private val page = activity.findViewById<PageLayout>(R.id.page_about)

    val isOpen: Boolean get() = host.current === page || host.parkedPage === page

    fun setup(open: Boolean) {
        page.visibility = View.GONE
        if (open) host.open(page, animate = false)
        activity.findViewById<View>(R.id.about_back).apply {
            setOnClickListener { hide() }
            pressFade()
        }
        activity.findViewById<TextView>(R.id.about_version).text = AppVersion.display(
            activity,
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty(),
        )

        activity.findViewById<View>(R.id.about_version).setOnClickListener { onVersionTap() }

        bindLink(R.id.row_about_source, R.id.about_source_text, R.string.about_source_code, R.string.link_github, GITHUB_URL)
        bindLink(R.id.row_about_telegram, R.id.about_telegram_text, R.string.about_join_telegram, R.string.link_telegram, TELEGRAM_URL)
    }

    // Как в Android: 7 быстрых нажатий (пауза дольше 1,5 с начинает счёт заново) открывают параметры разработчика
    private fun onVersionTap() {
        if (settings.developerMode) {
            say(activity.getString(R.string.dev_already))
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastTap > TAP_GAP_MS) taps = 0
        lastTap = now
        taps++
        val left = TAPS_NEEDED - taps
        if (left <= 0) {
            taps = 0
            settings.developerMode = true
            onDeveloperEnabled()
            say(activity.getString(R.string.dev_enabled))
        } else if (left <= 3) {
            say(activity.getString(R.string.dev_taps_left, left))
        }
    }

    private fun say(text: String) {
        toast?.cancel()
        toast = Toast.makeText(activity, text, Toast.LENGTH_SHORT).also { it.show() }
    }

    fun show() = host.open(page)

    fun hide() = host.close(page)

    // В строке выделяется только название («GitHub», «Telegram»), нажатие открывает всю строку
    private fun bindLink(rowId: Int, textId: Int, formatRes: Int, nameRes: Int, url: String) {
        val name = activity.getString(nameRes)
        val full = activity.getString(formatRes, name)
        val start = full.indexOf(name)
        val text = SpannableString(full).apply {
            setSpan(ForegroundColorSpan(activity.getColor(R.color.dock_active)), start, start + name.length, 0)
            setSpan(StyleSpan(Typeface.BOLD), start, start + name.length, 0)
        }
        activity.findViewById<TextView>(textId).text = text
        activity.findViewById<View>(rowId).setOnClickListener {
            activity.openLink(url)
        }
    }

    private companion object {
        const val TAPS_NEEDED = 7
        const val TAP_GAP_MS = 1500L
        const val GITHUB_URL = "https://github.com/Zhenya-3415/AndroidVM"
        const val TELEGRAM_URL = "https://t.me/Android_virtual_machine"
    }
}
