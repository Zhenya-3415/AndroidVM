package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

// «Подробности» проверки: причина итога, что делать, справка по терминам и копирование отчёта
object DetailsDialog {

    private val glossary = listOf(
        R.string.gl_avf_t to R.string.gl_avf_d,
        R.string.gl_hv_t to R.string.gl_hv_d,
        R.string.gl_pkvm_t to R.string.gl_pkvm_d,
        R.string.gl_pvm_t to R.string.gl_pvm_d,
        R.string.gl_root_t to R.string.gl_root_d,
        R.string.gl_selinux_t to R.string.gl_selinux_d,
    )

    fun show(activity: Activity) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }

        fun text(value: CharSequence, size: Float, medium: Boolean = false, alpha: Float = 1f) = TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(activity.getColor(R.color.title_text))
            this.alpha = alpha
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        val verdict = Verdict.current(activity)
        body.addView(text(verdict.reason, 16f, medium = true))
        verdict.hint?.let {
            body.addView(text(it, 14f, alpha = 0.7f), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        body.addView(
            text(activity.getString(R.string.details_glossary), 14f, medium = true, alpha = 0.55f),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) },
        )
        for ((term, description) in glossary) {
            body.addView(text(activity.getString(term), 15f, medium = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            body.addView(text(activity.getString(description), 14f, alpha = 0.7f))
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.getDrawable(R.drawable.popup_background)
            clipToOutline = true
        }
        content.addView(
            text(activity.getString(R.string.details_title), 20f, medium = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(12))
            },
        )
        // Окно по содержимому, но не выше половины экрана: длинная справка прокручивается
        val metrics = activity.resources.displayMetrics
        val dialogWidth = minOf(dp(360), metrics.widthPixels - dp(48))
        body.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(dialogWidth, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
        )
        val scrollHeight = minOf(body.measuredHeight, (metrics.heightPixels * 0.5f).toInt())
        content.addView(ScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(-1, scrollHeight))

        fun button(label: Int, onClick: () -> Unit) = TextView(activity).apply {
            setText(label)
            gravity = Gravity.CENTER
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(activity.getColor(R.color.dock_active))
            background = activity.getDrawable(R.drawable.button_background)
            isClickable = true
            setOnClickListener { onClick() }
        }
        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        buttons.addView(button(R.string.copy_report) { copyReport(activity) }, LinearLayout.LayoutParams(-1, dp(48)))
        buttons.addView(button(R.string.close) { dialog.dismiss() }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(24), dp(12), dp(24), dp(24)) })

        dialog.setContentView(content)
        IosDialog.style(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    // Отчёт без fingerprint и прочих идентификаторов: его можно спокойно вставить в чат
    private fun copyReport(activity: Activity) {
        thread {
            val report = try {
                LogExporter.report(activity)
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread {
                if (report == null) return@runOnUiThread
                activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("AVM", report))
                Toast.makeText(activity, R.string.report_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
