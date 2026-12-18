package ru.zhenya3415.androidvm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.animation.ValueAnimator
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.WindowInsets
import android.widget.TextView
import android.widget.Toast

// Первоначальная настройка в стиле AOSP: 1 Выбор языка -> 2 Тема и стиль -> 3 Разрешения -> 4 Обновления -> «Всё готово».
// Первый и последний экраны с плавной анимацией, на каждом шаге содержимое мягко появляется.
// «Доступ ко всем файлам» обязателен: без него некуда записывать краш-отчёты и логи (/sdcard/AVM), поэтому дальше
// шага «Разрешения» не пускает. Остальные разрешения необязательны, без них приложение работает в ограниченном режиме
class SetupActivity : Activity() {

    // Заголовок 0 = без заголовка (финал). Последний шаг без точек индикатора
    private val steps = listOf(
        R.id.step_welcome to R.string.setup_language_title,
        R.id.step_theme to R.string.settings_style_theme,
        R.id.step_permissions to R.string.setup_permissions,
        R.id.step_update to R.string.setup_updates,
        R.id.step_done to 0,
    )
    private val dotCount = 4
    private val dots = mutableListOf<View>()

    private var step = 0
    private lateinit var settings: AppSettings
    private lateinit var updates: UpdateController
    private lateinit var permissions: PermissionRows

    private val coreListener: () -> Unit = { permissions.render() }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppSettings.wrap(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        settings = AppSettings(this)
        Core.startModules()
        updates = UpdateController(this, settings)
        permissions = PermissionRows(this).also { it.bind() }

        findViewById<View>(R.id.setup_root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindLanguageRow(this, settings, ::recreate)
        bindThemeRows(this, settings, ::recreate, onStyleChanged = {})
        bindChannelRow(this, settings, ::checkUpdates)
        findViewById<View>(R.id.row_setup_check).setOnClickListener { checkUpdates() }
        buildDots()
        listOf(R.id.setup_back, R.id.setup_next).forEach { pressEffect(findViewById(it)) }

        findViewById<SetupAnimView>(R.id.anim_welcome).setIcon(R.drawable.ic_language)
        findViewById<SetupAnimView>(R.id.anim_done).setIcon(R.drawable.ic_check)

        findViewById<View>(R.id.setup_back).setOnClickListener { showStep(step - 1) }
        findViewById<View>(R.id.setup_next).setOnClickListener {
            if (step >= STEP_PERMISSIONS && !storageGranted()) {
                requireStorage()
            } else if (step < steps.lastIndex) {
                showStep(step + 1)
            } else {
                complete()
            }
        }
        // После смены языка (recreate) экран пересоздаётся: появление не проигрываем второй раз
        showStep(savedInstanceState?.getInt(KEY_STEP) ?: intent.getIntExtra(EXTRA_STEP, 0), animate = savedInstanceState == null)
        updates.restore()
    }

    override fun onStart() {
        super.onStart()
        Core.addListener(coreListener)
    }

    // Вернулись из системных настроек или менеджера root
    override fun onRestart() {
        super.onRestart()
        Core.refreshInfo()
    }

    override fun onResume() {
        super.onResume()
        permissions.render()
    }

    override fun onStop() {
        Core.removeListener(coreListener)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, step)
    }

    override fun onDestroy() {
        updates.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (step > 0) showStep(step - 1) else super.onBackPressed()
    }

