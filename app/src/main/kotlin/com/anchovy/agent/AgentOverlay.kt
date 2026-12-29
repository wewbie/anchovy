package com.anchovy.agent

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.animation.ValueAnimator
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Small floating window drawn from the accessibility service (window type TYPE_ACCESSIBILITY_OVERLAY,
 * so no "display over other apps" permission is needed).
 *
 * Collapsed it is a draggable pill showing what the agent is doing plus a stop button. It expands for
 * approvals and questions, and briefly shows the result when the task ends.
 */
class AgentOverlay(private val service: AgentAccessibilityService) {

    private enum class Mode { PILL, CONFIRM, ASK, GUIDE, RESULT }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences = service.getSharedPreferences("overlay", Context.MODE_PRIVATE)
    private val windowManager: WindowManager = service.getSystemService(WindowManager::class.java)
    private val density: Float = service.resources.displayMetrics.density

    /** Smallest touch target Android asks for. Declared before the views, which read it as they are built. */
    private val TOUCH = dp(48)

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun rounded(radius: Int, color: Int) = GradientDrawable().apply {
        cornerRadius = radius.toFloat()
        setColor(color)
    }

    /**
     * The round backing of an icon button: a 36dp disc, the size of the fish, inside the 48dp touch target,
     * so the buttons are spaced apart rather than touching.
     */
    private fun orb(color: Int) = InsetDrawable(rounded(dp(18), color), dp(6))

