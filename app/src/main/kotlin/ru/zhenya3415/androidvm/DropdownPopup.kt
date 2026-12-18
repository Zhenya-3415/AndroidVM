package ru.zhenya3415.androidvm

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView

// Выпадающий список в стиле KernelSU: скруглённая карточка, у выбранного пункта галочка
object DropdownPopup {

    // Строка со значением справа: по нажатию открывает список выбора
    fun <T> bind(
        activity: Activity,
        rowId: Int,
        valueId: Int,
        options: List<Pair<T, Int>>,
        current: () -> T,
        onPick: (T) -> Unit,
    ) {
        val row = activity.findViewById<View>(rowId)
        val value = activity.findViewById<TextView>(valueId)

        fun render() {
            val label = options.first { it.first == current() }.second
            value.setText(label)
        }

        render()
        row.setOnClickListener {
            val labels = options.map { activity.getString(it.second) }
            val selected = options.indexOfFirst { it.first == current() }
            show(row, labels, selected) { index ->
                onPick(options[index].first)
                render()
            }
        }
    }

    fun show(anchor: View, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val context = anchor.context
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val active = context.getColor(R.color.dock_active)
        val normal = context.getColor(R.color.title_text)

        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            background = context.getDrawable(R.drawable.popup_background)
            clipToOutline = true
            elevation = dp(10).toFloat()
        }
        // Поля вокруг карточки, чтобы окно не обрезало тень
        val wrapper = FrameLayout(context).apply {
            clipToPadding = false
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(list, FrameLayout.LayoutParams(dp(224), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val popup = PopupWindow(
            wrapper, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
        }

        items.forEachIndexed { index, label ->
            val chosen = index == selected
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(46)
                setPadding(dp(16), 0, dp(16), 0)
                background = context.getDrawable(R.drawable.pref_row_background)
                isSelected = chosen
                setOnClickListener {
                    if (index != selected) {
                        it.haptic(Haptic.SELECT)
                        onPick(index)
                    }
                    dismissAnimated(wrapper, popup)
                }
            }
            item.addView(
                TextView(context).apply {
                    text = label
                    textSize = 17f
                    setTextColor(if (chosen) active else normal)
                    typeface = Typeface.create(if (chosen) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (chosen) {
                item.addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_check)
                        imageTintList = android.content.res.ColorStateList.valueOf(active)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(20), dp(20))
                )
            }
            if (index > 0) list.addView(IosDialog.hairline(context))
            list.addView(item)
        }

        // Появление как у меню iOS: растёт из угла у строки на пружине, прозрачность проявляется быстрее
        popup.animationStyle = R.style.PopupFade
        wrapper.alpha = 0f
        wrapper.scaleX = 0.8f
        wrapper.scaleY = 0.8f
        wrapper.post {
            wrapper.pivotX = wrapper.width - dp(16).toFloat()
            wrapper.pivotY = dp(16).toFloat()
            Spring(response = 0.34f, damping = 0.72f) {
                val scale = 0.8f + 0.2f * it
                wrapper.scaleX = scale
                wrapper.scaleY = scale
                wrapper.alpha = (it * 3f).coerceIn(0f, 1f)
            }.apply { animateTo(1f) }
        }
        popup.showAsDropDown(anchor, dp(4), -dp(24), Gravity.END)
    }

    // Закрытие: чуть уменьшается и гаснет, затем окно снимается
    private fun dismissAnimated(wrapper: View, popup: PopupWindow) {
        wrapper.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(140)
            .setInterpolator(Motion.ios)
            .withEndAction { if (popup.isShowing) popup.dismiss() }
            .start()
    }
}
