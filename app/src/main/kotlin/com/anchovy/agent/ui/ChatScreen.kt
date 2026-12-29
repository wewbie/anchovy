package com.anchovy.agent.ui

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.anchovy.agent.AgentAccessibilityService
import com.anchovy.agent.AgentEngine
import com.anchovy.agent.CrashLog
import com.anchovy.agent.Entry
import com.anchovy.agent.LocalStrings
import com.anchovy.agent.OnDeviceRecognizer
import com.anchovy.agent.R
import com.anchovy.agent.SettingsStore
import com.anchovy.agent.SpeechModel
import com.anchovy.agent.SpeechResult
import com.anchovy.agent.Status
import com.anchovy.agent.VoiceInput
import com.anchovy.agent.VoiceInputStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a long press puts on the clipboard. */
private fun Entry.copyText(): String = when (this) {
    is Entry.UserText -> text
    is Entry.Notice -> text
    is Entry.Step -> buildString {
        if (thought.isNotBlank()) append(thought).append("\n\n")
        append(action)
        if (outcome.isNotBlank()) append("\n\n→ ").append(outcome)
    }
}

private val Suggestions = listOf(
    "Turn on dark mode",
    "Open Wi‑Fi settings",
    "Set an alarm for 7 am",
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(onOpenSettings: () -> Unit) {
    val state by AgentEngine.state.collectAsState()
    val context = LocalContext.current
    var serviceOn by remember { mutableStateOf(AgentAccessibilityService.instance != null) }
    var input by rememberSaveable { mutableStateOf("") }
    var crashLog by remember { mutableStateOf(CrashLog.read(context)) }
    val clipboard = LocalClipboardManager.current
    val t = LocalStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val copyEntry: (Entry) -> Unit = { entry ->
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        clipboard.setText(AnnotatedString(entry.copyText()))
        scope.launch { snackbarHostState.showSnackbar(t.copied) }
    }
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val voice by VoiceInput.state.collectAsState()
    var micAllowed by remember { mutableStateOf(VoiceInput.hasMicrophone(context)) }

    // The service is enabled in system settings, so re-check whenever the user comes back.
    // The microphone permission is granted in a dialog, and both are re-checked the same way.
    // Leaving the screen ends whatever was being listened to: nobody is there to see it.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    serviceOn = AgentAccessibilityService.instance != null
                    micAllowed = VoiceInput.hasMicrophone(context)
                }
                Lifecycle.Event.ON_STOP -> VoiceInput.cancel()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            VoiceInput.cancel()
        }
    }

    // Keyed on the last entry itself, so a step that gains its outcome counts as new too.
    LaunchedEffect(state.entries.size, state.entries.lastOrNull(), state.concluding) {
        // While the recap is being written, the indicator below the entries is the last thing in the list.
        val last = state.entries.lastIndex + if (state.concluding) 1 else 0
        if (last < 0) return@LaunchedEffect
        listState.animateScrollToItem(last)
        // Landing on the top of a card taller than the screen would hide the newest text, so carry on to its end.
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == last } ?: return@LaunchedEffect
        // (plus the list's own 12dp of space under the last card)
        val hidden = item.offset + item.size + with(density) { 12.dp.roundToPx() } - listState.layoutInfo.viewportSize.height
        if (hidden > 0) listState.animateScrollBy(hidden.toFloat())
    }

    val busy = state.status.isBusy
    val waitingForUser = state.status == Status.WaitingForUser
    val statusLabel = if (state.concluding) t.statusConcluding else when (state.status) {
        Status.Running -> t.statusRunning
        Status.WaitingConfirmation -> t.statusApproval
        Status.WaitingForUser -> t.statusWaiting
        Status.Guide -> t.statusYourTurn
        Status.Done -> t.statusDone
        Status.Failed -> t.statusStopped
        Status.Cancelled -> t.statusCancelled
        Status.Idle -> ""
    }

    // ------------------------------------------------------------------ speaking instead of typing

    /** Whether a message can go to the agent now; otherwise it stays in the box. */
    fun canSend(): Boolean = serviceOn && (!busy || waitingForUser || state.status == Status.Guide)

    fun say(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    /** What became of an utterance: sent as a message, or kept in the box when it cannot be sent now. */
    fun heard(result: SpeechResult, asked: Boolean) {
        val text = result.text
        if (text != null) {
            if (canSend()) AgentEngine.send(context, text) else input = text
        } else if (asked) {
            // Met with silence, the hands-free mode simply stays quiet; a press is told why nothing came of it.
            val problem = result.problem?.let(t.speechProblem) ?: t.nothingHeard
            // With what went wrong, so that one failure can be told from the next.
            say(if (result.detail == null) problem else "$problem (${result.detail})")
        }
    }

    /** Opens the microphone for one utterance; [asked] when the user pressed for it, not the hands-free mode. */
    fun listen(asked: Boolean) {
        if (!VoiceInput.start(context) { heard(it, asked) }) say(t.voiceUnavailable)
    }

    // What waiting for the permission prompt was worth, for when it is granted.
    var afterMicPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micAllowed = granted
        val next = afterMicPermission
        afterMicPermission = null
        if (granted) next?.invoke()
    }

    // True from the press of the microphone for as long as that press is a hold to talk.
    var holding by remember { mutableStateOf(false) }

    fun micDown() {
        // Only hands-free gets here while listening: a hold is still under the finger that started it.
        if (voice.listening) {
            VoiceInput.finish()
            return
        }
        holding = SettingsStore.load(context).voiceInput == VoiceInputStyle.Hold
        if (!micAllowed) {
            // Only a press asks for the microphone: it never opens by itself behind a permission prompt.
            if (!holding) afterMicPermission = { listen(asked = true) }
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        listen(asked = true)
    }

    fun micUp() {
        if (holding) VoiceInput.finish()
    }

    // Without a speech recognizer of its own, the phone needs the model, which takes a few seconds to load:
    // load it now, so the first utterance does not wait for it.
    LaunchedEffect(Unit) {
        if (!VoiceInput.hasPhoneRecognizer(context) && SpeechModel.isInstalled(context)) {
            withContext(Dispatchers.IO) { runCatching { OnDeviceRecognizer.get(context) } }
        }
    }

    // Hands-free: which of the agent's turns the microphone was opened after already.
    var autoQuestion by rememberSaveable { mutableLongStateOf(0L) }

    // Hands-free: while a task runs and it is the user's turn, the microphone opens by itself. It opens once
    // per turn: a turn met with silence waits for the button. A task that is done, failed or cancelled does
    // not open it again: only the microphone button starts the next task.
    LaunchedEffect(state.status, state.entries.lastOrNull()?.id) {
        if (SettingsStore.load(context).voiceInput != VoiceInputStyle.HandsFree) return@LaunchedEffect
        if (!micAllowed || input.isNotBlank() || voice.listening) return@LaunchedEffect
        val last = state.entries.lastOrNull() ?: return@LaunchedEffect
        if (state.status != Status.WaitingForUser || last.id == autoQuestion) return@LaunchedEffect
        autoQuestion = last.id
        listen(asked = false)
    }

    // Once a task is done, failed or cancelled, anything still listening stops: the microphone stays off
    // until the button is pressed again.
    LaunchedEffect(state.status) {
        if (!state.status.isBusy && voice.listening) VoiceInput.cancel()
    }

    // Typing takes over from speaking.
    LaunchedEffect(input) {
        if (input.isNotBlank() && voice.listening) VoiceInput.cancel()
    }

    SeaScaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AnchovyBadge(
                            size = 32.dp,
                            container = MaterialTheme.colorScheme.primary,
                            tint = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("Anchovy", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.width(10.dp))
                        // Takes the space that is left and shortens its label, so it never runs under the buttons.
                        if (statusLabel.isNotEmpty()) {
                            StatusChip(statusLabel, pulsing = busy, modifier = Modifier.weight(1f, fill = false))
                        }
                    }
                },
                actions = {
                    if (busy) {
                        IconButton(onClick = { AgentEngine.stop() }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = t.stopTask,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = t.settings)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding(),
            ) {
                if (!serviceOn) {
                    ServiceOffBanner(
                        onEnable = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }

                crashLog?.let { log ->
                    CrashBanner(
                        log = log,
                        onCopy = { clipboard.setText(AnnotatedString(log)) },
                        onDismiss = {
                            CrashLog.clear(context)
                            crashLog = null
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }

                if (state.entries.isEmpty()) {
                    EmptyState(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        onSuggestion = { input = it },
                        suggestions = t.suggestions,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(state.entries, key = { _, entry -> entry.id }) { index, entry ->
                            // With the recap still being written, the rail runs on down to the indicator.
                            EntryView(entry, isLastStep = index == state.entries.lastIndex && !state.concluding, onCopy = copyEntry)
                        }
                        if (state.concluding) {
                            item(key = "concluding") { ConcludingIndicator() }
                        }
                    }
                }

                state.prompt?.let { prompt ->
                    if (state.status == Status.WaitingConfirmation) {
                        ApprovalCard(
                            text = prompt,
                            onApprove = { AgentEngine.confirm(true) },
                            onReject = { AgentEngine.confirm(false) },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                }

                InputBar(
                    // While listening, the box shows what was heard so far.
                    value = if (voice.listening) voice.text else input,
                    onValueChange = {
                        if (voice.listening) VoiceInput.cancel()
                        input = it
                    },
                    placeholder = if (voice.listening && voice.text.isEmpty()) t.listeningPlaceholder
                        else if (waitingForUser) t.answerPlaceholder else t.taskPlaceholder,
                    // While a step is the user's to do, the box sends the agent a remark instead.
                    enabled = !busy || waitingForUser || state.status == Status.Guide,
                    sendEnabled = input.isNotBlank() && serviceOn && (!busy || waitingForUser || state.status == Status.Guide),
                    onSend = {
                        AgentEngine.send(context, input)
                        input = ""
                    },
                    listening = voice.listening,
                    onMicDown = ::micDown,
                    onMicUp = ::micUp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                )
            }
        }
    }
}

/** Buttons side by side that drop onto a new line when the screen or the text size leaves no room. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ButtonRow(content: @Composable () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** Shown after a crash, so the saved log can be copied out on phones with no other way to read it. */
@Composable
private fun CrashBanner(log: String, onCopy: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalStrings.current
    val header = log.lineSequence().take(3).joinToString(" · ")
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(10.dp))
                Text(t.crashedLastTime, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(2.dp))
            // The first lines of a stack trace can be very long; three lines is enough to recognise the crash.
            Text(header, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            ButtonRow {
                OutlinedButton(onClick = onDismiss, shape = CircleShape) { Text(t.dismiss) }
                Button(onClick = onCopy, shape = CircleShape) { Text(t.copyLog) }
            }
        }
    }
}

@Composable
private fun StatusChip(label: String, pulsing: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "status-pulse")
    val glow by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "glow",
    )
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = CircleShape,
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = if (pulsing) glow else 1f))
            )
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ServiceOffBanner(onEnable: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalStrings.current
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
            Spacer(Modifier.width(12.dp))
            Text(
                text = t.serviceOff,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = onEnable, shape = CircleShape) { Text(t.enable) }
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier, onSuggestion: (String) -> Unit, suggestions: List<String>) {
    val t = LocalStrings.current
    val transition = rememberInfiniteTransition(label = "swim")
    // Loop 0 → 2π and derive the bob and tilt from it so they stay in phase.
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(3600, easing = LinearEasing)),
        label = "phase",
    )
    val bob = (Math.sin(phase.toDouble()).toFloat() * 8f).dp
    val tilt = Math.sin((phase + 1.2f).toDouble()).toFloat() * 4f
    val bubbleProgress = (phase / (2f * Math.PI)).toFloat() % 1f

    // Scrollable, so that with the keyboard open the suggestions are still reachable instead of cut off.
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(contentAlignment = Alignment.Center) {
            // Soft halo behind the fish.
            Box(
                Modifier
                    .size(168.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0f),
                            )
                        )
                    )
            )
            Bubbles(
                progress = bubbleProgress,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-30).dp, y = 28.dp)
                    .size(56.dp),
            )
            AnchovyFish(
                modifier = Modifier
                    // An offset, not padding: the bob goes negative and padding must not.
                    .offset(y = -bob)
                    .size(width = 128.dp, height = 72.dp)
                    .graphicsLayer { rotationZ = tilt },
            )
        }
        Spacer(Modifier.height(24.dp))
        Text(
            t.emptyTitle,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            t.emptyBody,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        // Two per row at most, and a chip that does not fit gets a row of its own instead of being cut off.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            suggestions.forEach { SuggestionChip(it, onSuggestion) }
        }
    }
}