    /** Deep-sea gradient shared by the pill and the expanded card. */
    private fun seaBackground(radius: Int) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF1F3F63.toInt(), 0xFF132A44.toInt())).apply {
        cornerRadius = radius.toFloat()
        setStroke(dp(1), 0x40FFFFFF)
    }

    private fun text(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(service).apply {
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(8), dp(6), dp(8), dp(6))
    }

    /** The anchovy mark, so the pill is recognisable at a glance. Tapping it restores a minimized panel, so it is a 36dp target. */
    private val fishIcon = ImageView(service).apply {
        setImageResource(R.drawable.ic_fish)
        imageTintList = android.content.res.ColorStateList.valueOf(0xFFBFE3FF.toInt())
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = rounded(dp(18), 0x33FFFFFF)
        contentDescription = "Anchovy"
    }
    private val statusDot = View(service).apply { background = rounded(dp(8), COLOR_RUNNING) }
    private val statusText = text(14f, Color.WHITE, bold = true).apply {
        // No wider than a little over half a phone screen, so the pill always fits on it.
        maxWidth = min(dp(220), (service.screenWidth * 0.55f).toInt())
        maxLines = 3
    }
    /** Large, explicit touch target (48dp): acts on ACTION_UP so it does not depend on click handling. */
    private val stopText = text(17f, Color.WHITE, bold = true).apply {
        text = "✕"
        contentDescription = "Stop the task"
        gravity = Gravity.CENTER
        minWidth = TOUCH
        minHeight = TOUCH
        setPadding(0, 0, 0, 0)
        background = orb(0x40FFFFFF)
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.alpha = 0.5f
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.alpha = 1f
                    view.performClick()
                    AgentEngine.stop()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 1f
                    true
                }
                else -> false
            }
        }
    }
    private val detailText = text(13f, 0xE6FFFFFF.toInt()).apply {
        // The panel is as wide as its widest line; keep it from growing across the whole screen.
        maxWidth = min(dp(250), (service.screenWidth * 0.6f).toInt())
    }

    /**
     * Hands-free only: the microphone, so the user can talk to the agent from the panel, in whatever app
     * they are in. While it listens, the button lights up; a word said then interrupts a running task (it
     * is stopped and the words become the new task) or answers the agent when it is asking.
     */
    private val micButton = ImageView(service).apply {
        setImageResource(R.drawable.ic_mic)
        imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = orb(0x40FFFFFF)
        contentDescription = "Speak"
        setOnClickListener { onMicTap() }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.alpha = 0.5f
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.alpha = 1f
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 1f
                    true
                }
                else -> false
            }
        }
    }
    /** Whether the microphone opened from this panel is listening (or about to be told to stop). */
    private var listening = false

    /** Notices when the listening ended somewhere else (the chat screen was left, another listener took over). */
    private val syncListening = object : Runnable {
        override fun run() {
            if (!listening) return
            if (!VoiceInput.state.value.listening) setListening(false) else handler.postDelayed(this, 250L)
        }
    }

    private fun setListening(value: Boolean) {
        listening = value
        micButton.background = orb(if (value) COLOR_ACTION else 0x40FFFFFF)
        relabel()
        handler.removeCallbacks(syncListening)
        if (value) handler.postDelayed(syncListening, 250L)
    }

    private fun toast(message: String) {
        Toast.makeText(service, message, Toast.LENGTH_LONG).show()
    }

    /** The microphone button: starts listening, or ends it when it is already listening. */
    private fun onMicTap() {
        if (listening && !VoiceInput.state.value.listening) setListening(false)
        if (listening) {
            VoiceInput.finish()
            return
        }
        val app = service.applicationContext
        if (!VoiceInput.hasMicrophone(app)) {
            toast(t.micNeeded)
            return
        }
        val started = VoiceInput.start(app) { result ->
            if (!listening) return@start
            setListening(false)
            onHeard(result)
        }
        if (started) setListening(true) else toast(t.voiceUnavailable)
    }

    /** What became of what was said from the panel: a word to the agent, or why nothing came of it. */
    private fun onHeard(result: SpeechResult) {
        val said = result.text
        if (said != null) {
            AgentEngine.interrupt(service, said)
            return
        }
        val problem = result.problem ?: run {
            toast(t.nothingHeard)
            return
        }
        val message = t.speechProblem(problem)
        toast(if (result.detail == null) message else "$message (${result.detail})")
    }
    /** The most a dialogue takes of the screen; a longer one is scrolled through rather than making the panel taller. */
    private val detailMaxHeight = (service.screenHeight * 0.38f).toInt()


    /** The result being written out word by word, or null when none is. */
    private var flowing: String? = null
    /** Where each word of [flowing] ends, so the text shown so far is a prefix of the whole. */
    private var flowEnds: IntArray = IntArray(0)
    private var shownWords = 0
    /** The panel height the window was last placed for, so that it is not moved again for every word. */
    private var placedHeight = -1

    private val detailScroll = object : ScrollView(service) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // As tall as the text, up to the most a dialogue may take.
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            setMeasuredDimension(measuredWidth, min(measuredHeight, detailMaxHeight))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // Judged before the layout: whether the reader was at the end of the text as it was.
            val atEnd = detailText.height <= height || scrollY + height >= detailText.height - dp(4)
            super.onLayout(changed, l, t, r, b)
            if (flowing == null) return
            // Keeps the newest word in view as the result is written; a reader who scrolled up is left there.
            if (atEnd) scrollTo(0, detailText.height)
            // The panel grows with the text: once laid out, it is kept in its corner or on the screen.
            root.post { keepPlaced() }
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(detailText)
        // Touching the text leaves it where the reader puts it.
        setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) autoScroll?.cancel()
            false
        }
    }
    private var autoScroll: ValueAnimator? = null
    private val flowRunnable = Runnable { flowWord() }

    /** The text that was last carried down, so that showing the same card again does not start over. */
    private var scrolledFor: String? = null

    private val inputText = EditText(service).apply {
        hint = "Your answer"
        setHintTextColor(0x99FFFFFF.toInt())
        setTextColor(Color.WHITE)
        textSize = 14f
        inputType = InputType.TYPE_CLASS_TEXT
        maxLines = 3
        imeOptions = EditorInfo.IME_ACTION_SEND
        background = rounded(dp(16), 0x26FFFFFF)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit()
                true
            } else {
                false
            }
        }
    }
    private val sendButton = button("Send", COLOR_ACTION) { submit() }
    private val rejectButton = button("Reject", 0x4DFFFFFF) { AgentEngine.confirm(false) }
    private val allowButton = button("Allow", COLOR_ACTION) { AgentEngine.confirm(true) }
    // Wide, so it is easy to hit right after doing the instructed step with the other hand.
    private val doneButton = button("Done", COLOR_ACTION) { AgentEngine.stepDone() }.apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP)
    }
    private val guideRow = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        addView(doneButton)
    }

    // Built once: the buttons keep their row as parent, so a second confirmation can safely re-add the row.
    private val confirmRow = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        addView(rejectButton, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
        addView(allowButton, LinearLayout.LayoutParams(WRAP, WRAP))
    }
    private val askRow = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(inputText, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(sendButton, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
    }

    private val minimizeText = text(17f, Color.WHITE, bold = true).apply {
        text = "–"
        contentDescription = "Minimize Anchovy"
        gravity = Gravity.CENTER
        minWidth = TOUCH
        minHeight = TOUCH
        setPadding(0, 0, 0, 0)
        background = orb(0x40FFFFFF)
        setOnClickListener { minimizeTo(null) }
    }
    private val detailBlock = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }

    /** What is hidden while the panel is minimized: the fish, the status dot and the stop button stay. */
    private val expandedParts = ArrayList<View>()

    private val root = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        background = seaBackground(dp(24))
        clipToOutline = true
        elevation = dp(8).toFloat()
        setPadding(dp(8), dp(8), dp(8), dp(8))
        addView(
            LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(fishIcon, LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(View(service), LinearLayout.LayoutParams(dp(8), 1))
                addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)))
                val midSpacer = View(service)
                addView(midSpacer, LinearLayout.LayoutParams(dp(8), 1))
                addView(statusText)
                addView(micButton, LinearLayout.LayoutParams(TOUCH, TOUCH))
                addView(minimizeText)
                addView(stopText)
                // The microphone and the stop button stay in the minimized tab, so the user can always
                // speak to the agent or stop a running task.
                expandedParts += listOf(midSpacer, statusText, minimizeText)
            }
        )
        addView(detailBlock)
        expandedParts += detailBlock
        // A tap on the fish brings a minimized panel back.
        fishIcon.setOnClickListener { if (minimized) restorePanel() }
    }

    private val dragListener = object : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var downX = 0f
        private var downY = 0f

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = event.rawX
                    downY = event.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    // A drag by the user frees the panel from the corner the agent pinned it to.
                    prefs.edit().remove("corner").apply()
                    params.x = (startX + (event.rawX - downX)).roundToInt().coerceAtLeast(0)
                    params.y = (startY + (event.rawY - downY)).roundToInt().coerceAtLeast(0)
                    relayout()
                }
                MotionEvent.ACTION_UP -> {
                    // A minimized tab is parked at the edge; the panel returns from there to where it was before.
                    if (!minimized) prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
                    val moved = hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble())
                    if (moved < ViewConfiguration.get(service).scaledTouchSlop && mode == Mode.RESULT) openApp()
                }
            }
            return true
        }
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        title = "Anchovy agent"
    }

    private var attached = false
    private var failed = false
    private var mode: Mode = Mode.PILL
    private var suspended = false
    private var minimized = false

    private val hideRunnable = Runnable { hide() }

    /** The state shown last, so the panel can be reworded when the language changes under it. */
    private var lastState: AgentState = AgentState()

    /** The wording of the panel, in the language chosen in the settings. */
    private var t = wording()

    private fun wording() = Language.from(SettingsStore.load(service).language).strings

    /** The buttons are built once, so their labels follow a change of language here. */
    private fun followLanguage() {
        val next = wording()
        if (next === t) return
        t = next
        relabel()
        if (attached) renderTexts(lastState)
    }

    /** Puts the wording onto the buttons, which are built with English labels. */
    private fun relabel() {
        stopText.contentDescription = t.stopTask
        micButton.contentDescription = if (listening) t.stopListeningContentDescription else t.micContentDescription
        inputText.hint = t.answerHint
        sendButton.text = t.send
        rejectButton.text = t.reject
        allowButton.text = t.allow
        doneButton.text = t.done
        minimizeText.contentDescription = t.minimizeContentDescription
    }

    init {
        statusDot.setOnTouchListener(dragListener)
        statusText.setOnTouchListener(dragListener)
        // Not only followLanguage(): the panel may be built when the language was already changed.
        relabel()
    }

    /** A 48dp-high button; the touch target is padded out to 48dp wide as well. */
    private fun button(label: String, color: Int, onClick: () -> Unit) = text(14f, Color.WHITE, bold = true).apply {
        text = label
        gravity = Gravity.CENTER
        minWidth = TOUCH
        minHeight = TOUCH
        background = rounded(dp(24), color)
        setOnClickListener { onClick() }
    }

    // --------------------------------------------------------------------- rendering

    fun render(state: AgentState) {
        handler.removeCallbacks(hideRunnable)
        followLanguage()
        // The microphone belongs to hands-free: with hold-to-talk there is a finger on the button already.
        micButton.visibility = if (SettingsStore.load(service).voiceInput == VoiceInputStyle.HandsFree) View.VISIBLE else View.GONE
        renderTexts(state)
        statusDot.background = rounded(
            dp(8),
            when (state.status) {
                Status.Running -> COLOR_RUNNING
                Status.WaitingConfirmation -> COLOR_CONFIRM
                Status.WaitingForUser -> COLOR_ASK
                Status.Guide -> COLOR_GUIDE
                Status.Done -> COLOR_DONE
                else -> COLOR_FAILED
            }
        )
    }

    /** The status line and the card for [state]; also used when only the language changed. */
    private fun renderTexts(state: AgentState) {
        lastState = state
        when (state.status) {
            Status.Idle, Status.Cancelled -> hide()

            Status.Running -> {
                val last = state.entries.lastOrNull() as? Entry.Step
                statusText.text = if (last == null) t.thinking else t.stepStatus(last.number, last.thought.ifBlank { last.action })
                show(Mode.PILL)
            }

            Status.WaitingConfirmation -> {
                statusText.text = t.statusApproval
                detailText.text = state.prompt.orEmpty()
                show(Mode.CONFIRM)
            }

            Status.WaitingForUser -> {
                statusText.text = t.overlayAsks
                detailText.text = state.prompt.orEmpty()
                show(Mode.ASK)
            }

            Status.Guide -> {
                statusText.text = t.statusYourTurn
                detailText.text = state.prompt.orEmpty()
                show(Mode.GUIDE)
            }

            Status.Done, Status.Failed -> {
                // Only surface fresh results, not one from before the service was (re)started.
                if (System.currentTimeMillis() - state.finishedAt > 30_000L) {
                    hide()
                    return
                }
                val prefix = if (state.status == Status.Done) t.donePrefix else t.stoppedPrefix
                // The result goes in the scrolled card: as a status line it was cut off at three lines.
                statusText.text = prefix.trim()
                val message = lastMessage(state)
                detailText.text = message
                show(Mode.RESULT)
                flowResult(message)
            }
        }
    }

    /**
     * Writes the result word by word, the way a chat shows an answer as it is made, and carries the reader
     * down with it (see detailScroll). The card takes the width of the whole message from the first word,
     * so that it does not widen while the words come. The panel goes away some time after the last word.
     */
    private fun flowResult(message: String) {
        if (message == flowing) {
            // Shown again while being written, or after: it goes on where it was, and leaves in time.
            if (shownWords >= flowEnds.size) handler.postDelayed(hideRunnable, RESULT_LINGER_MS)
            return
        }
        stopFlow()
        handler.removeCallbacks(hideRunnable)
        detailText.text = message
        if (message.isBlank()) return
        flowing = message
        detailText.measure(
            MeasureSpec.makeMeasureSpec(detailText.maxWidth, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val fixedWidth = detailText.measuredWidth
        val lp = detailText.layoutParams
        val ends = WORD.findAll(message).map { it.range.last + 1 }.toList()
        detailText.layoutParams = lp.apply { width = fixedWidth }
        flowEnds = ends.toIntArray()
        shownWords = 0
        detailText.text = ""
        handler.post(flowRunnable)
    }

    /** Puts out the next word of the result, then asks for the one after it. */
    private fun flowWord() {
        val message = flowing ?: return
        if (shownWords >= flowEnds.size) return
        val end = flowEnds[shownWords++]
        detailText.text = message.substring(0, end)
        if (shownWords < flowEnds.size) {
            // A breath at the end of a sentence, else about thirty words a second.
            val pause = if (message[end - 1] in SENTENCE_END) 110L else 28L
            handler.postDelayed(flowRunnable, pause)
        } else {
            handler.postDelayed(hideRunnable, RESULT_LINGER_MS)
        }
    }

    private fun stopFlow() {
        handler.removeCallbacks(flowRunnable)
        flowing = null
        flowEnds = IntArray(0)
        shownWords = 0
        // A question or an instruction is as wide as its own lines.
        val lp = detailText.layoutParams
        if (lp.width != WRAP) detailText.layoutParams = lp.apply { width = WRAP }
    }

    /** Keeps a panel that changed size where it belongs: in its corner, or at least on the screen. */
    private fun keepPlaced() {
        if (!attached || root.height == placedHeight) return
        placedHeight = root.height
        val corner = prefs.getString("corner", null)
        if (!minimized && corner != null) placeInCorner(corner) else relayout()
    }

    private fun show(newMode: Mode) {
        if (failed) return
        mode = newMode
        placedHeight = -1
        if (newMode == Mode.CONFIRM) {
            detailBlock.removeAllViews()
            detailBlock.addView(detailScroll)
            detailBlock.addView(confirmRow)
        } else if (newMode == Mode.GUIDE) {
            detailBlock.removeAllViews()
            detailBlock.addView(detailScroll)
            detailBlock.addView(guideRow)
        } else if (newMode == Mode.ASK) {
            detailBlock.removeAllViews()
            detailBlock.addView(detailScroll)
            detailBlock.addView(askRow)
        } else {
            detailBlock.removeAllViews()
            // A result that says something is read in the scrolled card; it carries the text down when long.
            if (newMode == Mode.RESULT && detailText.text.isNotBlank()) detailBlock.addView(detailScroll)
        }
        detailBlock.setPadding(0, if (newMode == Mode.PILL || (newMode == Mode.RESULT && detailBlock.childCount == 0)) 0 else dp(4), 0, dp(2))
        setFocusable(newMode == Mode.ASK)
        // Only the pill can be minimized; a card that asks for something has to be whole.
        val edge = if (newMode == Mode.PILL) prefs.getString("min", null) else null
        val wasMinimized = minimized
        minimized = edge != null
        if (minimized != wasMinimized) {
            for (part in expandedParts) part.visibility = if (minimized) View.GONE else View.VISIBLE
            if (!minimized) {
                params.x = prefs.getInt("x", dp(12))
                params.y = prefs.getInt("y", dp(96))
            }
        }
        if (!attached) {
            params.x = prefs.getInt("x", dp(12))
            params.y = prefs.getInt("y", dp(96))
            try {
                windowManager.addView(root, params)
                attached = true
            } catch (e: Exception) {
                // Some ROMs refuse overlays even from an accessibility service; the app itself still works.
                failed = true
                android.util.Log.w(TAG, "Overlay unavailable", e)
            }
        } else {
            relayout()
        }
        // A pinned panel follows its corner when it grows or shrinks; the size is known only after layout.
        // A minimized tab sits at its edge; a pinned panel follows its corner. Both need the laid-out size.
        val min = prefs.getString("min", null)
        if (min != null) root.post { dock(min) } else prefs.getString("corner", null)?.let { pinned -> root.post { placeInCorner(pinned) } }
        if (newMode == Mode.ASK && attached) focusInput()
        // A result is carried down as it is written, by flowResult().
        if (newMode != Mode.RESULT) {
            stopFlow()
            if (newMode == Mode.CONFIRM || newMode == Mode.GUIDE || newMode == Mode.ASK) scrollDialogue() else scrolledFor = null
        }
    }

    /**
     * Carries a dialogue that does not fit down slowly, starting a moment after it appears, so that all of
     * it can be read. One that fits is left alone.
     */
    private fun scrollDialogue() {
        autoScroll?.cancel()
        autoScroll = null
        val text = detailText.text.toString()
        if (text == scrolledFor) return
        scrolledFor = text
        // Twice posted: the first runs before the panel has been laid out when it has just been attached.
        root.post {
            detailScroll.post {
                val beyond = detailText.height - detailScroll.height
                if (beyond < dp(12) || !attached) return@post
                autoScroll = ValueAnimator.ofInt(0, beyond).apply {
                    startDelay = 1_500L
                    // About 28dp a second: as fast as a person reads.
                    duration = (beyond * 1000L / dp(28)).coerceAtLeast(1_500L)
                    interpolator = LinearInterpolator()
                    addUpdateListener { detailScroll.scrollTo(0, it.animatedValue as Int) }
                    start()
                }
            }
        }
    }

    private fun setFocusable(focusable: Boolean) {
        val flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        if (params.flags != flags) params.flags = flags
    }

    private fun focusInput() {
        inputText.requestFocus()
        val imm = service.getSystemService(InputMethodManager::class.java)
        inputText.post { imm?.showSoftInput(inputText, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun relayout() {
        if (!attached) return
        val limit = (service.screenHeight - root.height - dp(24)).coerceAtLeast(0)
        params.y = params.y.coerceAtMost(limit)
        try {
            windowManager.updateViewLayout(root, params)
        } catch (e: Exception) {
            attached = false
        }
    }

    /**
     * Moves the panel to a screen corner for the agent, and keeps it there while the panel changes size.
     * Returns null when this device refuses to show the overlay at all, else a note for the transcript:
     * "" when the panel is where it was asked to be.
     */
    suspend fun moveTo(corner: String): String? {
        if (failed) return null
        prefs.edit().putString("corner", corner).apply()
        // A panel that is not on screen (any more) is put back; show() applies the corner once it is laid out.
        if (!attached) show(mode)
        if (!attached) return ""
        if (!placeInCorner(corner)) {
            // Not laid out yet: give it a couple of frames, then try the saved corner once more.
            awaitFrames(2)
            if (!placeInCorner(corner)) return ""
        }
        return settlePosition(params.x, params.y)
    }

    /** Where [corner] is for the panel's current size; false when the panel is not shown or not laid out yet. */
    private fun placeInCorner(corner: String): Boolean {
        if (!attached || root.width == 0 || root.height == 0) return false
        val maxX = (service.screenWidth - root.width - dp(12)).coerceAtLeast(0)
        val maxY = (service.screenHeight - root.height - dp(48)).coerceAtLeast(0)
        val x = if (corner.endsWith("right")) maxX else dp(12)
        val y = if (corner.endsWith("bottom")) maxY else dp(96).coerceAtMost(maxY)
        place(x, y, corner)
        return true
    }

    private fun place(x: Int, y: Int, corner: String) {
        params.x = x
        params.y = y
        prefs.edit().putString("corner", corner).putInt("x", x).putInt("y", y).apply()
        relayout()
    }

    private fun positionOnScreen(): Pair<Int, Int> {
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        return at[0] to at[1]
    }

    private fun near(at: Pair<Int, Int>, x: Int, y: Int): Boolean =
        Math.abs(at.first - x) <= dp(6) && Math.abs(at.second - y) <= dp(6)

    /**
     * Waits until the last move has been laid out and checks where the panel really is. When the window
     * manager left it elsewhere, the window is attached again at the wanted place and, if it is still off
     * by a fixed amount, shifted by that amount. Returns "" when the panel is where it was asked to be,
     * else a note saying what had to be done and where it ended up.
     */
    private suspend fun settlePosition(wantedX: Int, wantedY: Int): String {
        if (!attached) return ""
        awaitFrames(2)
        var at = positionOnScreen()
        if (near(at, wantedX, wantedY)) return ""
        android.util.Log.w(TAG, "Panel not where asked: wanted ($wantedX, $wantedY), is $at, " +
            "panel ${root.width}x${root.height}, screen ${service.screenWidth}x${service.screenHeight}")
        // Attached again: the position asked for when a window is added is honoured more reliably.
        try {
            windowManager.removeViewImmediate(root)
        } catch (e: Exception) {
            // already gone
        }
        attached = false
        params.x = wantedX
        params.y = wantedY
        try {
            windowManager.addView(root, params)
            attached = true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Panel could not be re-attached", e)
            return " (the panel was lost while moving it)"
        }
        awaitFrames(2)
        at = positionOnScreen()
        if (near(at, wantedX, wantedY)) return ""
        val how = "the window had to be attached again to move it"
        params.x = wantedX + (wantedX - at.first)
        params.y = wantedY + (wantedY - at.second)
        relayout()
        awaitFrames(2)
        at = positionOnScreen()
        if (near(at, wantedX, wantedY)) return " ($how)"
        return " ($how and it is still at ($at.first, $at.second) instead of ($wantedX, $wantedY); " +
            "panel ${root.width}x${root.height} px on a ${service.screenWidth}x${service.screenHeight} screen)"
    }

    /**
     * Shrinks the panel to a tab at the left or right edge of the screen (the nearer one when [side] names
     * neither), keeping its stop button. It stays there until restorePanel(), a tap on the fish, or a card
     * that needs the user.
     */
    fun minimizeTo(side: String?): Boolean {
        if (failed) return false
        if (!attached) show(mode)
        val edge = side?.lowercase()?.takeIf { it == "left" || it == "right" }
            ?: if (params.x + root.width / 2 < service.screenWidth / 2) "left" else "right"
        prefs.edit().putString("min", edge).apply()
        show(mode)
        return true
    }

    /** Undoes minimizeTo(). Returns where the panel is now, or null when it was not minimized. */
    fun restorePanel(): String? {
        if (!minimized) return null
        prefs.edit().remove("min").apply()
        show(mode)
        val corner = prefs.getString("corner", null)
        return if (corner == null) "back at its old place" else "pinned to the ${corner.replace('_', ' ')} corner"
    }

    private fun dock(side: String) {
        if (!attached || root.width == 0 || root.height == 0) return
        params.x = if (side == "left") 0 else (service.screenWidth - root.width).coerceAtLeast(0)
        params.y = ((service.screenHeight - root.height) / 2).coerceAtLeast(0)
        relayout()
    }

    /** Where the panel is: "minimize_left"/"minimize_right", its pinned corner, or null when free-floating or not shown. */
    fun corner(): String? {
        if (!attached) return null
        return prefs.getString("min", null)?.let { "minimize_$it" } ?: prefs.getString("corner", null)
    }

    private fun openApp() {
        val open = service.packageManager.getLaunchIntentForPackage(service.packageName) ?: return
        service.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun submit() {
        val answer = inputText.text?.toString()?.trim().orEmpty()
        if (answer.isEmpty()) return
        inputText.setText("")
        AgentEngine.send(service, answer)
    }

    // --------------------------------------------------------------------- lifecycle

    /**
     * Waits until the hidden state has gone through a traversal, so that the window manager stops delivering
     * touches to the panel, then a moment longer for the input system to catch up. Returns at once when the
     * panel is not on screen.
     */
    suspend fun awaitHidden() {
        if (!attached || !suspended) return
        awaitFrames(1)
        delay(50L)
    }

    /** Resumes after [frames] more traversals, at the latest after half a second. */
    private suspend fun awaitFrames(frames: Int) {
        repeat(frames) {
            withTimeoutOrNull(500L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    // onPreDraw runs in every traversal, after the window manager was told about the change.
                    val listener = object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            root.viewTreeObserver.removeOnPreDrawListener(this)
                            if (cont.isActive) cont.resume(Unit)
                            return true
                        }
                    }
                    root.viewTreeObserver.addOnPreDrawListener(listener)
                    cont.invokeOnCancellation { root.viewTreeObserver.removeOnPreDrawListener(listener) }
                    root.invalidate()
                }
            }
        }
    }

    fun hide() {
        handler.removeCallbacks(hideRunnable)
        stopFlow()
        if (!attached) return
        try {
            windowManager.removeViewImmediate(root)
        } catch (e: Exception) {
            // already gone
        }
        attached = false
    }

    /** Hidden for the duration of an injected gesture so the overlay cannot be tapped by mistake. */
    fun setSuspended(value: Boolean) {
        if (suspended == value) return
        suspended = value
        root.visibility = if (value) View.INVISIBLE else View.VISIBLE
    }

    companion object {
        private const val TAG = "AnchovyOverlay"

        private const val WRAP = WindowManager.LayoutParams.WRAP_CONTENT

        private const val MATCH_PARENT = WindowManager.LayoutParams.MATCH_PARENT

        /** How long the result stays once its last word is out. */
        private const val RESULT_LINGER_MS = 8_000L

        private val WORD = Regex("\\S+")

        private const val SENTENCE_END = ".!?。！？…"

        private const val COLOR_RUNNING = 0xFF6EC1FF.toInt()
        private const val COLOR_CONFIRM = 0xFFFFB74D.toInt()
        private const val COLOR_ASK = 0xFFBA68C8.toInt()
        private const val COLOR_GUIDE = 0xFF4DD0C4.toInt()
        private const val COLOR_DONE = 0xFF81C784.toInt()
        private const val COLOR_FAILED = 0xFFE57373.toInt()
        private const val COLOR_ACTION = 0xFF2F6FB5.toInt()

        fun lastMessage(state: AgentState): String {
            val last = state.entries.lastOrNull() ?: return ""
            return when (last) {
                is Entry.Step -> last.outcome.lineSequence().lastOrNull().orEmpty()
                is Entry.Notice -> last.text.lineSequence().firstOrNull().orEmpty()
                is Entry.UserText -> last.text
            }
        }
    }
}
