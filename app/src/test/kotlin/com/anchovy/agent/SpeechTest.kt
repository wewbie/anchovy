package com.anchovy.agent

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SpeechTest {

    private lateinit var dir: File

    @Before
    fun makeFolder() {
        dir = Files.createTempDirectory("anchovy-model").toFile()
    }

    @After
    fun removeFolder() {
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------------ the model's files

    @Test
    fun theModelIsMadeOfTheFilesTheRecognizerOpens() {
        assertEquals(listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"), SpeechModel.PARTS.map { it.name })
        // Every file is the compact one, and about a fifth of a gigabyte together.
        assertTrue(SpeechModel.PARTS.filter { it.name.endsWith(".onnx") }.all { it.remote.endsWith(".int8.onnx") })
        assertEquals(198_270_793L, SpeechModel.totalBytes)
        assertTrue(SpeechModel.PARTS.all { it.size > 0 })
        // Large enough to be worth a fingerprint, and each has the publisher's.
        assertTrue(SpeechModel.PARTS.filter { it.size > 1_000_000 }.all { it.sha256?.length == 64 })
    }

    @Test
    fun eachFileHasAnAddressAtEveryHost() {
        val first = SpeechModel.PARTS.first()
        val mirror = SpeechModel.address(first, "https://hf-mirror.com")
        assertEquals("https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/${first.remote}", mirror)
        assertFalse(mirror.endsWith(first.name))
    }

    @Test
    fun aFileIsWholeOnlyWithTheRightLengthAndContents() {
        val part = SpeechModel.Part("abc", "abc", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val file = File(dir, "abc")

        write(file, "ab")
        assertFalse(SpeechModel.isWhole(part, file))
        write(file, "abd")
        assertFalse(SpeechModel.isWhole(part, file))
        write(file, "abc")
        assertTrue(SpeechModel.isWhole(part, file))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SpeechModel.sha256(file))
    }

    @Test
    fun aFileWithoutAFingerprintIsJudgedByItsLength() {
        val part = SpeechModel.Part("list", "list", 2, null)
        val file = File(dir, "list")

        write(file, "a")
        assertFalse(SpeechModel.isWhole(part, file))
        write(file, "zz")
        assertTrue(SpeechModel.isWhole(part, file))
    }

    // ------------------------------------------------------------------ the phone's recognizer's languages

    @Test
    fun listensInThePhonesLanguageWhenTheRecognizerHasIt() {
        val supported = listOf("en-US", "zh-CN", "zh-TW", "fr-FR")
        assertEquals("zh-CN", chooseSpeechLanguage(listOf("zh-CN", "en"), supported))
        assertEquals("fr-FR", chooseSpeechLanguage(listOf("fr-CA", "en"), supported))
        assertEquals("en-US", chooseSpeechLanguage(listOf("en-GB", "en"), supported))
    }

    @Test
    fun fallsBackToTheAppsLanguageWhenTheRecognizerLacksThePhones() {
        assertEquals("zh-CN", chooseSpeechLanguage(listOf("ko-KR", "zh-CN"), listOf("en-US", "zh-CN")))
        assertEquals("en-US", chooseSpeechLanguage(listOf("ko-KR", "en"), listOf("en-US", "zh-CN")))
    }

    @Test
    fun asksForNoLanguageTheRecognizerDoesNotHave() {
        assertNull(chooseSpeechLanguage(listOf("ko-KR", "ko"), emptyList()))
        assertNull(chooseSpeechLanguage(listOf("ko-KR", "en"), listOf("zh-CN", "ja-JP")))
        // A language is not matched on its name being the start of another one's tag.
        assertNull(chooseSpeechLanguage(listOf("zh", "en"), listOf("zha-CN")))
    }

    @Test
    fun asksOnlyForAKnownLanguageTheRecognizerHas() {
        assertEquals(listOf("zh-CN"), speechLanguageCandidates(listOf("zh-CN", "en"), listOf("en-US", "zh-CN")))
        // None of the wanted ones: any it has is still better than one it will refuse.
        assertEquals(listOf("ja-JP"), speechLanguageCandidates(listOf("ko-KR", "en"), listOf("ja-JP", "fr-FR")))
    }

    @Test
    fun triesTheWantedLanguagesThenTheKnownOnesWhenTheRecognizerDidNotSay() {
        // An unknown list is null, or empty answers a recognizer that never said what it has.
        assertEquals(listOf("zh-CN", "en", "en-US"), speechLanguageCandidates(listOf("zh-CN", "en"), null))
        assertEquals(listOf("zh-CN", "en-US"), speechLanguageCandidates(listOf("zh-CN"), emptyList()))
        // Asked once each, whatever the case it was written in.
        assertEquals(listOf("en-us", "zh-CN"), speechLanguageCandidates(listOf("en-us"), null))
    }

    // ------------------------------------------------------------------ the model's wording

    @Test
    fun joinsTheChineseCharactersTheModelSeparates() {
        assertEquals("今天天气不错", tidyTranscript("今天 天气 不错"))
        assertEquals("打开Wi‑Fi设置", tidyTranscript("打开 Wi‑Fi 设置"))
    }

    @Test
    fun leavesEnglishWordsApart() {
        assertEquals("turn on dark mode", tidyTranscript("turn on dark mode"))
        assertEquals("turn on dark mode", tidyTranscript(" turn  on\ndark mode "))
        assertEquals("", tidyTranscript("   "))
    }

    private fun write(file: File, text: String): File = file.apply { writeText(text) }
}
