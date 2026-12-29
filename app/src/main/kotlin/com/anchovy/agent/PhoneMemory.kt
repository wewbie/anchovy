package com.anchovy.agent

import android.content.Context
import org.json.JSONObject
import java.io.File

/** One lesson about this phone. [app] is a package name, or [PhoneMemory.GENERAL] when it applies to the whole phone. */
class MemoryNote(val app: String, val text: String)

/**
 * Notes about the phone, kept as one markdown file in the app's private storage.
 * Only "- " lines under "## " headings are notes; anything else in the file is dropped on the next save.
 * A note may start with "WORKED:" (advice that got the task further) or "FAILED:" (what not to do again,
 * followed by what to do instead); other notes are plain facts.
 * Each app's section holds up to [MAX_NOTES_PER_SECTION] notes of each of those three kinds.
 * Pure logic, unit-tested on the JVM.
 */
object PhoneMemory {

    const val GENERAL = "General"
    const val MAX_NOTES_PER_SECTION = 1000
    const val MAX_NOTE_LENGTH = 240
    const val MAX_SECTIONS = 40

    /** How a note's advice turned out, from the tag at the start of its text. Untagged notes are plain facts. */
    enum class Outcome { Worked, Failed }

    const val WORKED_TAG = "WORKED:"
    const val FAILED_TAG = "FAILED:"

    private val SECTION = Regex("^##\\s+(.+?)\\s*$")
    private val NOTE = Regex("^[-*]\\s+(.+?)\\s*$")

    /** Reads the notes in a markdown file, in order. Unparseable or empty text gives an empty list. */
    fun parse(markdown: String): List<MemoryNote> {
        val notes = ArrayList<MemoryNote>()
        var section = GENERAL
        var subheading: Outcome? = null
        for (rawLine in markdown.lines()) {
            val line = rawLine.trimEnd()
            SECTION.find(line)?.let { m ->
                val name = m.groupValues[1].trim()
                section = if (name.equals(GENERAL, ignoreCase = true)) GENERAL else name
                subheading = null
                return@let
            }
            SUBSECTION.find(line)?.let { m ->
                subheading = when (m.groupValues[1].lowercase()) {
                    "worked" -> Outcome.Worked
                    "failed" -> Outcome.Failed
                    else -> null
                }
                return@let
            }
            NOTE.find(line)?.let { m ->
                // A note typed under a "### Worked" or "### Failed" heading counts as tagged, tag or no tag.
                val text = clean(m.groupValues[1])
                notes.add(MemoryNote(section, if (outcome(text) == null) tagged(subheading, text) else text))
            }
        }
        return notes
    }

    /** [notes] by kind, in the order they are written and shown: Worked, Failed, then plain facts. Empty kinds are left out. */
    fun groups(notes: List<MemoryNote>): List<Pair<Outcome?, List<MemoryNote>>> =
        ORDER.map { kind -> kind to notes.filter { outcome(it.text) == kind } }.filter { it.second.isNotEmpty() }

    /** The file text for [notes]: General first, then one section per app in first-seen order. */
    fun render(notes: List<MemoryNote>): String {
        val sections = LinkedHashMap<String, MutableList<MemoryNote>>()
        notes.forEach { sections.getOrPut(it.app) { ArrayList() }.add(it) }
        return buildString {
            appendLine("# Phone memory")
            appendLine()
            appendLine("Lessons Anchovy learned while operating this phone. Hints only - apps change, so the screen wins.")
            appendLine("Format: a \"## <package name>\" or \"## General\" heading, split into \"### Worked\", \"### Failed\" and \"### Facts\"; one \"- note\" per line.")
            for ((app, list) in sections) {
                appendLine()
                appendLine("## $app")
                for ((kind, group) in groups(list)) {
                    appendLine()
                    appendLine("### ${heading(kind)}")
                    group.forEach { appendLine("- ${it.text}") }
                }
            }
        }
    }

    /**
     * Existing notes followed by the new ones, without duplicates (same app and text, ignoring case).
     * In each app's section, each kind of note keeps its newest [MAX_NOTES_PER_SECTION]; only the last [MAX_SECTIONS] app sections survive.
     */
    fun merge(existing: List<MemoryNote>, added: List<MemoryNote>): List<MemoryNote> {
        // Keyed by app and kind of note.
        val sections = LinkedHashMap<String, MutableList<MemoryNote>>()
        val seen = HashSet<String>()
        for (note in existing + added) {
            val app = normalApp(note.app)
            val text = clean(note.text)
            if (text.isEmpty() || !seen.add("$app\u0000${text.lowercase()}")) continue
            val list = sections.getOrPut(key(app, outcome(text))) { ArrayList() }
            list.add(MemoryNote(app, text))
            if (list.size > MAX_NOTES_PER_SECTION) list.removeAt(0)
        }
        val apps = sections.keys.map { it.substringBefore('\u0000') }.distinct()
        val keep = apps.filter { it == GENERAL } + apps.filter { it != GENERAL }.takeLast(MAX_SECTIONS)
        return keep.flatMap { app -> ORDER.flatMap { sections[key(app, it)].orEmpty() } }
    }

