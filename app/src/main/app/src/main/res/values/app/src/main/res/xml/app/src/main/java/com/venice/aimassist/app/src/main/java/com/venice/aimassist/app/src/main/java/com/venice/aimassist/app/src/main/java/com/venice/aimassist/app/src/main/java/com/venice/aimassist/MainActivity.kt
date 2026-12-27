package com.venice.aimassist

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

object Detector {

    data class Target(val cx: Int, val cy: Int, val w: Int, val h: Int)

    const val WORK_WIDTH = 360f
    private const val MIN_RUN = 7
    private const val MAX_RUN = 44
    private const val MAX_BAR_H = 7

    fun detect(src: Bitmap): Target? {
        val sw = WORK_WIDTH.toInt()
        val sh = (src.height * sw / src.width.toFloat()).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val y0 = (sh * 0.08f).toInt()
        val y1 = (sh * 0.82f).toInt()
        val cxScreen = sw / 2f
        val cyScreen = sh / 2f

        var best: Target? = null
        var bestScore = Float.MAX_VALUE

        var y = y0
        while (y < y1) {
            var x = 0
            while (x < sw) {
                if (!isHp(px[y * sw + x])) {
                    x++
                    continue
                }
                var x2 = x
                while (x2 < sw && isHp(px[y * sw + x2])) x2++
                val run = x2 - x
                if (run in MIN_RUN..MAX_RUN) {
                    val midX = (x + x2) / 2
                    var hgt = 0
                    var yy = y
                    while (yy < y1 && isHp(px[yy * sw + midX])) {
                        hgt++
                        yy++
                    }
                    if (hgt in 2..MAX_BAR_H) {
                        val cx = (x + x2) / 2f
                        val headY = (yy + hgt * 2).toFloat()
                        val dx = (cx - cxScreen) / cxScreen
                        val dy = (headY - cyScreen) / cyScreen
                        val score = dx * dx + dy * dy * 1.8f
                        if (score < bestScore) {
                            bestScore = score
                            best = Target(cx.toInt(), headY.toInt(), run, hgt)
                        }
                    }
                }
                x = x2 + 1
            }
            y++
        }
        return best
    }

    private fun isHp(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r > 135 && g < 95 && b < 95 && (r - g) > 55 && (r - b) > 55
    }
}

class OverlayView(context: Context) : View(context) {

    @Volatile
    var target: Detector.Target? = null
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

class AimAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AimAccessibilityService? = null
        val busy = AtomicBoolean(false)
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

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
            override fun onCompleted(g: GestureDescription?) {
                busy.set(false)
            }

