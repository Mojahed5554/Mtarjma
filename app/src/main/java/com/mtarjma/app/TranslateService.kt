package com.mtarjma.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Why an accessibility service: its overlay window is trusted (touches pass through at full opacity, so you can
 * scroll the page under the translation) and takeScreenshotOfWindow captures the app WITHOUT our own overlay,
 * so we can keep watching the page while the translation is displayed.
 */
class TranslateService : AccessibilityService() {

    private class Shot(val bmp: Bitmap, val bounds: Rect)

    private lateinit var wm: WindowManager
    private lateinit var patches: PatchView
    private lateinit var dot: DotView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var loop: Job? = null
    private var visible = false
    private var shown: ByteArray? = null
    private var warned = false
    private var gen = 0   // bumped whenever the page changes, so a render that is still running stops drawing stale text

    override fun onServiceConnected() {
        super.onServiceConnected()
        Engine.init(this)
        if (::patches.isInitialized) return
        wm = getSystemService(WindowManager::class.java)
        patches = PatchView(this)
        val none = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        wm.addView(patches, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, none))
        addDot()
    }

    private fun params(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addDot() {
        val size = (44 * resources.displayMetrics.density).toInt()
        val sw = resources.displayMetrics.widthPixels
        val left = -(size * 0.28f).toInt()
        val right = sw - (size * 0.72f).toInt()
        val slop = ViewConfiguration.get(this).scaledTouchSlop * 2.5f   // a normal finger tap always counts as a tap
        dot = DotView(this)
        val lp = params(size, size, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).apply { x = right; y = 500 }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        dot.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (hypot(dx, dy) > slop) moved = true
                    if (moved) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); wm.updateViewLayout(v, lp) }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggle() else { lp.x = if (e.rawX < sw / 2) left else right; wm.updateViewLayout(v, lp) }
                }
            }
            true
        }
        wm.addView(dot, lp)
    }

    private fun toggle() {
        gen++
        if (loop == null) {
            warned = false
            dot.state = 1
            startLoop()
        } else {
            loop?.cancel(); loop = null
            dot.state = 0
            patches.clear(); visible = false; shown = null
        }
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_SHORT).show()

    // Scrolling or switching apps: reveal the real page at once; the loop translates again when it settles.
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || loop == null || e.packageName == packageName) return
        gen++
        if (visible) { patches.clear(); visible = false }
    }

    override fun onInterrupt() {}

    private fun startLoop() {
        loop = scope.launch {
            var prev: ByteArray? = null
            var force = true
            while (isActive) {
                val shot = shoot()
                if (shot != null) {
                    try {
                        val sig = withContext(Dispatchers.Default) { signature(shot.bmp) }
                        val s = shown
                        if (!(visible && s != null && same(sig, s))) {
                            if (visible) { patches.clear(); visible = false }
                            val p = prev
                            // translate right away on the first tap, afterwards only once the page stopped moving
                            if (force || (p != null && same(sig, p))) {
                                val first = force
                                dot.state = 2
                                try {
                                    val n = render(shot, ++gen)
                                    if (n >= 0) {
                                        shown = sig; force = false
                                        if (first && n == 0) toast(R.string.nothing)
                                    }
                                } finally {
                                    if (loop != null) dot.state = 1
                                }
                            }
                        }
                        prev = sig
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        delay(1500)
                    } finally {
                        shot.bmp.recycle()
                    }
                }
                delay(350)
            }
        }
    }

    private suspend fun shoot(): Shot? = suspendCancellableCoroutine { c ->
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val w = apps.firstOrNull { it.isActive } ?: apps.firstOrNull()
        if (w == null) {
            if (!warned) { warned = true; toast(R.string.err_window) }
            c.resume(null)
            return@suspendCancellableCoroutine
        }
        val bounds = Rect().also { w.getBoundsInScreen(it) }
        takeScreenshotOfWindow(w.id, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                hw?.recycle()
                r.hardwareBuffer.close()
                c.resume(bmp?.let { Shot(it, bounds) })
            }

            override fun onFailure(code: Int) {
                if (!warned && code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    warned = true
                    Toast.makeText(this@TranslateService, getString(R.string.err_shot, code), Toast.LENGTH_LONG).show()
                }
                c.resume(null)
            }
        })
    }

    /**
     * Translates every segment in parallel but draws them in reading order, each one as soon as it is ready, so the
     * top of the page appears first. Returns how many patches were drawn, or -1 if the page changed meanwhile.
     */
    private suspend fun render(shot: Shot, g: Int): Int {
        val text = recognizer.process(InputImage.fromBitmap(shot.bmp, 0)).await()
        val segs = Segments.of(text, shot.bmp.width)
        val hint = Engine.pageLang(segs.joinToString(" ") { it.text })
        val gate = Semaphore(if (Engine.online.value) 6 else 3)
        val sx = shot.bounds.width().toFloat() / shot.bmp.width
        val sy = shot.bounds.height().toFloat() / shot.bmp.height
        var done = 0
        var failed = 0
        coroutineScope {
            val jobs = segs.map { s -> async { runCatching { gate.withPermit { Engine.translate(s.text, hint) } } } }
            for ((i, j) in jobs.withIndex()) {
                val r = j.await()
                if (g != gen) { jobs.forEach { it.cancel() }; done = -1; break }
                if (r.isFailure) failed++
                val t = r.getOrNull() ?: continue
                val p = withContext(Dispatchers.Default) {
                    Painter.build(shot.bmp, segs[i], t, sx, sy, shot.bounds.left.toFloat(), shot.bounds.top.toFloat())
                }
                if (g != gen) { jobs.forEach { it.cancel() }; done = -1; break }
                if (p != null) { patches.add(p); visible = true; done++ }
            }
        }
        if (done >= 0 && segs.isNotEmpty() && failed == segs.size) error("translation unavailable")
        if (done >= 0) visible = true
        return done
    }

    /** Tiny grayscale thumbnail used to tell whether the page changed. */
    private fun signature(b: Bitmap): ByteArray {
        val s = Bitmap.createScaledBitmap(b, 40, 72, true)
        val px = IntArray(40 * 72)
        s.getPixels(px, 0, 40, 0, 0, 40, 72)
        s.recycle()
        return ByteArray(px.size) { i -> ((Color.red(px[i]) * 3 + Color.green(px[i]) * 6 + Color.blue(px[i])) / 10).toByte() }
    }

    private fun same(a: ByteArray, b: ByteArray): Boolean {
        var d = 0L
        for (i in a.indices) d += abs((a[i].toInt() and 255) - (b[i].toInt() and 255))
        return d.toFloat() / a.size < 1.2f
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wm.removeView(patches); wm.removeView(dot) }
        recognizer.close()
        super.onDestroy()
    }
}
