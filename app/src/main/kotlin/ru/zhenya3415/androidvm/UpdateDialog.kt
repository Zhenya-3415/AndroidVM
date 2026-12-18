package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

// Меню обновления: заголовок как в «О приложении» («Android Virtual Machine», «Beta №2»), под ним по центру размер APK,
// слева ниже — список изменений. «Обновить» качает APK с синей полоской и процентами справа, «Напомнить позже»
// откладывает напоминание. Когда APK скачан, менеджер просит подтвердить установку (в будущем: выключить ВМ) или
// отказаться: тогда APK остаётся в updater/latest_apk.apk до следующей проверки
class UpdateDialog(
    private val activity: Activity,
    private val settings: AppSettings,
    private val info: UpdateInfo,
    // APK уже лежит на телефоне, целый и не устаревший: качать заново не нужно
    private var downloaded: Boolean,
    private val onSnoozed: () -> Unit,
    private val onDownloaded: () -> Unit,
    private val onClosed: () -> Unit,
) {
    private enum class State { OFFER, DOWNLOADING, READY }

    private val dialog = Dialog(activity)
    private var detached = false
    private lateinit var bottom: LinearLayout
    private lateinit var middle: LinearLayout
    private var state = when {
        UpdateDownload.current?.info?.tag == info.tag -> State.DOWNLOADING
        downloaded -> State.READY
        else -> State.OFFER
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val metrics = activity.resources.displayMetrics
        val width = minOf(dp(340), metrics.widthPixels - dp(48))

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.getDrawable(R.drawable.popup_background)
            clipToOutline = true
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        content.addView(label(activity.getString(R.string.home_title), 22f, medium = true).apply { gravity = Gravity.CENTER })
        content.addView(
            label(AppVersion.display(activity, info.tag.removePrefix("v")), 14f, color = R.color.dock_inactive)
                .apply { gravity = Gravity.CENTER },
            lp(top = 2),
        )
        if (info.size > 0) {
            content.addView(
                label(activity.getString(R.string.update_size_mb, String.format(Locale.getDefault(), "%.1f", info.size / 1_048_576.0)), 16f)
                    .apply { gravity = Gravity.CENTER },
                lp(top = 12),
            )
        }
        middle = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(middle, lp(top = 16))
        bottom = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(bottom, lp(top = 20))

        render(width)
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            // Закрыли окно во время загрузки (кнопка «Отмена» или система): качать дальше незачем
            if (state == State.DOWNLOADING && !detached) UpdateDownload.cancel()
            onClosed()
        }
        IosDialog.style(dialog)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        if (state == State.DOWNLOADING) UpdateDownload.current?.let(::observe)
    }

    private fun render(width: Int = dialog.window?.attributes?.width ?: dp(300)) {
        middle.removeAllViews()
        bottom.removeAllViews()
        dialog.setCancelable(state != State.DOWNLOADING)
        when (state) {
            State.OFFER -> {
                middle.addView(label(activity.getString(R.string.update_dialog_changelog), 14f, medium = true, alpha = 0.55f))
                val text = label(info.changelog.ifBlank { activity.getString(R.string.update_no_changelog) }, 14f, alpha = 0.85f)
                text.setTextIsSelectable(false)
                // Список изменений прокручивается, если длинный: окно не выше ~35% экрана
                text.measure(
                    View.MeasureSpec.makeMeasureSpec(width - dp(48), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                val height = minOf(text.measuredHeight, (activity.resources.displayMetrics.heightPixels * 0.35f).toInt())
                middle.addView(ScrollView(activity).apply { addView(text) }, LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(6) })
                bottom.addView(primary(R.string.update_action_update) { startDownload() }, buttonLp())
                bottom.addView(secondary(R.string.update_action_later) { remindLater() }, buttonLp(top = 8))
            }
            State.DOWNLOADING -> {
                val bar = Bar()
                val percent = label("0%", 15f, medium = true).apply { gravity = Gravity.END; minWidth = dp(44) }
                barRef = bar
                percentRef = percent
                val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                row.addView(bar, LinearLayout.LayoutParams(0, dp(8), 1f))
                row.addView(percent, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
                middle.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(4) })
                bottom.addView(secondary(android.R.string.cancel) { dialog.dismiss() }, buttonLp())
            }
            State.READY -> {
                middle.addView(label(activity.getString(R.string.update_downloaded_title), 16f, medium = true).apply { gravity = Gravity.CENTER })
                val vms = VmGuard.runningCount()
                val body = if (vms > 0) activity.getString(R.string.update_install_vms, vms) else activity.getString(R.string.update_install_body)
                middle.addView(label(body, 14f, alpha = 0.7f).apply { gravity = Gravity.CENTER }, lp(top = 6))
                bottom.addView(
                    primary(if (vms > 0) R.string.update_install_stop_vms else R.string.update_install_now) { install() },
                    buttonLp(),
                )
                bottom.addView(secondary(R.string.update_decline) { decline() }, buttonLp(top = 8))
            }
        }
    }

    private var barRef: Bar? = null
    private var percentRef: TextView? = null

    private fun startDownload() {
        // В релизе нет APK: открываем страницу релиза
        if (info.apkUrl.isEmpty()) {
            if (info.url.isNotEmpty()) activity.openLink(info.url)
            dialog.dismiss()
            return
        }
        val job = UpdateDownload.start(activity, info)
        state = State.DOWNLOADING
        render()
        observe(job)
    }

    private fun observe(job: UpdateDownload.Job) {
        fun show(percent: Int) {
            barRef?.fraction = percent / 100f
            percentRef?.text = "$percent%"
        }
        job.owner = this
        show(job.percent)
        job.onProgress = ::show
        job.onFinish = { error ->
            if (error == null) {
                downloaded = true
                onDownloaded()
                state = State.READY
            } else {
                val corrupt = error.message?.contains("mismatch") == true
                Toast.makeText(activity, if (corrupt) R.string.update_corrupt else R.string.update_download_failed, Toast.LENGTH_LONG).show()
                state = State.OFFER
            }
            render()
        }
    }

    // Activity уничтожается: окно убираем, загрузку не трогаем
    fun detach() {
        detached = true
        UpdateDownload.current?.takeIf { it.owner === this }?.apply {
            onProgress = {}
            onFinish = {}
        }
        dialog.dismiss()
    }

    private fun remindLater() {
        val days = settings.remindDays
        UpdateStore.snooze(activity, info.tag, days)
        UpdateReminder.schedule(activity)
        UpdateReminder.requestPermission(activity)  // Android 13+: без него останется только плашка на главной
        val text = activity.resources.getQuantityString(R.plurals.days, days, days)
        Toast.makeText(activity, activity.getString(R.string.update_remind_set, text), Toast.LENGTH_LONG).show()
        onSnoozed()
        dialog.dismiss()
    }

    // «Установить»: ВМ (когда они появятся) выключаются, APK ставится поверх. Нет разрешения на установку:
    // открываем его настройки, APK остаётся и поставится при следующей проверке
    private fun install() {
        if (!UpdateInstaller.canInstall(activity)) {
            Toast.makeText(activity, R.string.update_allow_install, Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
            )
            dialog.dismiss()
            return
        }
        VmGuard.stopAll()
        dialog.dismiss()
        thread {
            try {
                UpdateInstaller.install(activity, UpdateStore.apk(activity))
            } catch (e: Exception) {
                Core.log(Core.ERROR, "update", "update install failed: $e")
                activity.runOnUiThread {
                    Toast.makeText(activity, activity.getString(R.string.update_install_failed, e.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun decline() {
        Toast.makeText(activity, R.string.update_saved_later, Toast.LENGTH_LONG).show()
        dialog.dismiss()
    }

    // ---- мелочи оформления

    private fun label(text: CharSequence, size: Float, medium: Boolean = false, alpha: Float = 1f, color: Int = R.color.title_text) =
        TextView(activity).apply {
            this.text = text
            textSize = size
            this.alpha = alpha
            setTextColor(activity.getColor(color))
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun buttonLp(top: Int = 0) = LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(top) }

    private fun button(text: Int, background: Int, color: Int, onClick: () -> Unit) = TextView(activity).apply {
        setText(text)
        gravity = Gravity.CENTER
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color)
        this.background = activity.getDrawable(background)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun primary(text: Int, onClick: () -> Unit) = button(text, R.drawable.button_primary_background, Color.WHITE, onClick)
    private fun secondary(text: Int, onClick: () -> Unit) =
        button(text, R.drawable.button_background, activity.getColor(R.color.dock_active), onClick)

    // Синяя полоска загрузки: дорожка и заливка со скруглением
    private inner class Bar : View(activity) {
        var fraction = 0f
            set(v) { field = v.coerceIn(0f, 1f); invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = activity.getColor(R.color.slider_track)
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawRoundRect(rect, r, r, paint)
            if (fraction > 0f) {
                paint.color = activity.getColor(R.color.dock_active)
                rect.set(0f, 0f, maxOf(height.toFloat(), width * fraction), height.toFloat())
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
    }
}
