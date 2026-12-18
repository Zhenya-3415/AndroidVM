package ru.zhenya3415.androidvm

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView

// Подтверждение опасного действия в стиле алерта iOS: вопрос, необязательное пояснение и две кнопки в ряд:
// «Нет, отменить» слева, «Да, уверен» красным справа
object ConfirmDialog {

    fun show(activity: Activity, message: Int? = null, onConfirm: () -> Unit) {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = activity.getDrawable(R.drawable.dialog_background)
            clipToOutline = true
        }
        content.addView(
            TextView(activity).apply {
                setText(R.string.confirm_title)
                gravity = Gravity.CENTER
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(activity.getColor(R.color.title_text))
                setPadding(activity.dp(20), activity.dp(22), activity.dp(20), if (message != null) activity.dp(4) else activity.dp(20))
            }
        )
        if (message != null) {
            content.addView(
                TextView(activity).apply {
                    setText(message)
                    gravity = Gravity.CENTER
                    textSize = 13f
                    setTextColor(activity.getColor(R.color.dock_inactive))
                    setPadding(activity.dp(20), 0, activity.dp(20), activity.dp(20))
                }
            )
        }
        content.addView(IosDialog.hairline(activity))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button(activity, R.string.confirm_no, R.color.dock_active, bold = false) { dialog.dismiss() }, buttonParams(activity))
        row.addView(IosDialog.hairline(activity, vertical = true))
        row.addView(
            button(activity, R.string.confirm_yes, R.color.danger, bold = true) {
                it.haptic(Haptic.CONFIRM)
                dialog.dismiss()
                onConfirm()
            },
            buttonParams(activity)
        )
        content.addView(row)

        dialog.setContentView(content)
        IosDialog.style(dialog)
        dialog.window?.apply {
            val screenWidth = activity.resources.displayMetrics.widthPixels
            setLayout(minOf(activity.dp(300), screenWidth - activity.dp(48)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun button(activity: Activity, label: Int, color: Int, bold: Boolean, onClick: (View) -> Unit) =
        TextView(activity).apply {
            setText(label)
            gravity = Gravity.CENTER
            textSize = 16f
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            setTextColor(activity.getColor(color))
            background = activity.getDrawable(R.drawable.pref_row_background)
            isClickable = true
            setOnClickListener { onClick(it) }
        }

    private fun buttonParams(activity: Activity) = LinearLayout.LayoutParams(0, activity.dp(50), 1f)

    private fun Context.dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
