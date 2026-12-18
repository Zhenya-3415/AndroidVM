package ru.zhenya3415.androidvm

import android.app.Activity
import android.view.View

// Экран «Параметры разработчика»: главный тумблер (как в AOSP) и уровень логгирования
class DeveloperPage(
    private val activity: Activity,
    private val host: SubPageHost,
    private val settings: AppSettings,
    private val onToggled: () -> Unit,
) {
    private val page = activity.findViewById<PageLayout>(R.id.page_developer)

    val isOpen: Boolean get() = host.current === page || host.parkedPage === page

    fun setup(open: Boolean) {
        page.visibility = View.GONE
        if (open) host.open(page, animate = false)
        activity.findViewById<View>(R.id.developer_back).apply {
            setOnClickListener { hide() }
            pressFade()
        }
        DropdownPopup.bind(
            activity = activity,
            rowId = R.id.row_log_level,
            valueId = R.id.log_level_value,
            options = listOf(
                LogLevel.OFF to R.string.log_off,
                LogLevel.INFO to R.string.log_info,
                LogLevel.WARNING to R.string.log_warning,
                LogLevel.ERROR to R.string.log_error,
                LogLevel.DEBUG to R.string.log_debug,
            ),
            current = { settings.logLevel },
            onPick = { settings.logLevel = it },
        )
        val toggle = activity.findViewById<IosSwitch>(R.id.dev_switch)
        toggle.isChecked = settings.developerMode
        applyEnabled(settings.developerMode)
        toggle.setOnCheckedChangeListener { _, checked ->
            settings.developerMode = checked
            applyEnabled(checked)
            onToggled()
        }
        activity.findViewById<View>(R.id.row_dev_toggle).setOnClickListener { toggle.toggle() }
    }

    // Выключено: параметры затемнены и недоступны, строка в настройках скрыта; включить снова можно тумблером
    private fun applyEnabled(on: Boolean) {
        val content = activity.findViewById<View>(R.id.dev_content)
        content.alpha = if (on) 1f else 0.4f
        setEnabledDeep(content, on)
    }

    private fun setEnabledDeep(v: View, on: Boolean) {
        v.isEnabled = on
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) setEnabledDeep(v.getChildAt(i), on)
    }

    fun show() = host.open(page)

    fun hide() = host.close(page)
}
