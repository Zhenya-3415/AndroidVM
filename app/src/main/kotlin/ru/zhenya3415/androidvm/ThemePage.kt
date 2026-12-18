package ru.zhenya3415.androidvm

import android.app.Activity
import android.view.View

// Экран «Тема и стиль» (по мотивам KernelSU): тема, blur, плавающий док и Liquid Glass
class ThemePage(
    private val activity: Activity,
    private val host: SubPageHost,
    private val settings: AppSettings,
    private val onThemeChanged: () -> Unit,
    private val onStyleChanged: () -> Unit,
) {

    private val page = activity.findViewById<PageLayout>(R.id.page_theme)

    val isOpen: Boolean get() = host.current === page || host.parkedPage === page

    fun setup(open: Boolean) {
        page.visibility = View.GONE
        if (open) host.open(page, animate = false)
        activity.findViewById<View>(R.id.theme_back).apply {
            setOnClickListener { hide() }
            pressFade()
        }

        bindThemeRows(activity, settings, onThemeChanged, onStyleChanged)
    }

    fun show() = host.open(page)

    fun hide() = host.close(page)
}