    private fun showStep(index: Int, animate: Boolean = true) {
        val forward = index >= step
        step = index.coerceIn(0, steps.lastIndex)
        steps.forEachIndexed { i, (viewId, _) ->
            findViewById<View>(viewId).visibility = if (i == step) View.VISIBLE else View.GONE
        }
        val title = findViewById<TextView>(R.id.setup_title)
        val titleRes = steps[step].second
        if (titleRes != 0) title.setText(titleRes)
        title.visibility = if (titleRes != 0) View.VISIBLE else View.INVISIBLE
        val edge = step == 0 || step == steps.lastIndex
        findViewById<View>(R.id.setup_back).visibility = if (step > 0 && step < steps.lastIndex) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.setup_next).setText(if (edge) R.string.setup_continue else R.string.setup_next)
        findViewById<View>(R.id.setup_dots).visibility = if (step < dotCount) View.VISIBLE else View.INVISIBLE
        updateDots(animate)
        permissions.render()
        if (animate) animateIn(findViewById(steps[step].first), forward)
    }

    // Индикатор шагов: активная точка вытягивается в «капсулу»
    private fun buildDots() {
        val box = findViewById<LinearLayout>(R.id.setup_dots)
        val d = resources.displayMetrics.density
        repeat(dotCount) {
            val v = View(this)
            v.background = GradientDrawable().apply {
                cornerRadius = 6 * d
                setColor(getColor(R.color.dock_active))
            }
            box.addView(v, LinearLayout.LayoutParams((8 * d).toInt(), (8 * d).toInt()).apply {
                marginStart = (4 * d).toInt(); marginEnd = (4 * d).toInt()
            })
            dots += v
        }
    }

    private fun updateDots(animate: Boolean) {
        val d = resources.displayMetrics.density
        dots.forEachIndexed { i, v ->
            val target = (if (i == step) 24 * d else 8 * d).toInt()
            val alpha = if (i == step) 1f else if (i < step) 0.6f else 0.25f
            if (!animate) {
                v.layoutParams = v.layoutParams.also { it.width = target }
                v.alpha = alpha
                return@forEachIndexed
            }
            ValueAnimator.ofInt(v.layoutParams.width, target).apply {
                duration = 320
                interpolator = DecelerateInterpolator(1.4f)
                addUpdateListener {
                    v.layoutParams = v.layoutParams.also { lp -> lp.width = it.animatedValue as Int }
                }
                start()
            }
            v.animate().alpha(alpha).setDuration(320).start()
        }
    }

    // Пружинка при нажатии на кнопку
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun pressEffect(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(110).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(2.2f)).start()
            }
            false
        }
    }

    // Нажатие на «Проверить наличие обновлений» или смена канала
    private fun checkUpdates() {
        if (steps[step].first != R.id.step_update) return
        val status = findViewById<TextView>(R.id.setup_check_value)
        status.setText(R.string.info_loading)
        findViewById<View>(R.id.card_update).visibility = View.GONE
        updates.check(manual = false, respectSnooze = false) { result ->
            status.setText(
                when {
                    result.isFailure -> R.string.update_failed
                    result.getOrNull() == null -> R.string.update_up_to_date
                    else -> R.string.setup_update_available
                }
            )
        }
    }

    // Плавное появление шага: блоки по очереди выезжают и проявляются, анимированный значок стартует заново
    private fun animateIn(stepView: View, forward: Boolean) {
        val group = stepView as? ViewGroup ?: return
        val shift = resources.displayMetrics.density * 28f * if (forward) 1f else -1f
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is SetupAnimView) {
                child.replayIntro()
                continue
            }
            child.alpha = 0f
            child.translationX = shift
            child.animate().alpha(1f).translationX(0f)
                .setStartDelay(60L * i + 80)
                .setDuration(420)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
    }

    private fun storageGranted() = Environment.isExternalStorageManager()

    // Возвращает на шаг «Разрешения» и объясняет, чего не хватает
    private fun requireStorage() {
        if (step != STEP_PERMISSIONS) showStep(STEP_PERMISSIONS)
        Toast.makeText(this, R.string.setup_storage_required, Toast.LENGTH_LONG).show()
    }

    private fun complete() {
        if (!storageGranted()) {
            requireStorage()
            return
        }
        settings.setupDone = true
        Native.nativeFlush()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        private const val KEY_STEP = "setup_step"

        // С какого шага начать (MainActivity возвращает на «Разрешения», если доступ к файлам отозвали)
        const val EXTRA_STEP = "step"
        const val STEP_PERMISSIONS = 2
    }
}
