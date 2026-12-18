package ru.zhenya3415.androidvm

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import kotlin.math.max

// Общий вид окон в стиле iOS: мягкое затемнение, размытие того, что за окном (Android 12+, если система умеет),
// появление алерта «оседанием» и выезд листа снизу
object IosDialog {

    fun style(dialog: Dialog, sheet: Boolean = false) {
        val window = dialog.window ?: return
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setWindowAnimations(if (sheet) R.style.IosSheetAnim else R.style.IosDialogAnim)
        window.setDimAmount(0.32f)
        if (Build.VERSION.SDK_INT >= 31) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            val attrs = window.attributes
            attrs.blurBehindRadius = (18 * dialog.context.resources.displayMetrics.density).toInt()
            window.attributes = attrs
        }
        if (sheet) window.setGravity(Gravity.BOTTOM)
    }

    // Тонкая линия между строками, 0.5dp (не меньше одного пикселя)
    fun hairline(context: Context, vertical: Boolean = false): View = View(context).apply {
        setBackgroundColor(context.getColor(R.color.separator))
        val px = max(1, (0.5f * context.resources.displayMetrics.density).toInt())
        layoutParams = if (vertical) LinearLayout.LayoutParams(px, ViewGroup.LayoutParams.MATCH_PARENT)
        else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px)
    }
}
