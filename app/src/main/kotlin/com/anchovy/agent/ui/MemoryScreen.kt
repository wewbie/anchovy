package com.anchovy.agent.ui

import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.anchovy.agent.LocalStrings
import com.anchovy.agent.MemoryNote
import com.anchovy.agent.PhoneMemory
import com.anchovy.agent.PhoneMemoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Lets the user read, add, change and delete the notes Anchovy remembers about this phone.
 * Every change is written straight to the memory file.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MemoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val t = LocalStrings.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var notes by remember { mutableStateOf(PhoneMemory.parse(PhoneMemoryStore.load(context))) }
    var writeJob by remember { mutableStateOf<Job?>(null) }
    var section by rememberSaveable { mutableStateOf(PhoneMemory.GENERAL) }
    var draft by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Int?>(null) }
    var editingText by remember { mutableStateOf("") }
    // The kind of the note being written or edited; null is a plain fact.
    var draftOutcome by rememberSaveable { mutableStateOf<PhoneMemory.Outcome?>(null) }
    var editingOutcome by remember { mutableStateOf<PhoneMemory.Outcome?>(null) }

    fun persist(next: List<MemoryNote>) {
        notes = next
        val previous = writeJob
        writeJob = scope.launch(Dispatchers.IO) {
            previous?.join() // writes land in the order they were made
            try {
                PhoneMemoryStore.save(context, PhoneMemory.render(next))
            } catch (e: Exception) {
                Log.w(TAG, "Could not save phone memory", e)
            }
        }
    }

    val sections = notes.map { it.app }.distinct()
    val target = PhoneMemory.normalApp(section)
    val targetFull = notes.count { it.app == target && PhoneMemory.outcome(it.text) == draftOutcome } >= PhoneMemory.MAX_NOTES_PER_SECTION
    val cleanDraft = PhoneMemory.clean(draft)
    // Only the chosen section is listed: a large memory would bury the other apps.
    val shown = PhoneMemory.groups(notes.filter { it.app == target })

    SeaScaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(t.memoryTitle, style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t.back)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { padding ->
        // The form is the first card of the list, not a fixed bar: it scrolls with the notes and so can never
        // squeeze them, whatever the screen height or the keyboard.
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "form") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = section,
                            onValueChange = { section = it.take(100) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(t.sectionLabel) },
                            supportingText = { Text(t.sectionHint) },
                            singleLine = true,
                            shape = MaterialTheme.shapes.medium,
                        )
                        if (sections.isNotEmpty()) {
                            // Scrolling chips: a long list of sections wraps instead of running off the card.
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                sections.forEach { name ->
                                    FilterChip(
                                        selected = name == target,
                                        onClick = { section = name },
                                        label = { Text(name, maxLines = 1) },
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { if (it.length <= PhoneMemory.MAX_NOTE_LENGTH) draft = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(t.newNote) },
                            supportingText = {
                                Text(
                                    if (targetFull) t.sectionFull(PhoneMemory.MAX_NOTES_PER_SECTION)
                                    else t.noteCount(draft.length, PhoneMemory.MAX_NOTE_LENGTH, t.outcomeHint)
                                )
                            },
                            maxLines = 4,
                            shape = MaterialTheme.shapes.medium,
                        )
                        OutcomePicker(draftOutcome) { draftOutcome = it }
                        Button(
                            onClick = {
                                // With no kind chosen the text is kept as typed, a typed "WORKED:" included.
                                val text = if (draftOutcome == null) cleanDraft else PhoneMemory.tagged(draftOutcome, draft)
                                persist(notes + MemoryNote(target, text))
                                draft = ""
                            },
                            enabled = cleanDraft.isNotEmpty() && !targetFull,
                            modifier = Modifier.fillMaxWidth(),
                            shape = CircleShape,
                        ) {
                            Text(t.addNote)
                        }
                    }
                }
            }
            if (notes.isEmpty()) {
                item(key = "empty") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(t.noNotesTitle, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            t.memoryEmptyBody,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                item(key = "summary") {
                    Text(
                        t.notesSummary(notes.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                for ((kind, group) in shown) {
                    item(key = "group:${kind?.name.orEmpty()}") {
                        GroupHeader(outcomeLabel(kind), group.size)
                    }
                    items(group, key = { it.hashCode().toString() + it.text.hashCode() }) { note ->
                        // By identity, so two identical-looking notes are still told apart.
                        val index = notes.indexOfFirst { it === note }
                        NoteRow(note.text, onClick = {
                            editing = index
                            editingText = PhoneMemory.body(note.text)
                            editingOutcome = PhoneMemory.outcome(note.text)
                        })
                    }
                }
            }
        }
    }

    editing?.let { index ->
        val note = notes.getOrNull(index) ?: return@let
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(note.app, style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = editingText,
                        onValueChange = { if (it.length <= PhoneMemory.MAX_NOTE_LENGTH) editingText = it },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 6,
                        shape = MaterialTheme.shapes.medium,
                    )
                    OutcomePicker(editingOutcome) { editingOutcome = it }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = PhoneMemory.clean(editingText).isNotEmpty(),
                    onClick = {
                        val text = if (editingOutcome == null) PhoneMemory.clean(editingText) else PhoneMemory.tagged(editingOutcome, editingText)
                        if (text != note.text) persist(notes.toMutableList().apply { set(index, MemoryNote(note.app, text)) })
                        editing = null
                    },
                ) { Text(t.save) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        editing = null
                        val before = notes
                        persist(notes.filterIndexed { i, _ -> i != index })
                        scope.launch {
                            val result = snackbar.showSnackbar(t.noteDeleted, actionLabel = t.undo, withDismissAction = true)
                            if (result == SnackbarResult.ActionPerformed) persist(before)
                        }
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.width(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(t.delete)
                    }
                    TextButton(onClick = { editing = null }) { Text(t.cancel) }
                }
            },
        )
    }
}

@Composable
private fun outcomeLabel(kind: PhoneMemory.Outcome?): String {
    val t = LocalStrings.current
    return when (kind) {
        PhoneMemory.Outcome.Worked -> t.outcomeWorked
        PhoneMemory.Outcome.Failed -> t.outcomeFailed
        null -> t.outcomePlain
    }
}

/** One chip per kind of note, for choosing where a note goes. */
@Composable
private fun OutcomePicker(chosen: PhoneMemory.Outcome?, onPick: (PhoneMemory.Outcome?) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (kind in listOf(null, PhoneMemory.Outcome.Worked, PhoneMemory.Outcome.Failed)) {
            FilterChip(
                selected = kind == chosen,
                onClick = { onPick(kind) },
                label = { Text(outcomeLabel(kind)) },
            )
        }
    }
}

/** A kind of note inside the chosen section, with how many notes it holds. */
@Composable
private fun GroupHeader(label: String, count: Int) {
    // Twice the list's gap above a heading, so kinds read as groups.
    Text(
        "$label ($count)",
        modifier = Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
    )
}

/** A note with a tag at its start shows the tag in its colour and the rest of the line as the text. */
@Composable
private fun NoteRow(text: String, onClick: () -> Unit) {
    val outcome = PhoneMemory.outcome(text)
    val labelColor = when (outcome) {
        PhoneMemory.Outcome.Worked -> Color(0xFF2E7D32)
        PhoneMemory.Outcome.Failed -> Color(0xFFC62828)
        null -> Color.Unspecified
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (outcome != null) {
                Text(
                    outcome.name.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColor,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(2.dp))
            }
            Text(PhoneMemory.body(text), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private const val TAG = "AnchovyMemory"
