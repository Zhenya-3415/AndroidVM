package ru.zhenya3415.androidvm

import android.app.Activity
import android.view.View

// Экран «Разрешения» в настройках: статус каждого разрешения и возможность выдать его снова
class PermissionsPage(private val activity: Activity, private val host: SubPageHost) {

    private val page = activity.findViewById<PageLayout>(R.id.page_permissions)
    private val rows = PermissionRows(activity)
    private val listener: () -> Unit = rows::render

    val isOpen: Boolean get() = host.current === page || host.parkedPage === page

    fun setup(open: Boolean) {
        page.visibility = View.GONE
        if (open) host.open(page, animate = false)
        activity.findViewById<View>(R.id.permissions_back).apply {
            setOnClickListener { hide() }
            pressFade()
        }
        rows.bind()
        rows.render()
    }

    // Вернулись из системных настроек или менеджера root
    fun attach() {
        Core.addListener(listener)
        rows.render()
    }

    fun detach() {
        Core.removeListener(listener)
    }

    fun show() {
        rows.render()
        host.open(page)
    }

    fun hide() = host.close(page)
}
