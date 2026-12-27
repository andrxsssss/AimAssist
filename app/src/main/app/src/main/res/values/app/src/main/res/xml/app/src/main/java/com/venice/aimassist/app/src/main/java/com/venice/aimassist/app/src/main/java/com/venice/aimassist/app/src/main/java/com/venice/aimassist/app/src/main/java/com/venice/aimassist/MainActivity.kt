package com.venice.aimassist

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.system.exitProcess

object Detector {
    data class Target(val x: Float, val y: Float, val w: Float, val h: Float)

    fun detect(px: IntArray, width: Int, height: Int): Target? {
        var result: Target? = null
        var score = Float.MAX_VALUE
        try {
            val cx = width / 2f
            val cy = height / 2f
            for (y in 0 until height) {
                var x = 0
                while (x < width) {
                    if (!isRed(px[y * width + x])) {
                        x++
                        continue
                    }
                    val start = x
                    while (x < width && isRed(px[y * width + x])) x++
                    val barWidth = x - start
                    if (barWidth < 10) continue

                    val mid = start + barWidth / 2
                    var barHeight = 1
                    while (
                        y + barHeight < height &&
                        barHeight < 18 &&
                        isRed(px[(y + barHeight) * width + mid])
                    ) barHeight++

                    val tx = start + barWidth / 2f
                    val ty = y + barHeight / 2f
                    val dx = tx - cx
                    val dy = ty - cy
                    val currentScore = dx * dx + dy * dy
                    if (currentScore < score) {
                        score = currentScore
                        result = Target(tx, ty, barWidth.toFloat(), barHeight.toFloat())
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun isRed(c: Int): Boolean {
        val r = (c shr 16) and 255
        val g = (c shr 8) and 255
        val b = c and 255
        return r >= 140 && g <= 110 && b <= 110 && r - g >= 55 && r - b >= 55
    }
}

class OverlayView(context: Context) : View(context) {
    @Volatile var target: Detector.Target? = null
        set(value) {
            field = value
            postInvalidateOnAnimation()
        }

    @Volatile var captureWidth = 1
    @Volatile var captureHeight = 1

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        paint.color = Color.CYAN
        canvas.drawCircle(cx, cy, 18f, paint)
        canvas.drawLine(cx - 34f, cy, cx - 9f, cy, paint)
        canvas.drawLine(cx + 9f, cy, cx + 34f, cy, paint)
        canvas.drawLine(cx, cy - 34f, cx, cy - 9f, paint)
        canvas.drawLine(cx, cy + 9f, cx, cy + 34f, paint)

        val t = target ?: return
        val sx = width / captureWidth.coerceAtLeast(1).toFloat()
        val sy = height / captureHeight.coerceAtLeast(1).toFloat()
        val tx = t.x * sx
        val ty = t.y * sy
        paint.color = Color.YELLOW
        canvas.drawRect(
            tx - t.w * sx / 2f - 12f,
            ty - t.h * sy / 2f - 18f,
            tx + t.w * sx / 2f + 12f,
            ty + t.h * sy / 2f + 18f,
            paint
        )
    }
}

class AimAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: AimAccessibilityService? = null
        private val busy = AtomicBoolean(false)
    }

    override fun onServiceConnected() {
        instance = this
        MainActivity.appendLog(this, "Accesibilidad conectada")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun drag(dx: Float, dy: Float) {
        if (!busy.compareAndSet(false, true)) return
        try {
            val size = screenSize()
            val path = Path().apply {
                moveTo(size.first / 2f, size.second * 0.62f)
                lineTo(size.first / 2f + dx, size.second * 0.62f + dy)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
                .build()
            if (!dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) = busy.set(false)
                    override fun onCancelled(g: GestureDescription?) = busy.set(false)
                }, null)
            ) busy.set(false)
        } catch (t: Throwable) {
            busy.set(false)
            MainActivity.appendLog(this, "Gesto falló\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun screenSize(): Pair<Int, Int> = try {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.let { Pair(it.width(), it.height()) }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
                .let { Pair(it.widthPixels, it.heightPixels) }
        }
    } catch (_: Throwable) {
        Pair(1, 1)
    }
}

class OverlayService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        @Volatile var running = false
        private const val MAX_CAPTURE_WIDTH = 480
    }

