package com.mtarjma.app

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.TypedValue
import android.view.*
import android.widget.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var w = 0
    private var h = 0
    private var dpi = 0

    private var bubble: View? = null
    private var resultView: View? = null
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        teardown()
        goForeground()
        setupProjection(intent.getIntExtra(EXTRA_CODE, 0), data)
        showBubble()
        return START_NOT_STICKY
    }

    // ---------- setup ----------

    private fun goForeground() {
        val ch = "mtarjma"
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(ch, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, ch)
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_text))
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_bubble), getString(R.string.stop), stop).build())
            .setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun setupProjection(code: Int, data: Intent) {
        val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        // Required on Android 14+: register the callback before creating the display.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        val b = wm.currentWindowMetrics.bounds
        w = b.width(); h = b.height(); dpi = resources.configuration.densityDpi
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = p.createVirtualDisplay(
            "mtarjma", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        )
        projection = p
    }

    /** Handles rotation: the same display is resized (a new one cannot be created on Android 14+). */
    private fun ensureSize() {
        val b = wm.currentWindowMetrics.bounds
        if (b.width() == w && b.height() == h) return
        w = b.width(); h = b.height()
        val old = reader
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display?.resize(w, h, dpi)
        display?.surface = reader!!.surface
        old?.close()
    }

    // ---------- floating bubble ----------

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val size = (56 * resources.displayMetrics.density).toInt()
        val v = ImageView(this).apply { setImageResource(R.drawable.ic_bubble); alpha = 0.92f }
        val lp = overlayParams(size, size).apply { x = 24; y = 400 }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); wm.updateViewLayout(v, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) onTap()
            }
            true
        }
        wm.addView(v, lp)
        bubble = v
    }

    // ---------- capture -> OCR -> translate -> overlay ----------

    private fun onTap() {
        if (busy) return
        busy = true
        ensureSize()
        bubble?.visibility = View.INVISIBLE            // keep the bubble out of the screenshot
        handler.postDelayed({ capture(0) }, 250)
    }

    private fun capture(tries: Int) {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            if (tries < 8) handler.postDelayed({ capture(tries + 1) }, 120) else { toast(R.string.error); restore() }
            return
        }
        val bmp = img.toBitmap()
        img.close()
        toast(R.string.working)
        scope.launch {
            var shown = false
            try {
                val text = recognizer.process(InputImage.fromBitmap(bmp, 0)).await()
                val items = text.textBlocks
                    .filter { it.boundingBox != null }
                    .map { b -> async { Engine.translate(b.text)?.let { b.boundingBox!! to it } } }
                    .awaitAll().filterNotNull()
                if (items.isEmpty()) toast(R.string.nothing) else { showResult(items); shown = true }
            } catch (e: Exception) {
                toast(R.string.error)
            } finally {
                bmp.recycle()
                if (!shown) restore()
            }
        }
    }

    private fun Image.toBitmap(): Bitmap {
        val p = planes[0]
        val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(p.buffer)
        return Bitmap.createBitmap(full, 0, 0, width, height)
    }

    private fun showResult(items: List<Pair<Rect, String>>) {
        val d = resources.displayMetrics.density
        val pad = (3 * d).toInt()
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x40000000)
            setOnClickListener { hideResult() }          // tap anywhere to dismiss
        }
        items.forEach { (r, s) ->
            val tv = TextView(this).apply {
                text = s
                setTextColor(Color.WHITE)
                setBackgroundColor(0xF2141420.toInt())
                setPadding(pad, pad, pad, pad)
                textDirection = View.TEXT_DIRECTION_ANY_RTL
                setAutoSizeTextTypeUniformWithConfiguration(8, 20, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            root.addView(tv, FrameLayout.LayoutParams(r.width(), r.height()).apply {
                leftMargin = r.left; topMargin = r.top
            })
        }
        wm.addView(root, overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT))
        resultView = root
    }

    private fun hideResult() {
        resultView?.let { runCatching { wm.removeView(it) } }
        resultView = null
        restore()
    }

    private fun restore() { bubble?.visibility = View.VISIBLE; busy = false }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_SHORT).show()

    // ---------- cleanup ----------

    private fun teardown() {
        handler.removeCallbacksAndMessages(null)
        resultView?.let { runCatching { wm.removeView(it) } }; resultView = null
        bubble?.let { runCatching { wm.removeView(it) } }; bubble = null
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.let { p -> projection = null; p.stop() }
        busy = false
    }

    override fun onDestroy() {
        teardown()
        scope.cancel()
        recognizer.close()
        Engine.close()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.mtarjma.app.STOP"
    }
}
