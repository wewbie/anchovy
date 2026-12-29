package com.anchovy.agent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

enum class Status {
    Idle, Running, WaitingConfirmation, WaitingForUser, Guide, Done, Failed, Cancelled;

    val isBusy: Boolean get() = this == Running || this == WaitingConfirmation || this == WaitingForUser || this == Guide
}

sealed class Entry {
    abstract val id: Long

    data class UserText(override val id: Long, val text: String) : Entry()

    data class Step(
        override val id: Long,
        val number: Int,
        val thought: String,
        val action: String,
        val outcome: String,
        val thumb: Bitmap?,
        /** Tokens reported by the model provider for the decision that produced this step. */
        val tokens: LlmClient.TokenUsage? = null,
    ) : Entry()

    data class Notice(override val id: Long, val text: String, val isError: Boolean) : Entry()
}

data class AgentState(
    val status: Status = Status.Idle,
    val entries: List<Entry> = emptyList(),
    /** Text shown in the approval card, or the agent's question while it waits for the user. */
    val prompt: String? = null,
    /** Wall-clock time at which the task reached a terminal status. */
    val finishedAt: Long = 0L,
    /** The task has its outcome and the recap is being written to phone memory. */
    val concluding: Boolean = false,
)

data class AppEntry(val label: String, val packageName: String)

/** Everything known about the screen at one step. */
class Snapshot(
    val shot: AgentAccessibilityService.Shot,
    val elements: List<UiElement>,
    val hasPassword: Boolean,
    val packageName: String,
) {
    fun findById(id: String): UiElement? = elements.firstOrNull { it.id == id }

    /** Smallest listed element containing the screenshot point. */
    fun elementAt(x: Int, y: Int): UiElement? {
        val sx = x / shot.scale
        val sy = y / shot.scale
        return elements.filter { it.rect.contains(sx.toInt(), sy.toInt()) }.minByOrNull { it.rect.width().toLong() * it.rect.height() }
    }

    fun labelOf(id: String?): String = id?.let { findById(it)?.label } ?: ""
}

/**
 * The agent loop: capture screen → ask the model → (confirm) → act → repeat.
 * Lives in a process-wide scope so the task keeps running while this app is in the background.
 */
object AgentEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(AgentState())
    val state: StateFlow<AgentState> = _state.asStateFlow()

    private var job: Job? = null
    private var nextId = 0L
    /** Reads assistant-mode instructions aloud while a task runs; null the rest of the time. */
    private var speaker: Speaker? = null
    private var confirmGate: CompletableDeferred<Boolean>? = null
    private var replyGate: CompletableDeferred<String>? = null
    /** Text the read_page action collected for the model; sent with the next step message, then dropped. */
    private var pageText: String? = null

    class TaskFailure(message: String) : Exception(message)

    /** Package-name fragments of payment/banking apps: their screens are never uploaded without approval. */
    private val SENSITIVE_PACKAGES = listOf(
        "alipay", "unionpay", "icbc", "ccb", "abchina", "bankcomm", "bankofchina", "cmbchina", "psbc",
        "cib", "spdb", "cmbc", "cebbank", "pingan", "ecitic", "bank",
    )

    /** Starts a task, or answers the agent's question if it is waiting for the user. */
    fun send(context: Context, text: String) {
        val message = text.trim()
        if (message.isEmpty()) return
        if (_state.value.status == Status.WaitingForUser || _state.value.status == Status.Guide) {
            replyGate?.complete(message)
        } else {
            start(context, message)
        }
    }

    /** The user tapped Done in the floating panel: the instructed step is done, so look at the screen again. */
    fun stepDone() {
        if (_state.value.status == Status.Guide) replyGate?.complete("")
    }

    fun start(context: Context, goal: String) {
        if (goal.isBlank() || _state.value.status.isBusy) return
        val appContext = context.applicationContext
        job = scope.launch { runTask(appContext, goal.trim()) }
    }

    /**
     * Something said to the agent from outside the chat (the microphone on the floating panel): an answer
     * while it waits for one, or a new instruction. A task still running is interrupted by it: it is
     * stopped the way the stop button stops it, and the words become the task instead.
     */
    fun interrupt(context: Context, text: String) {
        val message = text.trim()
        if (message.isEmpty()) return
        val status = _state.value.status
        if (status == Status.WaitingForUser || status == Status.Guide) {
            replyGate?.complete(message)
            return
        }
        if (status.isBusy) stop()
        start(context, message)
    }

    fun stop() {
        val current = job ?: return
        if (_state.value.status.isBusy) _state.update { it.copy(status = Status.Cancelled, prompt = null) }
        current.cancel()
    }

    fun confirm(approve: Boolean) {
        confirmGate?.complete(approve)
    }

    // --------------------------------------------------------------------- task loop

    private suspend fun runTask(context: Context, goal: String) {
        val myJob = coroutineContext[Job]
        val settings = SettingsStore.load(context)
        // What the user reads during the task; the model's own prompts stay in English.
        val t = Language.from(settings.language).strings
        val language = Language.from(settings.language)
        _state.value = AgentState(status = Status.Running, entries = listOf(Entry.UserText(newId(), goal)))
        pageText = null
        var finished = Status.Failed
        // Declared outside the try: the recap below runs from the catch blocks too.
        val history = ArrayList<String>()
        val appsSeen = LinkedHashSet<String>()
        var resultLine = "Result: the step limit was reached without completing the goal."
        // Set only once its step was carried out, so it is also the record of a complete step after a cancel.
        var pendingLine: String? = null
        // What the model intended with the pending step, so the recap can tell a bad plan from a bad aim.
        var pendingThought: String? = null
        // Why a task that failed was stopped, in the agent's words; null when nothing stopped it from outside.
        var stoppedBecause: String? = null
        var memoryNotes: List<MemoryNote> = emptyList()
        // Over every model call of the task, the recap's included.
        var usedPrompt = 0
        var usedCompletion = 0
        var calls = 0

        /**
         * Saves what the task taught and reports the token use. Called from every exit: failures teach most,
         * so a task that was stopped from outside (stuck in a loop, a sensitive screen, the user's cancel, ...)
         * is recapped too, from a single step on. [say] receives the lines to show in the chat, so a recap that
         * runs after its task was cancelled can hold them back. A failed recap never fails the task; [learn]
         * sees to that.
         */
        suspend fun recap(transcript: List<String>, say: (String) -> Unit) {
            // The task has its outcome; until the recap is in, the chat shows that Anchovy is still
            // jotting it down. Only for this task's own state: one started meanwhile has its own.
            val mine = job === myJob && (_state.value.status == Status.Running || _state.value.status == Status.Cancelled)
            if (mine) _state.update { it.copy(concluding = true) }
            try {
                val minimum = if (resultLine.startsWith(Prompt.SUCCESS_RESULT)) MIN_STEPS_TO_LEARN else MIN_STEPS_TO_LEARN_FROM_FAILURE
                if (transcript.size >= minimum) {
                    learn(context, settings, goal, transcript, resultLine, appsSeen, memoryNotes, stoppedBecause, say, t)?.let {
                        usedPrompt += it.prompt
                        usedCompletion += it.completion
                        calls++
                    }
                }
                if (calls > 0) say(
                    t.tokens(formatCount(usedPrompt + usedCompletion), calls, formatCount(usedPrompt), formatCount(usedCompletion)),
                )
            } finally {
                if (mine) _state.update { it.copy(concluding = false) }
            }
        }

        try {
            if (!settings.isConfigured) {
                throw TaskFailure(t.notConfigured)
            }
            val firstService = AgentAccessibilityService.instance
                ?: throw TaskFailure(t.serviceOffFailure)
            AgentNotifications.showRunning(context)
            // The speech engine takes a moment to start: have it ready before the first instruction.
            if (settings.assistantMode && settings.speakInstructions) speaker = Speaker(context, settings.speechRateInRange())
            val apps = installedApps(context)
            val system = Prompt.system(apps, settings.attachTree, FileStore.location(context), assist = settings.assistantMode, language = language.promptName)
            // Notes from earlier tasks, loaded once; a task started meanwhile is not picked up.
            memoryNotes = PhoneMemory.parse(PhoneMemoryStore.load(context))
            val maxSteps = settings.maxSteps.coerceIn(1, 250)
            var previousScreen: String? = null
            var previousAction: String? = null
            var sameActionCount = 0
            // True while the pending step moved our panel, which is not part of the app's screen signature.
            var pendingMovesPanel = false
            // The agent minimizes the panel for one step only: the step after `minimizedUntilStep`.
            var minimizedUntilStep = 0
            var settleMs = DEFAULT_LOAD_MS
            var invalidReplies = 0
            var failedInARow = 0
            var outcome: Status? = null
            // The model's working memory, replaced by each valid reply that carries one; it dies with the task.
            var taskNote: String? = null

            for (step in 1..maxSteps) {
                // Give animations and page loads a moment to settle before looking at the screen:
                // the previous action's estimated load time, instead of a fixed pause every step.
                delay(if (step == 1) 700L else settleMs)

                val service = AgentAccessibilityService.instance
                    ?: throw TaskFailure(t.serviceLost)
                // The panel was minimized for the step just done; put it back before the next one.
                if (step - 1 == minimizedUntilStep) service.restorePanel()?.let {
                    history.add("Anchovy panel: brought back, now $it. Move or minimize it again if it is in the way.")
                }
                val shot = service.captureScreenshot(settings.imageMaxSide)
                val root = service.rootInActiveWindow
                val read = ScreenReader.readTree(root)
                val snapshot = Snapshot(shot, read.elements, read.hasPassword, root?.packageName?.toString().orEmpty())
                if (snapshot.packageName.isNotEmpty()) appsSeen.add(snapshot.packageName)
                val screen = ScreenReader.signature(read.elements, snapshot.packageName)
                val screenChanged = previousScreen != null && screen != previousScreen
                pendingLine?.let {
                    val unchanged = if (screenChanged || pendingMovesPanel) "" else
                        " (the screen did not change${pendingThought?.let { t -> "; the plan had been: $t" }.orEmpty()})"
                    history.add(it + unchanged)
                }
                pendingLine = null
                pendingThought = null
                pendingMovesPanel = false
                if (screenChanged) sameActionCount = 1
                previousScreen = screen

                val imageWidth = shot.bitmap.width
                val imageHeight = shot.bitmap.height
                val encoded = jpegBase64(shot.bitmap)
                val thumb = thumbnail(shot.bitmap)
                shot.bitmap.recycle()

                val sensitive = sensitiveReason(snapshot, t)
                if (sensitive != null && !askConfirmation(myJob, t.sensitiveQuestion(sensitive))) {
                    throw TaskFailure(t.stoppedSensitive(sensitive))
                }
                if (sameActionCount >= 3 && !screenChanged) {
                    throw TaskFailure(t.repeatedAction)
                }

                val elementList = if (settings.attachTree) ScreenReader.render(read.elements, shot.scale) else null
                val pageForModel = pageText?.let { text ->
                    if (text.length <= Prompt.MAX_PAGE_TEXT) text
                    else text.take(Prompt.MAX_PAGE_TEXT) +
                        "\n[… ${text.length - Prompt.MAX_PAGE_TEXT} more characters were read but not shown]"
                }
                val stepMessage = Prompt.step(
                    goal = goal,
                    history = history.takeLast(8),
                    step = step,
                    maxSteps = maxSteps,
                    imageWidth = imageWidth,
                    imageHeight = imageHeight,
                    packageName = snapshot.packageName,
                    elementList = elementList,
                    memory = PhoneMemory.relevant(memoryNotes, snapshot.packageName),
                    panelCorner = service.panelCorner(),
                    note = taskNote,
                    pageText = pageForModel,
                )
                val reply = LlmClient.complete(settings, system, stepMessage, encoded)
                // The page text was for this one model call; what matters has to live on in the model's note or a file.
                pageText = null
                reply.usage?.let {
                    usedPrompt += it.prompt
                    usedCompletion += it.completion
                    calls++
                }
                if (reply.truncated) {
                    invalidReplies++
                    if (invalidReplies >= 2) throw TaskFailure(t.cutOffTwice)
                    history.add(
                        "Step $step: your previous reply was cut off before it ended, so it could not be read. Send a " +
                            "shorter one: a brief thought, at most ${AgentLogic.MAX_FILE_CHARS} characters of file content " +
                            "(split longer text over several files), fewer than ${AgentLogic.MAX_PATH_POINTS} path points."
                    )
                    continue
                }
                val decision = AgentLogic.parseDecision(reply.content)
                if (decision == null) {
                    invalidReplies++
                    if (invalidReplies >= 2) throw TaskFailure(t.unreadableTwice(AgentLogic.explainInvalid(reply.content)?.let { " $it" }.orEmpty()))
                    history.add("Step $step: your previous reply was not a valid action - ${AgentLogic.explainInvalid(reply.content) ?: "it was not a single valid JSON action object"}. Send ONE JSON object in the required format.")
                    continue
                }

                decision.note?.let { taskNote = it }
                val targetLabel = AgentLogic.targetLabel(
                    decision,
                    findById = { snapshot.labelOf(it) },
                    elementAt = { x, y -> snapshot.elementAt(x, y)?.label ?: "" },
                )
                val description = AgentLogic.describe(decision, targetLabel, t)
                val risk = if (decision.action in setOf("tap", "long_press", "long_press_drag")) AgentLogic.riskyReason(targetLabel, t) else null

                // In assistant mode the user does every touch themselves, so risky taps need no approval.
                if ((!settings.assistantMode && settings.confirmEveryStep) || risk != null) {
                    val question = if (risk != null) t.riskyQuestion(description, risk) else t.confirmQuestion(description)
                    if (!askConfirmation(myJob, question)) {
                        addNotice(t.rejected(description), isError = false)
                        history.add("Step $step: wanted to $description, but the user rejected it. Do not repeat it; choose another approach or finish.")
                        // The minimized panel stays away until that step has really been taken.
                        if (step == minimizedUntilStep) minimizedUntilStep++
                        previousAction = null
                        sameActionCount = 0
                        continue
                    }
                }

                when (decision.action) {
                    "done" -> {
                        addStep(step, decision, description, t.completed(decision.message.orEmpty()), thumb, reply.usage)
                        resultLine = "Result: the agent reported the goal complete. ${decision.message.orEmpty()}"
                        outcome = Status.Done
                        break
                    }
                    "fail" -> {
                        addStep(step, decision, description, t.gaveUp(decision.message.orEmpty()), thumb, reply.usage)
                        resultLine = "Result: the agent gave up. ${decision.message.orEmpty()}"
                        outcome = Status.Failed
                        break
                    }
                    "ask_user" -> {
                        val answer = askUser(myJob, decision.message.orEmpty())
                        addStep(step, decision, description, t.asked(decision.message.orEmpty(), answer), thumb, reply.usage)
                        history.add("Step $step: asked the user \"${decision.message}\" - the user answered: \"$answer\"")
                    }
                    else -> {
                        val instruction = if (settings.assistantMode && decision.action !in AgentLogic.GUIDED_BY_AGENT) {
                            AgentLogic.instruction(decision, description, t)
                        } else null
                        // A guided step is on screen while the user does it; a carried-out one only once it is over.
                        val guided = instruction?.let { addStep(step, decision, description, t.yourTurnOutcome(it), thumb, reply.usage) }
                        val result = if (instruction == null) {
                            execute(context, service, decision, snapshot, t)
                        } else {
                            val (remark, byItself) = guideUser(myJob, service, instruction, settings, language)
                            val done = if (remark == null) {
                                if (byItself) t.doneByYouAuto else t.doneByYou
                            } else t.youReplied(remark)
                            setStepOutcome(guided!!, done)
                            "done by the user" + if (remark != null) ", who said: \"$remark\"" else ""
                        }
                        // In automatic mode the step is listed once it is over.
                        if (guided == null) addStep(step, decision, description, result, thumb, reply.usage)
                        // Two failures in a row: tell the model to keep going instead of letting it give up.
                        failedInARow = if (result.startsWith(t.failed)) failedInARow + 1 else 0
                        pendingThought = decision.thought
                        pendingLine = "Step $step: $description -> $result" +
                            if (failedInARow >= 2) {
                                "\nNote: two actions in a row were unreachable. Do not give up: adjust the touch " +
                                    "position and try again, or go back a few steps (\"back\", or re-open the app) " +
                                    "and take another path. Use \"fail\" only after trying that."
                            } else ""
                        // A failed action loads nothing; otherwise wait for what the model expected.
                        settleMs = if (result.startsWith("failed")) 500L else AgentLogic.settleMs(decision, settings.patience)
                        // Moving the panel never changes the app, so repeating it is no sign of being stuck.
                        pendingMovesPanel = AgentLogic.movesPanel(decision)
                        if (decision.action == "minimize_panel") minimizedUntilStep = step + 1
                        val signature = AgentLogic.signature(decision).takeUnless { pendingMovesPanel }
                        sameActionCount = if (signature != null && signature == previousAction) sameActionCount + 1 else 1
                        previousAction = signature
                    }
                }
            }

            // The transcript is complete: the last step's result had no next screenshot to be checked against.
            finished = if (outcome == Status.Done) Status.Done else Status.Failed
            if (outcome == null) addNotice(t.stepLimit(maxSteps), isError = true)
            // The last step's result had no next screenshot to be checked against, so it is final as it stands.
            recap(history + listOfNotNull(pendingLine)) { addNotice(it, isError = false) }
        } catch (e: CancellationException) {
            finished = Status.Cancelled
            stoppedBecause = CANCELLED_BY_USER
            resultLine = "Result: the task was cancelled by the user before the agent finished it."
            val transcript = history + listOfNotNull(pendingLine)
            if (transcript.size >= MIN_STEPS_TO_LEARN_FROM_FAILURE) {
                // This coroutine is being cancelled, so the recap's model call has to run as its own job.
                scope.launch {
                    val lines = ArrayList<String>()
                    recap(transcript) { lines.add(it) }
                    // A task started meanwhile has replaced this transcript in the chat: leave that one alone.
                    if (job === myJob && _state.value.status == Status.Cancelled) {
                        _state.update { state ->
                            state.copy(entries = state.entries + lines.map { Entry.Notice(newId(), it, isError = false) })
                        }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            stoppedBecause = e.message ?: t.taskFailed
            addNotice(stoppedBecause!!, isError = true)
            resultLine = "Result: the task failed. $stoppedBecause"
            finished = Status.Failed
            // The transcript is cut short here: the pending step was never carried out.
            recap(history) { addNotice(it, isError = false) }
        } finally {
            confirmGate = null
            replyGate = null
            speaker?.close()
            speaker = null
            if (job === myJob) {
                val message = AgentOverlay.lastMessage(_state.value)
                _state.update { it.copy(status = finished, prompt = null, finishedAt = System.currentTimeMillis()) }
                if (finished != Status.Cancelled) AgentNotifications.showFinished(context, finished == Status.Done, message)
            }
        }
    }

    // --------------------------------------------------------------------- actions

    private suspend fun execute(context: Context, service: AgentAccessibilityService, d: Decision, snapshot: Snapshot, t: Strings): String {
        val scale = snapshot.shot.scale
        return when (d.action) {
            "tap", "long_press" -> {
                val element = d.target?.let { snapshot.findById(it) }
                val label = element?.let { " \"${it.label.ifEmpty { it.type }}\"" } ?: ""
                // A tap on a listed element goes through its node; the wording of what was done is the same either way.
                val done = { byPosition: Boolean -> if (d.action == "tap") t.tappedLabel(label, byPosition) else t.longPressedLabel(label, byPosition) }
                if (d.action == "tap" && element != null && service.clickNode(element.node)) {
                    done(false)
                } else {
                    val x: Float
                    val y: Float
                    if (element != null) {
                        x = element.rect.exactCenterX()
                        y = element.rect.exactCenterY()
                    } else if (d.x != null && d.y != null) {
                        x = d.x / scale
                        y = d.y / scale
                    } else {
                        return t.elementMissing(d.target.orEmpty())
                    }
                    val cx = x.coerceIn(1f, (service.screenWidth - 1).toFloat())
                    val cy = y.coerceIn(1f, (service.screenHeight - 1).toFloat())
                    if (d.action == "tap") service.tap(cx, cy) else service.longPress(cx, cy)
                    if (element != null) done(true) else if (d.action == "tap") t.tappedAt(d.x!!, d.y!!) else t.longPressedAt(d.x!!, d.y!!)
                }
            }
            "long_press_drag" -> {
                if (d.strokePoints != null) {
                    val w = (service.screenWidth - 1).toFloat()
                    val h = (service.screenHeight - 1).toFloat()
                    val points = d.strokePoints.map { (x, y) -> (x / scale).coerceIn(1f, w) to (y / scale).coerceIn(1f, h) }
                    // The finger waits on the first point first, as for any long press, then follows the rest.
                    service.longPressAlong(points)
                    return AgentLogic.describe(d, "", t)
                }
                val element = d.target?.let { snapshot.findById(it) }
                if (d.target != null && element == null) return t.elementMissing(d.target.orEmpty())
                val w = (service.screenWidth - 1).toFloat()
                val h = (service.screenHeight - 1).toFloat()
                val x = (element?.rect?.exactCenterX() ?: d.x!! / scale).coerceIn(1f, w)
                val y = (element?.rect?.exactCenterY() ?: d.y!! / scale).coerceIn(1f, h)
                val toX = (d.toX!! / scale).coerceIn(1f, w)
                val toY = (d.toY!! / scale).coerceIn(1f, h)
                service.longPressDrag(x, y, toX, toY, d.durationMs)
                AgentLogic.describe(d, element?.label.orEmpty(), t)
            }
            "type" -> type(context, service, d, snapshot, t)
            "swipe" -> {
                val direction = d.direction ?: "up"
                val w = service.screenWidth.toFloat()
                val h = service.screenHeight.toFloat()
                // A drawn stroke: one finger runs through the given points without lifting.
                if (d.strokePoints != null) {
                    val points = d.strokePoints.map { (x, y) -> (x / scale).coerceIn(1f, w - 1f) to (y / scale).coerceIn(1f, h - 1f) }
                    service.swipe(listOf(points), d.durationMs)
                    return AgentLogic.describe(d, "", t)
                }
                val vertical = direction == "up" || direction == "down"
                // A pinch or a turn starts around a point instead of moving across the screen.
                val around = direction == AgentLogic.PINCH_IN || direction == AgentLogic.PINCH_OUT || direction == AgentLogic.TURN
                // A diagonal such as down_left has no comfortable start of its own: the middle of the screen.
                val diagonal = direction in AgentLogic.SWIPE_DIRECTIONS && !vertical && direction != "left" && direction != "right"
                // Default start: a comfortable spot for a full-screen scroll.
                val sx = (if (d.x != null) d.x / scale else if (vertical || around || diagonal) 0.5f * w else if (direction == "right") 0.25f * w else 0.75f * w)
                    .coerceIn(0f, w - 1f)
                val sy = (if (d.y != null) d.y / scale else if (vertical) (if (direction == "up") 0.72f else 0.28f) * h else 0.5f * h)
                    .coerceIn(0f, h - 1f)
                val tx: Float
                val ty: Float
                if (around) {
                    tx = sx
                    ty = sy
                } else if (d.toX != null && d.toY != null) {
                    tx = (d.toX / scale).coerceIn(0f, w - 1f)
                    ty = (d.toY / scale).coerceIn(0f, h - 1f)
                } else {
                    // Each axis the direction names travels its share of the screen; the other one stays.
                    val dx = when {
                        "left" in direction -> -1f
                        "right" in direction -> 1f
                        else -> 0f
                    }
                    val dy = when {
                        "up" in direction -> -1f
                        "down" in direction -> 1f
                        else -> 0f
                    }
                    tx = (sx + dx * d.distance * w).coerceIn(0f, w - 1f)
                    ty = (sy + dy * d.distance * h).coerceIn(0f, h - 1f)
                }
                service.swipe(AgentLogic.fingerPaths(d, w, h, sx to sy, tx to ty), d.durationMs)
                if (d.fingers > 1 || d.pinch != null) AgentLogic.describe(d, "", t) else t.swiped(direction)
            }
            "back" -> if (service.back()) t.pressedBack else t.failedBack
            "home" -> if (service.home()) t.pressedHome else t.failedHome
            "open_app" -> openApp(context, d.app.orEmpty(), t)
            "move_panel" -> movePanel(service, d.corner.orEmpty(), t)
            "minimize_panel" -> minimizePanel(service, d.side, t)
            "write_file" -> {
                val text = d.content.orEmpty()
                if (text.length > AgentLogic.MAX_FILE_CHARS) t.textTooLong(text.length, AgentLogic.MAX_FILE_CHARS)
                else FileStore.write(context, d.path.orEmpty(), text)
            }
            "read_file" -> FileStore.read(context, d.path.orEmpty())
            "read_page" -> readPage(service, d, snapshot, t)
            "wait" -> {
                delay(2000L)
                t.waited
            }
            else -> t.unsupportedAction(d.action)
        }
    }

    // --------------------------------------------------------------------- reading a page

    /**
     * The read_page action: the text of the screen from the accessibility tree, every node in full.
     * With "scroll" it pages down through the content and adds what each screen brings that was not seen
     * yet, until the content stops moving or the page limit is reached. With "copy" (or by itself when the
     * tree has almost no text on a scrollable screen) it first tries the app's Select all + Copy, which
     * hands over the whole text of a browser page or document in one go. The collected text goes to
     * [pageText] for the next step message.
     */
    private suspend fun readPage(service: AgentAccessibilityService, d: Decision, snapshot: Snapshot, t: Strings): String {
        val firstScreen = ScreenReader.readPageText(service.rootInActiveWindow)
        if (d.copy || (firstScreen.length < COPY_FALLBACK_BELOW && hasScrollable(snapshot))) {
            val copied = copyPageText(service, snapshot)
            if (copied != null && copied.length > firstScreen.length) {
                val text = copied.take(ScreenReader.MAX_PAGE_CHARS)
                pageText = text
                return t.readPageRead(text.length) + t.readPageByCopy
            }
        }
        val maxScreens = if (d.scroll) (d.pages ?: AgentLogic.DEFAULT_READ_PAGES) else 1
        val collected = ArrayList<String>()
        val seen = HashSet<String>()
        var totalChars = 0
        fun addScreen(screenText: String): Int {
            // Lines already read on an earlier screen are overlap, not new text; within one screen repeats stay.
            val before = HashSet(seen)
            var added = 0
            for (line in screenText.lineSequence()) {
                val text = line.trim()
                if (text.isEmpty() || text in before || totalChars >= ScreenReader.MAX_PAGE_CHARS) continue
                collected.add(text)
                seen.add(text)
                totalChars += text.length + 1
                added++
            }
            return added
        }
        addScreen(firstScreen)
        var screens = 1
        var previousScreen = firstScreen
        val packageName = snapshot.packageName
        val width = service.screenWidth.toFloat()
        val height = service.screenHeight.toFloat()
        for (i in 1 until maxScreens) {
            if (totalChars >= ScreenReader.MAX_PAGE_CHARS) break
            // A full-screen scroll down: the same as a swipe up from the lower part of the screen.
            val sx = 0.5f * width
            val sy = 0.72f * height
            val ty = (sy - 0.55f * height).coerceAtLeast(1f)
            service.swipe(listOf(listOf(sx to sy, sx to ty)), 500L)
            delay(SCROLL_SETTLE_MS)
            val root = service.rootInActiveWindow ?: break
            if (root.packageName?.toString().orEmpty() != packageName) break
            val screenText = ScreenReader.readPageText(root)
            // The content did not move: the end of the page, or nothing here scrolls.
            if (screenText == previousScreen) break
            previousScreen = screenText
            if (addScreen(screenText) == 0) break
            screens++
        }
        if (collected.isEmpty()) return t.readPageEmpty
        val text = collected.joinToString("\n").take(ScreenReader.MAX_PAGE_CHARS)
        pageText = text
        return t.readPageRead(text.length) + (if (screens > 1) t.readPageScrolled(screens) else "")
    }

    /** Long-presses the biggest piece of text on screen and lets the app select and copy all of it. */
    private suspend fun copyPageText(service: AgentAccessibilityService, snapshot: Snapshot): String? {
        val target = snapshot.elements
            .filter { it.label.isNotEmpty() && !it.password && it.rect.width() > 0 && it.rect.height() > 0 }
            .maxWithOrNull(compareBy({ it.label.length }, { it.rect.width().toLong() * it.rect.height() }))
        val maxX = (service.screenWidth - 1).toFloat()
        val maxY = (service.screenHeight - 1).toFloat()
        val x = (target?.rect?.exactCenterX() ?: (service.screenWidth * 0.5f)).coerceIn(1f, maxX)
        val y = (target?.rect?.exactCenterY() ?: (service.screenHeight * 0.55f)).coerceIn(1f, maxY)
        return runCatching { service.copyTextAt(x, y) }.getOrNull()
    }

    private fun hasScrollable(snapshot: Snapshot): Boolean = snapshot.elements.any { it.scrollable }

    private suspend fun movePanel(service: AgentAccessibilityService, corner: String, t: Strings): String {
        val wasPinned = service.panelCorner()
        val note = service.movePanel(corner) ?: return t.panelUnavailable
        // Saying so spares the model from asking again for the corner the panel is already in.
        val already = if (corner == wasPinned) t.panelAlreadyThere else ""
        return t.panelMoved(t.cornerName(corner), already, note)
    }

    private fun minimizePanel(service: AgentAccessibilityService, side: String?, t: Strings): String {
        val before = service.panelCorner()
        if (!service.minimizePanel(side)) return t.panelUnavailable
        val edge = service.panelCorner()?.removePrefix("minimize_")?.let(t.sideName) ?: t.nearest
        val already = if (before?.startsWith("minimize_") == true) t.panelAlreadyMinimized else ""
        return t.panelMinimized(edge, already)
    }

    /**
     * Enters text into a field: by clipboard paste (the default), falling back to setting the text directly.
     * The field is the one the model named (by id, by point, or a field inside a named container), else the
     * focused one, else the only field on the screen. It is tapped like a user would when it is not focused,
     * and the text is checked afterwards; if it did not land, the field is tapped and it is tried once more.
     */
    private suspend fun type(context: Context, service: AgentAccessibilityService, d: Decision, snapshot: Snapshot, t: Strings): String {
        val text = d.text.orEmpty()
        val named = d.target?.let { snapshot.findById(it) }
        if (d.target != null && named == null) return t.elementMissing(d.target.orEmpty())
        val pointed = named ?: if (d.x != null && d.y != null) snapshot.elementAt(d.x, d.y) else null
        var wanted = pointed?.node?.let { if (pointed.editable) it else ScreenReader.editableInside(it) }
        val fields = snapshot.elements.filter { it.editable }
        var field = wanted ?: service.focusedInput() ?: fields.singleOrNull()?.node
            ?: return t.noField
        if (!field.isFocused) {
            tapField(service, field)
            delay(600L)
            field = service.focusedInput() ?: wanted?.let(::fresh) ?: fresh(field) ?: field
        }

        val wantsPaste = SettingsStore.load(context).pasteToType
        var how: String? = null
        for (attempt in 0..1) {
            if (attempt == 1) {
                // The text did not land: put the cursor in with a real tap and try again.
                if (!tapField(service, field)) break
                delay(600L)
                field = service.focusedInput() ?: field
            }
            if (wantsPaste && service.pasteInto(field, text)) {
                delay(400L)
                if (holds(field, text)) how = t.pasted
            }
            if (how == null && service.setText(field, text)) {
                delay(200L)
                if (holds(field, text)) how = if (wantsPaste) t.setDirectlyNoPaste else t.setDirectly
            }
            if (how != null) break
        }
        if (how == null) return t.textRejected

        var result = t.typed(text, how)
        if (d.submit) result += if (service.pressEnter(field)) t.pressedEnter else t.couldNotPressEnter
        return result
    }

    /** Taps the middle of a field on the screen, which gives it focus and the keyboard; false when it has no on-screen bounds. */
    private suspend fun tapField(service: AgentAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val x = rect.exactCenterX().coerceIn(1f, (service.screenWidth - 1).toFloat())
        val y = rect.exactCenterY().coerceIn(1f, (service.screenHeight - 1).toFloat())
        service.tap(x, y)
        return true
    }

    /** The same node with its current state, or null when it has left the screen. */
    private fun fresh(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = if (node.refresh()) node else null

    /** Whether the field shows the text now; a field that vanished meanwhile counts as empty. */
    private fun holds(field: AccessibilityNodeInfo, text: String): Boolean = fresh(field)?.text?.contains(text) == true

    private fun openApp(context: Context, query: String, t: Strings): String {
        val apps = installedApps(context)
        val q = query.trim()
        val app = apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.label.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.packageName.contains(q, ignoreCase = true) || it.label.contains(q, ignoreCase = true) }
            ?: return t.noMatchingApp(q)
        val intent: Intent = context.packageManager.getLaunchIntentForPackage(app.packageName)
            ?: return t.cannotLaunch(app.label)
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return t.opened(app.label, app.packageName)
    }

    private fun installedApps(context: Context): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = context.packageManager.queryIntentActivities(intent, 0)
        return resolved
            .mapNotNull { info ->
                val packageName = info.activityInfo?.packageName?.toString() ?: return@mapNotNull null
                if (packageName == Prompt.OWN_PACKAGE) return@mapNotNull null
                val label = runCatching { info.loadLabel(context.packageManager).toString() }.getOrDefault(packageName)
                AppEntry(label, packageName)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun sensitiveReason(snapshot: Snapshot, t: Strings): String? {
        if (snapshot.hasPassword) return t.passwordField
        val pkg = snapshot.packageName.lowercase()
        val hit = SENSITIVE_PACKAGES.firstOrNull { pkg.contains(it) }
        return if (hit != null) t.bankingApp(snapshot.packageName) else null
    }

    // --------------------------------------------------------------------- user interaction

    /** Pauses until the user approves or rejects in the app. */
    private suspend fun askConfirmation(myJob: Job?, question: String): Boolean {
        val gate = CompletableDeferred<Boolean>()
        confirmGate = gate
        _state.update { it.copy(status = Status.WaitingConfirmation, prompt = question) }
        try {
            return gate.await()
        } finally {
            if (confirmGate === gate) confirmGate = null
            if (job === myJob) _state.update { it.copy(status = Status.Running, prompt = null) }
        }
    }

    /**
     * Shows [instruction] in the floating panel and waits for the user to do it: until they tap Done, they
     * send a remark, or the screen has changed since the instruction and then stayed the same for a moment.
     * Returns the remark (null when they did as told) and whether the wait ended without Done being tapped.
     */
    private suspend fun guideUser(
        myJob: Job?,
        service: AgentAccessibilityService,
        instruction: String,
        settings: AppSettings,
        language: Language,
    ): Pair<String?, Boolean> {
        val gate = CompletableDeferred<String>()
        replyGate = gate
        _state.update { it.copy(status = Status.Guide, prompt = instruction) }
        // Cut off the previous instruction: this one is what counts now.
        speaker?.say(instruction, language)
        // What is on screen, for spotting the user's step without asking them for it.
        val screen = {
            service.rootInActiveWindow?.let { root ->
                ScreenReader.signature(ScreenReader.readTree(root).elements, root.packageName?.toString().orEmpty())
            }
        }
        var last = screen()
        var stableSince = System.currentTimeMillis()
        var changed = false
        try {
            while (true) {
                val remark = withTimeoutOrNull(GUIDE_POLL_MS) { gate.await() }
                if (remark != null) return remark to false
                // A remark that arrived as the wait ran out is not lost.
                if (gate.isCompleted) return gate.await() to false
                val now = screen()
                val time = System.currentTimeMillis()
                if (now != null && now != last) {
                    last = now
                    stableSince = time
                    changed = true
                }
                if (changed && time - stableSince >= GUIDE_STABLE_MS) return null to true
            }
        } finally {
            speaker?.stop()
            if (replyGate === gate) replyGate = null
            if (job === myJob) _state.update { it.copy(status = Status.Running, prompt = null) }
        }
    }

    /** Pauses until the user types an answer in the chat box. */
    private suspend fun askUser(myJob: Job?, question: String): String {
        val gate = CompletableDeferred<String>()
        replyGate = gate
        _state.update { it.copy(status = Status.WaitingForUser, prompt = question) }
        try {
            return gate.await()
        } finally {
            if (replyGate === gate) replyGate = null
            if (job === myJob) _state.update { it.copy(status = Status.Running, prompt = null) }
        }
    }

    // --------------------------------------------------------------------- state helpers

    private fun newId(): Long = ++nextId

    // --------------------------------------------------------------------- memory

    private const val MIN_STEPS_TO_LEARN = 2

    /** How often the screen is looked at while the user does an instructed step. */
    private const val GUIDE_POLL_MS = 400L

    /** A screen that changed since the instruction and then stayed the same this long counts as the step done. */
    private const val GUIDE_STABLE_MS = 3_000L

    /** Passed to the recap of a cancelled task, which stopped for a reason the transcript cannot show. */
    private const val CANCELLED_BY_USER =
        "the user cancelled it while it was running. The goal may already have been reached, or the user saw " +
            "the agent going the wrong way; the last step was never checked against the screen that followed."

    /** A failed task is recapped once it ran this many steps: one wrong turn is already a lesson. */
    private const val MIN_STEPS_TO_LEARN_FROM_FAILURE = 1

    /** read_page tries Select all + Copy by itself when the tree shows less text than this on a scrollable screen. */
    private const val COPY_FALLBACK_BELOW = 40

    /** Time given to the page to come to rest after read_page scrolls it. */
    private const val SCROLL_SETTLE_MS = 800L

    /**
     * One extra text-only model call that turns the transcript into notes for the memory file.
     * Returns the call's token usage, or null when the call failed (a failed update never fails the task).
     */
    private suspend fun learn(
        context: Context,
        settings: AppSettings,
        goal: String,
        transcript: List<String>,
        resultLine: String,
        appsSeen: Collection<String>,
        existing: List<MemoryNote>,
        stoppedBecause: String?,
        say: (String) -> Unit,
        t: Strings,
    ): LlmClient.TokenUsage? = try {
        val reply = LlmClient.complete(
            settings,
            LlmClient.memorySystem(),
            Prompt.learn(goal, transcript, resultLine, appsSeen, existing, stoppedBecause),
        )
        val fresh = PhoneMemory.parseLesson(reply.content, appsSeen)
        var added = 0
        withContext(Dispatchers.IO) {
            // Read the file again: the user may have edited it in the app while the task ran.
            val current = PhoneMemory.parse(PhoneMemoryStore.load(context))
            val merged = PhoneMemory.merge(current, fresh)
            added = merged.size - current.size
            if (added > 0) PhoneMemoryStore.save(context, PhoneMemory.render(merged))
        }
        val worked = fresh.count { PhoneMemory.outcome(it.text) == PhoneMemory.Outcome.Worked }
        val failed = fresh.count { PhoneMemory.outcome(it.text) == PhoneMemory.Outcome.Failed }
        val split = if (worked + failed > 0) t.workedFailed(worked, failed) else ""
        say(if (added > 0) t.recapSaved(added, split) else t.recapNothing)
        reply.usage
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        say(t.memoryNotUpdated(e.message.orEmpty()))
        null
    }

    private fun addNotice(text: String, isError: Boolean) {
        _state.update { it.copy(entries = it.entries + Entry.Notice(newId(), text, isError)) }
    }

    private fun addStep(step: Int, d: Decision, action: String, outcome: String, thumb: Bitmap?, tokens: LlmClient.TokenUsage?): Long {
        val id = newId()
        _state.update {
            it.copy(entries = it.entries + Entry.Step(id, step, d.thought, action, outcome, thumb, tokens))
        }
        return id
    }

    /** Replaces how a step ended, once a step that was listed while it was still being done is over. */
    private fun setStepOutcome(id: Long, outcome: String) {
        _state.update { state ->
            state.copy(entries = state.entries.map { if (it.id == id) (it as? Entry.Step)?.copy(outcome = outcome) ?: it else it })
        }
    }

    internal fun formatCount(value: Int): String = String.format(java.util.Locale.US, "%,d", value)

    private fun thumbnail(source: Bitmap): Bitmap {
        val width = 200
        val height = (source.height.toLong() * width / source.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    private fun jpegBase64(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
