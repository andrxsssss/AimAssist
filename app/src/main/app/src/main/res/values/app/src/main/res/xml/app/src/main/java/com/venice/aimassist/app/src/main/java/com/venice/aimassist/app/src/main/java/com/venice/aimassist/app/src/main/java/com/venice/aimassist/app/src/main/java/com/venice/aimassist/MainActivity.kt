// targetSdk recomendado: 34

package com.venice.aimassist

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import android.os.Looper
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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.system.exitProcess

object Detector {

    data class Target(
        val centerX: Float,
        val centerY: Float,
        val width: Float,
        val height: Float
    )

    private const val MIN_BAR_WIDTH = 10
    private const val MAX_BAR_HEIGHT = 18

    fun detect(pixels: IntArray, width: Int, height: Int): Target? {
        return try {
            if (width < 2 || height < 2 || pixels.size < width * height) return null

            val screenCenterX = width / 2f
            val screenCenterY = height / 2f
            var bestTarget: Target? = null
            var bestScore = Float.MAX_VALUE

            var y = 0
            while (y < height) {
                var x = 0

                while (x < width) {
                    if (!isRed(pixels[y * width + x])) {
                        x++
                        continue
                    }

                    val startX = x
                    while (x < width && isRed(pixels[y * width + x])) x++

                    val barWidth = x - startX
                    if (barWidth >= MIN_BAR_WIDTH) {
                        val centerX = startX + barWidth / 2f
                        var barHeight = 1

                        while (
                            y + barHeight < height &&
                            barHeight < MAX_BAR_HEIGHT &&
                            isRed(pixels[(y + barHeight) * width + centerX.toInt()])
                        ) {
                            barHeight++
                        }

                        val centerY = y + barHeight / 2f
                        val dx = centerX - screenCenterX
                        val dy = centerY - screenCenterY
                        val score = dx * dx + dy * dy

                        if (score < bestScore) {
                            bestScore = score
                            bestTarget = Target(
                                centerX = centerX,
                                centerY = centerY,
                                width = barWidth.toFloat(),
                                height = barHeight.toFloat()
                            )
                        }
                    }
                }

                y++
            }

            bestTarget
        } catch (_: Throwable) {
            null
        }
    }

    private fun isRed(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return r >= 140 && g <= 110 && b <= 110 && r - g >= 55 && r - b >= 55
    }
}

class OverlayView(context: Context) : View(context) {

    @Volatile
    var target: Detector.Target? = null
        set(value) {
            field = value
            postInvalidateOnAnimation()
        }

    @Volatile
    var captureWidth = 1

    @Volatile
    var captureHeight = 1

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    init {
        isClickable = false
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val centerX = width / 2f
        val centerY = height / 2f

        paint.color = Color.CYAN
        paint.strokeWidth = 3f
        canvas.drawCircle(centerX, centerY, 18f, paint)
        canvas.drawLine(centerX - 34f, centerY, centerX - 9f, centerY, paint)
        canvas.drawLine(centerX + 9f, centerY, centerX + 34f, centerY, paint)
        canvas.drawLine(centerX, centerY - 34f, centerX, centerY - 9f, paint)
        canvas.drawLine(centerX, centerY + 9f, centerX, centerY + 34f, paint)

        val currentTarget = target ?: return
        val scaleX = width / captureWidth.coerceAtLeast(1).toFloat()
        val scaleY = height / captureHeight.coerceAtLeast(1).toFloat()

        val targetX = currentTarget.centerX * scaleX
        val targetY = currentTarget.centerY * scaleY
        val halfWidth = (currentTarget.width * scaleX / 2f) + 12f
        val halfHeight = (currentTarget.height * scaleY / 2f) + 18f

        paint.color = Color.YELLOW
        paint.strokeWidth = 3f
        canvas.drawRect(
            targetX - halfWidth,
            targetY - halfHeight,
            targetX + halfWidth,
            targetY + halfHeight,
            paint
        )
    }
}

class AimAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AimAccessibilityService? = null

        private val gestureBusy = AtomicBoolean(false)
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

    fun drag(deltaX: Float, deltaY: Float) {
        if (!gestureBusy.compareAndSet(false, true)) return

        try {
            val screen = getScreenSize()
            val startX = screen.first / 2f
            val startY = screen.second * 0.62f

            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(startX + deltaX, startY + deltaY)
            }

            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
                .build()

            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        gestureBusy.set(false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        gestureBusy.set(false)
                    }
                },
                null
            )

            if (!started) gestureBusy.set(false)
        } catch (t: Throwable) {
            gestureBusy.set(false)
            MainActivity.appendLog(this, "Gesto falló\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics().also {
                    wm.defaultDisplay.getRealMetrics(it)
                }
                Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
            }
        } catch (_: Throwable) {
            Pair(1, 1)
        }
    }
}

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val MAX_CAPTURE_WIDTH = 480
        private const val FRAME_INTERVAL_MS = 80L
        private const val DEAD_ZONE = 10f
        private const val MAX_MOVE = 65f
        private const val MOVE_GAIN = 0.30f
    }

    private val serviceHandler = Handler(Looper.getMainLooper())
    private val analyzing = AtomicBoolean(false)

    private var windowManager: WindowManager? = null
    private var overlayView: OverlayView? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var reusableBitmap: android.graphics.Bitmap? = null
    private var reusablePixels = IntArray(0)
    private var bitmapWidth = 0
    private var bitmapHeight = 0
    private var pixelWidth = 0
    private var pixelHeight = 0

    private var lastFrameTime = 0L
    private var captureWidth = 0
    private var captureHeight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MainActivity.appendLog(this, "E1: servicio recibió intent")

        try {
            if (!Settings.canDrawOverlays(this)) {
                fail("E1: permiso de superposición no concedido")
                return START_NOT_STICKY
            }
            MainActivity.appendLog(this, "E1: permiso de superposición ok")

            if (AimAccessibilityService.instance == null) {
                fail("E2: accesibilidad no conectada")
                return START_NOT_STICKY
            }
            MainActivity.appendLog(this, "E2: accesibilidad conectada")

            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
            val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

            if (resultCode == -1 || resultData == null) {
                fail("E3: permiso de captura inválido")
                return START_NOT_STICKY
            }
            MainActivity.appendLog(this, "E3: permiso de captura recibido")

            if (!startForegroundSafely()) {
                return START_NOT_STICKY
            }

            val projectionManager = getSystemService(MediaProjectionManager::class.java)
            mediaProjection = try {
                projectionManager?.getMediaProjection(resultCode, resultData)
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "E5: getMediaProjection falló\n${MainActivity.stackTrace(t)}")
                null
            }

            val projection = mediaProjection
            if (projection == null) {
                fail("E5: no se obtuvo la proyección")
                return START_NOT_STICKY
            }

            MainActivity.appendLog(this, "E5: proyección obtenida")

            startFrameThread()

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    MainActivity.appendLog(this@OverlayService, "Proyección detenida por Android")
                    stopSelf()
                }
            }, frameHandler)

            if (!addOverlaySafely()) {
                return START_NOT_STICKY
            }

            installDisplayListener()

            if (!updateCaptureForCurrentScreen()) {
                return START_NOT_STICKY
            }

            return START_NOT_STICKY
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Arranque inesperado\n${MainActivity.stackTrace(t)}")
            fail("Error al iniciar")
            return START_NOT_STICKY
        }
    }

    private fun startForegroundSafely(): Boolean {
        return try {
            val channelId = "aim_assist_capture"
            val notificationManager = getSystemService(NotificationManager::class.java)

            try {
                notificationManager.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        "Aim Assist",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "E4: canal falló\n${MainActivity.stackTrace(t)}")
            }

            val notification = try {
                Notification.Builder(this, channelId)
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .setContentTitle("Aim Assist activo")
                    .setContentText("Captura y superposición activas")
                    .setOngoing(true)
                    .build()
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "E4: notificación falló\n${MainActivity.stackTrace(t)}")
                fail("E4: no se pudo crear notificación")
                return false
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        1001,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(1001, notification)
                }

                MainActivity.appendLog(this, "E4: foreground mediaProjection ok")
                true
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "E4: startForeground falló\n${MainActivity.stackTrace(t)}")
                fail("E4: foreground falló")
                false
            }
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "E4: error\n${MainActivity.stackTrace(t)}")
            fail("E4: error de foreground")
            false
        }
    }

    private fun startFrameThread() {
        try {
            if (frameThread != null) return

            frameThread = HandlerThread("AimAssistFrames").also {
                it.start()
                frameHandler = Handler(it.looper)
            }
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Hilo de frames falló\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun addOverlaySafely(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            fail("E6: permiso de superposición denegado")
            return false
        }

        return try {
            val wm = getSystemService(WindowManager::class.java)
            if (wm == null) {
                fail("E6: WindowManager no disponible")
                return false
            }

            windowManager = wm

            val view = OverlayView(this)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            try {
                wm.addView(view, params)
                overlayView = view
                MainActivity.appendLog(this, "E6: overlay agregado")
                true
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "E6: addView falló\n${MainActivity.stackTrace(t)}")
                fail("E6: addView falló")
                false
            }
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "E6: error\n${MainActivity.stackTrace(t)}")
            fail("E6: error de overlay")
            false
        }
    }

    private fun updateCaptureForCurrentScreen(): Boolean {
        val projection = mediaProjection ?: run {
            fail("E7: proyección no disponible")
            return false
        }

        val handler = frameHandler ?: run {
            fail("E7: hilo no disponible")
            return false
        }

        return try {
            val screen = getScreenSize()
            val newWidth = minOf(MAX_CAPTURE_WIDTH, screen.first)
            val newHeight = (
                screen.second.toFloat() / screen.first.coerceAtLeast(1) * newWidth
                ).toInt().coerceAtLeast(1)

            if (
                virtualDisplay != null &&
                newWidth == captureWidth &&
                newHeight == captureHeight
            ) {
                return true
            }

            val newReader = ImageReader.newInstance(
                newWidth,
                newHeight,
                PixelFormat.RGBA_8888,
                2
            )

            newReader.setOnImageAvailableListener({ source ->
                processFrame(source)
            }, handler)

            val previousReader = imageReader
            val previousDisplay = virtualDisplay

            if (previousDisplay == null) {
                val display = try {
                    projection.createVirtualDisplay(
                        "AimAssistCapture",
                        newWidth,
                        newHeight,
                        resources.displayMetrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        newReader.surface,
                        null,
                        handler
                    )
                } catch (t: Throwable) {
                    MainActivity.appendLog(
                        this,
                        "E7: createVirtualDisplay falló\n${MainActivity.stackTrace(t)}"
                    )
                    null
                }

                if (display == null) {
                    try {
                        newReader.close()
                    } catch (_: Throwable) {
                    }
                    fail("E7: display virtual falló")
                    return false
                }

                virtualDisplay = display
                imageReader = newReader
            } else {
                val resized = try {
                    previousDisplay.resize(
                        newWidth,
                        newHeight,
                        resources.displayMetrics.densityDpi
                    )
                    previousDisplay.setSurface(newReader.surface)
                    true
                } catch (t: Throwable) {
                    MainActivity.appendLog(
                        this,
                        "Resize de display virtual falló\n${MainActivity.stackTrace(t)}"
                    )
                    false
                }

                if (resized) {
                    imageReader = newReader
                    try {
                        previousReader?.close()
                    } catch (_: Throwable) {
                    }
                } else {
                    try {
                        previousDisplay.release()
                    } catch (_: Throwable) {
                    }
                    virtualDisplay = null

                    try {
                        previousReader?.close()
                    } catch (_: Throwable) {
                    }

                    val recreatedDisplay = try {
                        projection.createVirtualDisplay(
                            "AimAssistCapture",
                            newWidth,
                            newHeight,
                            resources.displayMetrics.densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            newReader.surface,
                            null,
                            handler
                        )
                    } catch (t: Throwable) {
                        MainActivity.appendLog(
                            this,
                            "Recrear display virtual falló\n${MainActivity.stackTrace(t)}"
                        )
                        null
                    }

                    if (recreatedDisplay == null) {
                        try {
                            newReader.close()
                        } catch (_: Throwable) {
                        }
                        fail("E7: no se pudo recrear captura")
                        return false
                    }

                    virtualDisplay = recreatedDisplay
                    imageReader = newReader
                }
            }

            captureWidth = newWidth
            captureHeight = newHeight
            overlayView?.captureWidth = newWidth
            overlayView?.captureHeight = newHeight
            overlayView?.postInvalidateOnAnimation()

            MainActivity.appendLog(this, "E7: captura ${newWidth}x$newHeight")
            true
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "E7: error\n${MainActivity.stackTrace(t)}")
            fail("E7: error de captura")
            false
        }
    }

    private fun processFrame(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        } ?: return

        val ownsAnalyzingFlag = analyzing.compareAndSet(false, true)
        if (!ownsAnalyzingFlag) {
            try {
                image.close()
            } catch (_: Throwable) {
            }
            return
        }

        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameTime < FRAME_INTERVAL_MS) return
            lastFrameTime = now

            val plane = image.planes.firstOrNull() ?: return
            val actualWidth = image.width
            val actualHeight = image.height
            val pixelStride = plane.pixelStride
            val paddedWidth = plane.rowStride / pixelStride

            ensureReusableBitmap(paddedWidth, actualHeight)
            ensureReusablePixels(actualWidth, actualHeight)

            val bitmap = reusableBitmap ?: return

            try {
                plane.buffer.rewind()
                bitmap.copyPixelsFromBuffer(plane.buffer)
                bitmap.getPixels(
                    reusablePixels,
                    0,
                    actualWidth,
                    0,
                    0,
                    actualWidth,
                    actualHeight
                )

                val target = Detector.detect(
                    reusablePixels,
                    actualWidth,
                    actualHeight
                )

                overlayView?.target = target

                if (target != null) {
                    steer(target, actualWidth, actualHeight)
                }
            } catch (t: Throwable) {
                MainActivity.appendLog(this, "Frame falló\n${MainActivity.stackTrace(t)}")
            }
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Proceso de frame falló\n${MainActivity.stackTrace(t)}")
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }

            if (ownsAnalyzingFlag) {
                analyzing.set(false)
            }
        }
    }

    private fun ensureReusableBitmap(width: Int, height: Int) {
        if (
            reusableBitmap != null &&
            bitmapWidth == width &&
            bitmapHeight == height
        ) {
            return
        }

        try {
            reusableBitmap?.recycle()
        } catch (_: Throwable) {
        }

        reusableBitmap = android.graphics.Bitmap.createBitmap(
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888
        )
        bitmapWidth = width
        bitmapHeight = height
    }

    private fun ensureReusablePixels(width: Int, height: Int) {
        if (pixelWidth == width && pixelHeight == height && reusablePixels.isNotEmpty()) {
            return
        }

        reusablePixels = IntArray(width * height)
        pixelWidth = width
        pixelHeight = height
    }

    private fun steer(target: Detector.Target, frameWidth: Int, frameHeight: Int) {
        try {
            val accessibility = AimAccessibilityService.instance ?: return

            val normalizedX = target.centerX / frameWidth.toFloat() - 0.5f
            val normalizedY = target.centerY / frameHeight.toFloat() - 0.5f
            val screen = getScreenSize()

            var deltaX = -normalizedX * screen.first * MOVE_GAIN
            var deltaY = -normalizedY * screen.second * MOVE_GAIN

            if (abs(deltaX) < DEAD_ZONE) deltaX = 0f
            if (abs(deltaY) < DEAD_ZONE) deltaY = 0f
            if (deltaX == 0f && deltaY == 0f) return

            accessibility.drag(
                deltaX.coerceIn(-MAX_MOVE, MAX_MOVE),
                deltaY.coerceIn(-MAX_MOVE, MAX_MOVE)
            )
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "Steer falló\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        return try {
            val wm = windowManager ?: getSystemService(WindowManager::class.java)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics().also {
                    wm.defaultDisplay.getRealMetrics(it)
                }
                Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
            }
        } catch (_: Throwable) {
            Pair(1, 1)
        }
    }

    private fun installDisplayListener() {
        try {
            val manager = getSystemService(DisplayManager::class.java) ?: return
            displayManager = manager

            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}

                override fun onDisplayRemoved(displayId: Int) {}

                override fun onDisplayChanged(displayId: Int) {
                    serviceHandler.post {
                        try {
                            if (mediaProjection != null && overlayView != null) {
                                updateCaptureForCurrentScreen()
                            }
                        } catch (t: Throwable) {
                            MainActivity.appendLog(
                                this@OverlayService,
                                "Cambio de pantalla falló\n${MainActivity.stackTrace(t)}"
                            )
                        }
                    }
                }
            }

            displayListener = listener
            manager.registerDisplayListener(listener, serviceHandler)
        } catch (t: Throwable) {
            MainActivity.appendLog(this, "DisplayListener falló\n${MainActivity.stackTrace(t)}")
        }
    }

    private fun releaseCapture() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null

        try {
            reusableBitmap?.recycle()
        } catch (_: Throwable) {
        }
        reusableBitmap = null
        reusablePixels = IntArray(0)
        bitmapWidth = 0
        bitmapHeight = 0
        pixelWidth = 0
        pixelHeight = 0
    }

    private fun fail(message: String) {
        MainActivity.appendLog(this, message)
        serviceHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        stopSelf()
    }

    override fun onDestroy() {
        try {
            displayListener?.let { listener ->
                displayManager?.unregisterDisplayListener(listener)
            }
        } catch (_: Throwable) {
        }

        releaseCapture()

        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null

        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (_: Throwable) {
        }
        overlayView = null

        try {
            frameThread?.quitSafely()
        } catch (_: Throwable) {
        }

        frameThread = null
        frameHandler = null
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {

    companion object {
        private const val FILE_NAME = "aimcrash.txt"

        @Volatile
        private var logUri: Uri? = null

        private val logLock = Any()

        fun stackTrace(error: Throwable): String {
            return try {
                StringWriter().use { stringWriter ->
                    PrintWriter(stringWriter).use { printWriter ->
                        error.printStackTrace(printWriter)
                    }
                    stringWriter.toString()
                }
            } catch (_: Throwable) {
                error.toString()
            }
        }

        fun appendLog(context: Context, text: String) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

            try {
                synchronized(logLock) {
                    val resolver = context.applicationContext.contentResolver
                    var uri = logUri

                    if (uri == null) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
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
                            logUri = uri
                            resolver.update(
                                uri,
                                ContentValues().apply {
                                    put(MediaStore.Downloads.IS_PENDING, 0)
                                },
                                null,
                                null
                            )
                        }
                    }

                    uri?.let { targetUri ->
                        resolver.openOutputStream(targetUri, "wa")
                            ?.bufferedWriter()
                            ?.use { writer ->
                                val date = SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss.SSS",
                                    Locale.US
                                ).format(Date())

                                writer.append("[$date] ")
                                writer.appendLine(text)
                            }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        fun installGlobalCrashHandler(context: Context) {
            val appContext = context.applicationContext

            Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
                appendLog(
                    appContext,
                    "CRASH GLOBAL\n${stackTrace(throwable)}"
                )

                try {
                    android.os.Process.killProcess(android.os.Process.myPid())
                } catch (_: Throwable) {
                }

                exitProcess(10)
            }
        }
    }

    private lateinit var projectionManager: MediaProjectionManager

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            if (result.resultCode != RESULT_OK || result.data == null) {
                showToast("Captura cancelada")
                appendLog(this, "Captura cancelada por el usuario")
                return@registerForActivityResult
            }

            if (!Settings.canDrawOverlays(this)) {
                showToast("Falta permiso de superposición")
                appendLog(this, "Activity: falta permiso de superposición")
                return@registerForActivityResult
            }

            if (AimAccessibilityService.instance == null) {
                showToast("Activá Accesibilidad primero")
                appendLog(this, "Activity: accesibilidad no conectada")
                return@registerForActivityResult
            }

            val serviceIntent = Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }

            try {
                startForegroundService(serviceIntent)
                appendLog(this, "Activity: foreground service solicitado")
            } catch (t: Throwable) {
                appendLog(this, "Activity: startForegroundService falló\n${stackTrace(t)}")
                showToast("No se pudo iniciar el servicio")
            }
        } catch (t: Throwable) {
            appendLog(this, "Activity: resultado de captura falló\n${stackTrace(t)}")
            showToast("Error de captura")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installGlobalCrashHandler(applicationContext)
        appendLog(this, "Activity creada")

        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (t: Throwable) {
            appendLog(this, "KEEP_SCREEN_ON falló\n${stackTrace(t)}")
        }

        projectionManager = try {
            getSystemService(MediaProjectionManager::class.java)
        } catch (t: Throwable) {
            appendLog(this, "MediaProjectionManager falló\n${stackTrace(t)}")
            throw t
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (t: Throwable) {
                appendLog(this, "Permiso notificación falló\n${stackTrace(t)}")
            }
        }

        setContentView(createContent())
    }

    private fun createContent(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)

            addView(TextView(this@MainActivity).apply {
                text = "Aim Assist\n\n1. Concedé Superposición.\n2. Activá Accesibilidad.\n3. Tocá Iniciar."
                textSize = 17f
            })

            addView(Button(this@MainActivity).apply {
                text = "1. Superposición"
                setOnClickListener {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (t: Throwable) {
                        appendLog(this@MainActivity, "Overlay settings falló\n${stackTrace(t)}")
                        showToast("No se pudo abrir Superposición")
                    }
                }
            })

            addView(Button(this@MainActivity).apply {
                text = "2. Accesibilidad"
                setOnClickListener {
                    try {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (t: Throwable) {
                        appendLog(this@MainActivity, "Accessibility settings falló\n${stackTrace(t)}")
                        showToast("No se pudo abrir Accesibilidad")
                    }
                }
            })

            addView(Button(this@MainActivity).apply {
                text = "3. Iniciar"
                setOnClickListener {
                    startCapture()
                }
            })

            addView(Button(this@MainActivity).apply {
                text = "Detener"
                setOnClickListener {
                    try {
                        stopService(Intent(this@MainActivity, OverlayService::class.java))
                        showToast("Servicio detenido")
                    } catch (t: Throwable) {
                        appendLog(this@MainActivity, "Stop service falló\n${stackTrace(t)}")
                    }
                }
            })
        }
    }

    private fun startCapture() {
        try {
            if (!Settings.canDrawOverlays(this)) {
                showToast("Concedé permiso de superposición")
                return
            }

            if (AimAccessibilityService.instance == null) {
                showToast("Activá el servicio de accesibilidad")
                return
            }

            projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            appendLog(this, "Inicio de captura falló\n${stackTrace(t)}")
            showToast("No se pudo pedir captura")
        }
    }

    private fun showToast(message: String) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }
}
