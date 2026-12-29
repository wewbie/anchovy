package com.anchovy.agent

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot

/** Settle time in milliseconds used when the model gives no load estimate. */
const val DEFAULT_LOAD_MS = 1500L

/** One action chosen by the model. */
class Decision(
    val thought: String,
    val action: String,
    val target: String? = null,
    val x: Int? = null,
    val y: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    val app: String? = null,
    val message: String? = null,
    /** For `type`: press the keyboard's enter / search key afterwards. */
    val submit: Boolean = false,
    /** For `swipe` and `long_press_drag`: explicit end point in screenshot pixels (a swipe needs [x], [y] as the start). */
    val toX: Int? = null,
    val toY: Int? = null,
    /** For `swipe`: fraction (0.05–0.9) of the screen's long/width to travel when no end point is given. */
    val distance: Float = 0.4f,
    /** For `swipe`: gesture length in milliseconds. Long values turn it into a drag. */
    val durationMs: Long = 400L,
    /** For `move_panel`: one of [AgentLogic.CORNERS]. */
    val corner: String? = null,
    /** For `swipe`: how many fingers move together, 1–3. A pinch or a turn always uses at least two. */
    val fingers: Int = 1,
    /** For `swipe`: "in" (fingers close, zoom out), "out" (fingers spread, zoom in) or [AgentLogic.TURN] (turn only). */
    val pinch: String? = null,
    /** For a pinch or a turn: degrees the fingers turn while moving; positive is clockwise. */
    val rotation: Float = 0f,
    /** The model's estimate of how long the screen needs to settle after this action, before the next one. */
    val loadMs: Long = DEFAULT_LOAD_MS,
    /** For `minimize_panel`: "left" or "right"; null for the nearer edge. */
    val side: String? = null,
    /** For `write_file` and `read_file`: a path inside Anchovy's own folder, with "/" as separator. */
    val path: String? = null,
    /** For `write_file`: the whole text of the file. */
    val content: String? = null,
    /**
     * For `swipe` and `long_press_drag`: points in screenshot pixels the finger runs through in one stroke,
     * for drawing. A long_press_drag holds the first point first.
     */
    val strokePoints: List<Pair<Int, Int>>? = null,
    /** In assistant mode: what the user is told to do; the action itself is not carried out. */
    val instruction: String? = null,
    /**
     * The model's working memory for the task: its plan, what was tried, what was learned. It is sent back
     * with every step and gone when the task ends. Null when the reply gave none, which keeps the earlier one.
     */
    val note: String? = null,
    /** For `read_page`: scroll down through the page and collect the text of each screen as well. */
    val scroll: Boolean = false,
    /** For `read_page` with scrolling: how many screens at most to read; null uses [AgentLogic.DEFAULT_READ_PAGES]. */
    val pages: Int? = null,
    /** For `read_page`: try the app's Select all + Copy to get the whole page's text at once. */
    val copy: Boolean = false,
)

/** Pure, Android-free logic: action parsing, risk detection, action descriptions. Unit-tested on the JVM. */
object AgentLogic {

    private val ACTION_ALIASES = mapOf(
        "click" to "tap",
        "drag" to "long_press_drag",
        "input_text" to "type",
        "input" to "type",
        "scroll" to "swipe",
        "pinch" to "swipe",
        "zoom" to "swipe",
        "zoom_in" to "swipe",
        "zoom_out" to "swipe",
        "rotate" to "swipe",
        "turn" to "swipe",
        "press_back" to "back",
        "press_home" to "home",
        "launch" to "open_app",
        "open" to "open_app",
        "minimize" to "minimize_panel",
        "hide_panel" to "minimize_panel",
        "collapse_panel" to "minimize_panel",
        "create_file" to "write_file",
        "save_file" to "write_file",
        "write" to "write_file",
        "new_file" to "write_file",
        "make_file" to "write_file",
        "write_text_file" to "write_file",
        "write_to_file" to "write_file",
        "file_write" to "write_file",
        "export_file" to "write_file",
        "read" to "read_file",
        "read_text_file" to "read_file",
        "read_from_file" to "read_file",
        "file_read" to "read_file",
        "view_file" to "read_file",
        "open_file" to "read_file",
        "grab_text" to "read_page",
        "get_text" to "read_page",
        "page_text" to "read_page",
        "read_text" to "read_page",
        "read_screen" to "read_page",
        "extract_text" to "read_page",
        "copy_text" to "read_page",
        "copy_page" to "read_page",
        "copy_all" to "read_page",
        "select_all" to "read_page",
        "terminate" to "done",
        "finished" to "done",
        "complete" to "done",
    )

