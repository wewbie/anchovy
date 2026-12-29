package com.anchovy.agent.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.anchovy.agent.AgentAccessibilityService
import com.anchovy.agent.AgentLogic
import com.anchovy.agent.AppSettings
import com.anchovy.agent.Language
import com.anchovy.agent.LocalStrings
import com.anchovy.agent.ModelProfile
import com.anchovy.agent.PhoneMemory
import com.anchovy.agent.PhoneMemoryStore
import com.anchovy.agent.SPEECH_RATE_MAX
import com.anchovy.agent.SPEECH_RATE_MIN
import com.anchovy.agent.SettingsStore
import com.anchovy.agent.SpeechModel
import com.anchovy.agent.SpeechModelDownload
import com.anchovy.agent.VoiceInput
import com.anchovy.agent.VoiceInputStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onOpenMemory: () -> Unit) {
    val context = LocalContext.current
    val t = LocalStrings.current
    val serviceOn = AgentAccessibilityService.instance != null
    val memoryCount = remember { PhoneMemory.parse(PhoneMemoryStore.load(context)).size }
    // Always have a profile to type into, even on a fresh install.
    var settings by remember { mutableStateOf(SettingsStore.load(context).let { if (it.profiles.isEmpty()) it.withNewProfile() else it }) }

    fun update(next: AppSettings) {
        settings = next
        SettingsStore.save(context, next)
    }

    fun editModel(edit: (ModelProfile) -> ModelProfile) {
        update(settings.editActiveProfile(edit))
    }

    SeaScaffold(
        topBar = {
            TopAppBar(
                title = { Text(t.settings, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t.back)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // Kept below the title bar, and lifted above the keyboard, so no field is ever hidden.
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .clipToBounds()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SettingsCard {
                    SectionTitle(t.languageSection)
                    Text(
                        t.languageSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Each language is named in itself, so it can be found whatever the app is set to.
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Language.entries.forEach { language ->
                            FilterChip(
                                selected = language.tag == settings.language,
                                onClick = { update(settings.copy(language = language.tag)) },
                                label = { Text(language.ownName, maxLines = 1) },
                            )
                        }
                    }
                }

                SettingsCard {
                    SectionTitle(t.modelSection)
                    Text(
                        t.savedModels,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        settings.profiles.forEach { profile ->
                            val selected = profile.id == settings.activeProfileId
                            FilterChip(
                                selected = selected,
                                onClick = { update(settings.withActiveProfile(profile.id)) },
                                label = { Text(profile.label, maxLines = 1) },
                            )
                        }
                        AssistChip(
                            onClick = { update(settings.withActiveProfileCopied()) },
                            label = { Text(t.saveAsNew) },
                            leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        )
                    }
                    OutlinedTextField(
                        value = settings.activeProfile?.name.orEmpty(),
                        onValueChange = { name -> editModel { it.copy(name = name) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(t.profileName) },
                        placeholder = { Text(t.optional) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                    OutlinedTextField(
                        value = settings.baseUrl,
                        onValueChange = { baseUrl -> editModel { it.copy(baseUrl = baseUrl) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(t.baseUrl) },
                        placeholder = { Text("https://api.openai.com/v1") },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedTextField(
                        value = settings.model,
                        onValueChange = { model -> editModel { it.copy(model = model) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(t.model) },
                        placeholder = { Text(t.modelPlaceholder) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                    )
                    OutlinedTextField(
                        value = settings.apiKey,
                        onValueChange = { apiKey -> editModel { it.copy(apiKey = apiKey) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(t.apiKey) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.medium,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    TextButton(
                        onClick = { update(settings.withoutProfile(settings.activeProfileId.orEmpty())) },
                        enabled = settings.profiles.size > 1,
                    ) {
                        Text(t.deleteModel)
                    }
                    Text(
                        t.endpointNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SettingsCard {
                    SectionTitle(t.behaviourSection)
                    SwitchRow(
                        title = t.attachTreeTitle,
                        subtitle = t.attachTreeSubtitle,
                        checked = settings.attachTree,
                        onChange = { update(settings.copy(attachTree = it)) },
                    )
                    Divider()
                    SwitchRow(
                        title = t.confirmEveryStepTitle,
                        subtitle = t.confirmEveryStepSubtitle,
                        checked = settings.confirmEveryStep,
                        onChange = { update(settings.copy(confirmEveryStep = it)) },
                    )
                    Divider()
                    SwitchRow(
                        title = t.assistantModeTitle,
                        subtitle = t.assistantModeSubtitle,
                        checked = settings.assistantMode,
                        onChange = { update(settings.copy(assistantMode = it)) },
                    )
                    Divider()
                    SwitchRow(
                        title = t.speakTitle,
                        subtitle = t.speakSubtitle,
                        checked = settings.speakInstructions,
                        onChange = { update(settings.copy(speakInstructions = it)) },
                    )
                    StepperRow(
                        title = t.speechRate,
                        subtitle = t.speechRateSubtitle,
                        value = String.format(java.util.Locale.US, "%.2f×", settings.speechRateInRange()),
                        onMinus = { update(settings.copy(speechRate = previousQuarter(settings.speechRateInRange()))) },
                        onPlus = { update(settings.copy(speechRate = nextQuarter(settings.speechRateInRange()))) },
                    )
                    Slider(
                        value = settings.speechRateInRange(),
                        // A quarter step, snapped to, so that the number shown is one the buttons can reach too.
                        onValueChange = { update(settings.copy(speechRate = quarter(it))) },
                        valueRange = SPEECH_RATE_MIN..SPEECH_RATE_MAX,
                    )
                    Divider()
                    SwitchRow(
                        title = t.pasteTitle,
                        subtitle = t.pasteSubtitle,
                        checked = settings.pasteToType,
                        onChange = { update(settings.copy(pasteToType = it)) },
                    )
                    Divider()
                    StepperRow(
                        title = t.maxSteps,
                        value = "${settings.maxSteps}",
                        onMinus = { update(settings.copy(maxSteps = (settings.maxSteps - 1).coerceAtLeast(1))) },
                        onPlus = { update(settings.copy(maxSteps = (settings.maxSteps + 1).coerceAtMost(250))) },
                    )
                    // Tapping up to 250 one step at a time is slow; the slider jumps straight there.
                    Slider(
                        value = settings.maxSteps.toFloat(),
                        onValueChange = { update(settings.copy(maxSteps = it.toInt().coerceIn(1, 250))) },
                        valueRange = 1f..250f,
                    )
                    Divider()
                    StepperRow(
                        title = t.patience,
                        subtitle = t.patienceSubtitle,
                        value = String.format(java.util.Locale.US, "%.2f×", settings.patience),
                        onMinus = { update(settings.copy(patience = (settings.patience - 0.25f).coerceAtLeast(AgentLogic.PATIENCE_MIN))) },
                        onPlus = { update(settings.copy(patience = (settings.patience + 0.25f).coerceAtMost(AgentLogic.PATIENCE_MAX))) },
                    )
                    Slider(
                        value = settings.patience,
                        onValueChange = { update(settings.copy(patience = (it / 0.25f).toInt() * 0.25f)) },
                        valueRange = AgentLogic.PATIENCE_MIN..AgentLogic.PATIENCE_MAX,
                    )
                    Divider()
                    StepperRow(
                        title = t.screenshotSize,
                        subtitle = t.screenshotSizeSubtitle,
                        value = "${settings.imageMaxSide} px",
                        onMinus = { update(settings.copy(imageMaxSide = (settings.imageMaxSide - 128).coerceAtLeast(384))) },
                        onPlus = { update(settings.copy(imageMaxSide = (settings.imageMaxSide + 128).coerceAtMost(2048))) },
                    )
                }

                VoiceCard(settings = settings, update = { update(it) })

                SettingsCard {
                    SectionTitle(t.memorySection)
                    Text(
                        if (memoryCount == 0) t.noNotes else t.notesCount(memoryCount),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        t.memoryHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenMemory, shape = CircleShape) {
                        Text(t.editMemories)
                    }
                }

                SettingsCard {
                    SectionTitle(t.accessibilitySection)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AnchovyBadge(
                            size = 44.dp,
                            container = if (serviceOn) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                            tint = if (serviceOn) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (serviceOn) t.serviceOnTitle else t.serviceOffTitle,
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                if (serviceOn) t.serviceOnSubtitle else t.serviceOffSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        StatusPill(serviceOn)
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, shape = CircleShape) {
                        Text(t.openAccessibility)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnchovyFish(Modifier.size(width = 28.dp, height = 20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Anchovy",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/**
 * Speaking to Anchovy instead of typing: how the microphone is used, whether it may be used at all, and the
 * speech model for phones that have no speech recognizer of their own.
 */
@Composable
private fun VoiceCard(settings: AppSettings, update: (AppSettings) -> Unit) {
    val context = LocalContext.current
    val t = LocalStrings.current
    val scheme = MaterialTheme.colorScheme

    // The permission is granted in a dialog, which is another activity: the answer shows on resume.
    var micAllowed by remember { mutableStateOf(VoiceInput.hasMicrophone(context)) }
    // Whether asking was refused for good, so that only the app's own settings page can change it.
    var micRefused by remember { mutableStateOf(false) }
    val micRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micAllowed = granted
        micRefused = !granted
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                micAllowed = VoiceInput.hasMicrophone(context)
                // A refusal that was for once only is not standing any more: asking is worth another try.
                micRefused = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val download by SpeechModelDownload.state.collectAsState()
    // Raised whenever the model is removed by hand, to look at the files again.
    var removed by remember { mutableIntStateOf(0) }
    val installed = remember(download, removed) { SpeechModel.isInstalled(context) }

    SettingsCard {
        SectionTitle(t.voiceSection)
        Text(t.voiceMode, style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = settings.voiceInput == VoiceInputStyle.Hold,
                onClick = { update(settings.copy(voiceInput = VoiceInputStyle.Hold)) },
                label = { Text(t.voiceHold, maxLines = 1) },
            )
            FilterChip(
                selected = settings.voiceInput == VoiceInputStyle.HandsFree,
                onClick = { update(settings.copy(voiceInput = VoiceInputStyle.HandsFree)) },
                label = { Text(t.voiceHandsFree, maxLines = 1) },
            )
        }
        Text(
            if (settings.voiceInput == VoiceInputStyle.Hold) t.voiceHoldHint else t.voiceHandsFreeHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Divider()
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.micTitle, style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (micAllowed) t.micAllowed else t.micNeeded,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!micAllowed) {
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        if (micRefused) {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                            )
                        } else {
                            micRequest.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    shape = CircleShape,
                ) { Text(if (micRefused) t.openAppSettings else t.allowMicrophone) }
            }
        }
        Divider()
        Text(t.recognizerTitle, style = MaterialTheme.typography.titleSmall)
        Text(
            if (VoiceInput.hasPhoneRecognizer(context)) t.recognizerPresent else t.recognizerMissing,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(t.onDeviceModelTitle, style = MaterialTheme.typography.bodyLarge)
        Text(
            t.onDeviceModelSubtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when {
            download.running -> {
                // In megabytes, not percent: on a slow link the whole first percent takes minutes.
                val size = if (download.total > 0) "${megabytes(download.received)} / ${megabytes(download.total)}" else megabytes(download.received)
                if (download.total > 0) {
                    LinearProgressIndicator(
                        progress = { download.received.toFloat() / download.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    // The server did not say how big the archive is: show that it is coming, not how far along.
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(t.downloadingModel(size), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { SpeechModelDownload.cancel() }, shape = CircleShape) { Text(t.cancel) }
            }
            download.error != null -> {
                val error = download.error
                Text(
                    t.downloadFailed(error ?: ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.error,
                )
                Button(onClick = { SpeechModelDownload.start(context) }, shape = CircleShape) { Text(t.tryAgain) }
            }
            installed -> {
                Text(t.onDeviceModelReady(megabytes(SpeechModel.bytes(context))), style = MaterialTheme.typography.bodyMedium)
                // Packed into the app: there is nothing to free on the phone, and nothing to bring back.
                if (!SpeechModel.isBundled(context)) {
                    OutlinedButton(
                        onClick = {
                            SpeechModel.delete(context)
                            removed++
                        },
                        shape = CircleShape,
                    ) { Text(t.delete) }
                }
            }
            else -> {
                Text(t.onDeviceModelMissing, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { SpeechModelDownload.start(context) }, shape = CircleShape) { Text(t.downloadModel) }
            }
        }
    }
}

/** A size in whole megabytes, written the same way in every language. */
private fun megabytes(bytes: Long): String = String.format(java.util.Locale.US, "%.0f MB", bytes / 1_000_000.0)

/** The speech speed adjuster moves in quarters: 0.25×, 0.5×, … up to 2×. */
private fun quarter(rate: Float): Float = Math.round(rate / 0.25f).coerceIn(1, 8) * 0.25f
private fun previousQuarter(rate: Float): Float = quarter(maxOf(rate - 0.25f, SPEECH_RATE_MIN))
private fun nextQuarter(rate: Float): Float = quarter(minOf(rate + 0.25f, SPEECH_RATE_MAX))

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@Composable
private fun Divider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun StatusPill(on: Boolean) {
    val t = LocalStrings.current
    val scheme = MaterialTheme.colorScheme
    val container = if (on) scheme.secondaryContainer else scheme.surfaceContainerHigh
    val content = if (on) scheme.onSecondaryContainer else scheme.onSurfaceVariant
    Surface(color = container, contentColor = content, shape = CircleShape) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .background(if (on) scheme.secondary else scheme.outline, CircleShape)
            )
            Spacer(Modifier.width(6.dp))
            Text(if (on) t.on else t.off, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AnchovyFish(Modifier.size(width = 24.dp, height = 16.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun StepperRow(title: String, value: String, onMinus: () -> Unit, onPlus: () -> Unit, subtitle: String? = null) {
    val t = LocalStrings.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = CircleShape) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StepButton("−", contentDescription = t.decrease(title), onClick = onMinus)
                Text(
                    value,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.widthIn(min = 36.dp),
                    textAlign = TextAlign.Center,
                )
                StepButton("+", contentDescription = t.increase(title), onClick = onPlus)
            }
        }
    }
}

@Composable
private fun StepButton(symbol: String, contentDescription: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.size(40.dp),
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
    ) {
        Text(symbol, style = MaterialTheme.typography.titleMedium)
    }
}
