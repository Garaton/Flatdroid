package com.garathon.flatdroid.viewer

import android.net.Uri
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceView
import android.view.View
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.garathon.flatdroid.settings.Resolution
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.util.debug.DebugMeter
import com.garathon.flatdroid.viewer.frames.FrameDrawer
import com.garathon.flatdroid.viewer.input.FieldSync
import com.garathon.flatdroid.viewer.input.KeyInput
import com.garathon.flatdroid.viewer.input.Keysyms
import com.garathon.flatdroid.viewer.input.MAX_TYPED
import com.garathon.flatdroid.viewer.input.PointerOutput
import com.garathon.flatdroid.viewer.input.TextBridge
import com.garathon.flatdroid.viewer.input.TextField
import com.garathon.flatdroid.viewer.input.ScrollMeter
import com.garathon.flatdroid.viewer.input.ScrollSpeed
import com.garathon.flatdroid.viewer.input.TouchGestures
import com.garathon.flatdroid.viewer.input.ViewerKeys
import com.garathon.flatdroid.viewer.protocol.Rfb
import com.garathon.flatdroid.viewer.protocol.Display
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import com.garathon.flatdroid.settings.LiveSettings

/**
 * The session's screen: the framebuffer ([FrameDrawer]) drawn fitted to the view (black bars around it), with
 * pinch to zoom and two-finger pan (let go at speed, it goes on). While the keyboard or the extra
 * keys are up, the frame can also be zoomed out and moved above them; it goes back when they close.
 * One finger drives the pointer through [TouchGestures]; a mouse drives it directly (Android draws
 * its pointer; the server draws none, see [Rfb.ENCODINGS]).
 */
@SuppressLint("ViewConstructor")
class ViewerView(context: Context, private val connection: ViewerConnection) : View(context), ViewerSink, PointerOutput {
    var onClosed: ((String?) -> Unit)? = null
    /** Key presses, with the extra keys row's latched Ctrl and Alt. */
    val keys = ViewerKeys(
        { down, keysym ->
            if (down) keyToApp(keysym)
            connection.key(down, keysym)
        },
        { down, keysym ->
            if (down) keyToApp(keysym)
            connection.typed(down, keysym)
        },
    )
    /** Keysyms sent for keys held down, by key code: the release sends the same one. */
    private val heldKeys = HashMap<Int, Int>()
    /** Modifiers pressed for a key whose event only said they were on, by key code: released with it. */
    private val addedModifiers = HashMap<Int, List<Int>>()
    var onClipboard: ((String) -> Unit)? = null
    var onClipboardRequested: (() -> String?)? = null
    var onImageCopied: ((Uri?) -> Unit)? = null
    var onImageRequested: (() -> Uri?)? = null
    var onBeforePaste: (() -> Unit)? = null
    /** A keyboard committed more text than is typed as keys ([MAX_TYPED]). */
    var onLongText: ((String) -> Unit)? = null
    /** Three fingers tapped (the soft keyboard opens or closes). */
    var onThreeFingerTap: (() -> Unit)? = null

    /** The framebuffer's size as drawn; 0 before the first frame. */
    private var frameWidth = 0
    private var frameHeight = 0
    /** How frames reach the screen, from the connection; null before the first frame. */
    private var frames: FrameDrawer? = null
    /** A surface behind this view that frames can go to straight (see [FrameDrawer.useSurface]); null while there is none. */
    private var surface: SurfaceView? = null
    /** [frames] go to [surface]: this view draws nothing. */
    private var onSurface = false
    private val destination = RectF()
    /** The part of the framebuffer on screen, in its pixels (from [visiblePart]). */
    private val visible = Rect()
    private val visibleRect = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val placement = Matrix()
    private val inverse = Matrix()
    private val point = FloatArray(2)

    /** The screen is this share of the view's size and follows it ([Resolution]); null for a fixed size. */
    var followPercent: Int? = null
    /**
     * With [followPercent], the screen follows only the part of the view above the keyboard and the
     * extra keys (a terminal app, used through the keyboard): it gets smaller instead of being panned,
     * once the keyboard is in place, and stays at the top meanwhile.
     */
    var fitAboveCover = false
    /** The size last asked of the server, so a refused one isn't asked again. */
    private var requestedSize: Pair<Int, Int>? = null
    /** The server's size changes so far, and their count when [requestedSize] was asked. */
    private var sizeChanges = 0
    private var sizeChangesAtRequest = 0
    /** Times [requestedSize] was asked. */
    private var requestTries = 0
    /**
     * Asks the server for the screen size that fits the view, once it has settled (rotation, first
     * frame, a size the server chose). The same size is asked again only when the server's size
     * changed since the last ask and settled elsewhere: a request can be undone by one still under
     * way (the session's own start-up size, or an ask from before a turn of the phone).
     */
    private val resizeCheck = Runnable {
        val percent = followPercent ?: return@Runnable
        if (frameWidth == 0 || width == 0 || height == 0) return@Runnable
        val wanted = Resolution.entries.first { it.percent == percent }.scaled(width, if (fitAboveCover) height - covered else height)
        if (wanted == frameWidth to frameHeight) return@Runnable
        if (wanted == requestedSize) {
            if (sizeChanges == sizeChangesAtRequest || requestTries >= RESIZE_TRIES) return@Runnable
            requestTries++
        } else {
            requestTries = 1
        }
        requestedSize = wanted
        sizeChangesAtRequest = sizeChanges
        connection.resize(wanted.first, wanted.second)
    }

    /** Pixels at the bottom of the view under the keyboard and the extra keys now: the frame can be moved above them. */
    private var coverHeight = 0
    /**
     * The same, as far as asking and copying go: what lies there isn't asked for or copied until
     * uncovered. Follows [coverHeight] once it has settled, as the keyboard slides in over several frames.
     */
    private var covered = 0
    private val coverSettled = Runnable {
        covered = coverHeight
        reportVisible()
        if (fitAboveCover) {
            removeCallbacks(resizeCheck)
            postDelayed(resizeCheck, RESIZE_DELAY_MS)
        }
    }

    /** How the frame lay before the keyboard came up. */
    private class Placement(val zoom: Float, val x: Float, val y: Float, val moved: Boolean)
    private var beforeCover: Placement? = null
    private var placing: ValueAnimator? = null

    /** The user panned or zoomed: while the keyboard is up, the frame no longer goes back when it closes. */
    private fun userPlaced() {
        if (coverHeight > 0) beforeCover = null
    }