    /** Straight swipes and the diagonals between them, e.g. down_left. */
    val SWIPE_DIRECTIONS = setOf("up", "down", "left", "right", "up_left", "up_right", "down_left", "down_right")

    /** Swipe directions for a pinch: the fingers move together (zoom out) or apart (zoom in). */
    const val PINCH_IN = "in"
    const val PINCH_OUT = "out"

    /** Swipe direction for turning the fingers without zooming. */
    const val TURN = "turn"

    /** read_page: screens read when scrolling was asked for without a count, and the most it may read. */
    const val DEFAULT_READ_PAGES = 5
    const val MAX_READ_PAGES = 10

    /** Action names that mean read_page with the Select all + Copy route. */
    private val READ_PAGE_COPY_ALIASES = setOf("copy_text", "copy_page", "copy_all", "select_all")

    private val DIRECTIONS = SWIPE_DIRECTIONS + setOf(PINCH_IN, PINCH_OUT, TURN)

    /** Share of the screen's short side that the fingers travel, as a fraction; pinches start close to the centre. */
    private const val PINCH_START = 0.15f
    private const val TURN_SPREAD = 0.25f

    /** Widest a finger may go from the centre: half of the short side, with a margin. */
    private const val MAX_REACH = 0.45f

    /** Distance between the fingers of a parallel multi-finger swipe. */
    private const val FINGER_GAP = 0.08f

    /** Settle time used when the model gives no estimate, and the bounds on an estimate. */
    const val PATIENCE_MIN = 0.25f
    const val PATIENCE_MAX = 4f
    private const val MIN_LOAD_MS = 0L
    private const val MAX_LOAD_MS = 30000L
    private const val MIN_SETTLE_MS = 200L
    private const val MAX_SETTLE_MS = 60000L

    val CORNERS = setOf("top_left", "top_right", "bottom_left", "bottom_right")

    /** Labels that often mark an irreversible action (English + Chinese). */
    private val RISKY = Regex(
        "pay|purchase|buy|checkout|send|submit|delete|remove|transfer|confirm|order|post|share|follow|" +
            "subscribe|uninstall|sign[ -]?(up|in|out)|log[ -]?out|donate|withdraw|" +
            "支付|付款|转账|发送|删除|提交|确认|购买|下单|发布|关注|订阅|卸载|退出登录|充值|提现|红包|捐",
        RegexOption.IGNORE_CASE
    )