@Composable
private fun SuggestionChip(label: String, onClick: (String) -> Unit) {
    AssistChip(
        onClick = { onClick(label) },
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    )
}

@Composable
private fun InputBar(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    sendEnabled: Boolean,
    listening: Boolean,
    onMicDown: () -> Unit,
    onMicUp: () -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalStrings.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            MicButton(listening = listening, enabled = enabled, onDown = onMicDown, onUp = onMicUp)
            Spacer(Modifier.width(4.dp))
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text(placeholder, maxLines = 1) },
                maxLines = 4,
                enabled = enabled,
                shape = RoundedCornerShape(22.dp),
                textStyle = MaterialTheme.typography.bodyLarge,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                ),
            )
            Spacer(Modifier.width(4.dp))
            val sendColors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                disabledContentColor = MaterialTheme.colorScheme.outline,
            )
            Button(
                onClick = onSend,
                enabled = sendEnabled,
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                colors = sendColors,
                contentPadding = PaddingValues(0.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = t.send, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * The microphone button. A press opens the microphone; letting go ends the utterance when the setting is
 * "hold to talk", and does nothing when it is hands-free (a second press ends it then).
 */
@Composable
private fun MicButton(listening: Boolean, enabled: Boolean, onDown: () -> Unit, onUp: () -> Unit) {
    val t = LocalStrings.current
    val scheme = MaterialTheme.colorScheme
    val container = when {
        listening -> scheme.primary
        enabled -> scheme.surfaceContainerHigh
        else -> scheme.surfaceContainerHighest
    }
    val tint = when {
        listening -> scheme.onPrimary
        enabled -> scheme.onSurfaceVariant
        else -> scheme.outline
    }
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics {
                role = Role.Button
                contentDescription = if (listening) t.stopListeningContentDescription else t.micContentDescription
                if (!enabled) disabled()
                // A screen reader cannot hold a button: its click only presses it, and the next one ends it.
                onClick { onDown(); true }
            }
            .clip(CircleShape)
            .background(container)
            // Keyed on whether the button may be used: a hold that is under way ends when it stops being one.
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        awaitFirstDown(requireUnconsumed = false)
                        onDown()
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            // Letting go, or losing the touch: the utterance ends either way.
                            onUp()
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_mic), contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun ApprovalCard(text: String, onApprove: () -> Unit, onReject: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalStrings.current
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AnchovyBadge(
                    size = 28.dp,
                    container = MaterialTheme.colorScheme.tertiary,
                    tint = MaterialTheme.colorScheme.onTertiary,
                )
                Spacer(Modifier.width(10.dp))
                Text(t.approveTitle, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(10.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(14.dp))
            ButtonRow {
                OutlinedButton(onClick = onReject, shape = CircleShape) {
                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(t.reject)
                }
                Button(onClick = onApprove, shape = CircleShape) {
                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(t.allow)
                }
            }
        }
    }
}

@Composable
private fun EntryView(entry: Entry, isLastStep: Boolean, onCopy: (Entry) -> Unit) {
    // Long press the whole message to copy its text.
    val copyable = Modifier.combinedClickable(onClick = {}, onLongClick = { onCopy(entry) })
    when (entry) {
        is Entry.UserText -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(22.dp, 6.dp, 22.dp, 22.dp),
                // A share of the width, so long messages stay narrow on a phone and on a tablet alike.
                modifier = Modifier.fillMaxWidth(0.82f).then(copyable),
            ) {
                Text(entry.text, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }

        is Entry.Notice -> Surface(
            color = if (entry.isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
            contentColor = if (entry.isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().then(copyable),
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (entry.isError) Icons.Default.Warning else Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (entry.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                )
                Spacer(Modifier.width(10.dp))
                Text(entry.text, style = MaterialTheme.typography.bodyMedium)
            }
        }

        is Entry.Step -> StepCard(entry, isLastStep, copyable)
    }
}

/**
 * Shown at the foot of the steps once a task has its outcome, while the recap is written to phone
 * memory: an anchovy bobbing and turning among rising bubbles, at the end of the step rail, with dots
 * that keep coming while it thinks.
 */
@Composable
private fun ConcludingIndicator(modifier: Modifier = Modifier) {
    val t = LocalStrings.current
    val scheme = MaterialTheme.colorScheme
    val motion = rememberInfiniteTransition(label = "concluding")
    val swim by motion.animateFloat(
        -1f, 1f,
        infiniteRepeatable(tween(1300, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "swim",
    )
    val bob by motion.animateFloat(
        -1f, 1f,
        infiniteRepeatable(tween(460, easing = LinearEasing), RepeatMode.Reverse),
        label = "bob",
    )
    val bubbles by motion.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(1900, easing = LinearEasing)),
        label = "bubbles",
    )
    val dots by motion.animateFloat(
        0f, 3f,
        infiniteRepeatable(tween(1500, easing = LinearEasing)),
        label = "dots",
    )
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(32.dp).height(44.dp), contentAlignment = Alignment.Center) {
            Bubbles(
                progress = bubbles,
                color = scheme.secondary.copy(alpha = 0.55f),
                modifier = Modifier.size(width = 22.dp, height = 40.dp),
            )
            AnchovyFish(
                modifier = Modifier
                    .size(width = 26.dp, height = 18.dp)
                    .graphicsLayer {
                        translationX = swim * 4.dp.toPx()
                        translationY = bob * 2.dp.toPx()
                        // Turning with the swim, and a little extra wobble with each bob.
                        rotationZ = swim * 10f + swim * bob * 6f
                    },
                tint = scheme.primary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Surface(
            color = scheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, scheme.outlineVariant),
        ) {
            Text(
                text = t.concluding + ".".repeat(dots.toInt().coerceIn(0, 2) + 1),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** A step shown on a vertical rail: the anchovy badge marks each step, the line ties them together. */
@Composable
private fun StepCard(entry: Entry.Step, isLastStep: Boolean, copyable: Modifier) {
    val t = LocalStrings.current
    val failed = entry.outcome.startsWith(t.failed)
    val scheme = MaterialTheme.colorScheme
    val badgeContainer by animateFloatAsState(if (failed) 1f else 0f, label = "badge")
    // As tall as the card: the line is the rail's spare height, so it runs from the badge to the next step.
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Column(
            modifier = Modifier.width(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnchovyBadge(
                size = 28.dp,
                container = lerp(scheme.primaryContainer, scheme.errorContainer, badgeContainer),
                tint = lerp(scheme.onPrimaryContainer, scheme.onErrorContainer, badgeContainer),
            )
            if (!isLastStep) {
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .width(2.dp)
                        .weight(1f)
                        .background(scheme.outlineVariant, RoundedCornerShape(1.dp))
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Card(
            Modifier
                .weight(1f)
                // The gap to the next step, inside the row, so the rail runs through it.
                .padding(bottom = if (isLastStep) 0.dp else 10.dp)
                .then(copyable),
            colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
            border = BorderStroke(1.dp, scheme.outlineVariant),
        ) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        t.step(entry.number),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    entry.tokens?.let {
                        Spacer(Modifier.width(8.dp))
                        Surface(color = scheme.surfaceContainerHigh, shape = CircleShape) {
                            Text(
                                t.tokensShort(AgentEngine.formatCount(it.total)),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (entry.thought.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(entry.thought, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = scheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = entry.action,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (failed) Icons.Default.Warning else Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (failed) scheme.error else scheme.secondary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        entry.outcome,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failed) scheme.error else scheme.onSurfaceVariant,
                    )
                }
                entry.thumb?.let { thumb ->
                    Spacer(Modifier.height(10.dp))
                    // Tap to open it large; the thumbnail alone is too small to read.
                    var zoomed by remember(entry.id) { mutableStateOf(false) }
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = t.thumbContentDescription,
                        modifier = Modifier
                            .widthIn(max = 180.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))
                            .clickable { zoomed = true },
                        contentScale = ContentScale.FillWidth,
                    )
                    if (zoomed) ZoomDialog(thumb) { zoomed = false }
                }
            }
        }
    }
}

/** A screenshot shown full screen: pinch to zoom, drag to pan, double-tap to jump in or out, tap to close. */
@Composable
private fun ZoomDialog(bitmap: Bitmap, onDismiss: () -> Unit) {
    val t = LocalStrings.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Color.Black) {
            Box(Modifier.fillMaxSize()) {
                var scale by remember { mutableFloatStateOf(1f) }
                var offset by remember { mutableStateOf(Offset.Zero) }
                var boxSize by remember { mutableStateOf(IntSize.Zero) }
                fun reset() {
                    scale = 1f
                    offset = Offset.Zero
                }
                val image = remember(bitmap) { bitmap.asImageBitmap() }
                Image(
                    bitmap = image,
                    contentDescription = t.zoomContentDescription,
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { boxSize = it }
                        .clipToBounds()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                        // Zoom about the centre of the picture, then pan; the picture cannot leave the screen.
                        .transformable(rememberTransformableState { zoom, pan, _ ->
                            val next = (scale * zoom).coerceIn(1f, MAX_ZOOM)
                            val grown = next / scale
                            offset = Offset(offset.x * grown + pan.x, offset.y * grown + pan.y)
                            scale = next
                            val maxX = boxSize.width * (scale - 1f) / 2f
                            val maxY = boxSize.height * (scale - 1f) / 2f
                            offset = Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
                        })
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onDoubleTap = { at ->
                                    if (scale > 1f) {
                                        reset()
                                    } else {
                                        // Jump in on the spot that was tapped.
                                        scale = 2.5f
                                        val centre = Offset(boxSize.width / 2f, boxSize.height / 2f)
                                        offset = (centre - at) * (scale - 1f) * 0.6f
                                    }
                                },
                                onTap = { onDismiss() },
                            )
                        },
                    contentScale = ContentScale.Fit,
                )
                Text(
                    t.zoomHint,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        // Clear of the gesture bar, and never edge to edge on a narrow screen.
                        .systemBarsPadding()
                        .padding(horizontal = 24.dp, vertical = 24.dp),
                )
            }
        }
    }
}

private const val MAX_ZOOM = 8f
