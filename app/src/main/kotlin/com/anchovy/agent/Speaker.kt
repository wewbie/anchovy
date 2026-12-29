package com.anchovy.agent

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Reads assistant-mode instructions aloud with the phone's own speech engine. Phones without an engine, or
 * without a voice for the chosen language, stay silent: speech is a convenience, never a reason to fail.
 * Why it is silent is written to the log (tag "AnchovySpeech").
 *
 * The engine starts asynchronously, so the first instruction may arrive before it is ready; that one is kept
 * and read as soon as the engine is. Safe to call from any thread.
 */
class Speaker(context: Context, /** How fast to read: 1 is the phone's normal pace. */ private val rate: Float = 1f) {

    @Volatile
    private var engine: TextToSpeech? = null

    /** Set once the engine has started, and protected by [lock] together with [waiting]. */
    private var ready = false

    /** What was asked for before the engine was ready, if anything. */
    private var waiting: Pair<String, Locale>? = null

    private val lock = Any()

    init {
        val speech = TextToSpeech(context.applicationContext) { status ->
            // The engine itself is set by then: the callback never arrives from inside the constructor.
            val first: Pair<String, Locale>? = synchronized(lock) {
                ready = status == TextToSpeech.SUCCESS
                waiting.also { waiting = null }
            }
            val speech = engine
            if (ready && speech != null) first?.let { (text, locale) ->
                read(speech, locale)?.let { speak(speech, it, text) }
            } else if (!ready) Log.w(TAG, "No speech engine started (status $status), so instructions are not read aloud. " +
                "Check that a text-to-speech engine is installed and enabled in the phone's settings.")
        }
        engine = speech
        speech.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
    }

    /** Reads [text] in [language], replacing anything still being read. */
    fun say(text: String, language: Language) {
        if (text.isBlank()) return
        val locale = Locale.forLanguageTag(language.tag)
        val first = synchronized(lock) {
            if (ready) null else { waiting = text to locale; true }
        }
        if (first != null) return
        val speech = engine ?: return
        val voice = read(speech, locale) ?: return
        speak(speech, voice, text)
    }

    /** The language to read in: the one chosen, else the language without its region. Null when there is no voice for either. */
    private fun read(speech: TextToSpeech, locale: Locale): Locale? {
        if (speech.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) return locale
        val plain = Locale.forLanguageTag(locale.language)
        // A voice that does not know the language would read it as noise.
        val fallback = if (plain.toString() != locale.toString() && speech.isLanguageAvailable(plain) >= TextToSpeech.LANG_AVAILABLE)
            plain else null
        if (fallback == null) Log.w(TAG, "The speech engine has no voice for $locale, so instructions in it are not read aloud. " +
            "Install that language's voice in the text-to-speech settings, or set the phone's speech engine to one that has it.")
        return fallback
    }

    private fun speak(speech: TextToSpeech, locale: Locale, text: String) {
        speech.language = locale
        speech.setSpeechRate(rate)
        // Read on the assistant sound stream, at the media volume.
        speech.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "instruction")
    }

    /** Stops reading; the instruction it was reading is over. */
    fun stop() {
        synchronized(lock) { waiting = null }
        if (ready) engine?.stop()
    }

    fun close() {
        synchronized(lock) {
            ready = false
            waiting = null
        }
        engine?.shutdown()
        engine = null
    }

    private companion object {
        const val TAG = "AnchovySpeech"
    }
}
