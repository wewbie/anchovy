package com.anchovy.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/** One UI element worth showing to the model. `rect` is in physical screen pixels. */
class UiElement(
    val id: String,
    val label: String,
    val type: String,
    val rect: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val password: Boolean,
    val node: AccessibilityNodeInfo,
) {
    val actionable: Boolean get() = clickable || editable || scrollable || checkable
}

class TreeRead(val elements: List<UiElement>, val hasPassword: Boolean)

/**
 * Turns the accessibility tree into a short numbered element list.
 * The raw tree can hold hundreds of container nodes; only labelled or actionable nodes survive.
 * Privacy filtering happens here, before anything leaves the device.
 */
object ScreenReader {
    const val MAX_ELEMENTS = 100
    private const val MAX_VISITED = 1000
    private const val MAX_DEPTH = 28

    /** Longest label kept in the element list; read_page returns the full text of a node. */
    private const val MAX_LABEL = 200

    /** What read_page collects from one screen: far more nodes and text than the element list holds. */
    private const val MAX_PAGE_VISITED = 3000
    private const val MAX_PAGE_DEPTH = 40
    const val MAX_PAGE_CHARS = 20_000

    private val CARD_NUMBER = Regex("(?<!\\d)(\\d[ -]?){13,19}(?!\\d)")
    private val ID_NUMBER = Regex("(?<![0-9Xx])\\d{17}[0-9Xx](?![0-9Xx])")

