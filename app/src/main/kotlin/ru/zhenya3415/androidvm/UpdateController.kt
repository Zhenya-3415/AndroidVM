package ru.zhenya3415.androidvm

import android.app.Activity
import android.view.View
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

// Проверка обновлений. Ручная проверка (кнопка в настройках) сразу открывает меню обновления.
// Автоматическая при запуске молчит, если ничего нет или нет сети, а найденное показывает плашкой на главной
// (нажатие открывает то же меню). Отложенная версия («Напомнить позже») прячется, пока не пройдёт интервал
class UpdateController(
    private val activity: Activity,
    private val settings: AppSettings,
) {
    private val banner = activity.findViewById<TextView>(R.id.card_update)

    // Найденное обновление и признак «APK уже скачан и годится»
    private var pending: Pair<UpdateInfo, Boolean>? = null
    private var dialog: UpdateDialog? = null

    // manual = true: нажата кнопка, результат — тост и меню. respectSnooze: прятать ли отложенную версию
    fun check(
        manual: Boolean,
        respectSnooze: Boolean = !manual,
        onResult: (Result<UpdateInfo?>) -> Unit = {},
    ) {
        if (manual) toast(R.string.update_checking)
        val current = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
        val channel = settings.updateChannel
        thread {
            val result = UpdateChecker.check(current, channel)
            // Сохранённый APK сверяется с GitHub здесь же, в фоне: хэш файла не должен тормозить интерфейс
            val ready = result.getOrNull()?.takeIf { UpdateDownload.current == null }?.let { UpdateStore.validLocal(activity, it) != null } ?: false
            activity.runOnUiThread {
                // Ответ по уже сменённому каналу не показываем
                if (activity.isDestroyed || channel != settings.updateChannel) return@runOnUiThread
                onResult(result)
                result
                    .onSuccess { info ->
                        if (info == null) {
                            pending = null
                            banner.visibility = View.GONE
                            if (manual) toast(R.string.update_up_to_date)
                        } else {
                            pending = info to ready
                            if (respectSnooze && UpdateStore.isSnoozed(activity, info.tag)) banner.visibility = View.GONE
                            else showBanner(info)
                            if (manual) openDialog()
                        }
                    }
                    .onFailure { if (manual) toast(R.string.update_failed) }
            }
        }
    }

    // Загрузка шла, пока Activity пересоздавалась: снова показываем её окно
    fun restore() {
        val info = UpdateDownload.current?.info ?: return
        pending = info to false
        showBanner(info)
        openDialog()
    }

    fun destroy() {
        dialog?.detach()
        dialog = null
    }

    private fun showBanner(info: UpdateInfo) {
        banner.text = activity.getString(
            R.string.update_new_version,
            AppVersion.display(activity, info.tag.removePrefix("v")),
        )
        banner.visibility = View.VISIBLE
        banner.setOnClickListener { openDialog() }
    }

    private fun openDialog() {
        val (info, ready) = pending ?: return
        if (dialog != null) return
        dialog = UpdateDialog(
            activity, settings, info, ready,
            onSnoozed = { banner.visibility = View.GONE },
            onDownloaded = { pending = info to true },
            onClosed = { dialog = null },
        ).also { it.show() }
    }

    private fun toast(res: Int) = Toast.makeText(activity, res, Toast.LENGTH_SHORT).show()
}