    /**
     * The keyboard and the extra keys cover [px] at the bottom of the view. The moment they start
     * closing all of the view counts again; once closed, the frame goes back to how it lay, unless
     * the user moved or zoomed it meanwhile ([userPlaced]): then it stays where they put it.
     */
    fun setCovered(px: Int) {
        val value = px.coerceAtLeast(0)
        if (value == coverHeight) return
        val closing = value < coverHeight
        if (coverHeight == 0) beforeCover = Placement(zoom, offsetX, offsetY, moved)
        coverHeight = value
        removeCallbacks(coverSettled)
        postDelayed(coverSettled, COVER_SETTLE_MS)
        if (closing && covered > 0) {
            covered = 0
            reportVisible()
            copyHidden()
        }
        zoom = zoom.coerceAtLeast(minZoom())
        layoutFrame()
        if (value == 0) {
            beforeCover?.let(::placeBack)
            beforeCover = null
        }
    }

    /** Moves the frame back to [to], smoothly (at once with reduce motion). */
    private fun placeBack(to: Placement) {
        if (zoom == to.zoom && offsetX == to.x && offsetY == to.y) return
        if (LiveSettings.user.value?.reduceMotion == true) {
            moved = to.moved
            zoom = to.zoom
            offsetX = to.x
            offsetY = to.y
            layoutFrame()
            return reportVisible()
        }
        val fromZoom = zoom
        val fromX = offsetX
        val fromY = offsetY
        moved = to.moved
        placing = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PLACE_BACK_MS
            addUpdateListener {
                val t = it.animatedFraction
                zoom = fromZoom + (to.zoom - fromZoom) * t
                offsetX = fromX + (to.x - fromX) * t
                offsetY = fromY + (to.y - fromY) * t
                layoutFrame()
                if (t == 1f) reportVisible()
            }
            start()
        }
    }

    private fun stopPlacing() {
        placing?.cancel()
        placing = null
    }

    /** Two fingers moved the frame: no longer kept centred in the black bars ([layoutFrame]). */
    private var moved = false

    /** Zoom relative to fitting the view; 1 = fitted. */
    private var zoom = 1f
    /** The framebuffer's top-left corner on the view. */
    private var offsetX = 0f
    private var offsetY = 0f

    private val copyMeter = DebugMeter("Viewer", "frames", listOf("scroll", "copy"))

    private val config = ViewConfiguration.get(context)
    private val gestures = TouchGestures(this, config.scaledTouchSlop.toFloat(), ViewerConnection.WHEEL_NOTCH)

    /** The connection's client, from the last frame: a scroll measurement reads its framebuffer. */
    private var client: Display? = null
    /**
     * While an app's scroll speed down or across is still being learnt
     * ([ViewerConnection.measuringScroll]), a drag is measured that way ([Measure]). The drag
     * itself is never held back for it, and frames in between aren't read.
     */
    private val measureDown = Measure(across = false)
    private val measureAcross = Measure(across = true)
    /** When the last frame came, while measuring. */
    private var lastFrameAt = 0L
    private val measured = Runnable {
        measureDown.finish()
        measureAcross.finish()
    }
    private val hold = Runnable { gestures.holdRecognised() }

    /** A drag let go with speed goes on, slowing down as Android's lists do. */
    private var velocity: VelocityTracker? = null
    private val flinger = OverScroller(context)
    private var flingFromX = 0f
    private var flingFromY = 0f
    private val flingStep = object : Runnable {
        override fun run() {
            if (!flinger.computeScrollOffset()) return
            gestures.flingTo(flingFromX + flinger.currX, flingFromY + flinger.currY)
            if (!flinger.isFinished) postOnAnimation(this) else endStepScroll()
        }
    }
    /** Two fingers let go at speed: the frame goes on moving, slowing down. */
    private val panFlinger = OverScroller(context)
    private var panFlungX = 0
    private var panFlungY = 0
    private val panFlingStep = object : Runnable {
        override fun run() {
            if (!panFlinger.computeScrollOffset()) return reportVisible()
            val dx = panFlinger.currX - panFlungX
            val dy = panFlinger.currY - panFlungY
            panFlungX = panFlinger.currX
            panFlungY = panFlinger.currY
            val x = offsetX
            val y = offsetY
            offsetX += dx
            offsetY += dy
            layoutFrame()
            // Against the edges: nothing left to move.
            val stuck = (dx != 0 || dy != 0) && offsetX == x && offsetY == y
            when {
                stuck -> stopPanFling()
                panFlinger.isFinished -> reportVisible()
                else -> postOnAnimation(this)
            }
        }
    }
    private var mouseButtons = 0
    private var wheelUp = 0f
    private var wheelRight = 0f
    private var pinching = false

    /** A three-finger tap may be under way: three fingers down, none moved, not too long ago. */
    private var threeFingerTap = false
    private var threeFingerTime = 0L
    private val fingerStarts = FloatArray(6)

    /** Two or more fingers are down: they pan (by their midpoint) and pinch, never the pointer. */
    private var twoFingers = false
    private var panX = 0f
    private var panY = 0f

    // Pans first ([pan]), so the scaling is around where the fingers are now.
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinching = true
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val old = scale()
            userPlaced()
            zoom = (zoom * detector.scaleFactor).coerceIn(minZoom(), MAX_ZOOM)
            val ratio = scale() / old
            // The point under the fingers stays under them.
            offsetX = detector.focusX - (detector.focusX - offsetX) * ratio
            offsetY = detector.focusY - (detector.focusY - offsetY) * ratio
            layoutFrame()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            pinching = false
            reportVisible()
        }
    }).apply {
        // Only a pinch zooms: a double tap and drag is the app's (a selection by words).
        isQuickScaleEnabled = false
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    // ---- Frames

    override fun frame(client: Display, frames: FrameDrawer) {
        this.client = client
        if (frames !== this.frames) {
            this.frames?.useSurface(null)
            this.frames = frames
            useSurface()
        }
        copyMeter.start()
        var copied: Boolean
        synchronized(client.frameLock) {
            val fb = client.framebuffer
            if (measureDown.measuring || measureAcross.measuring) lastFrameAt = SystemClock.uptimeMillis()
            copyMeter.step(0)
            if (fb.width != frameWidth || fb.height != frameHeight) {
                moved = false
                beforeCover = null
                frameWidth = fb.width
                frameHeight = fb.height
                layoutFrame()
                reportVisible()
                // The server's first frame says whether it can be resized: check once it is here,
                // and after any change of size, once it settles (a resize passes through others).
                sizeChanges++
                removeCallbacks(resizeCheck)
                postDelayed(resizeCheck, RESIZE_DELAY_MS)
            }
            visiblePart()
            copied = frames.frame(fb, visible)
            if (copied && onSurface) showFrame()
        }
        copyMeter.step(1)
        copyMeter.round()
        if (copied && !onSurface) invalidate()
    }

    /** A surface behind this view is ready for frames, or gone (null). Main thread. */
    fun surfaceChanged(surface: SurfaceView?) {
        if (surface === this.surface) return
        frames?.useSurface(null)
        this.surface = surface
        useSurface()
    }

    private fun useSurface() {
        val frames = frames ?: return
        val client = client ?: return
        synchronized(client.frameLock) {
            onSurface = frames.useSurface(surface)
            if (onSurface) showFrame()
        }
        setBackgroundColor(if (onSurface) Color.TRANSPARENT else Color.BLACK)
        if (!onSurface) invalidate()
    }

    /** Places the frame on the surface as [matrix] says. Under [Display.frameLock]. */
    private fun showFrame() {
        if (frameWidth == 0) return
        destination.set(0f, 0f, frameWidth.toFloat(), frameHeight.toFloat())
        matrix.mapRect(destination)
        frames?.show(destination)
    }

    /**
     * A drag's scroll one way ([across] or down), measured: the frame before its first notch that
     * way against the frame once the content has settled, [SCROLL_SETTLE_MS] after the last notch
     * ([ScrollMeter], of rows down, of columns across).
     */
    private inner class Measure(private val across: Boolean) {
        var measuring = false
            private set
        private var notches = 0
        private var lastNotchAt = 0L
        private var lines = 0
        private var before = IntArray(0)
        private var after = IntArray(0)

        /** [count] notches sent this way (signed): the first starts measuring, from the frame as it is now. */
        fun sent(count: Int) {
            if (count == 0 || !(measuring || connection.measuringScroll(across))) return
            if (!measuring) start()
            if (!measuring) return
            notches += count
            lastNotchAt = SystemClock.uptimeMillis()
            removeCallbacks(measured)
            postDelayed(measured, SCROLL_SETTLE_MS)
        }

        private fun start() {
            val client = client ?: return
            synchronized(client.frameLock) {
                val fb = client.framebuffer
                if (fb.width != frameWidth || fb.height != frameHeight) return
                val count = if (across) fb.width else fb.height
                if (before.size != count * ScrollMeter.BANDS) {
                    before = IntArray(count * ScrollMeter.BANDS)
                    after = IntArray(count * ScrollMeter.BANDS)
                }
                if (frames?.profile(fb, before, across) != true) return
                lines = count
            }
            notches = 0
            if (!measureDown.measuring && !measureAcross.measuring) lastFrameAt = SystemClock.uptimeMillis()
            measuring = true
        }

        /**
         * The content has settled after a measured drag: how far it moved over the notches sent
         * adjusts the app's speed. A drag that couldn't scroll (the end of the page, nothing
         * scrollable there, a blank page), or scrolled further than a frame can show, teaches nothing.
         */
        fun finish() {
            if (!measuring) return
            val client = client ?: return
            val read = synchronized(client.frameLock) {
                val fb = client.framebuffer
                if ((if (across) fb.width else fb.height) != lines || fb.width != frameWidth || fb.height != frameHeight) null else frames?.profile(fb, after, across)
            }
            if (read == false) return run { postDelayed(measured, PROFILE_RETRY_MS) } // an update is being read
            measuring = false
            val count = abs(notches)
            val way = if (across) "across" else "down"
            val skipped = when {
                read == null -> "the frame was resized"
                count < ScrollMeter.MIN_NOTCHES -> null
                // Notches went on after the frames had stopped: the content had reached its end.
                lastNotchAt - lastFrameAt > EDGE_MS -> "the content stopped before the notches"
                !ScrollMeter.changed(before, after, lines) -> "nothing moved"
                ScrollMeter.blank(before, after, lines) -> "nothing to follow (a blank page)"
                else -> ""
            }
            if (skipped != "") return run { skipped?.let { DebugLog.i { "Viewer: scroll $way not measured: $it" } } }
            val typical = connection.typicalUnit
            val min = ceil(count * typical / ScrollSpeed.PLAUSIBLE).toInt()
            val max = floor(count * typical * ScrollSpeed.PLAUSIBLE).toInt()
            // The content may have moved further than a frame can line up: a match would be a wrong one.
            if (max > lines * ScrollMeter.MAX_MOVE) return DebugLog.i { "Viewer: scroll $way not measured: may have moved too far to compare" }
            val t0 = System.nanoTime()
            val moved = ScrollMeter.shift(before, after, lines, notches > 0, min, max)
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            val unit = moved?.let { abs(it).toFloat() / count }
            val result = connection.scrollMeasured(across, unit)
            DebugLog.i { "Viewer: scroll $way of $count units measured ${unit?.let { "%.1f px a unit".format(java.util.Locale.ROOT, it) } ?: "nothing recognisable"} in $tookMs ms: $result" }
            setScrollSteps()
        }
    }

    /** The finger travel per scroll unit, down and across, at the current zoom: the content follows the finger. */
    private fun setScrollSteps() {
        gestures.scrollStep = connection.scrollUnit(across = false) * scale()
        gestures.scrollStepAcross = connection.scrollUnit(across = true) * scale()
    }

    /** The part of the framebuffer on screen now, above the keyboard and the extra keys, into [visible]. */
    private fun visiblePart() {
        visibleRect.set(0f, 0f, width.toFloat(), (height - covered).coerceAtLeast(1).toFloat())
        inverse.mapRect(visibleRect)
        visible.set(
            visibleRect.left.toInt().coerceIn(0, frameWidth), visibleRect.top.toInt().coerceIn(0, frameHeight),
            (visibleRect.right.toInt() + 1).coerceIn(0, frameWidth), (visibleRect.bottom.toInt() + 1).coerceIn(0, frameHeight),
        )
    }

    /** Catches up what changed out of sight and is in sight now (the keyboard closed, the view zoomed out or moved). */
    private fun copyHidden() {
        val frames = frames ?: return
        if (!frames.hasHidden) return
        val client = client ?: return
        visiblePart()
        val copied = synchronized(client.frameLock) { frames.reveal(client.framebuffer, visible) }
        if (copied) invalidate()
    }

    override fun clipboard(text: String) {
        onClipboard?.invoke(text)
    }

    override fun clipboardText(): String? = onClipboardRequested?.invoke()

    override fun clipboardImage(uri: Uri?) {
        onImageCopied?.invoke(uri)
    }

    override fun clipboardImageUri(): Uri? = onImageRequested?.invoke()

    override fun beforePaste() {
        onBeforePaste?.invoke()
    }

    override fun zoomTo(zoom: Float) {
        if (frameWidth == 0) return
        this.zoom = zoom.coerceIn(1f, MAX_ZOOM)
        offsetX = width / 2f - frameWidth * scale() / 2
        offsetY = height / 2f - frameHeight * scale() / 2
        layoutFrame()
        reportVisible()
    }

    override fun closed(error: String?) {
        onClosed?.invoke(error)
    }

    override fun onDraw(canvas: Canvas) {
        if (onSurface) return
        val frames = frames ?: return
        // Compose doesn't clip an embedded view: a zoomed or panned frame would cover the bar above.
        canvas.clipRect(0, 0, width, height)
        // Unscaled: no filtering needed.
        paint.isFilterBitmap = scale() != 1f
        frames.draw(canvas, matrix, paint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Keys go to the focused view: this one, not the bar's buttons (focus asked for before
        // the view is attached is lost).
        post { requestFocus() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        moved = false
        beforeCover = null
        layoutFrame()
        reportVisible()
        // Turning the phone changes the size in steps: resize once it settles.
        removeCallbacks(resizeCheck)
        postDelayed(resizeCheck, RESIZE_DELAY_MS)
    }

    private fun fitScale(): Float {
        if (frameWidth == 0 || width == 0 || height == 0) return 1f
        return min(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
    }

    private fun scale() = fitScale() * zoom

    /** The height above the keyboard and the extra keys. */
    private fun uncovered() = (height - coverHeight).coerceAtLeast(1).toFloat()

    /** Fitted, or while something covers the view, all of the frame above it. */
    private fun minZoom(): Float {
        if (coverHeight == 0 || frameWidth == 0 || width == 0) return 1f
        return (min(width.toFloat() / frameWidth, uncovered() / frameHeight) / fitScale()).coerceAtMost(1f)
    }

    /**
     * Clamps the offset (inside the view when smaller than it, centred until [moved]; else no
     * black past the edges, but what the keyboard covers can be moved above it) and updates the matrix.
     */
    private fun layoutFrame() {
        if (frameWidth == 0) return
        val s = scale()
        val w = frameWidth * s
        val h = frameHeight * s
        val room = uncovered()
        // Smaller than the view: centred until moved, then anywhere within the black bars.
        offsetX = if (w <= width) (if (moved) offsetX.coerceIn(0f, width - w) else (width - w) / 2) else offsetX.coerceIn(width - w, 0f)
        offsetY = when {
            h > height -> offsetY.coerceIn(room - h, 0f)
            moved -> offsetY.coerceIn(min(0f, room - h), height - h)
            // A terminal stays at the top while the keyboard slides over it, then gets smaller.
            fitAboveCover -> 0f
            zoom < 1f -> (room - h) / 2
            else -> (height - h) / 2
        }
        // Unscaled, on whole pixels: half a pixel off (a frame one pixel narrower than the view, centred)
        // makes a compositor that samples the nearest pixel drop and double columns here and there.
        if (s == 1f) {
            offsetX = round(offsetX)
            offsetY = round(offsetY)
        }
        placement.setScale(s, s)
        placement.postTranslate(offsetX, offsetY)
        // The keyboard's every frame comes here: nothing to redraw unless the frame moved.
        if (placement == matrix) return
        matrix.set(placement)
        matrix.invert(inverse)
        copyHidden()
        if (onSurface) client?.let { synchronized(it.frameLock) { showFrame() } } else invalidate()
    }

    /** Tells the connection which part of the framebuffer is on screen (all of it while two fingers move it, and it flies on). */
    private fun reportVisible() {
        if (twoFingers || !panFlinger.isFinished) return
        if (frameWidth == 0) return
        if (zoom <= 1f && covered == 0) return connection.visibleRegion(0, 0, frameWidth, frameHeight, whole = true)
        visiblePart()
        connection.visibleRegion(visible.left, visible.top, visible.width(), visible.height(), whole = visible.width() == frameWidth && visible.height() == frameHeight)
    }

    // ---- Touch

    /** The midpoint of the fingers that stay down ([skip]: the one being lifted, or -1). */
    private fun midpoint(event: MotionEvent, skip: Int): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        var n = 0
        for (i in 0 until event.pointerCount) {
            if (i == skip) continue
            x += event.getX(i); y += event.getY(i); n++
        }
        return if (n == 0) 0f to 0f else x / n to y / n
    }

    /** Two-finger drag: moves the framebuffer with the fingers' midpoint (when zoomed in; fitted it stays centred). */
    private fun pan(event: MotionEvent) {
        val (x, y) = midpoint(event, -1)
        moved = true
        userPlaced()
        offsetX += x - panX
        offsetY += y - panY
        panX = x; panY = y
        layoutFrame()
    }

    private fun endTwoFingers() {
        if (!twoFingers) return
        twoFingers = false
        reportVisible()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) return mouse(event)
        mouseInUse = false
        if (twoFingers) velocity?.addMovement(event)
        if (twoFingers && event.actionMasked == MotionEvent.ACTION_MOVE) pan(event)
        if (threeFingerTap && event.actionMasked == MotionEvent.ACTION_MOVE) {
            val slop = config.scaledTouchSlop
            for (i in 0 until minOf(3, event.pointerCount)) {
                if (kotlin.math.abs(event.getX(i) - fingerStarts[2 * i]) > slop || kotlin.math.abs(event.getY(i) - fingerStarts[2 * i + 1]) > slop) {
                    threeFingerTap = false
                }
            }
        }
        scaler.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!hasFocus()) requestFocus()
                // A touch stops a fling, as in Android's lists; a scroll in steps goes on without a stop.
                stopFling()
                removeCallbacks(stepScrollStop)
                removeCallbacks(hoverAfterScroll)
                stopPanFling()
                stopPlacing()
                (velocity ?: VelocityTracker.obtain().also { velocity = it }).clear()
                velocity?.addMovement(event)
                // A notch's worth of the framebuffer, at the current zoom: the content follows the finger.
                setScrollSteps()
                // Only in steps: moves apart from them keep apps scrolling. Wheel notches come with
                // the pointer's place in the same event, and a move between them ends Gecko's scroll.
                gestures.pointerFollowsScroll = connection.scrollsInSteps
                touchAfterTap = followsTap(event.eventTime, event.x, event.y)
                gestures.down(event.x, event.y, touchAfterTap)
                postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(hold)
                stopFling()
                gestures.cancel()
                threeFingerTap = event.pointerCount == 3 && event.eventTime - event.downTime < THREE_FINGER_TAP_MS
                if (threeFingerTap) {
                    threeFingerTime = event.eventTime
                    for (i in 0 until 3) { fingerStarts[2 * i] = event.getX(i); fingerStarts[2 * i + 1] = event.getY(i) }
                }
                if (!twoFingers) {
                    twoFingers = true
                    velocity?.clear()
                    velocity?.addMovement(event)
                    // Zooming and panning reveal parts not asked for while zoomed in: the whole screen until the fingers lift.
                    if (frameWidth > 0) connection.visibleRegion(0, 0, frameWidth, frameHeight, whole = true)
                }
                midpoint(event, -1).let { (x, y) -> panX = x; panY = y }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // The midpoint of the fingers left, so the next move doesn't jump.
                midpoint(event, event.actionIndex).let { (x, y) -> panX = x; panY = y }
                if (event.pointerCount - 1 < 2) {
                    if (twoFingers) panFling(event)
                    endTwoFingers()
                }
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1 && !twoFingers && !pinching) {
                velocity?.addMovement(event)
                gestures.move(event.x, event.y)
                if (!gestures.waitingForHold) removeCallbacks(hold)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                val wasScrolling = gestures.scrolling && !twoFingers
                gestures.up(event.x, event.y)
                if (wasScrolling) fling(event)
                // In steps, the app is told when scrolling stops (a fling tells at its end).
                if (wasScrolling && flinger.isFinished) endStepScroll()
                endTwoFingers()
                if (threeFingerTap && event.eventTime - threeFingerTime < THREE_FINGER_TAP_MS) onThreeFingerTap?.invoke()
                threeFingerTap = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                stopFling()
                stopPanFling()
                gestures.cancel()
                endTwoFingers()
                threeFingerTap = false
            }
        }
        return true
    }

    /** Goes on scrolling after a drag let go at speed (Android's fling: its minimum speed, decay and maximum). */
    private fun fling(event: MotionEvent) {
        val tracker = velocity ?: return
        tracker.addMovement(event)
        tracker.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
        val vx = tracker.xVelocity
        val vy = tracker.yVelocity
        if (kotlin.math.hypot(vx, vy) < config.scaledMinimumFlingVelocity) return
        flingFromX = event.x
        flingFromY = event.y
        flinger.fling(0, 0, vx.roundToInt(), vy.roundToInt(), Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
        postOnAnimation(flingStep)
    }

    /**
     * A scroll in steps ended: the app is told it stopped only [STEP_STOP_DELAY_MS] later. Told at
     * once, toolkits that scroll on by themselves after a touchpad lifts (GTK 4) would glide on
     * from the last steps' speed, past where the finger left the content. A new touch meanwhile
     * takes the stop back. Then the pointer goes to where the finger lifted ([TouchGestures.scrollEnded]).
     */
    private fun endStepScroll() {
        if (!connection.scrollsInSteps) return gestures.scrollEnded()
        removeCallbacks(stepScrollStop)
        postDelayed(stepScrollStop, STEP_STOP_DELAY_MS)
    }

    private val stepScrollStop = Runnable {
        connection.scrollEnd()
        // A moment later: an app still ending its scroll ignored a move sent with the stop.
        postDelayed(hoverAfterScroll, HOVER_AFTER_STOP_MS)
    }

    private val hoverAfterScroll = Runnable { gestures.scrollEnded() }

    private fun stopFling() {
        // A fling in steps cut short: the app is told the scroll stopped.
        if (!flinger.isFinished) endStepScroll()
        flinger.forceFinished(true)
        removeCallbacks(flingStep)
    }

    /** The fingers' pan goes on from their speed as the first lifts ([event]), its limits Android's. */
    private fun panFling(event: MotionEvent) {
        val tracker = velocity ?: return
        tracker.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
        var vx = 0f
        var vy = 0f
        for (i in 0 until event.pointerCount) {
            vx += tracker.getXVelocity(event.getPointerId(i))
            vy += tracker.getYVelocity(event.getPointerId(i))
        }
        vx /= event.pointerCount
        vy /= event.pointerCount
        if (kotlin.math.hypot(vx, vy) < config.scaledMinimumFlingVelocity) return
        panFlungX = 0
        panFlungY = 0
        panFlinger.fling(0, 0, vx.roundToInt(), vy.roundToInt(), Int.MIN_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MAX_VALUE)
        postOnAnimation(panFlingStep)
    }

    private fun stopPanFling() {
        if (panFlinger.isFinished) return
        panFlinger.forceFinished(true)
        removeCallbacks(panFlingStep)
        reportVisible()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) releaseKeys()
    }

    /** The key-ups would go elsewhere now: the app would go on seeing the keys held. */
    private fun releaseKeys() {
        heldKeys.values.forEach(keys::up)
        heldKeys.clear()
        addedModifiers.values.flatten().forEach(keys::up)
        addedModifiers.clear()
        keys.releaseAll()
    }

    override fun onDetachedFromWindow() {
        surfaceChanged(null)
        // Its delayed send would be dropped with the view's callbacks, leaving the button held.
        flushRelease()
        releaseKeys()
        stopFling()
        stopPanFling()
        stopPlacing()
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }

    /** View coordinates to the framebuffer's, inside it. */
    private fun remote(x: Float, y: Float): Pair<Int, Int> {
        if (frameWidth == 0) return 0 to 0
        point[0] = x; point[1] = y
        inverse.mapPoints(point)
        return point[0].toInt().coerceIn(0, frameWidth - 1) to point[1].toInt().coerceIn(0, frameHeight - 1)
    }

    private fun pointer(buttons: Int, x: Float, y: Float) {
        hoverX = -1
        if (buttons != 0 && appButtons == 0) pressToApp(tap = true)
        appButtons = buttons
        flushRelease()
        val (rx, ry) = remote(x, y)
        connection.pointer(buttons, rx, ry)
    }

    /**
     * Something may be selected in the app (a hold or drag, a double tap, a mouse, keys with a
     * modifier): an empty edit would replace it, so the cursor isn't asked for ([askCursor]). Over
     * once the keyboard edits, which replaces a selection anyway.
     */
    private var selectionPossible = false
    /** When the last tap was let go ([click]), and where (in the view) it went. */
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    /** The touch going on is a double or triple tap's later one ([followsTap]). */
    private var touchAfterTap = false

    /**
     * A touch down at [downAt] at ([x], [y]) follows the last tap as Android's double taps do: 40 ms
     * to the system's double tap timeout (300 ms) after it was let go, within its double tap slop
     * (100 dp). Not with a modifier key held (a Ctrl-click is one click).
     */
    private fun followsTap(downAt: Long, x: Float, y: Float): Boolean {
        val gap = downAt - lastTapAt
        return !keys.modifiersOn && gap >= DOUBLE_TAP_MIN_MS && gap <= ViewConfiguration.getDoubleTapTimeout() &&
            hypot(x - lastTapX, y - lastTapY) <= ViewConfiguration.get(context).scaledDoubleTapSlop
    }
    /**
     * After a lone tap, the keyboard asks the app where its cursor went ([TextBridge.askCursor]),
     * unless it did as the app took the tap. The tap let go of any selection.
     */
    private val askCursor = Runnable {
        selectionPossible = false
        bridge?.askCursor()
    }
    /** What the next press in the app may do ([pressToApp]): a hold, drag or mouse may select. */
    private var nextPress = FieldSync.Press.SELECT

    /** Buttons held in the app by touch: [pressToApp] once when the first goes down. */
    private var appButtons = 0

    /**
     * A button or key goes down in the app: what the keyboard composes is typed first
     * ([TextBridge.letGo]), and a pending [askCursor] waits for the next tap.
     */
    private fun pressToApp(tap: Boolean) {
        removeCallbacks(askCursor)
        bridge?.letGo(tap, nextPress)
    }

    /** A key goes down in the app ([pressToApp]); with a modifier it may select. */
    private fun keyToApp(keysym: Int) {
        val selects = keys.modifiersOn || Keysyms.isModifier(keysym)
        if (selects) selectionPossible = true
        nextPress = if (selects) FieldSync.Press.SELECT else FieldSync.Press.MOVE
        pressToApp(tap = false)
        nextPress = FieldSync.Press.SELECT
    }

    /** The keyboard's edits to the app's text field: any but asking for the cursor replaces a selection. */
    private fun editText(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?) {
        if (commit != "" || deleteBefore > 0 || deleteAfter > 0 || !preedit.isNullOrEmpty()) selectionPossible = false
        connection.editText(deleteBefore, deleteAfter, commit, preedit)
    }

    /** A tap's release still to be sent ([click]). */
    private var pendingRelease: Runnable? = null

    /** Sends a tap's release now: anything after it (a double tap's second press) has to come after it. */
    private fun flushRelease() {
        val release = pendingRelease ?: return
        pendingRelease = null
        removeCallbacks(release)
        release.run()
    }

    /**
     * A tap: the button is let go [CLICK_RELEASE_MS] after it went down, not in the same instant,
     * about as long as a finger on a mouse button. Programs that look at their input a few times a
     * second (an old game's menus) missed a press that was already over. Any input meanwhile sends
     * the release first ([flushRelease]).
     */
    override fun click(button: Int, tapX: Float, tapY: Float) {
        val now = SystemClock.uptimeMillis()
        // The second or third tap of a double or triple tap selects in most apps.
        val again = button == 0 && touchAfterTap
        val lone = button == 0 && !again && !keys.modifiersOn
        // A finger's second tap lands apart from its first, further than apps let a double click's
        // clicks lie (GTK and Qt: 5 pixels): it goes where the first went, as Android's double tap does.
        val x = if (again) lastTapX else tapX
        val y = if (again) lastTapY else tapY
        lastTapAt = now
        lastTapX = x
        lastTapY = y
        // A selection there before stays until the button is let go: the app is asked only after.
        val selectedBefore = selectionPossible || bridge?.selected == true
        if (!lone) selectionPossible = true
        nextPress = if (!lone) FieldSync.Press.SELECT else if (selectedBefore) FieldSync.Press.MOVE_LATER else FieldSync.Press.MOVE
        touch(0, x, y)
        touch(1 shl button, x, y)
        nextPress = FieldSync.Press.SELECT
        val delay = ViewerDebug.clickReleaseMs(context.cacheDir) ?: CLICK_RELEASE_MS
        if (lone) postDelayed(askCursor, delay + if (selectedBefore) ASK_AFTER_SELECTION_MS else ASK_CURSOR_MS)
        val (rx, ry) = remote(x, y)
        val here = steering
        val release = Runnable {
            appButtons = 0
            if (here) connection.pointerBy(0, 0, 0, frameWidth, frameHeight) else connection.pointer(0, rx, ry)
        }
        if (delay == 0L) {
            release.run()
        } else {
            pendingRelease = release
            postDelayed({ if (pendingRelease === release) flushRelease() }, delay)
        }
    }

    override fun press(button: Int, x: Float, y: Float) {
        // A hold or a drag: it may select.
        selectionPossible = true
        if (touchAfterTap) {
            // A double tap held or dragged: the app's double click, where the first tap went. No triple after it.
            touchAfterTap = false
            lastTapAt = 0L
            touch(0, lastTapX, lastTapY)
            mouseButtons = 1 shl button
            return touch(mouseButtons, lastTapX, lastTapY)
        }
        touch(0, x, y)
        mouseButtons = 1 shl button
        touch(mouseButtons, x, y)
    }

    override fun move(x: Float, y: Float) = touch(mouseButtons, x, y)

    override fun release(x: Float, y: Float) {
        mouseButtons = 0
        touch(0, x, y)
    }

    /**
     * The app's pointer is hidden ([pointerHidden]), as a game's is while it steers by it: a finger's
     * drag moves it by its travel ([look]) instead of scrolling, and taps and holds act where it is,
     * so a tap doesn't swing the view to the finger. Not while a text field is focused: editors hide
     * the pointer while typing, and a tap there places the cursor.
     */
    private var steering = false
    /** The app hid its pointer ([pointerHidden]). */
    private var pointerHiddenByApp = false

    private fun updateSteering() {
        steering = pointerHiddenByApp && textField == null
        gestures.steering = steering
    }

    /** A touch gesture's pointer at [x], [y], or where the pointer is while [steering]. */
    private fun touch(buttons: Int, x: Float, y: Float) {
        if (!steering) return pointer(buttons, x, y)
        if (buttons != 0 && appButtons == 0) pressToApp(tap = true)
        appButtons = buttons
        flushRelease()
        connection.pointerBy(buttons, 0, 0, frameWidth, frameHeight)
    }

    /** What is left of a finger's travel below a framebuffer pixel ([look]). */
    private var lookRestX = 0f
    private var lookRestY = 0f

    override fun look(dx: Float, dy: Float) {
        flushRelease()
        val s = scale()
        lookRestX += dx / s
        lookRestY += dy / s
        val mx = lookRestX.toInt()
        val my = lookRestY.toInt()
        lookRestX -= mx
        lookRestY -= my
        connection.pointerBy(mouseButtons, mx, my, frameWidth, frameHeight)
    }

    override fun scroll(x: Float, y: Float, down: Int, right: Int) {
        // The pointer goes where the scroll is: the next hover moves it again.
        hoverX = -1
        flushRelease()
        measureDown.sent(down)
        measureAcross.sent(right)
        if (connection.scrollsInSteps) {
            val (rx, ry) = remote(x, y)
            return connection.scrollSteps(rx, ry, down, right)
        }
        // A diagonal drag's notches along its way, not all down and then all across.
        for (vertical in TouchGestures.interleave(down, right)) {
            wheel(x, y, if (vertical) (if (down > 0) WHEEL_DOWN else WHEEL_UP) else (if (right > 0) WHEEL_RIGHT else WHEEL_LEFT), 1)
        }
    }

    private fun wheel(x: Float, y: Float, bit: Int, notches: Int) {
        repeat(notches) {
            pointer(mouseButtons or (1 shl bit), x, y)
            pointer(mouseButtons, x, y)
        }
    }

    override fun held() {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    /** Where the last [hover] put the pointer, in the framebuffer (-1: elsewhere since): a still finger sends nothing more. */
    private var hoverX = -1
    private var hoverY = -1

    override fun hover(x: Float, y: Float) {
        hoverTo(x, y)
    }

    override fun scrollHover(x: Float, y: Float) {
        if (hoverTo(x, y)) connection.primeScroll()
    }

    /** [hover]; true if the pointer was sent somewhere new. */
    private fun hoverTo(x: Float, y: Float): Boolean {
        if (steering) return false
        val (rx, ry) = remote(x, y)
        if (rx == hoverX && ry == hoverY) return false
        hoverX = rx; hoverY = ry
        flushRelease()
        connection.pointer(mouseButtons, rx, ry)
        return true
    }

    // ---- Keyboard

    override fun onCheckIsTextEditor() = true

    /** The app's focused text field, as the compositor tells it; null for none, or an app that doesn't say. */
    private var textField: TextField? = null
    /** The keyboard's connection to [textField], while it has one. */
    private var bridge: TextBridge? = null

    /** Whether the keyboard was last started for keys because a modifier was on. */
    private var keysForModifiers = false
    /**
     * Keys with a modifier may have changed the field in a way the app doesn't report (GTK 3
     * reports no selection, so a Ctrl+A goes unseen): the keyboard starts without its text, until
     * the app tells it again.
     */
    private var fieldUnsure = false

    init {
        // A latched or held Ctrl, Alt or Shift needs keys, not text: the keyboard is switched over.
        keys.onModifiersChanged = {
            if (keys.modifiersOn != keysForModifiers && textField?.inputType != null) {
                if (!keys.modifiersOn) fieldUnsure = true
                restartKeyboard()
            }
        }
    }

    /**
     * The keyboard works on the app's text field ([TextBridge]) when the app tells which one it is
     * and that it takes words (not a terminal); it presses keys otherwise ([KeyInput]).
     */
    override fun textField(field: TextField?) {
        val before = textField?.inputType
        if ((field == null) != (textField == null) || field?.inputType != before) {
            DebugLog.i { "Viewer: ${if (field == null) "no text field" else "a text field (purpose ${field.purpose}, hint ${field.hint})"}" }
        }
        textField = field
        updateSteering()
        if (field != null) fieldUnsure = false
        if (field?.inputType != before) return restartKeyboard()
        if (field != null) bridge?.appChanged(field)
    }

    private fun restartKeyboard() {
        context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_ACTION_NONE
        val field = textField
        val type = field?.inputType
        keysForModifiers = keys.modifiersOn
        if (field != null && type != null && !keys.modifiersOn) {
            // While the place of the cursor isn't known, the keyboard offers nothing, and doesn't
            // take an empty copy for the start of a sentence.
            val waiting = bridge?.waiting == true
            val known = if (fieldUnsure || waiting) TextField(hint = field.hint, purpose = field.purpose, textKnown = field.textKnown) else field
            outAttrs.inputType = if (waiting) (type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES.inv() else type
            // A hidden field's text isn't learnt by the keyboard.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && (type and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
            return TextBridge(this, keys, known, ::editText, bridge).also {
                bridge = it
                outAttrs.initialSelStart = it.selectionStart
                outAttrs.initialSelEnd = it.selectionEnd
            }
        }
        bridge = null
        // Visible-password text: most keyboards then offer no suggestions or autocorrection,
        // which would otherwise retype words the app already received.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        return KeyInput(this, keys) { onLongText?.invoke(it) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        Keysyms.editKey(keyCode)?.let { if (event.repeatCount == 0) keys.chord(it); return true }
        val keysym = keysym(keyCode, event) ?: return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0 && !Keysyms.isModifier(keysym)) {
            // A keyboard app's shortcut (Undo as Z with Ctrl on) comes as one event: no Ctrl key of its own.
            val added = missingModifiers(event)
            added.forEach { keys.down(it) }
            addedModifiers[keyCode] = added
        }
        heldKeys[keyCode] = keysym
        keys.down(keysym)
        return true
    }

    /**
     * Ctrl, Alt, Meta and Shift that [event] says are on but no held key presses. Shift too, though
     * the character is already capital: with Ctrl, X apps read the key, not the character (Redo
     * as Ctrl+Shift+Z).
     */
    private fun missingModifiers(event: KeyEvent): List<Int> {
        val held = heldKeys.values
        val shortcut = event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
        return listOfNotNull(
            Keysyms.SHIFT_L.takeIf { shortcut && event.isShiftPressed && Keysyms.SHIFT_L !in held && Keysyms.SHIFT_R !in held },
            Keysyms.CONTROL_L.takeIf { event.isCtrlPressed && Keysyms.CONTROL_L !in held && Keysyms.CONTROL_R !in held },
            Keysyms.ALT_L.takeIf { event.isAltPressed && Keysyms.ALT_L !in held && Keysyms.ALT_R !in held },
            Keysyms.SUPER_L.takeIf { event.isMetaPressed && Keysyms.SUPER_L !in held && Keysyms.SUPER_R !in held },
        )
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (Keysyms.editKey(keyCode) != null) return true
        val keysym = heldKeys.remove(keyCode) ?: return super.onKeyUp(keyCode, event)
        keys.up(keysym)
        addedModifiers.remove(keyCode)?.asReversed()?.forEach { keys.up(it) }
        return true
    }

    /**
     * The keysym for a key: its own for keys that aren't characters, else the character it types
     * without Ctrl and Meta (sent as keys of their own), and without Alt if Alt makes none. Back,
     * volume and other system keys have none and stay Android's.
     */
    private fun keysym(keyCode: Int, event: KeyEvent): Int? {
        if (keyCode == KeyEvent.KEYCODE_BACK) return null
        Keysyms.ofKeyCode(keyCode)?.let { return it }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv()
        var char = event.getUnicodeChar(meta)
        if (char == 0) char = event.getUnicodeChar(meta and KeyEvent.META_ALT_MASK.inv())
        if (char == 0 || char and KeyCharacterMap.COMBINING_ACCENT != 0) return null
        return Keysyms.ofChar(char)
    }

    // ---- Mouse

    /** Android's buttons to RFB's mask: left, middle, right in bits 0, 1, 2. */
    private fun buttons(state: Int): Int =
        (if (state and MotionEvent.BUTTON_PRIMARY != 0) 1 else 0) or
            (if (state and MotionEvent.BUTTON_TERTIARY != 0) 2 else 0) or
            (if (state and MotionEvent.BUTTON_SECONDARY != 0) 4 else 0)

    private fun mouse(event: MotionEvent): Boolean {
        mouseInUse = true
        if (event.buttonState != 0) selectionPossible = true
        mouseButtons = buttons(event.buttonState)
        // An app that holds the pointer gets only relative moves, which a captured mouse gives. With
        // an X server's frames its own move of the hidden pointer says so; labwc tells nothing of it
        // (a locked pointer doesn't move), so there the mouse moving is enough. An app that only hid
        // its pointer shows it again when the mouse moves, and that lets the capture go.
        if (steering && connection.locksOnHiddenPointer) pointerLock(true)
        pointer(mouseButtons, event.x, event.y)
        return true
    }

    /** The last pointer input came from a mouse: only a mouse is captured ([pointerLock]). */
    private var mouseInUse = false
    /** What is left of captured movements below a framebuffer pixel. */
    private var capturedRestX = 0f
    private var capturedRestY = 0f

    /**
     * While the app steers by the mouse (its pointer hidden, and moved back by the app itself, or
     * on Wayland the mouse moved while it is hidden, [mouse]):
     * Android's pointer capture (Android 8 and later) has a mouse give movements without an edge.
     * Released when the app shows its pointer again, and by Android when Flatdroid loses focus.
     */
    override fun pointerHidden(hidden: Boolean) {
        pointerHiddenByApp = hidden
        updateSteering()
    }

    override fun pointerLock(locked: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (locked) {
            if (mouseInUse && hasWindowFocus() && !hasPointerCapture()) {
                capturedRestX = 0f
                capturedRestY = 0f
                requestPointerCapture()
            }
        } else if (hasPointerCapture()) {
            releasePointerCapture()
        }
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return false
        flushRelease()
        mouseButtons = buttons(event.buttonState)
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL).toInt()
            val bit = if (v > 0) WHEEL_UP else WHEEL_DOWN
            repeat(kotlin.math.abs(v)) {
                connection.pointerBy(mouseButtons or (1 shl bit), 0, 0, frameWidth, frameHeight)
                connection.pointerBy(mouseButtons, 0, 0, frameWidth, frameHeight)
            }
            return true
        }
        // Each sample is a movement of its own, the batched ones included.
        var dx = event.x
        var dy = event.y
        for (i in 0 until event.historySize) {
            dx += event.getHistoricalX(i)
            dy += event.getHistoricalY(i)
        }
        val s = scale()
        capturedRestX += dx / s
        capturedRestY += dy / s
        val mx = capturedRestX.toInt()
        val my = capturedRestY.toInt()
        capturedRestX -= mx
        capturedRestY -= my
        connection.pointerBy(mouseButtons, mx, my, frameWidth, frameHeight)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return super.onGenericMotionEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> mouse(event)
            MotionEvent.ACTION_SCROLL -> {
                // One notch per unit, what is left of one kept for the next event (fine wheels and
                // trackpads send fractions); Android's vertical axis is positive upwards, its horizontal one to the right.
                wheelUp += event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                wheelRight += event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                val v = wheelUp.toInt()
                val h = wheelRight.toInt()
                wheelUp -= v
                wheelRight -= h
                wheel(event.x, event.y, if (v > 0) WHEEL_UP else WHEEL_DOWN, kotlin.math.abs(v))
                wheel(event.x, event.y, if (h > 0) WHEEL_RIGHT else WHEEL_LEFT, kotlin.math.abs(h))
            }
            else -> return super.onGenericMotionEvent(event)
        }
        return true
    }

    companion object {
        private const val MAX_ZOOM = 8f
        /**
         * How long a tap holds the button ([click]). Minecraft 1.0's world list at 3 frames/s on a
         * Cortex-A53 took 100 ms in every try, 75 ms in most, 50 ms and less rarely.
         */
        private const val CLICK_RELEASE_MS = 100L
        /** A double tap's second touch at least this long after the first was let go (Android's hidden minimum). */
        private const val DOUBLE_TAP_MIN_MS = 40L
        /**
         * How long after a lone tap's release the app is asked where its cursor went, if it didn't
         * tell as it took the tap (GTK 3 does, and is asked then).
         */
        private const val ASK_CURSOR_MS = 150L
        /** The same after a selection: past a double tap's second tap, which would select again. */
        private const val ASK_AFTER_SELECTION_MS = 450L
        /** After the last notch, how long the content may still move (apps that scroll smoothly animate it). */
        private const val SCROLL_SETTLE_MS = 600L
        /** Notches sent this long after the content last moved: it had reached its end. */
        private const val EDGE_MS = 200L
        /** A settled frame being updated is read again this much later. */
        private const val PROFILE_RETRY_MS = 50L
        /** Longer than GTK 4 looks back for a touchpad's speed when it lifts (150 ms). */
        private const val STEP_STOP_DELAY_MS = 250L
        /** How long after a scroll's stop the pointer goes to where the finger lifted ([TouchGestures.scrollEnded]). */
        private const val HOVER_AFTER_STOP_MS = 50L
        /** The keyboard has stopped moving when the covered height stays this long. */
        private const val COVER_SETTLE_MS = 150L
        /** The frame's way back to where it lay, once the keyboard has closed. */
        private const val PLACE_BACK_MS = 200L
        private const val RESIZE_DELAY_MS = 250L
        /** Asks for one size before it is left to the server. */
        private const val RESIZE_TRIES = 3
        /** Three fingers down and up within this: a tap, not the start of a pinch. */
        private const val THREE_FINGER_TAP_MS = 400L
        // Wheel "buttons" 4 to 7, as bits of the pointer mask.
        private const val WHEEL_UP = 3
        private const val WHEEL_DOWN = 4
        private const val WHEEL_LEFT = 5
        private const val WHEEL_RIGHT = 6
    }
}
