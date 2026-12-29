package com.anchovy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLogicTest {

    // ---------------------------------------------------------------- parsing

    @Test
    fun parsesPlainJsonAction() {
        val d = AgentLogic.parseDecision("""{"thought":"open settings","action":"tap","target":"e4"}""")
        assertNotNull(d)
        assertEquals("tap", d!!.action)
        assertEquals("e4", d.target)
    }

    @Test
    fun parsesJsonInsideCodeFenceAndProse() {
        val raw = "Here is my decision:\n```json\n{\"action\": \"swipe\", \"direction\": \"up\", \"thought\": \"scroll \\\"down\\\" the list {ok}\"\n}\n```\nDone."
        val d = AgentLogic.parseDecision(raw)
        assertNotNull(d)
        assertEquals("swipe", d!!.action)
        assertEquals("up", d.direction)
    }

    @Test
    fun mapsCommonActionAliases() {
        assertEquals("tap", AgentLogic.parseDecision("""{"action":"click","x":10,"y":20}""")!!.action)
        assertEquals("type", AgentLogic.parseDecision("""{"action":"input_text","text":"hi"}""")!!.action)
        assertEquals("back", AgentLogic.parseDecision("""{"action":"press_back"}""")!!.action)
        assertEquals("done", AgentLogic.parseDecision("""{"action":"terminate","summary":"ok"}""")!!.action)
    }

    @Test
    fun parsesTheTaskNote() {
        val d = AgentLogic.parseDecision("""{"action":"tap","target":"e4","note":"opened Settings; Wi-Fi tab is next"}""")!!
        assertEquals("opened Settings; Wi-Fi tab is next", d.note)
        assertEquals("plan", AgentLogic.parseDecision("""{"action":"back","scratchpad":"plan"}""")!!.note)
        assertNull(AgentLogic.parseDecision("""{"action":"back"}""")!!.note)
        assertNull(AgentLogic.parseDecision("""{"action":"back","note":"  "}""")!!.note)
        assertEquals(AgentLogic.MAX_NOTE_CHARS, AgentLogic.parseDecision("""{"action":"back","note":"${"x".repeat(5000)}"}""")!!.note!!.length)
    }

    @Test
    fun stepMessageCarriesTheTaskNote() {
        val with = Prompt.step("goal", emptyList(), 5, 10, 100, 200, "com.a", null, note = "e12 rejected: use position")
        assertTrue(with.contains("Your note for this task"))
        assertTrue(with.contains("e12 rejected: use position"))
        assertTrue(Prompt.step("goal", emptyList(), 5, 10, 100, 200, "com.a", null).contains("Your note for this task").not())
        assertTrue(Prompt.system(emptyList(), treeAttached = false).contains("\"note\" is your memory for this task"))
    }

    @Test
    fun roundsFloatCoordinates() {
        val d = AgentLogic.parseDecision("""{"action":"tap","x":120.6,"y":99.2}""")
        assertEquals(121, d!!.x)
        assertEquals(99, d.y)
    }

    @Test
    fun rejectsIncompleteOrUnknownActions() {
        assertNull(AgentLogic.parseDecision("""{"action":"tap"}"""))            // no target, no coordinates
        assertNull(AgentLogic.parseDecision("""{"action":"tap","x":10}"""))    // only one coordinate
        assertNull(AgentLogic.parseDecision("""{"action":"type"}"""))          // no text
        assertNull(AgentLogic.parseDecision("""{"action":"open_app"}"""))      // no app
        assertNull(AgentLogic.parseDecision("""{"action":"teleport"}"""))      // unknown
        assertNull(AgentLogic.parseDecision("I cannot do that."))
    }

    @Test
    fun parsesMovePanelOnlyWithAKnownCorner() {
        val d = AgentLogic.parseDecision("""{"action":"move_panel","corner":"Bottom-Right"}""")!!
        assertEquals("bottom_right", d.corner)
        assertEquals("move the Anchovy panel to the bottom right corner", AgentLogic.describe(d, ""))
        assertNull(AgentLogic.parseDecision("""{"action":"move_panel","corner":"middle"}"""))
        assertNull(AgentLogic.parseDecision("""{"action":"move_panel"}"""))
    }

    @Test
    fun readsTheCornerFromOtherSpellings() {
        assertEquals("bottom_right", AgentLogic.cornerName("bottom-right"))
        assertEquals("bottom_right", AgentLogic.cornerName("bottomRight"))
        assertEquals("top_left", AgentLogic.cornerName("Upper Left Corner"))
        assertEquals("top_left", AgentLogic.cornerName("top_left|top_right|bottom_right|bottom_left"))
        assertNull(AgentLogic.cornerName("center"))
        assertNull(AgentLogic.cornerName("top"))
        assertNull(AgentLogic.cornerName("left"))
    }

    @Test
    fun parsesMinimizePanel() {
        val d = AgentLogic.parseDecision("""{"action":"minimize_panel","side":"Right"}""")!!
        assertEquals("right", d.side)
        assertEquals("minimize the Anchovy panel to the right edge of the screen", AgentLogic.describe(d, ""))
        assertTrue(AgentLogic.movesPanel(d))
        assertNull(AgentLogic.parseDecision("""{"action":"minimize_panel"}""")!!.side)
        assertEquals("minimize_panel", AgentLogic.parseDecision("""{"action":"hide_panel"}""")!!.action)
    }

    // ---------------------------------------------------------------- risk detection

    @Test
    fun readsDiagonalSwipeDirectionsFromTheUsualSpellings() {
        assertEquals("down_left", AgentLogic.swipeDirection("down_left"))
        assertEquals("down_left", AgentLogic.swipeDirection("Down-Left"))
        assertEquals("down_left", AgentLogic.swipeDirection("downLeft"))
        assertEquals("up_left", AgentLogic.swipeDirection("left and up"))
        assertEquals("up_right", AgentLogic.swipeDirection("right_up"))
        assertEquals("up", AgentLogic.swipeDirection("up"))
        assertEquals("sideways", AgentLogic.swipeDirection("sideways"))
        val d = AgentLogic.parseDecision("""{"action":"swipe","direction":"downRight","distance":0.5}""")!!
        assertEquals("down_right", d.direction)
        assertEquals(0.5f, d.distance)
        assertEquals("swipe down-right", AgentLogic.describe(d, ""))
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","direction":"sideways"}"""))
    }

    @Test
    fun keepsFileActionsInsideTheFolder() {
        val w = AgentLogic.parseDecision("""{"action":"write_file","path":"notes\\ideas.txt","content":"hello"}""")!!
        assertEquals("write file \"notes\\ideas.txt\"", AgentLogic.describe(w, ""))
        assertEquals("notes/ideas.txt", AgentLogic.safePath(w.path!!))
        assertEquals("hello", w.content)
        assertEquals("write_file", AgentLogic.parseDecision("""{"action":"save_file","path":"a.txt","content":""}""")!!.action)
        assertEquals("read_file", AgentLogic.parseDecision("""{"action":"read_file","path":"a.txt"}""")!!.action)
        assertNull(AgentLogic.parseDecision("""{"action":"write_file","path":"a.txt"}"""))      // no content
        assertNull(AgentLogic.parseDecision("""{"action":"write_file","content":"x"}"""))       // no path
        assertNull(AgentLogic.parseDecision("""{"action":"read_file"}"""))                     // no path
        assertEquals("a.txt", AgentLogic.safePath("./a.txt"))
        assertEquals("a/b.txt", AgentLogic.safePath("/a/b.txt"))
        assertNull(AgentLogic.safePath("../a.txt"))                               // would climb out of the folder
        assertEquals("a.txt", AgentLogic.safePath("notes/../a.txt"))
        assertNull(AgentLogic.safePath("../.."))
        assertNull(AgentLogic.safePath("   "))
    }

    @Test
    fun readsFileActionsFromOtherNamesAndExplainsBadOnes() {
        val w = AgentLogic.parseDecision("""{"action":"create_file","filename":"a.txt","data":"hi"}""")!!
        assertEquals("write_file", w.action)
        assertEquals("a.txt", w.path)
        assertEquals("hi", w.content)
        assertEquals("", AgentLogic.parseDecision("""{"action":"write_file","path":"a.txt","content":""}""")!!.content)
        assertEquals("read_file", AgentLogic.parseDecision("""{"action":"read_text_file","file":"a.txt"}""")!!.action)
        assertEquals(null, AgentLogic.explainInvalid("""{"action":"write_file","path":"a.txt","content":"x"}"""))
        assertEquals(null, AgentLogic.explainInvalid("""{"action":"tap","x":1,"y":2}"""))
        assertEquals("The reply contained no JSON object.", AgentLogic.explainInvalid("nope"))
        assertEquals("There is no action \"teleport\". Use one of the actions in the list.", AgentLogic.explainInvalid("""{"action":"teleport"}"""))
        assertEquals("write_file needs a \"content\": the full text of the file (\"\" for an empty file).",
            AgentLogic.explainInvalid("""{"action":"write_file","path":"a.txt"}"""))
        assertEquals("read_file needs a \"path\".", AgentLogic.explainInvalid("""{"action":"read_file"}"""))
    }

    @Test
    fun drawsStrokesThroughPoints() {
        val curve = AgentLogic.parseDecision(
            """{"action":"swipe","path":[[100,200],[300,520],[540,380]],"duration_ms":1500}"""
        )!!
        assertEquals(listOf(100 to 200, 300 to 520, 540 to 380), curve.strokePoints)
        assertEquals(1500L, curve.durationMs)
        assertEquals("draw a stroke through 3 points, from (100, 200) to (540, 380) slowly (1500 ms)", AgentLogic.describe(curve, ""))
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","path":[[100,200]]}"""))   // never a plain swipe instead

        val hold = AgentLogic.parseDecision("""{"action":"long_press_drag","points":[{"x":10,"y":20},{"x":30,"y":40}]}""")!!
        assertEquals(listOf(10 to 20, 30 to 40), hold.strokePoints)
        assertTrue(AgentLogic.describe(hold, "").startsWith("long-press (10, 20), then draw through 2 points"))

        // Too few points is not a stroke, and the model is told why.
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","path":[[100,200]]}"""))
        assertEquals("A drawn stroke needs a \"path\" with at least two [x,y] points, like [[120,300],[300,520]].",
            AgentLogic.explainInvalid("""{"action":"swipe","path":[[100,200]]}"""))
        // A straight swipe still works, and a file path is not mistaken for a stroke.
        assertEquals("up", AgentLogic.parseDecision("""{"action":"swipe"}""")!!.direction)
        assertEquals("notes/a.txt", AgentLogic.parseDecision("""{"action":"write_file","path":"notes/a.txt","content":"x"}""")!!.path)
    }

    @Test
    fun flagsIrreversibleLabels() {
        assertNotNull(AgentLogic.riskyReason("Send message"))
        assertNotNull(AgentLogic.riskyReason("确认付款"))
        assertNotNull(AgentLogic.riskyReason("删除此联系人"))
        assertNotNull(AgentLogic.riskyReason("Log out"))
    }

    @Test
    fun doesNotFlagOrdinaryLabels() {
        assertNull(AgentLogic.riskyReason("Display"))
        assertNull(AgentLogic.riskyReason("设置"))
        assertNull(AgentLogic.riskyReason(""))
    }

    @Test
    fun parsesSwipesWithStartEndAndSpeed() {
        val plain = AgentLogic.parseDecision("""{"action":"swipe","direction":"up"}""")!!
        assertEquals(0.4f, plain.distance)
        assertEquals(400L, plain.durationMs)
        assertNull(plain.x)

        val fromPoint = AgentLogic.parseDecision("""{"action":"swipe","direction":"down","x":300,"y":900}""")!!
        assertEquals(300, fromPoint.x)
        assertNull(fromPoint.toX)
        assertEquals("swipe down from (300, 900)", AgentLogic.describe(fromPoint, ""))

        val drag = AgentLogic.parseDecision(
            """{"action":"swipe","direction":"right","x":100,"y":500,"to_x":700,"to_y":500,"duration_ms":1500}"""
        )!!
        assertEquals(700, drag.toX)
        assertEquals(1500L, drag.durationMs)
        assertEquals("swipe right from (100, 500) to (700, 500) slowly (1500 ms)", AgentLogic.describe(drag, ""))

        // Bad values are clamped or rejected rather than crashing.
        assertEquals(5000L, AgentLogic.parseDecision("""{"action":"swipe","duration_ms":99999}""")!!.durationMs)
        assertEquals(0.9f, AgentLogic.parseDecision("""{"action":"swipe","distance":5}""")!!.distance)
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","x":100}"""))
    }

    @Test
    fun parsesLongPressDrags() {
        val byTarget = AgentLogic.parseDecision(
            """{"action":"long_press_drag","target":"e3","to_x":300,"to_y":700,"duration_ms":1200}"""
        )!!
        assertEquals(300, byTarget.toX)
        assertEquals(700, byTarget.toY)
        assertEquals(1200L, byTarget.durationMs)
        assertEquals("long-press [e3] then drag to (300, 700)", AgentLogic.describe(byTarget, ""))

        val alias = AgentLogic.parseDecision("""{"action":"drag","x":100,"y":500,"to_x":700,"to_y":500}""")!!
        assertEquals("long_press_drag", alias.action)
        assertEquals(400L, alias.durationMs)
        assertEquals("long-press (100, 500) then drag to (700, 500)", AgentLogic.describe(alias, ""))

        // Both a start and an end point are needed.
        assertNull(AgentLogic.parseDecision("""{"action":"long_press_drag","target":"e3"}"""))
        assertNull(AgentLogic.parseDecision("""{"action":"long_press_drag","to_x":700,"to_y":500}"""))
    }

    // ---------------------------------------------------------------- multi-touch

    @Test
    fun parsesPinchesAndTurns() {
        val zoomIn = AgentLogic.parseDecision("""{"action":"swipe","direction":"out"}""")!!
        assertEquals("out", zoomIn.pinch)
        assertEquals(2, zoomIn.fingers)
        assertEquals(0.25f, zoomIn.distance)
        assertEquals(600L, zoomIn.durationMs)
        assertEquals("pinch out (zoom in) around the screen centre", AgentLogic.describe(zoomIn, ""))

        val zoomOut = AgentLogic.parseDecision("""{"action":"swipe","direction":"in","x":540,"y":1200,"distance":0.4}""")!!
        assertEquals("in", zoomOut.pinch)
        assertEquals(0.4f, zoomOut.distance)
        assertEquals("pinch in (zoom out) around (540, 1200)", AgentLogic.describe(zoomOut, ""))

        val both = AgentLogic.parseDecision("""{"action":"swipe","direction":"out","rotate":-30}""")!!
        assertEquals(-30f, both.rotation)
        assertEquals("pinch out (zoom in) around the screen centre while turning 30° counter-clockwise", AgentLogic.describe(both, ""))

        val turn = AgentLogic.parseDecision("""{"action":"rotate","degrees":45,"x":100,"y":200}""")!!
        assertEquals(AgentLogic.TURN, turn.pinch)
        assertEquals(45f, turn.rotation)
        assertEquals("rotate 45° clockwise around (100, 200)", AgentLogic.describe(turn, ""))
    }

    @Test
    fun mapsZoomAliasesAndClampsTurns() {
        assertEquals(AgentLogic.PINCH_OUT, AgentLogic.parseDecision("""{"action":"zoom_in"}""")!!.pinch)
        assertEquals(AgentLogic.PINCH_IN, AgentLogic.parseDecision("""{"action":"pinch","direction":"in"}""")!!.pinch)
        assertEquals(AgentLogic.PINCH_OUT, AgentLogic.parseDecision("""{"action":"pinch"}""")!!.pinch)
        assertEquals(180f, AgentLogic.parseDecision("""{"action":"rotate","degrees":999}""")!!.rotation)
        assertEquals(90f, AgentLogic.parseDecision("""{"action":"rotate"}""")!!.rotation)
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","direction":"turn","rotate":0}""")) // nothing would move
        assertNull(AgentLogic.parseDecision("""{"action":"swipe","direction":"out","x":10}""")) // half a point
    }

    @Test
    fun parsesMultiFingerSwipes() {
        val two = AgentLogic.parseDecision("""{"action":"swipe","direction":"up","fingers":2}""")!!
        assertEquals(2, two.fingers)
        assertNull(two.pinch)
        assertEquals(0.4f, two.distance)
        assertEquals("swipe up with 2 fingers", AgentLogic.describe(two, ""))
        assertEquals(3, AgentLogic.parseDecision("""{"action":"swipe","fingers":9}""")!!.fingers)
        assertEquals("swipe up", AgentLogic.describe(AgentLogic.parseDecision("""{"action":"swipe"}""")!!, ""))
    }

    @Test
    fun oneFingerSwipeIsStillStartToEnd() {
        val d = AgentLogic.parseDecision("""{"action":"swipe","direction":"up"}""")!!
        val paths = AgentLogic.fingerPaths(d, 1000f, 2000f, 500f to 1600f, 500f to 400f)
        assertEquals(1, paths.size)
        assertEquals(listOf(500f to 1600f, 500f to 400f), paths[0])
    }

    @Test
    fun pinchSpreadsTwoFingersAroundThePoint() {
        val out = AgentLogic.parseDecision("""{"action":"swipe","direction":"out","x":500,"y":1000}""")!!
        val paths = AgentLogic.fingerPaths(out, 1000f, 2000f, 500f to 1000f, 500f to 1000f)
        assertEquals(2, paths.size)
        // Fingers open from 0.15 to 0.4 of the short side (1000 px) away from the centre.
        assertEquals(150f, distance(paths[0].first(), 500f to 1000f), 0.5f)
        assertEquals(400f, distance(paths[0].last(), 500f to 1000f), 0.5f)
        // The two fingers are mirror images, so the centre of the pinch stays put.
        assertEquals(paths[0].first().first, 1000f - paths[1].first().first, 0.01f)
        assertInside(paths, 1000f, 2000f)

        val inside = AgentLogic.parseDecision("""{"action":"swipe","direction":"in"}""")!!
        val closing = AgentLogic.fingerPaths(inside, 1000f, 2000f, 500f to 1000f, 500f to 1000f)
        assertEquals(400f, distance(closing[0].first(), 500f to 1000f), 0.5f)
        assertEquals(150f, distance(closing[0].last(), 500f to 1000f), 0.5f)
    }

    @Test
    fun pinchNearAnEdgeKeepsEveryFingerOnScreen() {
        val d = AgentLogic.parseDecision("""{"action":"swipe","direction":"out","x":0,"y":0,"distance":0.9}""")!!
        val paths = AgentLogic.fingerPaths(d, 1000f, 2000f, 2f to 2f, 2f to 2f)
        assertEquals(2, paths.size)
        assertInside(paths, 1000f, 2000f)
        assertTrue(paths[0].last() != paths[0].first()) // still a real pinch, not collapsed to a point
    }

    @Test
    fun turnMovesFingersAlongACircle() {
        val d = AgentLogic.parseDecision("""{"action":"rotate","degrees":90}""")!!
        val paths = AgentLogic.fingerPaths(d, 1000f, 2000f, 500f to 1000f, 500f to 1000f)
        assertEquals(2, paths.size)
        // A quarter turn: a finger on the right of the centre ends below it.
        assertEquals(750f, paths[0].first().first, 0.5f)
        assertEquals(1000f, paths[0].first().second, 0.5f)
        assertEquals(500f, paths[0].last().first, 0.5f)
        assertEquals(1250f, paths[0].last().second, 0.5f)
        assertInside(paths, 1000f, 2000f)
    }

    @Test
    fun twoFingerSwipeRunsParallelPaths() {
        val d = AgentLogic.parseDecision("""{"action":"swipe","direction":"up","fingers":2}""")!!
        val paths = AgentLogic.fingerPaths(d, 1000f, 2000f, 500f to 1600f, 500f to 400f)
        assertEquals(2, paths.size)
        // Side by side across the direction of travel: 80 px apart (0.08 of the short side).
        assertEquals(80f, paths[1].first().first - paths[0].first().first, 0.01f)
        assertEquals(1600f, paths[0].first().second, 0.01f)
        assertEquals(400f, paths[1].last().second, 0.01f)
        assertEquals(3, AgentLogic.fingerPaths(AgentLogic.parseDecision("""{"action":"swipe","fingers":3}""")!!, 1000f, 2000f, 500f to 1600f, 500f to 400f).size)
    }

    private fun distance(a: Pair<Float, Float>, b: Pair<Float, Float>): Float =
        kotlin.math.hypot(a.first - b.first, a.second - b.second)

    private fun assertInside(paths: List<List<Pair<Float, Float>>>, w: Float, h: Float) {
        for (path in paths) for ((x, y) in path) {
            assertTrue("x $x out of screen", x >= 1f && x <= w - 1f)
            assertTrue("y $y out of screen", y >= 1f && y <= h - 1f)
        }
    }

    @Test
    fun readsTokenUsageWhenPresent() {
        val usage = LlmClient.extractUsage(
            """{"usage":{"prompt_tokens":1100,"completion_tokens":134,"total_tokens":1234}}"""
        )!!
        assertEquals(1100, usage.prompt)
        assertEquals(134, usage.completion)
        assertEquals(1234, usage.total)
        assertNull(LlmClient.extractUsage("""{"choices":[]}"""))
    }

    @Test
    fun extractContentAcceptsStringOrParts() {
        assertEquals("hi", LlmClient.extractContent("""{"choices":[{"message":{"role":"assistant","content":"hi"}}]}"""))
        assertEquals(
            "a b",
            LlmClient.extractContent("""{"choices":[{"message":{"content":[{"type":"text","text":"a "},{"type":"text","text":"b"}]}}]}""")
        )
    }

    // ---------------------------------------------------------------- descriptions

    @Test
    fun describeTapByElementOmitsPoint() {
        assertEquals("tap \"Settings\" [e4]", described("""{"action":"tap","target":"e4"}""", "Settings"))
    }

    @Test
    fun describeTapByPoint() {
        assertEquals("tap (120, 340)", described("""{"action":"tap","x":120,"y":340}""", ""))
    }

    private fun described(json: String, label: String): String =
        AgentLogic.describe(AgentLogic.parseDecision(json)!!, label)

    @Test
    fun targetLabelPrefersElementIdThenPoint() {
        val tap = AgentLogic.parseDecision("""{"action":"tap","target":"e2"}""")!!
        assertEquals("Wi-Fi", AgentLogic.targetLabel(tap, { if (it == "e2") "Wi-Fi" else null }, { _, _ -> "under" }))
        val byPoint = AgentLogic.parseDecision("""{"action":"tap","x":5,"y":5}""")!!
        assertEquals("under", AgentLogic.targetLabel(byPoint, { null }, { _, _ -> "under" }))
    }

    // ---------------------------------------------------------------- settle time

    private fun settle(json: String, patience: Float = 1f): Long =
        AgentLogic.settleMs(AgentLogic.parseDecision(json)!!, patience)

    @Test
    fun loadEstimateDefaultsAndClamps() {
        assertEquals(1500L, settle("""{"action":"tap","target":"e2"}"""))
        assertEquals(6000L, settle("""{"action":"tap","target":"e2","load_ms":6000}"""))
        assertEquals(30000L, settle("""{"action":"open_app","app":"a.b","load_ms":999999}"""))
        assertEquals(200L, settle("""{"action":"tap","x":1,"y":1,"load_ms":-50}"""))
    }

    @Test
    fun patienceScalesTheEstimate() {
        val tap = """{"action":"tap","target":"e2","load_ms":2000}"""
        assertEquals(2000L, settle(tap, 1f))
        assertEquals(3500L, settle(tap, 1.75f))
        assertEquals(500L, settle(tap, 0.25f))
    }

    @Test
    fun waitActionIsNotWaitedForTwice() {
        assertEquals(200L, settle("""{"action":"wait","load_ms":8000}""", 4f))
    }

    // ---------------------------------------------------------------- saved models

    private fun profile(name: String = "", url: String = "https://a.example/v1", model: String = "m1"): ModelProfile =
        ModelProfile(Profiles.newId(), name, url, model, "key-$model")

    @Test
    fun profilesSurviveJsonRoundTrip() {
        val saved = listOf(profile("Work"), profile("", "https://b.example/v1", "m2"))
        val loaded = Profiles.parse(Profiles.encode(saved))
        assertEquals(saved, loaded)
        assertEquals("Work", loaded[0].label)
        assertEquals("m2 · b.example", loaded[1].label)
    }

    @Test
    fun brokenProfileListsAreDroppedOrSkipped() {
        assertTrue(Profiles.parse(null).isEmpty())
        assertTrue(Profiles.parse("not json").isEmpty())
        assertEquals(1, Profiles.parse("""[{"name":"x"},{"id":"a","model":"m"}]""").size)
    }

    @Test
    fun switchingProfilesSwapsTheWholeConfiguration() {
        val a = profile("A", "https://a.example/v1", "m1")
        val b = profile("B", "https://b.example/v1", "m2")
        val s = AppSettings(profiles = listOf(a, b), activeProfileId = a.id)
        assertEquals("https://a.example/v1", s.baseUrl)
        assertEquals("key-m1", s.apiKey)
        val onB = s.withActiveProfile(b.id)
        assertEquals("https://b.example/v1", onB.baseUrl)
        assertEquals("m2", onB.model)
        assertEquals("key-m2", onB.apiKey)
        assertEquals(s, s.withActiveProfile("missing"))
    }

    @Test
    fun editingOnlyTouchesTheActiveProfile() {
        val a = profile("A", model = "m1")
        val b = profile("B", model = "m2")
        val s = AppSettings(profiles = listOf(a, b), activeProfileId = b.id)
        val edited = s.editActiveProfile { it.copy(model = "m3") }
        assertEquals(a, edited.profiles[0])
        assertEquals("m3", edited.model)
        assertEquals("m3", edited.profiles[1].model)
    }

    @Test
    fun newProfileIsSavedAndSelected() {
        val a = profile("A")
        val s = AppSettings(profiles = listOf(a), activeProfileId = a.id).withNewProfile()
        assertEquals(2, s.profiles.size)
        assertEquals("", s.baseUrl)
        assertEquals(s.profiles[1].id, s.activeProfileId)
        assertEquals(a, s.profiles[0])
    }

    @Test
    fun saveAsNewCopiesTheActiveModelUnderItsOwnId() {
        val a = profile("A")
        val s = AppSettings(profiles = listOf(a), activeProfileId = a.id).withActiveProfileCopied()
        assertEquals(listOf(a.id, s.activeProfileId), s.profiles.map { it.id })
        assertEquals(s.baseUrl, s.profiles[1].baseUrl)
        assertEquals(s.apiKey, s.profiles[1].apiKey)
        val renamed = s.editActiveProfile { it.copy(name = "B", model = "m9") }
        assertEquals("A", renamed.profiles[0].name)
        assertEquals("m1", renamed.profiles[0].model)
    }

    @Test
    fun deletingFallsBackToAnotherProfile() {
        val a = profile("A", model = "m1")
        val b = profile("B", model = "m2")
        val s = AppSettings(profiles = listOf(a, b), activeProfileId = a.id)
        val gone = s.withoutProfile(a.id)
        assertEquals(listOf(b), gone.profiles)
        assertEquals("m2", gone.model)
        assertEquals(s, s.withoutProfile("missing"))
    }

    // ---------------------------------------------------------------- privacy

    @Test
    fun redactsValidCardNumbersOnly() {
        assertTrue(ScreenReader.redact("card 4111 1111 1111 1111").contains("[redacted card number]"))
        assertTrue(ScreenReader.redact("4111111111111111").contains("[redacted card number]"))
        assertEquals("Order 1234567890123456", ScreenReader.redact("Order 1234567890123456"))
    }

    @Test
    fun redactsIdNumbers() {
        assertEquals("id [redacted ID number]", ScreenReader.redact("id 11010119900307123X"))
    }

    @Test
    fun luhnCheck() {
        assertTrue(ScreenReader.luhnValid("4111111111111111"))
        assertTrue(ScreenReader.luhnValid("5500 0000 0000 0004"))
        assertTrue(!ScreenReader.luhnValid("1234567890123456"))
        assertTrue(!ScreenReader.luhnValid("1234"))
    }

    // ---------------------------------------------------------------- assistant mode

    private fun guided(json: String, description: String = "unused") =
        AgentLogic.instruction(AgentLogic.parseDecision(json)!!, description)

    @Test
    fun instructionPrefersTheModelsOwnWording() {
        assertEquals("Tap the third item, \"Connections\".", guided("""{"action":"tap","target":"e3","instruction":"Tap the third item, \"Connections\"."}"""))
    }

    @Test
    fun instructionFallsBackToTheTypedText() {
        assertEquals("Type \"hello\" and press enter.", guided("""{"action":"type","text":"hello","submit":true}"""))
    }

    @Test
    fun instructionFallsBackToTheActionDescription() {
        assertEquals("Press Back.", guided("""{"action":"back"}""", "press Back"))
    }

    @Test
    fun onlyActionsOutsideTheUsersAppAreCarriedOutInAssistantMode() {
        assertEquals(setOf("open_app", "move_panel", "minimize_panel", "wait"), AgentLogic.GUIDED_BY_AGENT)
    }

    // ---------------------------------------------------------------- language

    @Test
    fun englishStaysTheWordingOfTheTestsAndTheDefault() {
        assertEquals(En, Language.from(null).strings)
        assertEquals(En, Language.from("xx").strings)
        assertEquals("swipe down-left from (10, 20) to (30, 40)", describe("""{"action":"swipe","direction":"down_left","x":10,"y":20,"to_x":30,"to_y":40}""", En))
    }

    @Test
    fun simplifiedChineseNamesTheSameActions() {
        val zh = Language.from("zh-CN").strings
        assertEquals("点按 \"设置\" [e3] (120, 340)", describe("""{"action":"tap","target":"e3","x":120,"y":340}""", zh, "设置"))
        assertEquals("输入“你好”并按回车", describe("""{"action":"type","text":"你好","submit":true}""", zh))
        assertEquals("向左下 滑动，从 (10, 20) 开始，到 (30, 40)", describe("""{"action":"swipe","direction":"down_left","x":10,"y":20,"to_x":30,"to_y":40}""", zh))
        assertEquals("把 Anchovy 面板移到左上角", describe("""{"action":"move_panel","corner":"top_left"}""", zh))
        assertEquals("按下返回键", describe("""{"action":"back"}""", zh))
    }

    @Test
    fun theFailurePrefixIsWhatBothLanguagesMarkAFailedStepWith() {
        assertTrue(En.elementMissing("e1").startsWith(En.failed))
        assertTrue(Zh.elementMissing("e1").startsWith(Zh.failed))
        assertTrue(En.failedBack.startsWith(En.failed))
        assertTrue(Zh.failedBack.startsWith(Zh.failed))
        assertTrue(En.readPageEmpty.startsWith(En.failed))
        assertTrue(Zh.readPageEmpty.startsWith(Zh.failed))
    }

    @Test
    fun theAssistantInstructionFollowsTheLanguageWhenTheModelGivesNone() {
        val zh = Language.from("zh-CN").strings
        val d = AgentLogic.parseDecision("""{"action":"tap","target":"e3"}""")!!
        assertEquals("Tap \"Wi‑Fi\" [e3].", AgentLogic.instruction(d, "tap \"Wi‑Fi\" [e3]", En))
        assertEquals("点按 \"Wi‑Fi\" [e3]。", AgentLogic.instruction(d, "点按 \"Wi‑Fi\" [e3]", zh))
    }

    @Test
    fun thePromptTellsTheModelWhichLanguageToThinkIn() {
        val prompt = Prompt.system(emptyList(), treeAttached = false, language = Language.SimplifiedChinese.promptName)
        assertTrue(prompt.contains("in Simplified Chinese (简体中文)"))
        assertTrue(prompt.contains("reasoning in it too"))
    }

    // ---------------------------------------------------------------- reading a page

    @Test
    fun parsesReadPageWithItsOptions() {
        val plain = AgentLogic.parseDecision("""{"action":"read_page"}""")!!
        assertEquals("read_page", plain.action)
        assertTrue(!plain.scroll && plain.pages == null && !plain.copy)
        val scroll = AgentLogic.parseDecision("""{"action":"read_page","scroll":true,"pages":3}""")!!
        assertTrue(scroll.scroll)
        assertEquals(3, scroll.pages)
        val pagesOnly = AgentLogic.parseDecision("""{"action":"read_page","pages":2}""")!!
        assertTrue(pagesOnly.scroll)
        assertEquals(2, pagesOnly.pages)
        assertEquals(AgentLogic.MAX_READ_PAGES, AgentLogic.parseDecision("""{"action":"read_page","pages":50}""")!!.pages)
        val copy = AgentLogic.parseDecision("""{"action":"copy_text"}""")!!
        assertEquals("read_page", copy.action)
        assertTrue(copy.copy)
        assertTrue(AgentLogic.parseDecision("""{"action":"read_page","copy":true}""")!!.copy)
        assertEquals("read_page", AgentLogic.parseDecision("""{"action":"grab_text"}""")!!.action)
        assertNull(AgentLogic.explainInvalid("""{"action":"read_page"}"""))
    }

    @Test
    fun namesReadPageInBothLanguages() {
        assertEquals("read the page text", describe("""{"action":"read_page"}""", En))
        assertEquals(
            "read the page text (up to 3 screens, scrolling down)",
            describe("""{"action":"read_page","pages":3}""", En),
        )
        val zh = Language.from("zh-CN").strings
        assertEquals("读取页面文字", describe("""{"action":"read_page"}""", zh))
        assertEquals("读取页面文字（向下滚动，最多 5 屏）", describe("""{"action":"read_page","scroll":true}""", zh))
    }

    @Test
    fun pageTextGoesIntoTheStepAfterIt() {
        val with = Prompt.step("goal", emptyList(), 2, 10, 100, 200, "com.a", null, pageText = "Chapter One\nIt was a bright day.")
        assertTrue(with.contains("Text read from the page"))
        assertTrue(with.contains("It was a bright day."))
        assertTrue(Prompt.step("goal", emptyList(), 2, 10, 100, 200, "com.a", null).contains("Text read from the page").not())
        assertTrue(Prompt.system(emptyList(), treeAttached = false).contains("\"action\":\"read_page\""))
    }

    private fun describe(json: String, t: Strings, label: String = ""): String =
        AgentLogic.describe(AgentLogic.parseDecision(json)!!, label, t)
}