    /** Parses the model's reply. Returns null unless it contains exactly one usable action object. */
    fun parseDecision(raw: String): Decision? {
        val jsonText = LlmClient.extractJson(raw) ?: return null
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val rawAction = json.optString("action").trim().lowercase()
        val action = ACTION_ALIASES[rawAction] ?: rawAction
        val thought = json.optString("thought").trim()
        val x = coordinate(json, "x")
        val y = coordinate(json, "y")
        val target = json.optString("target").trim().ifEmpty { null }
        val text = if (json.has("text")) json.optString("text") else null
        val message = listOf("summary", "message", "question", "text", "answer")
            .firstOrNull { json.has(it) }
            ?.let { json.optString(it).trim() }
            ?.ifEmpty { null }
        val app = json.optString("app").trim().ifEmpty { null }
        val givenDirection = json.optString("direction").trim()
        val corner = cornerName(json.optString("corner"))
        val path = firstText(json, "path", "file", "file_name", "filename", "file_path", "name")?.takeIf { !it.startsWith('[') }
        val stroke = stroke(json)
        // A reply that names a stroke must draw one: a straight swipe instead would be the wrong gesture.
        val strokeWanted = listOf("path", "points").any { !json.isNull(it) && json.optJSONArray(it) != null }
        val content = firstText(json, "content", "text", "data", "body", "value")

        // Two-finger gestures are swipes too: the direction says whether the fingers close, spread or turn.
        var direction = swipeDirection(givenDirection)
        val turnRaw = firstNumber(json, "rotate", "rotation", "degrees", "rotate_degrees")
        var rotation = if (turnRaw.isNaN()) 0f else turnRaw.toFloat().coerceIn(-180f, 180f)
        if (rawAction in setOf("pinch", "zoom", "zoom_in", "zoom_out", "rotate", "turn")) {
            direction = when (rawAction) {
                "zoom_in" -> PINCH_OUT
                "zoom_out" -> PINCH_IN
                "rotate", "turn" -> if (direction == PINCH_IN || direction == PINCH_OUT) direction else TURN
                else -> if (direction == PINCH_IN || direction == PINCH_OUT) direction else PINCH_OUT
            }
            if (direction == TURN && rotation == 0f) rotation = 90f
        }
        val pinch = when (direction) {
            PINCH_IN, PINCH_OUT, TURN -> direction
            else -> null
        }
        var fingers = json.optInt("fingers", 1).coerceIn(1, 3)
        if (pinch != null) fingers = maxOf(2, fingers)

        val dragToX = firstCoordinate(json, "to_x", "x2", "end_x")
        val dragToY = firstCoordinate(json, "to_y", "y2", "end_y")
        val valid = when (action) {
            "tap", "long_press" -> target != null || (x != null && y != null)
            "long_press_drag" ->
                if (strokeWanted) stroke != null
                else (target != null || (x != null && y != null)) && dragToX != null && dragToY != null
            "type" -> text != null
            "swipe" -> if (strokeWanted) stroke != null else direction in DIRECTIONS && (direction != TURN || rotation != 0f) &&
                ((x != null && y != null) || (x == null && y == null))
            "open_app" -> app != null
            "move_panel" -> corner in CORNERS
            "minimize_panel" -> true
            "write_file" -> path != null && content != null
            "read_file" -> path != null
            "ask_user" -> !message.isNullOrEmpty()
            else -> action in setOf("back", "home", "wait", "done", "fail", "read_page")
        }
        if (!valid) return null
        val submit = json.optBoolean("submit", false) || json.optBoolean("press_enter", false)
        val toX = firstCoordinate(json, "to_x", "x2", "end_x")
        val toY = firstCoordinate(json, "to_y", "y2", "end_y")
        // Pinches travel less than scrolls by default, and move more slowly so the app follows.
        val isPinch = direction == PINCH_IN || direction == PINCH_OUT
        val distanceDefault = if (isPinch) 0.25 else 0.4
        val distanceRaw = json.optDouble("distance", distanceDefault)
        val distance = if (distanceRaw.isNaN()) distanceDefault.toFloat() else distanceRaw.toFloat().coerceIn(0.05f, 0.9f)
        val durationRaw = firstCoordinate(json, "duration_ms", "duration")
        val duration = (durationRaw?.toLong() ?: if (pinch != null) 600L else 400L).coerceIn(100L, 5000L)
        val pages = json.optInt("pages", 0).let { if (it > 0) it.coerceIn(1, MAX_READ_PAGES) else null }
        val scroll = if (json.has("scroll") && !json.isNull("scroll")) json.optBoolean("scroll", false) else pages != null
        val copy = json.optBoolean("copy", false) || rawAction in READ_PAGE_COPY_ALIASES
        return Decision(
            thought, action, target, x, y, text, direction, app, message, submit,
            if (toX != null && toY != null) toX else null,
            if (toX != null && toY != null) toY else null,
            distance, duration, corner, fingers, pinch, rotation,
            loadMs(json),
            json.optString("side").trim().lowercase().takeIf { it == "left" || it == "right" },
            path,
            content,
            stroke,
            json.optString("instruction").trim().ifEmpty { null },
            note(json),
            scroll,
            pages,
            copy,
        )
    }

