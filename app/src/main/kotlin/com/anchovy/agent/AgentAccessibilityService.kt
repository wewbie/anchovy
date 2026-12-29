package com.anchovy.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The only privileged component. Android 11+ lets an accessibility service take screenshots
 * and inject gestures, so the agent needs neither root nor MediaProjection.
 */
class AgentAccessibilityService : AccessibilityService() {

    /** `scale` maps screenshot pixels back to physical screen pixels (screen = screenshot / scale). */
    class Shot(val bitmap: Bitmap, val scale: Float)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { mainHandler.post(it) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlay: AgentOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val floating = AgentOverlay(this)
        overlay = floating
        scope.launch { AgentEngine.state.collect { floating.render(it) } }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        scope.cancel()
        overlay?.hide()
        overlay = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /** Reached from the notification's Stop action. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) AgentEngine.stop()
        return super.onStartCommand(intent, flags, startId)
    }

    val screenWidth: Int get() = resources.displayMetrics.widthPixels
    val screenHeight: Int get() = resources.displayMetrics.heightPixels

    suspend fun captureScreenshot(maxSide: Int): Shot {
        var lastError = -1
        repeat(4) { attempt ->
            val (buffer, colorSpace, error) = suspendCancellableCoroutine<Triple<HardwareBuffer?, ColorSpace?, Int>> { cont ->
                takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val captured: HardwareBuffer = result.hardwareBuffer
                            if (cont.isActive) cont.resume(Triple(captured, result.colorSpace, 0)) else captured.close()
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(Triple(null, null, errorCode))
                        }
                    }
                )
            }
            if (buffer != null) return buffer.toScaledBitmap(maxSide, colorSpace)
            lastError = error
            // The system enforces a minimum interval between captures; back off and retry.
            delay(700L * (attempt + 1))
        }
        throw AgentEngine.TaskFailure(
            Language.from(SettingsStore.load(this).language).strings.captureFailed(lastError),
        )
    }

    private fun HardwareBuffer.toScaledBitmap(maxSide: Int, colorSpace: ColorSpace?): Shot {
        val hardware = Bitmap.wrapHardwareBuffer(this, colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
            ?: throw AgentEngine.TaskFailure(
                Language.from(SettingsStore.load(applicationContext).language).strings.captureUnreadable,
            )
        try {
            val scale = (maxSide.toFloat() / max(width, height)).coerceAtMost(1f)
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            // A copy() to a config is always a software bitmap; createBitmap() may return a hardware one,
            // which a software Canvas cannot draw into.
            val full = hardware.copy(Bitmap.Config.ARGB_8888, false)
            val out = Bitmap.createScaledBitmap(full, w, h, true)
            if (out !== full) full.recycle()
            return Shot(out, w.toFloat() / width)
        } finally {
            hardware.recycle()
            close()
        }
    }

    suspend fun tap(x: Float, y: Float) = gesture(listOf(listOf(x to y)), 60L)

    suspend fun longPress(x: Float, y: Float) = gesture(listOf(listOf(x to y)), 650L)

    /** Holds a point for as long as a long press, then drags the finger to another point. */
    suspend fun longPressDrag(x: Float, y: Float, toX: Float, toY: Float, moveMs: Long) = strokeSegments(
        listOf(
            listOf(x to y) to LONG_PRESS_MS,
            listOf(x to y, toX to toY) to moveMs.coerceIn(100L, 5000L),
        )
    )

    /** Holds the first point for as long as a long press, then runs the finger through the other points. */
    suspend fun longPressAlong(points: List<Pair<Float, Float>>) = strokeSegments(
        listOf(
            listOf(points.first()) to LONG_PRESS_MS,
            points to (points.size.coerceAtLeast(2) * 250L).coerceIn(400L, 5000L),
        )
    )

