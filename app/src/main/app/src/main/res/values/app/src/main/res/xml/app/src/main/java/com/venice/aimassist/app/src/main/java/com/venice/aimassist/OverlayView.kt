package com.venice.aimassist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class OverlayView(context: Context) : View(context) {

    @Volatile var target: Detector.Target? = null
        set(value) {
            if (value?.cx == field?.cx && value?.cy == field?.cy) return
            field = value
            postInvalidateOnAnimation()
        }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isClickable = false
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f

        p.style = Paint.Style.STROKE
        p.strokeWidth = 2.5f
        p.color = Color.parseColor("#00E5FF")
        canvas.drawCircle(cx, cy, 15f, p)
        canvas.drawLine(cx - 26f, cy, cx - 8f, cy, p)
        canvas.drawLine(cx + 8f, cy, cx + 26f, cy, p)
        canvas.drawLine(cx, cy - 26f, cx, cy - 8f, p)
        canvas.drawLine(cx, cy + 8f, cx, cy + 26f, p)

        val t = target ?: return
        val k = width / Detector.WORK_WIDTH
        p.color = Color.parseColor("#FFD60A")
        canvas.drawRect(
            t.cx * k - 22f, t.cy * k - 32f,
            t.cx * k + 22f, t.cy * k + 10f, p
        )
    }
}
