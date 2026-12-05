package dev.omalauncher.wayland

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import androidx.annotation.AnyThread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

data class Layer(
    val surface: Surface,
    val store: PixelStore?,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val scale: Float,
    val inPopup: Boolean,
)

data class SurfaceHit(
    val surface: Surface,
    val x: Float,
    val y: Float,
    val inPopup: Boolean = false,
    val scale: Float = 1f,
)

/** Some Linux apps can't get as small as a phone screen: a minimum size wider than a phone, a big dialog. */
internal fun fitScale(
    w: Int,
    h: Int,
    viewW: Int,
    viewH: Int,
): Float = if (w <= 0 || h <= 0 || viewW <= 0 || viewH <= 0) 1f else minOf(1f, viewW.toFloat() / w, viewH.toFloat() / h)

class WindowRenderer(
    private val server: WaylandServer,
    private val window: XdgToplevel,
    private val translucent: Boolean = false,
) {
    private val rendererId = System.identityHashCode(this)
    private var lastFrame = 0L

    private val released = AtomicBoolean(false)
    private val thread =
        object : HandlerThread("wl-render") {
            override fun run() {
                Log.i(TAG, "thread started renderer=$rendererId thread=$id")
                try {
                    super.run()
                } finally {
                    Log.i(TAG, "thread stopped renderer=$rendererId thread=$id")
                }
            }
        }.apply { start() }
    private val handler = Handler(thread.looper)
    private var choreographer: Choreographer? = null
    private val frameRequested = AtomicBoolean(false)

    private val lock = ReentrantLock()
    private var native = 0L
    private var attachedSurface: android.view.Surface? = null
    private var attachGeneration = 0L
    private var width = 0
    private var height = 0

    @Volatile
    var background = 0xFF1A1B26.toInt()
        set(value) {
            if (value == field) return
            field = value
            redrawAll = true
            requestFrame()
        }

    @Volatile
    var visibleHeight = 0

    private var drawn: List<Layer> = emptyList()

    @Volatile
    private var redrawAll = true
    private val dirty = IntArray(4)

    private var buffers = BufferDamage()
    private val callback = Choreographer.FrameCallback(::frame)

    @Volatile
    var scene: List<Layer> = emptyList()
        private set

    val identity get() = rendererId

    val isReleased get() = released.get()

    val threadAlive get() = thread.isAlive

    fun attach(
        surface: android.view.Surface,
        w: Int,
        h: Int,
    ) {
        val retryGeneration =
            lock.withLock {
                if (released.get()) {
                    Log.e(TAG, "cannot attach released renderer=$rendererId surface=${System.identityHashCode(surface)}")
                    return
                }
                attachGeneration++
                attachedSurface = surface
                width = w
                height = h
                if (native != 0L) {
                    Log.i(TAG, "replacing native window renderer=$rendererId native=$native")
                    Native.windowRelease(native)
                }
                native = 0L
                if (createNativeLocked(surface)) null else attachGeneration
            }
        if (retryGeneration == null) {
            Log.i(TAG, "surface attached renderer=$rendererId surface=${System.identityHashCode(surface)} size=${w}x$h")
            requestFrame()
        } else {
            scheduleAttachRetry(surface, retryGeneration, attempt = 1)
        }
    }

    private fun createNativeLocked(surface: android.view.Surface): Boolean {
        val created = Native.windowCreate(surface, width, height, translucent)
        if (created == 0L) {
            Log.e(
                TAG,
                "native window creation failed renderer=$rendererId surface=${System.identityHashCode(surface)} " +
                    "valid=${surface.isValid} size=${width}x$height",
            )
            return false
        }
        native = created
        buffers = BufferDamage()
        redrawAll = true
        Log.i(TAG, "native window attached renderer=$rendererId native=$created surface=${System.identityHashCode(surface)}")
        return true
    }

    private fun scheduleAttachRetry(
        surface: android.view.Surface,
        generation: Long,
        attempt: Int,
    ) {
        val delay = RETRY_DELAY_MS shl (attempt - 1)
        val posted =
            handler.postDelayed(
                {
                    val result =
                        lock.withLock {
                            if (released.get() || generation != attachGeneration || attachedSurface !== surface || native != 0L) {
                                AttachRetryResult.STALE
                            } else if (createNativeLocked(surface)) {
                                AttachRetryResult.ATTACHED
                            } else {
                                AttachRetryResult.FAILED
                            }
                        }
                    when (result) {
                        AttachRetryResult.ATTACHED -> {
                            Log.i(
                                TAG,
                                "native window recovered renderer=$rendererId surface=${System.identityHashCode(surface)} retries=$attempt",
                            )
                            requestFrame()
                        }
                        AttachRetryResult.FAILED -> {
                            if (attempt < MAX_ATTACH_RETRIES) {
                                scheduleAttachRetry(surface, generation, attempt + 1)
                            } else {
                                Log.e(
                                    TAG,
                                    "native window creation retries exhausted renderer=$rendererId " +
                                        "surface=${System.identityHashCode(surface)} retries=$attempt",
                                )
                            }
                        }
                        AttachRetryResult.STALE -> Unit
                    }
                },
                delay,
            )
        if (!posted) {
            Log.e(TAG, "could not schedule native window retry renderer=$rendererId surface=${System.identityHashCode(surface)}")
        }
    }

    /** SurfaceHolder requires that no frame uses the surface once this returns. */
    fun detach() = lock.withLock { detachLocked() }

    fun release() {
        lock.withLock {
            if (!released.compareAndSet(false, true)) {
                Log.w(TAG, "renderer already released renderer=$rendererId")
                return
            }
            detachLocked()
        }
        val stopped = thread.quitSafely()
        Log.i(TAG, "thread stop requested renderer=$rendererId thread=${thread.id} accepted=$stopped")
    }

    private fun detachLocked() {
        val surface = attachedSurface
        val releasedNative = native
        attachGeneration++
        attachedSurface = null
        if (releasedNative != 0L) Native.windowRelease(releasedNative)
        native = 0L
        Log.i(
            TAG,
            "surface detached renderer=$rendererId native=$releasedNative surface=${surface?.let(System::identityHashCode)}",
        )
    }

    @AnyThread
    fun requestFrame() {
        if (released.get()) {
            Log.e(TAG, "frame requested after renderer release renderer=$rendererId")
            return
        }
        if (!frameRequested.compareAndSet(false, true)) return
        if (!handler.post {
                val c = choreographer ?: Choreographer.getInstance().also { choreographer = it }
                c.postFrameCallback(callback)
            }
        ) {
            frameRequested.set(false)
            Log.e(TAG, "frame request rejected renderer=$rendererId threadAlive=${thread.isAlive}")
        }
    }

    private fun frame(nanos: Long) {
        if (nanos - lastFrame < MIN_INTERVAL) {
            choreographer?.postFrameCallback(callback)
            return
        }
        lastFrame = nanos
        frameRequested.set(false)
        lock.withLock {
            if (native == 0L) return
            val layers = synchronized(server) { buildScene() }
            redrawAll = collectDirty(layers) && !draw(layers)
            drawn = layers
            scene = layers
        }
        synchronized(server) {
            val time = (nanos / 1_000_000).toInt()
            for (l in scene) l.surface.flushFrames(time)
        }
    }

    private fun collectDirty(layers: List<Layer>): Boolean {
        var l = Int.MAX_VALUE
        var t = Int.MAX_VALUE
        var r = Int.MIN_VALUE
        var b = Int.MIN_VALUE
        for (layer in layers) {
            val store = layer.store ?: continue
            val d = synchronized(store) { store.takeDamage() } ?: continue
            val sx = layer.width.toFloat() / store.width
            val sy = layer.height.toFloat() / store.height
            l = minOf(l, layer.x + (d[0] * sx).toInt())
            t = minOf(t, layer.y + (d[1] * sy).toInt())
            r = maxOf(r, layer.x + kotlin.math.ceil(d[2] * sx).toInt())
            b = maxOf(b, layer.y + kotlin.math.ceil(d[3] * sy).toInt())
        }
        if (redrawAll || layers != drawn) {
            l = 0
            t = 0
            r = width
            b = height
        }
        dirty[0] = l.coerceAtLeast(0)
        dirty[1] = t.coerceAtLeast(0)
        dirty[2] = r.coerceAtMost(width)
        dirty[3] = b.coerceAtMost(height)
        return dirty[0] < dirty[2] && dirty[1] < dirty[3]
    }

    private fun draw(layers: List<Layer>): Boolean {
        val buffer = Native.windowBegin(native)
        if (buffer == 0L) return false
        buffers.repaint(buffer, Native.windowCanary(native), dirty, width, height)
        Native.windowClear(native, dirty, background)
        for (layer in layers) {
            val store = layer.store ?: continue
            synchronized(store) {
                if (store.ptr != 0L) Native.windowBlit(native, store.ptr, layer.x, layer.y, layer.width, layer.height, store.opaque)
            }
        }
        buffers.drawn(buffer, Native.windowCanary(native))
        Native.windowEnd(native)
        return true
    }

    private fun buildScene(): List<Layer> {
        val g = window.xdg.effectiveGeometry
        val output = server.output.scale
        val scale = output * fitScale(g.width * output, g.height * output, width, visibleBottom())
        val layers = ArrayList<Layer>()
        addTree(layers, window.surface, -g.x * scale, -g.y * scale, scale, inPopup = false)
        for (popup in server.popups) {
            if (server.toplevelOf(popup.surface) !== window) continue
            val origin = geometryOrigin(popup.xdg, scale) ?: continue
            val pg = popup.xdg.effectiveGeometry
            addTree(layers, popup.surface, origin.first - pg.x * scale, origin.second - pg.y * scale, scale, inPopup = true)
        }
        return layers
    }

    private fun addTree(
        layers: MutableList<Layer>,
        surface: Surface,
        x: Float,
        y: Float,
        scale: Float,
        inPopup: Boolean,
    ) {
        for (sub in surface.children) if (sub.below) addTree(layers, sub.surface, x + sub.x * scale, y + sub.y * scale, scale, inPopup)
        val store = surface.store
        val w = ((store?.width ?: surface.bufferWidth) * scale / surface.bufferScale).roundToInt()
        val h = ((store?.height ?: surface.bufferHeight) * scale / surface.bufferScale).roundToInt()
        layers += Layer(surface, store, x.roundToInt(), y.roundToInt(), w, h, scale, inPopup)
        for (sub in surface.children) if (!sub.below) addTree(layers, sub.surface, x + sub.x * scale, y + sub.y * scale, scale, inPopup)
    }

    private fun geometryOrigin(
        xdg: XdgSurface,
        scale: Float,
        depth: Int = 0,
    ): Pair<Float, Float>? {
        if (xdg.toplevel === window) return 0f to 0f
        val popup = xdg.popup ?: return null
        if (depth >= MAX_NESTING) return null
        val parent = geometryOrigin(popup.parent ?: return null, scale, depth + 1) ?: return null
        val p = popup.position
        val x = (parent.first + p.x * scale).coerceIn(0f, (width - p.width * scale).coerceAtLeast(0f))
        val y = (parent.second + p.y * scale).coerceIn(0f, (visibleBottom() - p.height * scale).coerceAtLeast(0f))
        return x to y
    }

    private fun visibleBottom() = visibleHeight.takeIf { it in 1..height } ?: height

    fun hitTest(
        x: Float,
        y: Float,
    ): SurfaceHit? {
        val layers = scene
        for (l in layers.asReversed()) {
            if (l.store == null || l.surface.destroyed || x < l.x || y < l.y || x >= l.x + l.width || y >= l.y + l.height) continue
            val lx = (x - l.x) / l.scale
            val ly = (y - l.y) / l.scale
            if (!l.surface.takesInput(lx, ly)) continue
            return SurfaceHit(l.surface, lx, ly, l.inPopup, l.scale)
        }
        val base = layers.firstOrNull { it.surface === window.surface } ?: return null
        return SurfaceHit(base.surface, (x - base.x) / base.scale, (y - base.y) / base.scale, scale = base.scale)
    }

    val hasPopups get() = scene.any { it.inPopup }

    private enum class AttachRetryResult {
        ATTACHED,
        FAILED,
        STALE,
    }

    private companion object {
        const val TAG = "wl-renderer"
        const val MAX_ATTACH_RETRIES = 5
        const val RETRY_DELAY_MS = 100L

        /** Linux apps draw in software under proot: following a 120 Hz screen took twice the CPU and battery. */
        const val MIN_INTERVAL = 1_000_000_000L / 60 * 3 / 4
    }
}
