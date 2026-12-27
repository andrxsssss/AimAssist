package com.venice.aimassist

import android.Manifest
import android.accessibilityservice.*
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.*
import android.media.ImageReader
import android.media.projection.*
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
import java.io.*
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
        var best = Float.MAX_VALUE
        try {
            for (y in 0 until height) {
                var x = 0
                while (x < width) {
                    if (!red(px[y * width + x])) {
                        x++
                        continue
                    }
                    val start = x
                    while (x < width && red(px[y * width + x])) x++
                    val barW = x - start
                    if (barW < 10) continue

                    val middle = start + barW / 2
                    var barH = 1
                    while (
                        y + barH < height &&
                        barH < 18 &&
                        red(px[(y + barH) * width + middle])
                    ) barH++

                    val tx = start + barW / 2f
                    val ty = y + barH / 2f
                    val dx = tx - width / 2f
                    val dy = ty - height / 2f
                    val score = dx * dx + dy * dy
                    if (score < best) {
                        best = score
                        result = Target(tx, ty, barW.toFloat(), barH.toFloat())
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun red(c: Int): Boolean {
        val r = c shr 16 and 255
        val g = c shr 8 and 255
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

    @Volatile var captureW = 1
    @Volatile var captureH = 1

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        paint.color = Color.CYAN
        canvas.drawCircle(x, y, 18f, paint)
        canvas.drawLine(x - 34f, y, x - 9f, y, paint)
        canvas.drawLine(x + 9f, y, x + 34f, y, paint)
        canvas.drawLine(x, y - 34f, x, y - 9f, paint)
        canvas.drawLine(x, y + 9f, x, y + 34f, paint)

        val t = target ?: return
        val sx = width / captureW.coerceAtLeast(1).toFloat()
        val sy = height / captureH.coerceAtLeast(1).toFloat()
        paint.color = Color.YELLOW
        canvas.drawRect(
            t.x * sx - t.w * sx / 2f - 12f,
            t.y * sy - t.h * sy / 2f - 18f,
            t.x * sx + t.w * sx / 2f + 12f,
            t.y * sy + t.h * sy / 2f + 18f,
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
                moveTo(size.first / 2f, size.second * .62f)
                lineTo(size.first / 2f + dx, size.second * .62f + dy)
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
            MainActivity.appendLog(this, MainActivity.trace(t))
        }
    }

    private fun screenSize(): Pair<Int, Int> = try {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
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
        const val CODE = "result_code"
        const val DATA = "result_data"
        @Volatile var running = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val processing = AtomicBoolean(false)
    private var wm: WindowManager? = null
    private var overlay: OverlayView? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var bitmapW = 0
    private var bitmapH = 0
    private var pixelsW = 0
    private var pixelsH = 0
    private var lastFrame = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        running = true
        report("E1: iniciando")
        try {
            if (!Settings.canDrawOverlays(this)) return fail("E1: falta superposición")
            if (AimAccessibilityService.instance == null) return fail("E2: accesibilidad no conectada")

            val code = intent?.getIntExtra(CODE, -1) ?: -1
            val data = intent?.getParcelableExtra<Intent>(DATA)
                ?: return fail("E3: captura inválida")
            if (code == -1) return fail("E3: código inválido")
            report("E3: permiso de captura recibido")

            if (!foreground()) return START_NOT_STICKY

            thread = HandlerThread("AimFrames").also {
                it.start()
                handler = Handler(it.looper)
            }

            projection = try {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(code, data)
            } catch (t: Throwable) {
                MainActivity.appendLog(this, MainActivity.trace(t))
                null
            } ?: return fail("E5: no se obtuvo proyección")

            report("E5: proyección obtenida")
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    report("Proyección detenida")
                    stopSelf()
                }
            }, handler)

            if (!addOverlay()) return START_NOT_STICKY
            if (!createOrResize()) return START_NOT_STICKY
            report("E7: activo")
            return START_NOT_STICKY
        } catch (t: Throwable) {
            MainActivity.appendLog(this, MainActivity.trace(t))
            return fail("Error al iniciar")
        }
    }

    private fun foreground(): Boolean {
        try {
            val channel = "aim_capture"
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channel, "Aim Assist", NotificationManager.IMPORTANCE_LOW)
            )
            val notification = Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Aim Assist activo")
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else startForeground(1001, notification)
            report("E4: foreground ok")
            return true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, MainActivity.trace(t))
            fail("E4: foreground falló")
            return false
        }
    }

    private fun addOverlay(): Boolean {
        try {
            if (!Settings.canDrawOverlays(this)) {
                fail("E6: superposición denegada")
                return false
            }
            wm = getSystemService(WindowManager::class.java)
            overlay = OverlayView(this)
            wm!!.addView(
                overlay,
                WindowManager.LayoutParams(
                    -1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.TOP or Gravity.START }
            )
            report("E6: overlay agregado")
            return true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, MainActivity.trace(t))
            fail("E6: addView falló")
            return false
        }
    }

    private fun createOrResize(): Boolean {
        try {
            val size = screenSize()
            val w = minOf(480, size.first.coerceAtLeast(1))
            val h = (size.second.toFloat() * w / size.first.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ process(it) }, handler)

            if (display == null) {
                display = projection!!.createVirtualDisplay(
                    "AimCapture", w, h, resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface, null, handler
                )
            } else {
                try {
                    display!!.resize(w, h, resources.displayMetrics.densityDpi)
                    display!!.setSurface(newReader.surface)
                } catch (t: Throwable) {
                    MainActivity.appendLog(this, "resize\n${MainActivity.trace(t)}")
                    try { display!!.release() } catch (_: Throwable) {}
                    display = projection!!.createVirtualDisplay(
                        "AimCapture", w, h, resources.displayMetrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        newReader.surface, null, handler
                    )
                }
            }

            try { reader?.close() } catch (_: Throwable) {}
            reader = newReader
            overlay?.captureW = w
            overlay?.captureH = h
            report("E7: captura ${w}x$h")
            return true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, MainActivity.trace(t))
            fail("E7: captura falló")
            return false
        }
    }

    private fun process(source: ImageReader) {
        val image = try { source.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        if (!processing.compareAndSet(false, true)) {
            try { image.close() } catch (_: Throwable) {}
            return
        }
        try {
            if (SystemClock.elapsedRealtime() - lastFrame < 80) return
            lastFrame = SystemClock.elapsedRealtime()

            val plane = image.planes[0]
            val w = image.width
            val h = image.height
            val paddedW = plane.rowStride / plane.pixelStride
            ensureBuffers(paddedW, w, h)

            plane.buffer.rewind()
            bitmap!!.copyPixelsFromBuffer(plane.buffer)
            bitmap!!.getPixels(pixels, 0, w, 0, 0, w, h)
            val target = Detector.detect(pixels, w, h)
            overlay?.target = target
            if (target != null) steer(target, w, h)
        } catch (t: Throwable) {
            MainActivity.appendLog(this, MainActivity.trace(t))
        } finally {
            try { image.close() } catch (_: Throwable) {}
            processing.set(false)
        }
    }

    private fun ensureBuffers(paddedW: Int, w: Int, h: Int) {
        if (bitmap == null || bitmapW != paddedW || bitmapH != h) {
            try { bitmap?.recycle() } catch (_: Throwable) {}
            bitmap = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
            bitmapW = paddedW
            bitmapH = h
        }
        if (pixelsW != w || pixelsH != h) {
            pixels = IntArray(w * h)
            pixelsW = w
            pixelsH = h
        }
    }

    private fun steer(t: Detector.Target, w: Int, h: Int) {
        val access = AimAccessibilityService.instance ?: return
        val size = screenSize()
        var dx = -((t.x / w) - .5f) * size.first * .30f
        var dy = -((t.y / h) - .5f) * size.second * .30f
        if (abs(dx) < 10) dx = 0f
        if (abs(dy) < 10) dy = 0f
        if (dx != 0f || dy != 0f) access.drag(dx.coerceIn(-65f, 65f), dy.coerceIn(-65f, 65f))
    }

    private fun screenSize(): Pair<Int, Int> = try {
        val manager = wm ?: getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
            manager.currentWindowMetrics.bounds.let { Pair(it.width(), it.height()) }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { manager.defaultDisplay.getRealMetrics(it) }
                .let { Pair(it.widthPixels, it.heightPixels) }
        }
    } catch (_: Throwable) {
        Pair(1, 1)
    }

    private fun fail(message: String): Int {
        report(message)
        main.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        stopSelf()
        return START_NOT_STICKY
    }

    private fun report(text: String) = MainActivity.updateStatus(this, text)

    override fun onDestroy() {
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        try { overlay?.let { wm?.removeView(it) } } catch (_: Throwable) {}
        try { bitmap?.recycle() } catch (_: Throwable) {}
        try { thread?.quitSafely() } catch (_: Throwable) {}
        running = false
        MainActivity.updateStatus(this, "Detenido")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    companion object {
        private const val LOG = "aimcrash.txt"
        private val lock = Any()
        @Volatile private var mediaUri: Uri? = null
        @Volatile private var statusRef: WeakReference<TextView>? = null
        @Volatile private var startRef: WeakReference<Button>? = null

        fun trace(t: Throwable): String = StringWriter().use { sw ->
            PrintWriter(sw).use { t.printStackTrace(it) }
            sw.toString()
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
                if (writeMedia(context, line)) return
                if (writeFile(context.getExternalFilesDir(null)?.let { File(it, LOG) }, line)) return
                writeFile(File(context.filesDir, LOG), line)
            }
        }

        private fun writeMedia(context: Context, line: String): Boolean {
            if (Build.VERSION.SDK_INT < 29) return false
            return try {
                val resolver = context.contentResolver
                if (mediaUri == null) {
                    mediaUri = resolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, LOG)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                    )
                }
                mediaUri?.let {
                    resolver.openOutputStream(it, "wa")?.use { out ->
                        out.write(line.toByteArray(Charsets.UTF_8))
                    }
                } != null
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
                appendLog(app, "CRASH GLOBAL\n${trace(error)}")
                try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Throwable) {}
                exitProcess(10)
            }
        }
    }

    private lateinit var manager: MediaProjectionManager
    private lateinit var status: TextView
    private lateinit var start: Button

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    private val capture = registerForActivityResult(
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
                updateStatus(this, "E2: activá accesibilidad")
                return@registerForActivityResult
            }
            start.isEnabled = false
            startForegroundService(Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.CODE, result.resultCode)
                putExtra(OverlayService.DATA, result.data)
            })
            updateStatus(this, "E1: servicio solicitado")
        } catch (t: Throwable) {
            start.isEnabled = true
            updateStatus(this, "Error: ${t.javaClass.simpleName}")
            appendLog(this, trace(t))
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        installCrashHandler(applicationContext)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = getSystemService(MediaProjectionManager::class.java)
        if (Build.VERSION.SDK_INT >= 33) {
            try { notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) } catch (_: Throwable) {}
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
                    updateStatus(this@MainActivity, "No se pudo abrir superposición")
                    appendLog(this@MainActivity, trace(t))
                }
            }
        })
        root.addView(Button(this).apply {
            text = "2. Accesibilidad"
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                catch (t: Throwable) {
                    updateStatus(this@MainActivity, "No se pudo abrir accesibilidad")
                    appendLog(this@MainActivity, trace(t))
                }
            }
        })
        start = Button(this).apply {
            text = "3. Iniciar"
            setOnClickListener {
                try {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        updateStatus(this@MainActivity, "E1: concedé superposición")
                    } else if (AimAccessibilityService.instance == null) {
                        updateStatus(this@MainActivity, "E2: activá accesibilidad")
                    } else {
                        capture.launch(manager.createScreenCaptureIntent())
                    }
                } catch (t: Throwable) {
                    updateStatus(this@MainActivity, "Error al pedir captura")
                    appendLog(this@MainActivity, trace(t))
                }
            }
        }
        root.addView(start)
        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                try {
                    stopService(Intent(this@MainActivity, OverlayService::class.java))
                    start.isEnabled = true
                    updateStatus(this@MainActivity, "Deteniendo...")
                } catch (t: Throwable) {
                    updateStatus(this@MainActivity, "Error al detener")
                    appendLog(this@MainActivity, trace(t))
                }
            }
        })

        statusRef = WeakReference(status)
        startRef = WeakReference(start)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        start.isEnabled = !OverlayService.running
    }
}
