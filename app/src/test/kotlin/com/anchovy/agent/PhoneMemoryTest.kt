package com.anchovy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneMemoryTest {

    private fun texts(notes: List<MemoryNote>) = notes.map { "${it.app}|${it.text}" }

    @Test
    fun parsesGeneralAndAppSections() {
        val notes = PhoneMemory.parse(
            """
            # Phone memory

            prose that is not a note

            ## General
            - keep the volume low

            ## com.tencent.mm
            - Chats tab is bottom left
            * starred bullets count too
            """.trimIndent()
        )
        assertEquals(
            listOf("General|keep the volume low", "com.tencent.mm|Chats tab is bottom left", "com.tencent.mm|starred bullets count too"),
            texts(notes),
        )
    }

    @Test
    fun emptyOrMissingFileGivesNoNotes() {
        assertTrue(PhoneMemory.parse("").isEmpty())
    }

    @Test
    fun renderThenParseRoundTrips() {
        val notes = listOf(MemoryNote("com.a", "second app"), MemoryNote("General", "general note"))
        assertEquals(texts(notes).sorted(), texts(PhoneMemory.parse(PhoneMemory.render(notes))).sorted())
    }

    @Test
    fun mergeAddsDropsDuplicatesAndKeepsExistingOrder() {
        val existing = listOf(MemoryNote("com.a", "one"))
        val merged = PhoneMemory.merge(
            existing,
            listOf(MemoryNote("com.a", " ONE "), MemoryNote("com.b", "two"), MemoryNote("", "  ")),
        )
        assertEquals(listOf("com.a|one", "com.b|two"), texts(merged))
    }

    @Test
    fun mergeKeepsOnlyTheNewestNotesPerSection() {
        val existing = (1..PhoneMemory.MAX_NOTES_PER_SECTION).map { MemoryNote("com.a", "note $it") }
        val merged = PhoneMemory.merge(existing, listOf(MemoryNote("com.a", "newest")))
        assertEquals(PhoneMemory.MAX_NOTES_PER_SECTION, merged.size)
        assertEquals("note 2", merged.first().text)
        assertEquals("newest", merged.last().text)
    }

    @Test
    fun mergeCapsEachKindOfNoteSeparately() {
        val cap = PhoneMemory.MAX_NOTES_PER_SECTION
        val facts = (1..cap + 1).map { MemoryNote("com.a", "fact $it") }
        val worked = (1..cap).map { MemoryNote("com.a", "WORKED: step $it") }
        val merged = PhoneMemory.merge(facts + worked, listOf(MemoryNote("com.a", "FAILED: never do this")))
        assertEquals(2 * cap + 1, merged.size)
        // The oldest fact went; every worked note stayed.
        assertTrue(merged.none { it.text == "fact 1" })
        assertEquals(cap, merged.count { PhoneMemory.outcome(it.text) == PhoneMemory.Outcome.Worked })
    }

    @Test
    fun fileSplitsAnAppIntoWorkedFailedAndFacts() {
        val notes = listOf(
            MemoryNote("com.a", "fact"), MemoryNote("com.a", "FAILED: wrong way"), MemoryNote("com.a", "WORKED: right way"),
        )
        val file = PhoneMemory.render(notes)
        val headings = file.lines().filter { it.startsWith("###") }
        assertEquals(listOf("### Worked", "### Failed", "### Facts"), headings)
        assertEquals(texts(PhoneMemory.groups(notes).flatMap { it.second }), texts(PhoneMemory.parse(file)))
    }

    @Test
    fun untaggedNoteUnderASubheadingTakesItsKind() {
        val notes = PhoneMemory.parse("## com.a\n### Failed\n- wrong way\n### Worked\n- right way\n### Facts\n- fact\n")
        assertEquals(
            listOf("FAILED: wrong way", "WORKED: right way", "fact").map { "com.a|$it" },
            texts(notes),
        )
    }

    @Test
    fun relevantReturnsOwnSectionAndGeneral() {
        val notes = listOf(MemoryNote("General", "g"), MemoryNote("com.a", "a"), MemoryNote("com.b", "b"))
        assertEquals(listOf("General|g", "com.a|a"), texts(PhoneMemory.relevant(notes, "com.a")))
        assertTrue(PhoneMemory.relevant(notes, "com.zzz").any { it.app == "com.b" }.not())
    }

    @Test
    fun parsesLessonAndFilesUnknownAppsUnderGeneral() {
        val raw = """{"notes":[{"app":"com.a","note":"path that worked"},{"app":"com.hallucinated","note":"x"},{"note":"whole phone"}]}"""
        val notes = PhoneMemory.parseLesson(raw, listOf("com.a"))
        assertEquals(listOf("com.a|path that worked", "General|x", "General|whole phone"), texts(notes))
        assertTrue(PhoneMemory.parseLesson("not json at all", listOf("com.a")).isEmpty())
        assertTrue(PhoneMemory.parseLesson("""{"notes":[]}""", listOf("com.a")).isEmpty())
    }

    @Test
    fun stepMessageShowsOnlyRelevantNotes() {
        val withNotes = Prompt.step("goal", emptyList(), 1, 10, 100, 200, "com.a", null, listOf(MemoryNote("com.a", "tap by position")))
        assertTrue(withNotes.contains("Notes about this phone"))
        assertTrue(withNotes.contains("- tap by position"))

        val without = Prompt.step("goal", emptyList(), 1, 10, 100, 200, "com.a", null)
        assertTrue(without.contains("Notes about this phone").not())
    }

    @Test
    fun stepMessageReportsThePanelCorner() {
        val pinned = Prompt.step("goal", emptyList(), 1, 10, 100, 200, "com.a", null, panelCorner = "top_right")
        assertTrue(pinned.contains("pinned to the top right corner"))
        val tab = Prompt.step("goal", emptyList(), 1, 10, 100, 200, "com.a", null, panelCorner = "minimize_left")
        assertTrue(tab.contains("minimized to the left edge"))
        assertTrue(Prompt.step("goal", emptyList(), 1, 10, 100, 200, "com.a", null).contains("Anchovy panel").not())
    }

    @Test
    fun lessonNotesCarryTheirOutcome() {
        val raw = """{"notes":[
            {"app":"com.a","note":"the Chats tab is bottom left","outcome":"worked"},
            {"app":"com.a","note":"FAILED: paste is ignored in the search field; type directly","outcome":"failed"},
            {"note":"the Settings app takes 3 s to open"},
            {"note":"   ","outcome":"worked"}]}"""
        val notes = PhoneMemory.parseLesson(raw, listOf("com.a"))
        assertEquals(
            listOf(
                "com.a|WORKED: the Chats tab is bottom left",
                "com.a|FAILED: paste is ignored in the search field; type directly",
                "General|the Settings app takes 3 s to open",
            ),
            texts(notes),
        )
    }

    @Test
    fun outcomeIsReadFromTheTagInAnyCase() {
        assertEquals(PhoneMemory.Outcome.Worked, PhoneMemory.outcome("WORKED: tap by position"))
        assertEquals(PhoneMemory.Outcome.Failed, PhoneMemory.outcome(" failed: nothing happens"))
        assertEquals(null, PhoneMemory.outcome("the Chats tab is bottom left"))
        assertEquals("tap by position", PhoneMemory.body("worked: tap by position"))
        assertEquals("plain", PhoneMemory.body("plain"))
        assertEquals("FAILED: x", PhoneMemory.tagged(PhoneMemory.Outcome.Failed, "worked: x"))
        assertEquals("", PhoneMemory.tagged(PhoneMemory.Outcome.Worked, "  "))
        assertTrue(PhoneMemory.tagged(PhoneMemory.Outcome.Worked, "x".repeat(400)).length <= PhoneMemory.MAX_NOTE_LENGTH)
    }

    @Test
    fun recapPromptFocusesOnWhatWentWrongAfterAFailure() {
        val transcript = listOf("Step 1: tapped \"Settings\" -> the screen did not change; the plan had been: open settings")
        val failed = Prompt.learn("goal", transcript, "Result: the task failed. The same action was repeated", listOf("com.a"), emptyList(), "repeated three times")
        assertTrue(failed.contains("This task FAILED"))
        assertTrue(failed.contains("The task stopped because: repeated three times"))
        assertTrue(failed.contains("outcome"))
        assertTrue(failed.contains("the plan had been"))

        val limit = Prompt.learn("goal", transcript, "Result: the step limit was reached", listOf("com.a"), emptyList())
        assertTrue(limit.contains("step limit"))

        val done = Prompt.learn("goal", transcript, Prompt.SUCCESS_RESULT + " ok", listOf("com.a"), emptyList())
        assertTrue(done.contains("This task FAILED").not())
        assertTrue(done.contains("outcome\":\"failed\""))
    }

    @Test
    fun cleanCollapsesWhitespaceAndCapsLength() {
        assertEquals("a b", PhoneMemory.clean("  a\n\nb  "))
        assertEquals(PhoneMemory.MAX_NOTE_LENGTH, PhoneMemory.clean("x".repeat(400)).length)
    }
}
