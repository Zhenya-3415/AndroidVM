package ru.zhenya3415.androidvm

import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView

class MainActivity : Activity() {

    // Порядок вкладок: id кнопки в доке -> id страницы
    private val tabs = listOf(
        R.id.tab_home to R.id.page_home,
        R.id.tab_machines to R.id.page_machines,
        R.id.tab_files to R.id.page_files,
        R.id.tab_settings to R.id.page_settings,
    )

    private var currentTab = 0
    private lateinit var settings: AppSettings
    private lateinit var settingsPage: SettingsPage
    private lateinit var aboutPage: AboutPage
    private lateinit var developerPage: DeveloperPage
    private lateinit var themePage: ThemePage
    private lateinit var permissionsPage: PermissionsPage
    private lateinit var updates: UpdateController
    private lateinit var homePage: HomePage

    private lateinit var host: SubPageHost
    private lateinit var scrim: View
    private var tabAnimator: ValueAnimator? = null
    private lateinit var contentLayer: View
    private lateinit var topBar: View
    private lateinit var topBackdrop: BackdropView
    private lateinit var topTitle: TextView
    // Малый заголовок проявляется, когда большой уезжает под панель (как в iOS)
    private var titleFade = 0f
    private lateinit var dock: DockLayout
    private var topInset = 0
    private var bottomInset = 0

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppSettings.wrap(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        // Без выданного доступа ко всем файлам дальше настройки не пускаем: краш-отчёты и логи некуда писать.
        // Если доступ отозвали уже после настройки, возвращаем на шаг «Разрешения»
        val storageOk = Environment.isExternalStorageManager()
        if (!settings.setupDone || !storageOk) {
            val step = if (settings.setupDone) SetupActivity.STEP_PERMISSIONS else 0
            startActivity(Intent(this, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_STEP, step))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        Core.startModules()

        contentLayer = findViewById(R.id.content_layer)
        scrim = findViewById(R.id.scrim)
        host = SubPageHost(findViewById(R.id.base_layer), scrim, ::refreshBackdrops)
        topBar = findViewById(R.id.top_bar)
        topBackdrop = findViewById(R.id.top_backdrop)
        topTitle = findViewById(R.id.top_title)
        dock = findViewById(R.id.dock)
        dock.onTabDragged = { index -> selectTab(index) }
        dock.backdropSource = findViewById(R.id.scene)

        applyInsets(findViewById(R.id.root))
        applyStyle()
        // Язык и тема применяются при пересоздании Activity (см. attachBaseContext)
        developerPage = DeveloperPage(this, host, settings, onToggled = { settingsPage.refreshDeveloper() })
        developerPage.setup(savedInstanceState?.getBoolean(KEY_DEVELOPER_OPEN) ?: false)
        aboutPage = AboutPage(this, host, settings, onDeveloperEnabled = { settingsPage.refreshDeveloper() })
        aboutPage.setup(savedInstanceState?.getBoolean(KEY_ABOUT_OPEN) ?: false)
        themePage = ThemePage(
            this,
            host,
            settings,
            onThemeChanged = ::recreateSmoothly,
            onStyleChanged = ::applyStyle,
        )
        themePage.setup(savedInstanceState?.getBoolean(KEY_THEME_OPEN) ?: false)
        permissionsPage = PermissionsPage(this, host)
        permissionsPage.setup(savedInstanceState?.getBoolean(KEY_PERMISSIONS_OPEN) ?: false)
        UpdateStore.cleanupInstalled(this)
        updates = UpdateController(this, settings)
        settingsPage = SettingsPage(
            this,
            settings,
            onLanguageChanged = ::recreateSmoothly,
            onOpenAbout = aboutPage::show,
            onOpenTheme = themePage::show,
            onOpenPermissions = permissionsPage::show,
            onOpenDeveloper = developerPage::show,
            onCheckUpdates = { updates.check(manual = true) },
        )
        settingsPage.setup(savedInstanceState)
        findViewById<TextView>(R.id.status_version).text =
            getString(R.string.status_version, baseVersion())
        homePage = HomePage(this)
        smoothHomeLayout()

        tabs.forEachIndexed { index, (tabId, _) ->
            findViewById<View>(tabId).apply {
                setOnClickListener { selectTab(index, popToRoot = true) }
                // TalkBack: вкладка читается как «Главная, вкладка, выбрана», а не как безымянная область
                accessibilityDelegate = TabAccessibility
            }
        }
        watchContentChanges()
        updates.restore()
        if (settings.checkUpdates) updates.check(manual = false)
        val restoredTab = savedInstanceState?.getInt(KEY_TAB) ?: 0
        selectTab(restoredTab, animate = false)
        // Вложенный экран принадлежит вкладке «Настройки»: если пересоздали на другой вкладке, он ждёт в стороне
        if (restoredTab != settingsTab && host.hasOpen) host.park(false)
    }

    override fun onStart() {
        super.onStart()
        // Вернулись из другого приложения (например, менеджера root): данные могли измениться
        if (!Core.consumeFreshStart()) Core.refreshInfo()
        homePage.attach()
        permissionsPage.attach()
    }

    override fun onStop() {
        homePage.detach()
        permissionsPage.detach()
        super.onStop()
    }

    override fun onDestroy() {
        if (::updates.isInitialized) updates.destroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
        outState.putBoolean(KEY_ABOUT_OPEN, aboutPage.isOpen)
        outState.putBoolean(KEY_DEVELOPER_OPEN, developerPage.isOpen)
        outState.putBoolean(KEY_THEME_OPEN, themePage.isOpen)
        outState.putBoolean(KEY_PERMISSIONS_OPEN, permissionsPage.isOpen)
        settingsPage.saveState(outState)
    }

    // «Назад» на вложенных экранах возвращает в настройки, а не закрывает приложение
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (host.hasOpen) host.closeTop() else super.onBackPressed()
    }

