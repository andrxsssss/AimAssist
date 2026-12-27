package com.venice.aimassist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "rc"
        const val EXTRA_RESULT_DATA = "rd"
        private const val CAPTURE_WIDTH = 480
        private const val FRAME_MS = 60L
        private const val MAX_STEP = 70f
        private const val DEADZONE = 8f
        private const val GAIN = 0.35f
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: OverlayView? = null
    private var wm: WindowManager? = null
    private var thread: HandlerThread? = null
    private var buffer: Bitmap? = null
    private var lastFrame = 0L
    private val working = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (code < 0 || data == null) { stopSelf(); return START_NOT_STICKY }

        startInForeground()

        wm = getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)

        val view = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            metrics.widthPixels, metrics.heightPixels,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm?.addView(view, lp)
        overlay = view

        val capH = (metrics.heightPixels * CAPTURE_WIDTH / metrics.widthPixels.toFloat()).toInt()

        val ht = HandlerThread("frames").also { it.start() }
        thread = ht
        val handler = Handler(ht.looper)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        projection = proj

        proj?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        reader = ImageReader.newInstance(
            CAPTURE_WIDTH, capH, PixelFormat.RGBA_8888, 2
        ).also { r -> r.setOnImageAvailableListener({ ir -> onFrame(ir) }, handler) }

        virtualDisplay = proj?.createVirtualDisplay(
            "aim", CAPTURE_WIDTH, capH, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface, null, handler
        )

        return START_STICKY
    }

    private fun onFrame(ir: ImageReader) {
        val image = ir.acquireLatestImage() ?: return
        val now = SystemClock.elapsedRealtime()
        if (working.get() || now - lastFrame < FRAME_MS) { image.close(); return }
        lastFrame = now
        working.set(true)

        try {
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height

            val paddedWidth = rowStride / pixelStride
            var buf = buffer
            if (buf == null || buf.width != paddedWidth || buf.height != h) {
                buf?.recycle()
                buf = Bitmap.createBitmap(paddedWidth, h, Bitmap.Config.ARGB_8888)
                buffer = buf
            }
            buf.copyPixelsFromBuffer(plane.buffer)

            val frame = if (paddedWidth != w) Bitmap.createBitmap(buf, 0, 0, w, h) else buf
            val target = Detector.detect(frame)

            overlay?.target = target

            if (target != null) steer(target)
        } finally {
            image.close()
            working.set(false)
        }
    }

    private fun steer(t: Detector.Target) {
        val acc = AimAccessibilityService.instance ?: return
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()

        var dx = -((t.cx / Detector.WORK_WIDTH) - 0.5f) * w * GAIN
        var dy = -((t.cy / Detector.WORK_WIDTH) - 0.5f) * h * GAIN

        if (kotlin.math.abs(dx) < DEADZONE) dx = 0f
        if (kotlin.math.abs(dy) < DEADZONE) dy = 0f
        if (dx == 0f && dy == 0f) return

        dx = dx.coerceIn(-MAX_STEP, MAX_STEP)
        dy = dy.coerceIn(-MAX_STEP, MAX_STEP)
        acc.drag(dx, dy)
    }

    private fun startInForeground() {
        val id = "aim_channel"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(id, "Aim Assist", NotificationManager.IMPORTANCE_LOW)
        )
        val notif: Notification = Notification.Builder(this, id)
            .setContentTitle("Aim Assist activo")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, notif)
    }

    override fun onDestroy() {
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        buffer?.recycle()
        overlay?.let { runCatching { wm?.removeView(it) } }
        thread?.quitSafely()
        super.onDestroy()
    }
}