    /**
     * The points of a drawn stroke from "path" or "points": [[x,y],[x,y],…] in screenshot pixels, also
     * accepted as [{"x":…,"y":…}]. Null when there are fewer than two usable points.
     */
    fun stroke(json: JSONObject): List<Pair<Int, Int>>? {
        val key = listOf("path", "points").firstOrNull { !json.isNull(it) && json.optJSONArray(it) != null }
            ?: return null
        val array = json.optJSONArray(key) ?: return null
        val points = ArrayList<Pair<Int, Int>>()
        for (i in 0 until array.length()) {
            val item = array.opt(i) ?: continue
            val px: Double
            val py: Double
            when (item) {
                is JSONArray -> {
                    if (item.length() < 2) continue
                    px = item.optDouble(0, Double.NaN)
                    py = item.optDouble(1, Double.NaN)
                }
                is JSONObject -> {
                    px = item.optDouble("x", Double.NaN)
                    py = item.optDouble("y", Double.NaN)
                }
                else -> continue
            }
            if (px.isNaN() || py.isNaN()) continue
            points.add(Math.round(px).toInt().coerceAtLeast(0) to Math.round(py).toInt().coerceAtLeast(0))
            if (points.size == MAX_PATH_POINTS) break
        }
        return if (points.size >= 2) points else null
    }

    /** The most characters of working memory a reply may carry; a longer one is cut, since it goes into every later prompt. */
    const val MAX_NOTE_CHARS = 1500

    /** The working memory the model sends with its action, or null when the reply has none or it is blank. */
    fun note(json: JSONObject): String? =
        firstText(json, "note", "notes", "scratchpad")?.take(MAX_NOTE_CHARS)

    /** The maximum size of a file the agent writes: it has to fit into one reply of the model. */
    const val MAX_FILE_CHARS = 6000

    /** The most points one drawn stroke may name; the gesture gets a smooth curve anyway. */
    const val MAX_PATH_POINTS = 200

    /**
     * [relativePath] with the separators and stray dots cleaned up ("notes\\a.txt", "./notes/a.txt" both
     * become "notes/a.txt"), or null when it is blank, absolute, or climbs out of the folder with "..".
     */
    fun safePath(relativePath: String): String? {
        val parts = ArrayList<String>()
        for (part in relativePath.trim().replace('\\', '/').split('/')) {
            val name = part.trim()
            when (name) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.size - 1)
                else -> parts.add(name)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/")
    }

    /** Whether [d] only repositions the agent's own panel, which is no part of the app on screen. */
    fun movesPanel(d: Decision): Boolean = d.action == "move_panel" || d.action == "minimize_panel"

    /**
     * The corner the model meant, from any of the usual spellings: "bottom_right", "bottom-right",
     * "topRight", "upper left", "bottom_left_corner". Null when it names no corner of the screen.
     */
    fun cornerName(raw: String): String? {
        val name = raw.lowercase()
        val vertical = when {
            "top" in name || "upper" in name -> "top"
            "bottom" in name || "lower" in name -> "bottom"
            else -> return null
        }
        val horizontal = when {
            "left" in name -> "left"
            "right" in name -> "right"
            else -> return null
        }
        return "${vertical}_$horizontal"
    }