    private val main = Handler(Looper.getMainLooper())
    private val analyzing = AtomicBoolean(false)
    private var wm: WindowManager? = null
    private var overlay: OverlayView? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var bitmapW = 0
    private var bitmapH = 0
    private var pixelW = 0
    private var pixelH = 0
    private var captureW = 0
    private var captureH = 0
    private var lastFrame = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        report("E1: iniciando")

        try {
            if (!Settings.canDrawOverlays(this)) return fail("E1: falta permiso de superposición")
            report("E1: superposición ok")

            if (AimAccessibilityService.instance == null) return fail("E2: accesibilidad no conectada")
            report("E2: accesibilidad ok")

            val code = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
            val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                ?: return fail("E3: captura inválida")
            if (code == -1) return fail("E3: código de captura inválido")
            report("E3: permiso de captura recibido")

            if (!startForegroundSafe()) return START_NOT_STICKY

            startWorker()
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = try {
                manager.getMediaProjection(code, data)
            } catch (t: Throwable) {
                null.also { MainActivity.appendLog(this, "E5 getMediaProjection\n${MainActivity.stackTrace(t)}") }
            } ?: return fail("E5: no se obtuvo proyección")

            report("E5: proyección obtenida")
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    report("Proyección detenida")
                    stopSelf()
                }
            }, workerHandler)

            if (!addOverlay()) return START_NOT_STICKY
            installDisplayListener()
            if (!updateCapture()) return START_NOT_STICKY

            report("E7: activo")
            return START_NOT_STICKY
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Inicio inesperado\n${MainActivity.stackTrace(t)}")
            return fail("Error al iniciar")
        }
    }

    private fun startForegroundSafe(): Boolean {
        return try {
            val channel = "aim_capture"
            val nm = getSystemService(NotificationManager::class.java)
            try {
                nm.createNotificationChannel(
                    NotificationChannel(channel, "Aim Assist", NotificationManager.IMPORTANCE_LOW)
                )
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "Canal\n${MainActivity.stackTrace(t)}")
            }

            val notification = try {
                Notification.Builder(this, channel)
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("Aim Assist activo")
                    .setOngoing(true)
                    .build()
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "Notificación\n${MainActivity.stackTrace(t)}")
                fail("E4: notificación falló")
                return false
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                } else {
                    startForeground(1001, notification)
                }
                report("E4: foreground ok")
                true
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "startForeground\n${MainActivity.stackTrace(t)}")
                fail("E4: foreground falló")
                false
            }
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Foreground\n${MainActivity.stackTrace(t)}")
            fail("E4: error foreground")
            false
        }
    }

    private fun startWorker() {
        if (worker != null) return
        worker = HandlerThread("AimFrames").also {
            it.start()
            workerHandler = Handler(it.looper)
        }
    }

    private fun addOverlay(): Boolean {
        return try {
            if (!Settings.canDrawOverlays(this)) {
                fail("E6: superposición denegada")
                return false
            }
            wm = getSystemService(WindowManager::class.java)
            val view = OverlayView(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            wm!!.addView(view, lp)
            overlay = view
            report("E6: overlay agregado")
            true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "addView\n${MainActivity.stackTrace(t)}")
            fail("E6: addView falló")
            false
        }
    }

    private fun updateCapture(): Boolean {
        val mp = projection ?: run {
            fail("E7: sin proyección")
            return false
        }
        val handler = workerHandler ?: run {
            fail("E7: sin hilo")
            return false
        }

        try {
            val screen = screenSize()
            val newW = minOf(MAX_CAPTURE_WIDTH, screen.first.coerceAtLeast(1))
            val newH = (screen.second.toFloat() * newW / screen.first.coerceAtLeast(1))
                .toInt().coerceAtLeast(1)

            if (newW == captureW && newH == captureH && display != null) return true

            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ processFrame(it) }, handler)

            val oldReader = reader
            val oldDisplay = display

            if (oldDisplay == null) {
                display = mp.createVirtualDisplay(
                    "AimCapture", newW, newH, resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, newReader.surface, null, handler
                )
            } else {
                val resized = try {
                    oldDisplay.resize(newW, newH, resources.displayMetrics.densityDpi)
                    oldDisplay.setSurface(newReader.surface)
                    true
                } catch (t: Throwable) {
                    MainActivity.appendLog(this, "resize\n${MainActivity.stackTrace(t)}")
                    false
                }

                if (!resized) {
                    try { oldDisplay.release() } catch (_: Throwable) {}
                    display = mp.createVirtualDisplay(
                        "AimCapture", newW, newH, resources.displayMetrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, newReader.surface, null, handler
                    )
                }
            }

            reader = newReader
            try { oldReader?.close() } catch (_: Throwable) {}
            captureW = newW
            captureH = newH
            overlay?.captureWidth = newW
            overlay?.captureHeight = newH
            overlay?.postInvalidateOnAnimation()
            report("E7: captura ${newW}x$newH")
            return true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Display virtual\n${MainActivity.stackTrace(t)}")
            fail("E7: captura falló")
            return false
        }
    }

    private fun processFrame(source: ImageReader) {
        val image = try { source.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        val owns = analyzing.compareAndSet(false, true)
        if (!owns) {
            try { image.close() } catch (_: Throwable) {}
            return
        }

        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrame < 80L) return
            lastFrame = now

            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val paddedWidth = plane.rowStride / plane.pixelStride
            ensureBuffers(paddedWidth, width, height)

            val frame = bitmap ?: return
            plane.buffer.rewind()
            frame.copyPixelsFromBuffer(plane.buffer)
            frame.getPixels(pixels, 0, width, 0, 0, width, height)

            val target = Detector.detect(pixels, width, height)
            overlay?.target = target
            if (target != null) steer(target, width, height)
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Frame\n${MainActivity.stackTrace(t)}")
        } finally {
            try { image.close() } catch (_: Throwable) {}
            analyzing.set(false)
        }
    }

    private fun ensureBuffers(paddedWidth: Int, width: Int, height: Int) {
        if (bitmapW != paddedWidth || bitmapH != height || bitmap == null) {
            try { bitmap?.recycle() } catch (_: Throwable) {}
            bitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            bitmapW = paddedWidth
            bitmapH = height
        }
        if (pixelW != width || pixelH != height) {
            pixels = IntArray(width * height)
            pixelW = width
            pixelH = height
        }
    }

    private fun steer(target: Detector.Target, width: Int, height: Int) {
        try {
            val access = AimAccessibilityService.instance ?: return
            val screen = screenSize()
            var dx = -((target.x / width) - 0.5f) * screen.first * 0.30f
            var dy = -((target.y / height) - 0.5f) * screen.second * 0.30f
            if (abs(dx) < 10f) dx = 0f
            if (abs(dy) < 10f) dy = 0f
            if (dx != 0f || dy != 0f) access.drag(dx.coerceIn(-65f, 65f), dy.coerceIn(-65f, 65f))
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Steer\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun screenSize(): Pair<Int, Int> = try {
        val manager = wm ?: getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.currentWindowMetrics.bounds.let { Pair(it.width(), it.height()) }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { manager.defaultDisplay.getRealMetrics(it) }
                .let { Pair(it.widthPixels, it.heightPixels) }
        }
    } catch (_: Throwable) {
        Pair(1, 1)
    }

    private fun installDisplayListener() {
        try {
            displayManager = getSystemService(DisplayManager::class.java)
            displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) {}
                override fun onDisplayRemoved(id: Int) {}
                override fun onDisplayChanged(id: Int) {
                    main.post { if (projection != null) updateCapture() }
                }
            }
            displayManager?.registerDisplayListener(displayListener, main)
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "DisplayListener\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun fail(message: String): Int {
        report(message)
        main.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        stopSelf()
        return START_NOT_STICKY
    }

    private fun report(message: String) {
        MainActivity.updateStatus(this, message)
    }

    override fun onDestroy() {
        try { displayListener?.let { displayManager?.unregisterDisplayListener(it) } } catch (_: Throwable) {}
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        try { overlay?.let { wm?.removeView(it) } } catch (_: Throwable) {}
        try { bitmap?.recycle() } catch (_: Throwable) {}
        try { worker?.quitSafely() } catch (_: Throwable) {}
        display = null
        reader = null
        projection = null
        overlay = null
        bitmap = null
        running = false
        MainActivity.updateStatus(this, "Detenido")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    companion object {
        private const val LOG_NAME = "aimcrash.txt"
        private val lock = Any()
        @Volatile private var logUri: Uri? = null
        @Volatile private var statusRef: WeakReference<TextView>? = null
        @Volatile private var startRef: WeakReference<Button>? = null

        fun stackTrace(t: Throwable): String = try {
            StringWriter().use { sw ->
                PrintWriter(sw).use { t.printStackTrace(it) }
                sw.toString()
            }
        } catch (_: Throwable) {
            t.toString()
        }

        fun updateStatus(context: Context, text: String) {
            appendLog(context, text)
            Handler(Looper.getMainLooper()).post {
                statusRef?.get()?.text = text
                startRef?.get()?.isEnabled = !OverlayService.running
            }
        }

        fun appendLog(context: Context, text: String) {
            val line = "[${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}] $text\n"
            synchronized(lock) {
                if (writeMediaStore(context, line)) return
                if (writeFile(context.getExternalFilesDir(null)?.let { File(it, LOG_NAME) }, line)) return
                writeFile(File(context.filesDir, LOG_NAME), line)
            }
        }

        private fun writeMediaStore(context: Context, line: String): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            return try {
                val resolver = context.contentResolver
                var uri = logUri
                if (uri == null) {
                    uri = resolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, LOG_NAME)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                    )
                    logUri = uri
                }
                if (uri == null) false else {
                    resolver.openOutputStream(uri, "wa")?.use {
                        it.write(line.toByteArray(Charsets.UTF_8))
                    } != null
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun writeFile(file: File?, line: String): Boolean = try {
            if (file == null) false else {
                file.parentFile?.mkdirs()
                FileOutputStream(file, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
                true
            }
        } catch (_: Throwable) {
            false
        }

        fun installCrashHandler(context: Context) {
            val app = context.applicationContext
            Thread.setDefaultUncaughtExceptionHandler { _, error ->
                appendLog(app, "CRASH GLOBAL\n${stackTrace(error)}")
                try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Throwable) {}
                exitProcess(10)
            }
        }
    }

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var status: TextView
    private lateinit var startButton: Button

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            if (result.resultCode != RESULT_OK || result.data == null) {
                updateStatus(this, "Captura cancelada")
                return@registerForActivityResult
            }
            if (!Settings.canDrawOverlays(this)) {
                updateStatus(this, "E1: falta superposición")
                return@registerForActivityResult
            }
            if (AimAccessibilityService.instance == null) {
                updateStatus(this, "E2: accesibilidad no conectada")
                return@registerForActivityResult
            }
            startButton.isEnabled = false
            startForegroundService(Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            })
            updateStatus(this, "E1: servicio solicitado")
        } catch (t: Throwable) {
            startButton.isEnabled = true
            updateStatus(this, "Error: ${t.javaClass.simpleName}")
            appendLog(this, "Inicio\n${stackTrace(t)}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler(applicationContext)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        projectionManager = getSystemService(MediaProjectionManager::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Throwable) {}
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
        }

        root.addView(TextView(this).apply {
            text = "Aim Assist\n\n1. Concedé Superposición.\n2. Activá Accesibilidad.\n3. Tocá Iniciar."
            textSize = 17f
        })

        status = TextView(this).apply {
            text = "Listo"
            textSize = 16f
            setPadding(0, 24, 0, 24)
        }
        root.addView(status)

        root.addView(Button(this).apply {
            text = "1. Superposición"
            setOnClickListener {
                try {
                    startActivity(Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    ))
                } catch (t: Throwable) {
                    updateStatus(this@MainActivity, "Error al abrir superposición")
                    appendLog(this@MainActivity, stackTrace(t))
                }
            }
        })

        root.addView(Button(this).apply {
            text = "2. Accesibilidad"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (t: Throwable) {
                    updateStatus(this@MainActivity, "Error al abrir accesibilidad")
                    appendLog(this@MainActivity, stackTrace(t))
                }
            }
        })

        startButton = Button(this).apply {
            text = "3. Iniciar"
            setOnClickListener { startCapture() }
        }
        root.addView(startButton)

        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                try {
                    stopService(Intent(this@MainActivity, OverlayService::class.java))
                    startButton.isEnabled = true
                    updateStatus(this@MainActivity, "Deteniendo...")
                } catch (t: Throwable) {
                    updateStatus(this@MainActivity, "Error al detener")
                    appendLog(this@MainActivity, stackTrace(t))
                }
            }
        })

        statusRef = WeakReference(status)
        startRef = WeakReference(startButton)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        startButton.isEnabled = !OverlayService.running
    }

    private fun startCapture() {
        try {
            if (!Settings.canDrawOverlays(this)) {
                updateStatus(this, "E1: concedé superposición")
                return
            }
            if (AimAccessibilityService.instance == null) {
                updateStatus(this, "E2: activá accesibilidad")
                return
            }
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            updateStatus(this, "Error al pedir captura")
            appendLog(this, stackTrace(t))
        }
    }
}
