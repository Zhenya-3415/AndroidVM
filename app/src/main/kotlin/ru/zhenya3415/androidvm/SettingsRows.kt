package ru.zhenya3415.androidvm

import android.app.Activity
import android.view.View
import android.widget.TextView
import kotlin.math.roundToInt

// Строки настроек, общие для вкладки «Настройки» и первоначальной настройки
fun bindLanguageRow(activity: Activity, settings: AppSettings, onChanged: () -> Unit) = DropdownPopup.bind(
    activity = activity,
    rowId = R.id.row_language,
    valueId = R.id.language_value,
    options = listOf(
        AppLanguage.SYSTEM to R.string.lang_system,
        AppLanguage.RU to R.string.lang_ru,
        AppLanguage.EN to R.string.lang_en,
    ),
    current = { settings.language },
    onPick = {
        settings.language = it
        onChanged()
    },
)

fun bindChannelRow(activity: Activity, settings: AppSettings, onChanged: () -> Unit = {}) = DropdownPopup.bind(
    activity = activity,
    rowId = R.id.row_update_channel,
    valueId = R.id.update_channel_value,
    options = listOf(
        UpdateChannel.RELEASES to R.string.channel_releases,
        UpdateChannel.BETA to R.string.channel_beta,
    ),
    current = { settings.updateChannel },
    onPick = {
        settings.updateChannel = it
        onChanged()
    },
)

// Тема, blur, плавающий док и Liquid Glass (разметка view_theme_rows)
fun bindThemeRows(
    activity: Activity,
    settings: AppSettings,
    onThemeChanged: () -> Unit,
    onStyleChanged: () -> Unit,
) {
    DropdownPopup.bind(
        activity = activity,
        rowId = R.id.row_theme_mode,
        valueId = R.id.theme_mode_value,
        options = listOf(
            AppTheme.SYSTEM to R.string.theme_system,
            AppTheme.LIGHT to R.string.theme_light,
            AppTheme.DARK to R.string.theme_dark,
        ),
        current = { settings.theme },
        onPick = {
            settings.theme = it
            onThemeChanged()
        },
    )

    // Пресет графики ставит blur / Liquid Glass / физическое стекло разом; ручные тумблеры ниже могут вывести
    // значения из пресета, тогда в строке «Своя»
    val graphicsValue = activity.findViewById<TextView>(R.id.graphics_value)
    val presets = listOf(GraphicsQuality.LOW, GraphicsQuality.MEDIUM, GraphicsQuality.HIGH, GraphicsQuality.MAX)
    fun presetLabel(q: GraphicsQuality) = when (q) {
        GraphicsQuality.LOW -> R.string.graphics_low
        GraphicsQuality.MEDIUM -> R.string.graphics_medium
        GraphicsQuality.HIGH -> R.string.graphics_high
        GraphicsQuality.MAX -> R.string.graphics_max
        GraphicsQuality.CUSTOM -> R.string.graphics_custom
    }
    fun renderGraphics() = graphicsValue.setText(presetLabel(settings.graphicsQuality))
    renderGraphics()
    // Эти значения заданы ниже: им нужны переключатели и строки, которые объявлены после
    var syncRows: () -> Unit = {}

    bindSwitch(activity, R.id.row_blur, R.id.switch_blur, settings.blur) {
        settings.blur = it
        renderGraphics()
        onStyleChanged()
    }

    // Liquid Glass относится к плавающему доку, поэтому без него строка скрыта;
    // ползунок прозрачности нужен только при включённом стекле
    val glassRow = Collapsible(activity.findViewById(R.id.row_liquid_glass))
    val clarityRow = Collapsible(activity.findViewById(R.id.row_glass_clarity))
    fun renderRows(animate: Boolean) {
        glassRow.set(settings.floatingDock, animate)
        clarityRow.set(settings.floatingDock && settings.liquidGlass, animate)
    }
    renderRows(animate = false)

    bindSwitch(activity, R.id.row_floating_dock, R.id.switch_floating_dock, settings.floatingDock) {
        settings.floatingDock = it
        renderRows(animate = true)
        renderGraphics()
        onStyleChanged()
    }
    bindSwitch(activity, R.id.row_liquid_glass, R.id.switch_liquid_glass, settings.liquidGlass) {
        settings.liquidGlass = it
        renderRows(animate = true)
        renderGraphics()
        onStyleChanged()
    }

    syncRows = {
        activity.findViewById<IosSwitch>(R.id.switch_blur).isChecked = settings.blur
        activity.findViewById<IosSwitch>(R.id.switch_floating_dock).isChecked = settings.floatingDock
        activity.findViewById<IosSwitch>(R.id.switch_liquid_glass).isChecked = settings.liquidGlass
        renderRows(animate = true)
    }
    activity.findViewById<View>(R.id.row_graphics).setOnClickListener { row ->
        val labels = presets.map { activity.getString(presetLabel(it)) }
        DropdownPopup.show(row, labels, presets.indexOf(settings.graphicsQuality)) { index ->
            settings.graphicsQuality = presets[index]
            syncRows()
            renderGraphics()
            onStyleChanged()
        }
    }

    // Ползунок прозрачности как в KernelSU: 11 ключевых точек (0..100% с шагом 10%) с магнитом
    // и тактильным откликом; док меняется вместе с движением ползунка
    val clarityValue = activity.findViewById<TextView>(R.id.glass_clarity_value)
    fun renderClarity(step: Int) {
        clarityValue.text = "${step * 10}%"
    }
    renderClarity(settings.glassClarity)
    activity.findViewById<MiuixSlider>(R.id.seek_glass_clarity).apply {
        minValue = 0f
        maxValue = 10f
        keyPoints = List(11) { it.toFloat() }
        showKeyPoints = true
        magnetThreshold = 0.5f
        setValue(settings.glassClarity.toFloat(), animate = false)
        onValueChange = { v ->
            val step = v.roundToInt().coerceIn(0, 10)
            renderClarity(step)
            if (step != settings.glassClarity) {
                settings.glassClarity = step
                onStyleChanged()
            }
        }
    }
}

// Нажатие на всю строку переключает тумблер
private fun bindSwitch(activity: Activity, rowId: Int, switchId: Int, initial: Boolean, onToggle: (Boolean) -> Unit) {
    val toggle = activity.findViewById<IosSwitch>(switchId)
    toggle.isChecked = initial
    toggle.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
    activity.findViewById<View>(rowId).setOnClickListener { toggle.toggle() }
}