    /** The first of the [keys] that is present with a non-blank text value; an empty text counts for "content". */
    private fun firstText(json: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (!json.has(key) || json.isNull(key)) continue
            val value = json.optString(key)
            if (value.isNotBlank()) return value.trim()
            if (key == "content") return ""
        }
        return null
    }

    private val KNOWN_ACTIONS = setOf(
        "tap", "long_press", "long_press_drag", "type", "swipe", "back", "home", "wait", "done", "fail",
        "ask_user", "open_app", "move_panel", "minimize_panel", "write_file", "read_file", "read_page",
    )

    /**
     * Why the model's reply is not a usable action, in a sentence the model can act on, or null when it is
     * fine or says nothing to go on (no JSON object in it).
     */
    fun explainInvalid(raw: String): String? {
        val jsonText = LlmClient.extractJson(raw) ?: return "The reply contained no JSON object."
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return "The reply contained JSON that could not be read."
        val action = json.optString("action").trim().lowercase().let { ACTION_ALIASES[it] ?: it }
        return when {
            action.isEmpty() -> "The reply had no \"action\"."
            action !in KNOWN_ACTIONS -> "There is no action \"$action\". Use one of the actions in the list."
            action == "write_file" && firstText(json, "path", "file", "file_name", "filename", "file_path", "name") == null ->
                "write_file needs a \"path\"."
            action == "write_file" && firstText(json, "content", "text", "data", "body", "value") == null ->
                "write_file needs a \"content\": the full text of the file (\"\" for an empty file)."
            action == "read_file" && firstText(json, "path", "file", "file_name", "filename", "file_path", "name") == null ->
                "read_file needs a \"path\"."
            (action == "swipe" || action == "long_press_drag") &&
                listOf("path", "points").any { !json.isNull(it) && json.optJSONArray(it) != null } && stroke(json) == null ->
                "A drawn stroke needs a \"path\" with at least two [x,y] points, like [[120,300],[300,520]]."
            action == "move_panel" && cornerName(json.optString("corner")) == null ->
                "move_panel needs a \"corner\": top_left, top_right, bottom_left or bottom_right."
            action == "open_app" && json.optString("app").isBlank() -> "open_app needs an \"app\": the package name."
            action == "type" && json.optString("text").isBlank() -> "type needs a \"text\"."
            action == "ask_user" && json.optString("question").isBlank() -> "ask_user needs a \"question\"."
            else -> null
        }
    }

    private val camelCase = Regex("([a-z])([A-Z])")

    /**
     * The swipe direction the model meant, from the usual spellings: "down_left", "down-left", "downLeft",
     * "left and down". A name that is no direction at all comes back unchanged, so the check against
     * [DIRECTIONS] rejects it.
     */
    fun swipeDirection(raw: String): String {
        if (raw.isBlank()) return "up"
        val words = raw.trim().replace(camelCase, "$1 $2").lowercase().split('_', '-', ' ').filter { it.isNotEmpty() }
        val vertical = words.firstOrNull { it == "up" || it == "down" } ?: return raw.trim()
        val horizontal = words.firstOrNull { it == "left" || it == "right" } ?: return raw.trim()
        return "${vertical}_$horizontal"
    }

    private fun loadMs(json: JSONObject): Long {
        val raw = firstNumber(json, "load_ms", "wait_ms")
        if (raw.isNaN()) return DEFAULT_LOAD_MS
        return raw.toLong().coerceIn(MIN_LOAD_MS, MAX_LOAD_MS)
    }

    /**
     * How long to wait after [d] before looking at the screen again: the model's estimate, scaled by the
     * user's [patience] multiplier (1 = exactly as estimated, higher = more cautious).
     */
    fun settleMs(d: Decision, patience: Float): Long {
        if (d.action == "wait") return MIN_SETTLE_MS
        return Math.round(d.loadMs * patience).toLong().coerceIn(MIN_SETTLE_MS, MAX_SETTLE_MS)
    }

    private fun firstCoordinate(json: JSONObject, vararg keys: String): Int? =
        keys.firstNotNullOfOrNull { key -> coordinate(json, key) }

    private fun firstNumber(json: JSONObject, vararg keys: String): Double =
        keys.firstOrNull { key -> !json.isNull(key) }?.let { key -> json.optDouble(key, Double.NaN) } ?: Double.NaN

    private fun coordinate(json: JSONObject, key: String): Int? {
        if (!json.has(key)) return null
        val value = json.optDouble(key, Double.NaN)
        if (value.isNaN()) return null
        return Math.round(value).toInt().coerceAtLeast(0)
    }

    /** Identifies an action for stuck detection. */
    fun signature(d: Decision): String =
        listOf(
            d.action, d.target ?: "", d.x ?: "", d.y ?: "", d.text ?: "", d.direction ?: "", d.app ?: "", d.submit,
            d.toX ?: "", d.toY ?: "", d.distance, d.durationMs, d.corner ?: "",
            d.fingers, d.pinch ?: "", d.rotation, d.side ?: "",
            d.path ?: "", if (d.action == "write_file") d.content.hashCode() else "", d.strokePoints?.hashCode() ?: "",
            if (d.action == "read_page") "${d.scroll}|${d.pages ?: ""}|${d.copy}" else "",
        )
            .joinToString("|")

    /**
     * Turns a swipe into one path per finger, all in the same pixel space as [start] and [end].
     * A one-finger swipe is just start to end. With several fingers the paths run side by side;
     * a pinch spreads them around [start]; a turn moves them along a circle around it.
     * [width] and [height] bound the screen: every point stays inside them.
     */
    fun fingerPaths(
        d: Decision,
        width: Float,
        height: Float,
        start: Pair<Float, Float>,
        end: Pair<Float, Float>,
    ): List<List<Pair<Float, Float>>> {
        val turning = d.pinch != null
        val count = if (turning) maxOf(2, d.fingers) else d.fingers.coerceAtLeast(1)
        val travelX = end.first - start.first
        val travelY = end.second - start.second
        if (count == 1 && !turning) return listOf(listOf(start, end))

        val short = minOf(width, height)

        if (!turning) {
            // Fingers sit side by side, offset across the direction of travel.
            val length = hypot(travelX, travelY)
            val alongX = if (length > 0f) travelX / length else 0f
            val alongY = if (length > 0f) travelY / length else 1f
            val gap = FINGER_GAP * short
            return (0 until count).map { i ->
                val shift = gap * (i - (count - 1) / 2f)
                val acrossX = -alongY * shift
                val acrossY = alongX * shift
                List(SAMPLES + 1) { s ->
                    val t = s.toFloat() / SAMPLES
                    (start.first + acrossX + travelX * t).coerceIn(1f, width - 1f) to
                        (start.second + acrossY + travelY * t).coerceIn(1f, height - 1f)
                }
            }
        }

        // How far each finger sits from the centre at the start and at the end of the gesture.
        val reach = (PINCH_START + d.distance) * short
        var fromSpread: Float
        var toSpread: Float
        when (d.pinch) {
            PINCH_OUT -> { fromSpread = PINCH_START * short; toSpread = reach }
            PINCH_IN -> { toSpread = PINCH_START * short; fromSpread = reach }
            else -> { fromSpread = TURN_SPREAD * short; toSpread = fromSpread }
        }
        val most = MAX_REACH * short
        if (fromSpread > most) fromSpread = most
        if (toSpread > most) toSpread = most

        // Keep the centre where every finger fits on the screen.
        val cx = fit(start.first, maxOf(fromSpread, toSpread), width)
        val cy = fit(start.second, maxOf(fromSpread, toSpread), height)
        val turn = d.rotation * Math.PI / 180.0
        return (0 until count).map { i ->
            val angle = 2.0 * Math.PI * i / count
            List(SAMPLES + 1) { s ->
                val t = s.toFloat() / SAMPLES
                val radius = fromSpread + (toSpread - fromSpread) * t
                val at = angle + turn * t
                (cx + radius * Math.cos(at).toFloat()).coerceIn(1f, width - 1f) to
                    (cy + radius * Math.sin(at).toFloat()).coerceIn(1f, height - 1f)
            }
        }
    }

    private const val SAMPLES = 12

    private fun fit(value: Float, reach: Float, size: Float): Float {
        val low = reach + 1f
        val high = size - reach - 1f
        return if (low > high) size / 2f else value.coerceIn(low, high)
    }

    /** Returns a reason when the label of the thing being tapped looks irreversible. */
    fun riskyReason(label: String, t: Strings = En): String? {
        val match = RISKY.find(label) ?: return null
        return t.riskyReason(match.value)
    }

    /** Short human-readable description, used in the transcript, confirmations and the step history. */
    fun describe(d: Decision, targetLabel: String, t: Strings = En): String {
        val label = targetLabel.takeIf { it.isNotEmpty() }?.let { " \"$it\"" } ?: ""
        val element = d.target?.let { " [$it]" } ?: ""
        val point = if (d.x != null && d.y != null) " (${d.x}, ${d.y})" else ""
        return when (d.action) {
            "tap" -> t.tapAction("$label$element$point")
            "long_press" -> t.longPressAction("$label$element$point")
            "long_press_drag" -> if (d.strokePoints != null) {
                t.longPressDraw("${d.strokePoints.first()}", d.strokePoints.size, "${d.strokePoints.last()}")
            } else t.longPressDragTo("$label$element$point", "(${d.toX}, ${d.toY})")
            "type" -> t.typeAction(d.text!!) + if (d.submit) t.pressEnterSuffix else ""
            "swipe" -> if (d.strokePoints != null) {
                t.drawStroke(d.strokePoints.size, "${d.strokePoints.first()}", "${d.strokePoints.last()}") +
                    if (d.durationMs >= 800L) t.slowlySuffix(d.durationMs) else ""
            } else {
                val from = if (d.x != null && d.y != null) t.fromSuffix(d.x, d.y) else ""
                val to = if (d.toX != null && d.toY != null) t.toSuffix(d.toX, d.toY) else ""
                val slow = if (d.durationMs >= 800L) t.slowlySuffix(d.durationMs) else ""
                val around = if (d.x != null && d.y != null) t.aroundPoint(d.x, d.y) else t.aroundCentre
                val degrees = kotlin.math.abs(d.rotation).let { if (it == it.toLong().toFloat()) "${it.toLong()}" else "$it" }
                val clockwise = if (d.rotation > 0f) t.clockwise else t.anticlockwise
                val turn = if (d.rotation == 0f) "" else t.whileTurning(degrees, clockwise)
                when {
                    d.pinch == PINCH_OUT -> t.pinchOut(around, turn, slow)
                    d.pinch == PINCH_IN -> t.pinchIn(around, turn, slow)
                    d.pinch == TURN -> t.rotateAction(degrees, clockwise, around, slow)
                    else -> t.swipeAction(t.swipeDirection(d.direction!!), from, to) +
                        (if (d.fingers > 1) t.fingersSuffix(d.fingers) else "") + slow
                }
            }
            "back" -> t.pressBackAction
            "home" -> t.pressHomeAction
            "open_app" -> t.openAppAction(d.app!!)
            "move_panel" -> t.movePanelAction(d.corner!!)
            "minimize_panel" -> t.minimizePanelAction(d.side ?: t.nearer)
            "wait" -> t.wait
            "write_file" -> t.writeFileAction(d.path!!)
            "read_file" -> t.readFileAction(d.path!!)
            "read_page" -> t.readPageAction(if (d.scroll) (d.pages ?: DEFAULT_READ_PAGES) else 0)
            else -> d.action
        }
    }

    /** Actions the agent still carries out itself in assistant mode: none of them touches the user's app. */
    val GUIDED_BY_AGENT = setOf("open_app", "move_panel", "minimize_panel", "wait")

    /**
     * What the floating panel tells the user to do in assistant mode: the model's own "instruction" when it
     * gave one, else a sentence made from the action. [description] is [describe] for the action.
     */
    fun instruction(d: Decision, description: String, t: Strings = En): String {
        d.instruction?.let { return it }
        if (d.action == "type") d.text?.let { return t.instructionType(it, if (d.submit) t.pressEnterSuffix else "") }
        return t.instructionFrom(description)
    }

    /** Label of the element a tap/long-press refers to: by id, else whatever is under the point. */
    fun targetLabel(d: Decision, findById: (String) -> String?, elementAt: (Int, Int) -> String?): String {
        if (d.action !in setOf("tap", "long_press", "long_press_drag")) return ""
        d.target?.let { target -> findById(target)?.let { return it } }
        if (d.x != null && d.y != null) elementAt(d.x, d.y)?.let { return it }
        return ""
    }
}