            override fun onCancelled(g: GestureDescription?) {
                busy.set(false)
            }
        }, null)
    }
}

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
        MainActivity.appendAimLog(this, "Servicio: recibió intent")

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (code < 0 || data == null) {
            MainActivity.appendAimLog(this, "Servicio: intent de proyección inválido")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            wm = getSystemService(WindowManager::class.java)
            val windowManager = wm
            if (windowManager == null) {
                MainActivity.appendAimLog(this, "Servicio: WindowManager es null")
                stopSelf()
                return START_NOT_STICKY
            }

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.getRealMetrics(metrics)

            val view = OverlayView(this)
            val lp = WindowManager.LayoutParams(
                metrics.widthPixels,
                metrics.heightPixels,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            try {
                windowManager.addView(view, lp)
                overlay = view
                MainActivity.appendAimLog(this, "Servicio: addView ok")
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: addView falló\n${MainActivity.throwableToString(t)}"
                )
                stopSelf()
                return START_NOT_STICKY
            }

            val capH = (metrics.heightPixels * CAPTURE_WIDTH /
                metrics.widthPixels.toFloat()).toInt()

            val ht = HandlerThread("frames").also { it.start() }
            thread = ht
            val handler = Handler(ht.looper)

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = try {
                mpm?.getMediaProjection(code, data)
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: getMediaProjection falló\n${MainActivity.throwableToString(t)}"
                )
                stopSelf()
                return START_NOT_STICKY
            }

            if (proj == null) {
                MainActivity.appendAimLog(this, "Servicio: MediaProjection es null")
                stopSelf()
                return START_NOT_STICKY
            }

            projection = proj

            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    MainActivity.appendAimLog(this@OverlayService, "Servicio: proyección detenida")
                    stopSelf()
                }
            }, handler)

            reader = ImageReader.newInstance(
                CAPTURE_WIDTH,
                capH,
                PixelFormat.RGBA_8888,
                2
            ).also { r ->
                r.setOnImageAvailableListener({ ir -> onFrame(ir) }, handler)
            }

            try {
                virtualDisplay = proj.createVirtualDisplay(
                    "aim",
                    CAPTURE_WIDTH,
                    capH,
                    metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader?.surface,
                    null,
                    handler
                )
                MainActivity.appendAimLog(this, "Servicio: proyección ok")
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: createVirtualDisplay falló\n${MainActivity.throwableToString(t)}"
                )
                stopSelf()
                return START_NOT_STICKY
            }

            return START_STICKY
        } catch (t: Throwable) {
            MainActivity.appendAimLog(
                this,
                "Servicio: error de arranque\n${MainActivity.throwableToString(t)}"
            )
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun onFrame(ir: ImageReader) {
        val image = ir.acquireLatestImage() ?: return
        val now = SystemClock.elapsedRealtime()
        if (working.get() || now - lastFrame < FRAME_MS) {
            image.close()
            return
        }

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

            val frame = if (paddedWidth != w) {
                Bitmap.createBitmap(buf, 0, 0, w, h)
            } else {
                buf
            }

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

    private fun startInForeground(): Boolean {
        return try {
            val id = "aim_channel"
            val nm = getSystemService(NotificationManager::class.java)

            try {
                nm.createNotificationChannel(
                    NotificationChannel(
                        id,
                        "Aim Assist",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: createNotificationChannel falló\n${MainActivity.throwableToString(t)}"
                )
            }

            val notif: Notification = try {
                Notification.Builder(this, id)
                    .setContentTitle("Aim Assist activo")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .build()
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: armado de Notification falló\n${MainActivity.throwableToString(t)}"
                )
                return false
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        1,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(1, notif)
                }

                MainActivity.appendAimLog(this, "Servicio: foreground ok")
                true
            } catch (t: Throwable) {
                MainActivity.appendAimLog(
                    this,
                    "Servicio: startForeground falló\n${MainActivity.throwableToString(t)}"
                )
                false
            }
        } catch (t: Throwable) {
            MainActivity.appendAimLog(
                this,
                "Servicio: preparación de foreground falló\n${MainActivity.throwableToString(t)}"
            )
            false
        }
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

class MainActivity : AppCompatActivity() {

    companion object {
        private const val CRASH_FILE_NAME = "aimcrash.txt"

        @Volatile
        private var crashFileUri: Uri? = null

        private val logLock = Any()

        fun throwableToString(t: Throwable): String {
            return StringWriter().use { sw ->
                PrintWriter(sw).use { pw ->
                    t.printStackTrace(pw)
                }
                sw.toString()
            }
        }

        fun appendAimLog(context: Context, text: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

            runCatching {
                synchronized(logLock) {
                    val resolver = context.applicationContext.contentResolver
                    var uri = crashFileUri

                    if (uri == null) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, CRASH_FILE_NAME)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(
                                MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS
                            )
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }

                        uri = resolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            values
                        )

                        if (uri != null) {
                            crashFileUri = uri
                            resolver.update(
                                uri!!,
                                ContentValues().apply {
                                    put(MediaStore.Downloads.IS_PENDING, 0)
                                },
                                null,
                                null
                            )
                        }
                    }

                    uri?.let { target ->
                        resolver.openOutputStream(target, "wa")?.bufferedWriter()?.use { writer ->
                            writer.appendLine("[${
                                java.text.SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss.SSS",
                                    java.util.Locale.US
                                ).format(java.util.Date())
                            }] $text")
                            writer.flush()
                        }
                    }
                }
            }
        }

        fun installCrashHandler(context: Context) {
            val appContext = context.applicationContext

            Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
                appendAimLog(
                    appContext,
                    "CRASH GLOBAL\n${throwableToString(throwable)}"
                )

                android.os.Process.killProcess(android.os.Process.myPid())
                exitProcess(10)
            }
        }
    }

    private lateinit var projectionManager: MediaProjectionManager

    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val i = Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(i)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installCrashHandler(applicationContext)

        projectionManager = getSystemService(MediaProjectionManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 110, 56, 56)
        }

        root.addView(TextView(this).apply {
            text = "Aim Assist Overlay\n\n" +
                "Hace los 5 pasos en orden. Los dos ultimos son obligatorios en HyperOS."
            textSize = 15f
        })

        root.addView(Button(this).apply {
            text = "1. Superposicion"
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        })

        root.addView(Button(this).apply {
            text = "2. Accesibilidad"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })

        root.addView(Button(this).apply {
            text = "3. Autorrestart"
            setOnClickListener {
                val i = Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                )
                runCatching { startActivity(i) }
            }
        })

        root.addView(Button(this).apply {
            text = "4. Bateria sin restricciones"
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        })

        root.addView(Button(this).apply {
            text = "5. Iniciar"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    return@setOnClickListener
                }
                captureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        })

        setContentView(root)
    }
}