    /** Notes to show the model while [packageName] is in the foreground: its own section plus General. Null when there are none. */
    fun relevant(notes: List<MemoryNote>, packageName: String): List<MemoryNote> {
        val app = normalApp(packageName)
        return notes.filter { it.app == GENERAL || it.app == app }
    }

    /** The tag on a note, or null for an untagged one. Any letter case is accepted, so the user can type it too. */
    fun outcome(text: String): Outcome? {
        val upper = text.trimStart().uppercase()
        return when {
            upper.startsWith(WORKED_TAG) -> Outcome.Worked
            upper.startsWith(FAILED_TAG) -> Outcome.Failed
            else -> null
        }
    }

    /** The note without its tag, for display. */
    fun body(text: String): String = outcome(text)?.let { text.trimStart().substring(TAG_LENGTH).trim() } ?: text

    /** [text] carrying [outcome]'s tag instead of any tag it already had. */
    fun tagged(outcome: Outcome?, text: String): String {
        // Leaves room for the tag, so the note still fits the edit field in the app.
        val bare = body(clean(text)).take(MAX_NOTE_LENGTH - TAG_LENGTH - 1)
        if (bare.isEmpty()) return ""
        return when (outcome) {
            null -> bare
            Outcome.Worked -> "$WORKED_TAG $bare"
            Outcome.Failed -> "$FAILED_TAG $bare"
        }
    }

    private const val TAG_LENGTH = 7 // both tags are "WORKED:" / "FAILED:"

    private val SUBSECTION = Regex("^###\\s+(.+?)\\s*$")

    /** The kinds of a note, plain facts last. */
    private val ORDER = listOf(Outcome.Worked, Outcome.Failed, null)

    private fun key(app: String, kind: Outcome?) = "$app\u0000${kind?.name.orEmpty()}"

    /** What a kind of note is called in the file: Worked, Failed or Facts. */
    fun heading(kind: Outcome?): String = when (kind) {
        Outcome.Worked -> "Worked"
        Outcome.Failed -> "Failed"
        null -> "Facts"
    }

    /**
     * Notes in the model's reply to [Prompt.learn]:
     * {"notes":[{"app":"<package or empty>","note":"...","outcome":"worked"|"failed"}]}.
     * "outcome" is optional; a note without it stays untagged. A note about an app that was not seen in the
     * task is filed under General.
     */
    fun parseLesson(raw: String, appsSeen: Collection<String>): List<MemoryNote> {
        val json = LlmClient.extractJson(raw)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyList()
        val items = json.optJSONArray("notes") ?: return emptyList()
        val known = appsSeen.map { it.lowercase() }.toSet()
        val notes = ArrayList<MemoryNote>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val app = item.optString("app").trim()
            val outcome = when (item.optString("outcome").trim().lowercase()) {
                "worked" -> Outcome.Worked
                "failed" -> Outcome.Failed
                else -> null
            }
            val text = tagged(outcome, item.optString("note"))
            if (text.isNotEmpty()) {
                notes.add(MemoryNote(if (app.isNotEmpty() && app.lowercase() in known) app else GENERAL, text))
            }
        }
        return notes
    }

    fun clean(text: String): String = text.replace(Regex("\\s+"), " ").trim().take(MAX_NOTE_LENGTH)

    /** Trims a section name; any spelling of "general" becomes [GENERAL]. */
    fun normalApp(app: String): String {
        val name = app.trim()
        return if (name.equals(GENERAL, ignoreCase = true)) GENERAL else name
    }
}

/** Reads and writes the memory file. */
object PhoneMemoryStore {

    fun load(context: Context): String = runCatching {
        File(context.filesDir, "PHONE_MEMORY.md").takeIf { it.isFile }?.readText().orEmpty()
    }.getOrDefault("")

    fun save(context: Context, markdown: String) {
        File(context.filesDir, "PHONE_MEMORY.md").writeText(markdown)
    }
}