    fun readTree(root: AccessibilityNodeInfo?): TreeRead {
        val candidates = ArrayList<Pair<UiElement, Int>>() // element, document order
        if (root == null) return TreeRead(emptyList(), false)
        var visited = 0
        var hasPassword = false
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty() && visited < MAX_VISITED) {
            val (node, depth) = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue
            if (node.isPassword) hasPassword = true

            val ownText = redact(node.text?.toString().orEmpty())
            val desc = redact(node.contentDescription?.toString().orEmpty())
            val editable = isTextField(node)
            val actionable = node.isClickable || node.isLongClickable || editable || node.isScrollable || node.isCheckable
            var label = ownText.ifEmpty { desc }
            if (label.isEmpty() && actionable) label = descendantText(node)
            label = label.take(MAX_LABEL)
            if (node.isPassword && label.isEmpty()) label = "[password field]"

            if (label.isNotEmpty() || actionable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                candidates.add(
                    UiElement(
                        id = "", // assigned after trimming
                        label = label,
                        type = node.className?.toString()?.substringAfterLast('.')?.ifEmpty { "View" } ?: "View",
                        rect = rect,
                        clickable = node.isClickable || node.isLongClickable,
                        editable = editable,
                        scrollable = node.isScrollable,
                        checkable = node.isCheckable,
                        checked = node.isChecked,
                        password = node.isPassword,
                        node = node,
                    ) to candidates.size
                )
            }
            if (depth < MAX_DEPTH) {
                for (i in node.childCount - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it to depth + 1) }
                }
            }
        }

        // A labelled child inside a clickable container that carries the same label is redundant.
        val kept = candidates.filter { (e, _) ->
            e.actionable || candidates.none { (o, _) -> o !== e && o.actionable && o.label == e.label }
        }
        val limited = if (kept.size <= MAX_ELEMENTS) kept else {
            // Keep the most useful ones: labelled + actionable first, then labelled, then bare containers.
            val ranked = kept.mapIndexed { rank, (e, order) -> Triple(rankOf(e), order, e) }
                .sortedWith(compareBy({ it.first }, { it.second }))
            val chosen = ranked.take(MAX_ELEMENTS).sortedBy { it.second }.map { it.third to it.second }
            chosen
        }
        val elements = limited.mapIndexed { i, (e, _) -> e.copy(id = "e${i + 1}") }
        return TreeRead(elements, hasPassword)
    }

    /**
     * All the text visible on the screen, in reading order, one node text per line. Unlike [readTree]
     * nothing is shortened, dropped for having no action, or capped at an element count: this is for
     * reading a page, not for choosing where to tap. What must stay on the phone is redacted here too.
     * A node that shows the same text as the line before it (a parent around its label) is skipped.
     */
    fun readPageText(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val out = StringBuilder()
        var last = ""
        var visited = 0
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty() && visited < MAX_PAGE_VISITED && out.length < MAX_PAGE_CHARS) {
            val (node, depth) = stack.removeLast()
            visited++
            if (!node.isVisibleToUser) continue
            if (!node.isPassword) {
                val own = node.text?.toString().orEmpty()
                val text = redact(own.ifEmpty { node.contentDescription?.toString().orEmpty() })
                if (text.isNotEmpty() && text != last) {
                    out.append(text).append('\n')
                    last = text
                    if (out.length >= MAX_PAGE_CHARS) break
                }
            }
            if (depth < MAX_PAGE_DEPTH) {
                for (i in node.childCount - 1 downTo 0) {
                    node.getChild(i)?.let { stack.addLast(it to depth + 1) }
                }
            }
        }
        return out.toString().trim()
    }

    /**
     * Whether a node takes text. Some apps leave `isEditable` off, so the class name and the actions the
     * node offers are checked as well.
     */
    fun isTextField(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isEditable) return true
        if (node.className?.toString()?.endsWith("EditText") == true) return true
        return node.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } == true
    }

    /** The nearest field inside a node (a labelled container whose child is the real input), or null. */
    fun editableInside(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(root to 0)
        var seen = 0
        while (queue.isNotEmpty() && seen < 40) {
            val (node, depth) = queue.removeFirst()
            seen++
            if (isTextField(node) && node.isVisibleToUser) return node
            if (depth < 5) {
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.addLast(it to depth + 1) }
            }
        }
        return null
    }

    private fun rankOf(e: UiElement): Int = when {
        e.label.isNotEmpty() && e.actionable -> 0
        e.label.isNotEmpty() -> 1
        else -> 2
    }

    private fun UiElement.copy(id: String) = UiElement(
        id, label, type, Rect(rect), clickable, editable, scrollable, checkable, checked, password, node
    )

    /** Text of a labelled descendant, for clickable containers that have no text of their own. */
    private fun descendantText(node: AccessibilityNodeInfo): String {
        val texts = ArrayList<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(node to 0)
        var seen = 0
        while (queue.isNotEmpty() && seen < 12 && texts.size < 2) {
            val (n, d) = queue.removeFirst()
            seen++
            val t = redact(n.text?.toString().orEmpty())
            if (t.isNotEmpty() && !n.isPassword) texts.add(t) else if (d < 4) {
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it to d + 1) }
            }
        }
        return texts.joinToString(" · ").take(MAX_LABEL)
    }

    /** Replaces values that must never be sent off-device with type placeholders. */
    fun redact(text: String): String {
        var out = text.trim()
        out = CARD_NUMBER.replace(out) { m -> if (luhnValid(m.value)) "[redacted card number]" else m.value }
        out = ID_NUMBER.replace(out, "[redacted ID number]")
        return out
    }

    internal fun luhnValid(digits: String): Boolean {
        val d = digits.filter { it.isDigit() }
        if (d.length < 13) return false
        var sum = 0
        for (i in d.indices) {
            var n = d[d.length - 1 - i] - '0'
            if (i % 2 == 1) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
        }
        return sum % 10 == 0
    }

    /** Human-readable element list; coordinates are converted to screenshot pixels. */
    fun render(elements: List<UiElement>, scale: Float): String {
        if (elements.isEmpty()) return "(no accessibility elements on this screen - use screenshot coordinates)"
        return elements.joinToString("\n") { e ->
            val flags = ArrayList<String>()
            if (e.clickable) flags.add("clickable")
            if (e.editable) flags.add("editable")
            if (e.scrollable) flags.add("scrollable")
            if (e.checkable) flags.add(if (e.checked) "checked" else "unchecked")
            if (e.password) flags.add("password")
            val label = if (e.label.isEmpty()) "" else " \"${e.label.replace('\n', ' ')}\""
            String.format(
                Locale.US,
                "[%s]%s | %s | %s | x=%d,y=%d,w=%d,h=%d",
                e.id, label, e.type, if (flags.isEmpty()) "static" else flags.joinToString(","),
                Math.round(e.rect.left * scale), Math.round(e.rect.top * scale),
                Math.round(e.rect.width() * scale), Math.round(e.rect.height() * scale)
            )
        }
    }

    fun signature(elements: List<UiElement>, packageName: String): String {
        val sb = StringBuilder(packageName)
        for (e in elements) sb.append('|').append(e.label).append('@').append(e.rect.toShortString()).append(e.checked)
        return sb.toString()
    }
}