    /** Moves every finger along its path at once, in physical screen pixels. A longer duration makes it a slow drag. */
    suspend fun swipe(paths: List<List<Pair<Float, Float>>>, durationMs: Long) {
        if (paths.isEmpty() || paths.any { it.isEmpty() }) return
        gesture(paths, durationMs.coerceIn(100L, 5000L))
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** Moves the floating panel to a corner (top_left, top_right, bottom_left, bottom_right).
     *  Returns a note for the transcript, or null when the panel is not shown. */
    suspend fun movePanel(corner: String): String? = overlay?.moveTo(corner)

    /** Shrinks the floating panel to a tab at the left or right edge of the screen. */
    fun minimizePanel(side: String?): Boolean = overlay?.minimizeTo(side) == true

    /** Brings a minimized panel back. Returns where it is now, or null when it was not minimized. */
    fun restorePanel(): String? = overlay?.restorePanel()

    /** Corner the floating panel is pinned to, "minimize_left"/"minimize_right" when minimized, or null. */
    fun panelCorner(): String? = overlay?.corner()

    fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    /** Clicks the node, or its nearest clickable ancestor. */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 6) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            hops++
        }
        return false
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Types by clipboard: puts the text on the clipboard and pastes it into the focused field, selecting the
     * existing content first so it is replaced. The target app does the pasting, so this behaves like real user
     * input and works for any script / keyboard.
     */
    fun pasteInto(node: AccessibilityNodeInfo, text: String): Boolean {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Anchovy", text))
        val length = node.text?.length ?: 0
        if (length > 0) {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
                }
            )
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE, null)
        // Do not leave the typed text sitting on the clipboard; apps read it immediately when pasting.
        mainHandler.postDelayed({ clipboard.clearPrimaryClip() }, 2000L)
        return ok
    }

    /** Presses the keyboard's enter / search / go key for the focused field. */
    fun pressEnter(node: AccessibilityNodeInfo): Boolean =
        node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id, null)

    /**
     * Makes the app at [x], [y] (physical pixels) copy its whole text: long-presses there to bring up the
     * text selection, taps "Select all" and "Copy" in the toolbar that appears, and returns what landed on
     * the clipboard. Null when no such toolbar showed up or Android did not let the copy be read back.
     */
    suspend fun copyTextAt(x: Float, y: Float): String? {
        longPress(x, y)
        awaitMenuLabel(SELECT_ALL_LABELS, 1500L)?.let {
            activate(it)
            delay(350L)
        }
        val copy = awaitMenuLabel(COPY_LABELS, 1200L) ?: return null
        activate(copy)
        delay(350L)
        return clipboardText()
    }

    private fun clipboardText(): String? {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        val text = runCatching { clip.getItemAt(0).coerceToText(this).toString() }.getOrNull()
        return text?.takeIf { it.isNotBlank() }
    }

    /** Waits for a toolbar or menu item with one of [labels] to show up in any window. */
    private suspend fun awaitMenuLabel(labels: Set<String>, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            findMenuLabel(labels)?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            delay(100L)
        }
    }

    /** A visible node in any window whose text or description is one of [labels] (selection toolbar, popup menu). */
    private fun findMenuLabel(labels: Set<String>): AccessibilityNodeInfo? {
        // Other windows need flagRetrieveInteractiveWindows; the active one is always there to fall back on.
        val roots = runCatching { windows }.getOrNull()?.mapNotNull { it.root }.orEmpty()
            .ifEmpty { listOfNotNull(rootInActiveWindow) }
        for (root in roots) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var seen = 0
            while (stack.isNotEmpty() && seen < 400) {
                val node = stack.removeLast()
                seen++
                if (node.isVisibleToUser) {
                    val label = (node.text ?: node.contentDescription)?.toString()?.trim()?.lowercase()
                    if (label != null && label in labels) return node
                    for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
                }
            }
        }
        return null
    }

    /** Clicks a menu item, falling back to a tap in its middle when it does not take the click action. */
    private suspend fun activate(node: AccessibilityNodeInfo): Boolean {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        node.parent?.let { if (it.isClickable && it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true }
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return false
        val x = rect.exactCenterX().coerceIn(1f, (screenWidth - 1).toFloat())
        val y = rect.exactCenterY().coerceIn(1f, (screenHeight - 1).toFloat())
        tap(x, y)
        return true
    }

    private suspend fun gesture(paths: List<List<Pair<Float, Float>>>, duration: Long) {
        // Hide our own overlay while the fingers are "down" so the gesture can never land on it. The hide
        // has to be through first: otherwise the touch starts on the panel, nudging or stopping it instead
        // of reaching the app underneath.
        overlay?.setSuspended(true)
        try {
            overlay?.awaitHidden()
            strokeSegments(paths.take(MAX_STROKES).map { it to duration })
        } finally {
            overlay?.setSuspended(false)
        }
    }

    /**
     * Each segment is a point list and how long the fingers take to run along it. The segments run one after
     * another with the fingers staying down in between, so a one-point segment is a hold.
     */
    private suspend fun strokeSegments(segments: List<Pair<List<Pair<Float, Float>>, Long>>) {
        if (segments.isEmpty() || segments.any { it.first.isEmpty() }) return
        var next = 1
        var last: GestureDescription.StrokeDescription? = null
        suspendCancellableCoroutine { cont ->
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    // A continuation has to be dispatched from inside this callback, before the finger lifts.
                    val previous = last
                    if (next < segments.size && previous != null) {
                        val (points, duration) = segments[next]
                        next++
                        val continued = previous.continueStroke(points.toPath(), 0, duration, next < segments.size)
                        last = continued
                        dispatchGesture(GestureDescription.Builder().addStroke(continued).build(), this, null)
                        return
                    }
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onCancelled(gestureDescription: GestureDescription) {
                    last = null
                    if (cont.isActive) cont.resume(Unit)
                }
            }
            val (points, duration) = segments[0]
            val stroke = GestureDescription.StrokeDescription(points.toPath(), 0, duration, segments.size > 1)
            last = stroke
            val dispatched = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), callback, null)
            if (!dispatched && cont.isActive) cont.resume(Unit)
        }
    }

    private fun List<Pair<Float, Float>>.toPath(): Path {
        val path = Path()
        forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        return path
    }

    companion object {
        const val ACTION_STOP = "com.anchovy.agent.STOP"

        /** How long the finger stays down for a long press. */
        private const val LONG_PRESS_MS = 650L

        /** Android refuses a gesture with more strokes than this. */
        private val MAX_STROKES = GestureDescription.getMaxStrokeCount()

        /** Labels of the text-selection toolbar's "Select all" and "Copy" items, in the common languages. */
        private val SELECT_ALL_LABELS = setOf(
            "select all", "全选", "全選", "全部選取", "すべて選択", "모두 선택", "alle auswählen",
            "tout sélectionner", "seleccionar todo", "выделить все", "tümünü seç", "pilih semua", "chọn tất cả",
        )
        private val COPY_LABELS = setOf(
            "copy", "copy all", "复制", "複製", "コピー", "복사", "kopieren", "copier", "copiar",
            "копировать", "kopyala", "salin", "sao chép",
        )

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set
    }
}
