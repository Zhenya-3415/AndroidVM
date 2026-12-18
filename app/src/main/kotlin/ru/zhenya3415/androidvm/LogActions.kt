package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Window
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

// «Отправить логи»: собирает архив logs-гггг-мм-дд-чч-мм.tar.gz и сразу открывает системный выбор, кому его отправить
object LogActions {

    fun send(activity: Activity) {
        collect(activity, transform = { it }) { archive ->
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/gzip"
                putExtra(Intent.EXTRA_STREAM, LogProvider.uriFor(activity, archive))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.settings_send_logs)))
        }
    }

    // Сбор идёт в фоне под индикатором загрузки, результат обрабатывается в главном потоке
    private fun collect(activity: Activity, transform: (File) -> File, onDone: (File) -> Unit) {
        val loading = showLoading(activity)
        thread {
            val result = try {
                transform(LogExporter.build(activity))
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                loading.dismiss()
                if (result != null) onDone(result)
                else Toast.makeText(activity, R.string.log_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showLoading(activity: Activity): Dialog {
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply {
            background = activity.getDrawable(R.drawable.popup_background)
            setPadding(padding, padding, padding, padding)
            addView(ProgressBar(activity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(
                    activity.getColor(R.color.dock_active)
                )
            })
        }
        return Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setContentView(box)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            show()
        }
    }
}