    private val settingsTab: Int get() = tabs.indexOfFirst { it.first == R.id.tab_settings }

    // Как стеки вкладок в iOS: уходя с «Настроек», вложенный экран (О приложении, Тема и стиль) не закрывается,
    // а прячется и возвращается, когда снова откроете «Настройки». Повторное нажатие на текущую вкладку
    // возвращает к её корню (только нажатие, перетаскивание плашки экран не закрывает)
    private fun selectTab(index: Int, animate: Boolean = true, popToRoot: Boolean = false) {
        val changed = index != currentTab
        if (changed) {
            if (currentTab == settingsTab && host.hasOpen) host.park(animate)
            else if (index == settingsTab && host.hasParked) host.unpark(animate)
        } else if (popToRoot && host.hasOpen) {
            host.closeTop(animate)
        }
        if (changed && animate) dock.haptic(Haptic.SELECT)
        val previous = currentTab
        currentTab = index
        tabs.forEachIndexed { i, (tabId, _) -> findViewById<View>(tabId).isSelected = i == index }
        dock.setSelectedIndex(index, animate)
        setTitle(index, animate && changed)
        switchPages(previous, index, animate && changed)
    }

    // Вкладки перетекают друг в друга; прерванная смена на лету завершается без скачков
    private fun switchPages(from: Int, to: Int, animate: Boolean) {
        tabAnimator?.cancel()
        tabAnimator = null
        tabs.forEachIndexed { i, (_, pageId) ->
            findViewById<View>(pageId).apply {
                alpha = 1f
                visibility = if (i == to) View.VISIBLE else View.GONE
            }
        }
        if (animate && from != to) {
            val outgoing = findViewById<View>(tabs[from].second)
            val incoming = findViewById<View>(tabs[to].second)
            outgoing.visibility = View.VISIBLE
            incoming.alpha = 0f
            tabAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                interpolator = Motion.ios
                addUpdateListener {
                    val t = it.animatedValue as Float
                    incoming.alpha = t
                    outgoing.alpha = 1f - t
                    refreshBackdrops()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        if (cancelled) return
                        outgoing.visibility = View.GONE
                        outgoing.alpha = 1f
                        incoming.alpha = 1f
                    }
                })
                start()
            }
        }
        refreshBackdrops()
    }

    // Заголовок общий для всех страниц и живёт в верхней панели
    private fun setTitle(index: Int, animate: Boolean) {
        val res = when (index) {
            0 -> R.string.home_title
            3 -> R.string.settings_title
            else -> 0
        }
        val text = if (res == 0) "" else getString(res)
        topTitle.animate().cancel()
        titleFade = computeTitleFade(index)
        if (!animate || topTitle.text.toString() == text) {
            topTitle.alpha = titleFade
            topTitle.text = text
            return
        }
        topTitle.animate().alpha(0f).setDuration(90).withEndAction {
            topTitle.text = text
            topTitle.animate().alpha(titleFade).setDuration(220).setInterpolator(Motion.ios).start()
        }.start()
    }

    // 0 — большой заголовок виден целиком, 1 — ушёл под панель. У страниц без большого заголовка — 1
    private fun computeTitleFade(index: Int): Float {
        val (scrollId, largeId) = when (index) {
            0 -> R.id.home_scroll to R.id.home_large_title
            3 -> R.id.settings_scroll to R.id.settings_large_title
            else -> return 1f
        }
        val scrollY = findViewById<View>(scrollId).scrollY
        val bottom = findViewById<View>(largeId).bottom
        val span = px(24).toFloat()
        return ((scrollY - (bottom - span)) / span).coerceIn(0f, 1f)
    }

    private fun updateTitleFade() {
        val fade = computeTitleFade(currentTab)
        if (fade == titleFade) return
        titleFade = fade
        topTitle.alpha = fade
    }

    // Смена темы или языка: плавное растворение вместо резкой перезагрузки окна
    @Suppress("DEPRECATION")
    private fun recreateSmoothly() {
        recreate()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    // Blur, Liquid Glass и плавающий док: применяется сразу, без перезапуска
    private fun applyStyle() {
        topBackdrop.source = contentLayer
        topBackdrop.blurEnabled = settings.blur
        dock.backdropSource = findViewById(R.id.scene)
        dock.configure(settings.floatingDock, settings.blur, settings.liquidGlass, bottomInset, settings.glassClarity / 10f, settings.physicalGlass)
        refreshBackdrops()
    }

    // Размытие и стекло показывают живой снимок контента: перерисовываем при прокрутке и смене макета
    private fun watchContentChanges() {
        val onScroll = View.OnScrollChangeListener { _, _, _, _, _ ->
            updateTitleFade()
            refreshBackdrops()
        }
        findViewById<View>(R.id.home_scroll).setOnScrollChangeListener(onScroll)
        findViewById<View>(R.id.settings_scroll).setOnScrollChangeListener(onScroll)
        findViewById<View>(R.id.root).viewTreeObserver.addOnGlobalLayoutListener {
            updateTitleFade()
            refreshBackdrops()
        }
    }

    private fun refreshBackdrops() {
        if (settings.blur) topBackdrop.invalidate()
        if (dock.needsBackdrop) dock.invalidate()
    }

    // Версия без канала: "1.0.0-b1" -> "1.0.0"
    private fun baseVersion(): String =
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty().substringBefore('-')

    // Блоки на главной не прыгают: появление плашки обновления, рост карточек от пришедших данных
    // и любые другие смещения идут на той же кривой и за то же время, что и остальной интерфейс
    private fun smoothHomeLayout() {
        val cards = findViewById<ViewGroup>(R.id.home_cards)
        cards.layoutTransition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
            for (type in intArrayOf(
                LayoutTransition.APPEARING, LayoutTransition.DISAPPEARING,
                LayoutTransition.CHANGE_APPEARING, LayoutTransition.CHANGE_DISAPPEARING, LayoutTransition.CHANGING,
            )) {
                setDuration(type, 380)
                setStartDelay(type, 0)
                setInterpolator(type, Motion.ios)
            }
        }
    }

    // Чтобы контент и док не заезжали под системные панели и вырез.
    // Страницы продолжаются под верхней и нижней панелями, чтобы их можно было размыть
    private fun applyInsets(root: ViewGroup) {
        root.setOnApplyWindowInsetsListener { view, insets ->
            // Жестовая полоска и кнопки навигации: берём наибольший из отступов
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.mandatorySystemGestures()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            topInset = bars.top
            bottomInset = bars.bottom
            layoutBars()
            insets
        }
        root.requestApplyInsets()
    }

    private fun layoutBars() {
        // Слой с контентом растягивается на весь экран, включая зоны системных панелей
        (contentLayer.layoutParams as FrameLayout.LayoutParams).let {
            it.topMargin = -topInset
            it.bottomMargin = -bottomInset
            contentLayer.layoutParams = it
        }
        (scrim.layoutParams as FrameLayout.LayoutParams).let {
            it.topMargin = -topInset
            it.bottomMargin = -bottomInset
            scrim.layoutParams = it
        }
        val barHeight = px(TOP_BAR_DP) + topInset
        (topBar.layoutParams as FrameLayout.LayoutParams).let {
            it.height = barHeight
            it.topMargin = -topInset
            topBar.layoutParams = it
        }
        topTitle.setPadding(px(16), topInset, px(16), 0)
        listOf(R.id.home_scroll, R.id.settings_scroll).forEach {
            findViewById<View>(it).setPadding(0, barHeight, 0, bottomInset)
        }
        dock.configure(settings.floatingDock, settings.blur, settings.liquidGlass, bottomInset, settings.glassClarity / 10f, settings.physicalGlass)
    }

    private companion object {
        const val KEY_TAB = "current_tab"
        const val KEY_ABOUT_OPEN = "about_open"
        const val KEY_DEVELOPER_OPEN = "developer_open"
        const val KEY_THEME_OPEN = "theme_open"
        const val KEY_PERMISSIONS_OPEN = "permissions_open"
        const val TOP_BAR_DP = 56
    }
}

// Вкладки дока самописные: подпись берётся из текста внутри, роль и выбранность сообщаем сами
private object TabAccessibility : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        val label = (host as? ViewGroup)?.let { group ->
            (0 until group.childCount).map { group.getChildAt(it) }.filterIsInstance<TextView>().firstOrNull()?.text
        }
        if (label != null) info.text = label
        info.className = "android.widget.TabWidget"
        info.isSelected = host.isSelected
    }
}
