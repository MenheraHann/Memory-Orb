package com.wultonhan.memory

import android.app.AlertDialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import java.util.function.Consumer
import kotlin.math.roundToInt

private fun View.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

private fun View.glass(radius: Int, vararg colors: Int) =
    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).apply {
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1).coerceAtLeast(1), 0x42FFFFFF)
    }

// These dialogs have their own Android window. Blur the backdrop once, keeping
// the labels and button edges sharp even when the system disables blur.
private fun AlertDialog.glassWindow() {
    val window = window ?: return
    val decor = window.decorView
    val panel = decor.glass(28, 0xF535373C.toInt(), 0xFC202228.toInt(), 0xFA292B30.toInt())
    window.setBackgroundDrawable(panel)
    val manager = window.windowManager ?: return
    val onBlur = Consumer<Boolean> { enabled ->
        panel.alpha = if (enabled) 198 else 255
        window.setBackgroundBlurRadius(if (enabled) decor.dp(26).coerceAtMost(96) else 0)
        window.setDimAmount(if (enabled) .14f else .30f)
    }
    decor.doOnAttach {
        manager.addCrossWindowBlurEnabledListener(onBlur)
        it.doOnDetach { manager.removeCrossWindowBlurEnabledListener(onBlur) }
    }
}

private fun TextView.railAction(row: Boolean = false) {
    val radius = if (row) 18 else 24
    val surface = glass(radius, 0x30FFFFFF, 0x17FFFFFF, 0x0CFFFFFF, 0x1FFFFFFF)
    val mask = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(Color.WHITE)
    }
    val ripple = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), surface, mask)
    backgroundTintList = null
    background = InsetDrawable(ripple,dp(if (row) 12 else 3),dp(3),dp(if (row) 12 else 3),dp(3))
    setTextColor(Color.WHITE)
    setPaddingRelative(dp(if (row) 28 else 16),dp(12),dp(if (row) 28 else 16),dp(12))
    minimumHeight = dp(if (row) 54 else 48)
}

internal fun AlertDialog.Builder.showRailActions(): AlertDialog = create().also { dialog ->
    dialog.glassWindow()
    dialog.show()
    dialog.listView?.divider = null
    dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.railAction()
    dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.railAction()
    dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.railAction()
}

// Keep selection and dismissal with AlertDialog, including keyboard input.
internal fun AlertDialog.Builder.railItems(labels: List<String>, listener: DialogInterface.OnClickListener) =
    setAdapter(object : ArrayAdapter<String>(context,android.R.layout.simple_list_item_1,labels) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = super.getView(position,convertView,parent)
            if (convertView == null && item is TextView) {
                item.isSingleLine = false
                item.textSize = 16f
                item.railAction(row = true)
            }
            return item
        }
    },listener)
