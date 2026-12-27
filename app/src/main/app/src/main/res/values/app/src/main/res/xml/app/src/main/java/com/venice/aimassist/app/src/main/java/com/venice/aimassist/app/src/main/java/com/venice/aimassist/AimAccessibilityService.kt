package com.venice.aimassist

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean

class AimAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: AimAccessibilityService? = null
        val busy = AtomicBoolean(false)
    }

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { instance = null; super.onDestroy() }

    fun drag(dx: Float, dy: Float, durationMs: Long = 32) {
        if (!busy.compareAndSet(false, true)) return
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val sx = w / 2f
        val sy = h * 0.66f
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(sx + dx, sy + dy)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { busy.set(false) }
            override fun onCancelled(g: GestureDescription?) { busy.set(false) }
        }, null)
    }
}
