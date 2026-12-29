package com.anchovy.agent

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.LocaleList
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Why listening ended without anything usable being heard. */
enum class SpeechProblem { Microphone, Network, Busy, Recognizer, Model }

/**
 * How one utterance ended. Exactly one of the two is about what became of it: [text] when something was
 * heard, [problem] when nothing was and something is to blame. Neither: there was only silence.
 */
data class SpeechResult(val text: String?, val problem: SpeechProblem?, /** What went wrong, in the words of whatever did, for the message shown. */ val detail: String? = null) {
    companion object {
        val SILENCE = SpeechResult(null, null)
    }
}

/** Listens for one utterance and reports the wording as it grows. Every method is called on the main thread. */
interface SpeechListener {
    /** [onEnd] is called exactly once on the main thread, unless [cancel] comes first. */
    fun start(onText: (String) -> Unit, onEnd: (SpeechResult) -> Unit)

    /** Stops listening: the last of what was heard is still reported. */
    fun finish()

    /** Stops listening, and reports nothing. */
    fun cancel()
}

/** The on-device model's wording as it would be written: it puts spaces between Chinese characters. */
internal fun tidyTranscript(raw: String): String =
    SPACE_BESIDE_CHINESE.replace(raw, "").replace(WHITE_SPACE, " ").trim()

// Beside anything outside ASCII, on either side of it: Chinese is written without spaces, also next to
// Latin words and numbers ("打开Wi‑Fi设置"), while Latin words keep theirs ("turn on dark mode").
private val SPACE_BESIDE_CHINESE = Regex("\\s+(?=[^\\x00-\\x7F])|(?<=[^\\x00-\\x7F])\\s+")
private val WHITE_SPACE = Regex("\\s+")

/**
 * The microphone of the chat screen: one utterance at a time, from whichever engine this phone has.
 * The phone's own speech recognizer comes first; where there is none, or when it fails, the model
 * downloaded in Settings runs on the phone itself. Called from the main thread only.
 */
object VoiceInput {
    data class State(
        val listening: Boolean = false,
        /** What was heard so far of the utterance being listened to. */
        val text: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** The utterance being listened to; null when there is none. */
    private var session: Session? = null
    private val main = Handler(Looper.getMainLooper())

    private class Session(val onEnd: (SpeechResult) -> Unit) {
        var listener: SpeechListener? = null
    }

    /** Whether the app may record. */
    fun hasMicrophone(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Whether this phone has a speech recognizer of its own. */
    fun hasPhoneRecognizer(context: Context): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    /**
     * Starts listening. Returns false, and listens to nothing, when this phone has no way to.
     * [onEnd] gets the outcome on the main thread, once; starting again replaces it.
     */
    fun start(context: Context, onEnd: (SpeechResult) -> Unit): Boolean {
        cancel()
        val appContext = context.applicationContext
        val current = Session(onEnd)
        session = current
        val phone = hasPhoneRecognizer(appContext)
        if (!(open(appContext, current, usePhone = phone) || (phone && open(appContext, current, usePhone = false)))) {
            cancel()
            return false
        }
        return true
    }

    /** Ends the utterance: the last of what was heard is still reported. */
    fun finish() {
        session?.listener?.finish()
    }

    /** Ends the utterance, and reports nothing. */
    fun cancel() {
        val old = session
        session = null
        old?.listener?.cancel()
        old?.listener = null
        _state.value = State()
    }

    /** Starts one engine for [current]; false when it could not be started. */
    private fun open(context: Context, current: Session, usePhone: Boolean): Boolean {
        if (!usePhone && !SpeechModel.isInstalled(context)) return false
        val engine: SpeechListener = try {
            if (usePhone) PlatformSpeechListener(context) else OnDeviceSpeechListener(context)
        } catch (e: Exception) {
            Log.w(TAG, "The speech listener could not be created", e)
            return false
        }
        current.listener = engine
        _state.value = State(listening = true)
        try {
            engine.start(
                onText = { text -> if (session === current) _state.update { it.copy(text = text) } },
                onEnd = { result -> ended(context, current, engine, result) },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Listening could not start", e)
            runCatching { engine.cancel() }
            if (session === current) current.listener = null
            return false
        }
        // Whatever happens, an utterance does not go on for ever: one that was never reported back ends here.
        main.postDelayed(
            { if (session === current && current.listener === engine) ended(context, current, engine, SpeechResult(null, SpeechProblem.Recognizer)) },
            WATCHDOG_MS,
        )
        return true
    }

    private fun ended(context: Context, current: Session, engine: SpeechListener, result: SpeechResult) {
        // A listener that was replaced or cancelled may still be reporting: that is not this utterance.
        if (session !== current || current.listener !== engine) return
        current.listener = null
        engine.cancel()
        if (result.problem != null && engine is PlatformSpeechListener && open(context, current, usePhone = false)) {
            // The phone's recognizer let us down: the model on the phone gets a turn of its own.
            Log.w(TAG, "The phone's speech recognizer did not work (${result.problem}); trying the on-device model")
            return
        }
        session = null
        _state.value = State()
        current.onEnd(result)
    }

    private const val WATCHDOG_MS = 60_000L
    private const val TAG = "AnchovySpeech"
}

/** What the phone's own speech recognizer heard. Its callbacks arrive on the main thread. */
private class PlatformSpeechListener(private val context: Context) : SpeechListener {
    private val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
    private val main = Handler(Looper.getMainLooper())
    private var onText: ((String) -> Unit)? = null
    private var onEnd: ((SpeechResult) -> Unit)? = null
    private var over = false
    private var started = false

    /** Waiting on a short timer before asking the recognizer again. */
    private var retrying = false
    private var permissionRetried = false

    /** What the recognizer said it has; null when it did not say (which is not the same as having nothing). */
    private var supported: List<String>? = null

    /** The languages to ask for, in the order to ask; the one at [at] is being asked for now. */
    private var candidates: List<String> = emptyList()
    private var at = 0

    init {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(partial: Bundle) {
                // The wording so far is provisional: it may still change before the final result.
                heard(partial)?.let { if (!over) onText?.invoke(it) }
            }

            override fun onResults(results: Bundle) {
                rememberWorking()
                val text = heard(results)
                end(if (text == null) SpeechResult.SILENCE else SpeechResult(text, null))
            }

            override fun onError(error: Int) {
                if (over) return
                when (error) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        // The app does hold the microphone: a recognizer that still says otherwise right
                        // after the permission was granted is asked once more before it is given up on.
                        if (!permissionRetried && VoiceInput.hasMicrophone(context)) {
                            permissionRetried = true
                            retry(PERMISSION_RETRY_MS)
                            return
                        }
                    }
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> {
                        // Not one it has: the next one gets a turn.
                        if (nextCandidate()) return
                    }
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        // One it has, whose model is not on the phone: it can bring it in itself, and then
                        // the same language is asked for again. Not when the model on the phone (which
                        // needs nothing from the recognizer's own service) is there to take over instead.
                        if (!downloadTried && Build.VERSION.SDK_INT >= 33 && !SpeechModel.isInstalled(context) && downloadModel()) return
                        if (nextCandidate()) return
                    }
                    // It listened, in this language: one it does not have would have said so already.
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> rememberWorking()
                }
                report(error, null)
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onRmsChanged(rmsdB: Float) {}
        })
    }

    private fun heard(bundle: Bundle): String? =
        bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifEmpty { null }

    /** What the recognizer said, in its own error code, when it was asked which languages it has. */
    private var checkError: Int? = null

    /** Whether the recognizer was already asked to download the model for the language at [at]. */
    private var downloadTried = false

    /** Waiting on a model the recognizer is downloading. */
    private var downloading = false

    /** Moves on to the next language to ask for; false when there is none left. */
    private fun nextCandidate(): Boolean {
        if (at + 1 >= candidates.size) return false
        at++
        downloadTried = false
        retry(0L)
        return true
    }

    /**
     * Asks the recognizer to bring in the model for the language at [at], if it can; true when that is
     * under way. On success the same language is asked for again; on failure the next one gets a turn.
     */
    private fun downloadModel(): Boolean {
        downloading = true
        val intent = intentFor(candidates.getOrNull(at))
        val mine = at
        val timeout = Runnable {
            if (over || !downloading || at != mine) return@Runnable
            downloading = false
            if (!nextCandidate()) report(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, "its model did not finish downloading")
        }
        try {
            recognizer.triggerModelDownload(
                intent,
                ContextCompat.getMainExecutor(context),
                object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {}

                    override fun onScheduled() {}

                    override fun onSuccess() {
                        if (over || !downloading || at != mine) return
                        downloading = false
                        main.removeCallbacks(timeout)
                        // The model is there now: this language works from here on.
                        candidates.getOrNull(at)?.let { readyLanguage = it }
                        begin()
                    }

                    override fun onError(error: Int) {
                        if (over || !downloading || at != mine) return
                        downloading = false
                        main.removeCallbacks(timeout)
                        if (!nextCandidate()) report(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, "its model could not be downloaded: error $error: ${nameOf(error)}")
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "The recognizer could not be asked to download a model", e)
            downloading = false
            return false
        }
        main.postDelayed(timeout, DOWNLOAD_TIMEOUT_MS)
        return true
    }

    /** Reports [error] as the end of this utterance, with what was asked for and what there is. */
    private fun report(error: Int, note: String?) {
        // With the recognizer's own code: phones differ in which ones they send, and what they
        // mean is the one thing that tells a broken recognizer from one without a network.
        val why = "error $error: ${nameOf(error)}" + when (error) {
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                // What was asked for and what there is: that is what tells a recognizer without the
                // language from one that answered before it knew.
                "; asked for ${listeningIn ?: "the phone's own language"}, it has: " +
                    (supported?.take(12)?.joinToString()
                        ?: "(unknown: the recognizer did not say" + (checkError?.let { ", check answered error $it: ${nameOf(it)}" } ?: "") + ")") +
                    if (note == null) "" else "; $note"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                if (VoiceInput.hasMicrophone(context)) " (the app has the microphone permission; the recognizer refused it)" else ""
            else -> ""
        }
        end(
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_AUDIO -> silence(SpeechProblem.Microphone, why)
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> silence(SpeechProblem.Network, why)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> silence(SpeechProblem.Busy, why)
                // Silence counts as nothing heard, not as a failure: a recognizer that is working fine
                // reports both when the user said nothing and when it could not make anything of it.
                // Which of the three it was, and in which language, is still told: that is what says
                // whether the microphone was not heard at all or the words were not in its language.
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_CLIENT ->
                    SpeechResult(null, null, why + ", listening in ${listeningIn ?: "the phone's own language"}")
                else -> silence(SpeechProblem.Recognizer, why)
            },
        )
    }

    private fun silence(problem: SpeechProblem, why: String) = SpeechResult(null, problem, why)

    /** The recognizer's own name for one of its error codes. */
    private fun nameOf(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK -> "network"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
        SpeechRecognizer.ERROR_AUDIO -> "audio recording failed"
        SpeechRecognizer.ERROR_SERVER -> "server error"
        SpeechRecognizer.ERROR_CLIENT -> "client error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "speech timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "insufficient permissions"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "server disconnected"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "language not supported"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "language unavailable"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "cannot listen on this connection"
        else -> "unknown"
    }

    override fun start(onText: (String) -> Unit, onEnd: (SpeechResult) -> Unit) {
        this.onText = onText
        this.onEnd = onEnd
        wanted = wantedLanguages(context)
        supported = supportedLanguages
        candidates = buildCandidates()
        // Asked in the background, with a recognizer of its own, so that it never holds up the listening:
        // the answer is kept for the next utterances, and for another language if this one is refused.
        if (supported == null) askLanguages()
        begin()
    }

    private fun baseIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    /** The intent to listen (or be asked) in [language]; left to the recognizer's own choice when null. */
    private fun intentFor(language: String?): Intent = baseIntent().apply {
        language?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) }
    }

    /** The languages to ask for, in the order to ask. */
    private fun buildCandidates(): List<String> {
        val rest = speechLanguageCandidates(wanted, supported)
        val ready = readyLanguage ?: return rest
        return listOf(ready) + rest.filter { !it.equals(ready, ignoreCase = true) }
    }

    /** Asks, on a recognizer of its own, which languages the phone's recognizer has. */
    private fun askLanguages() {
        val appContext = context.applicationContext
        val probe = if (Build.VERSION.SDK_INT >= 33) {
            try {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "A recognizer to ask which languages it has could not be created", e)
                null
            }
        } else {
            null
        }
        // Asked in the phone's own language: a check without one is one some recognizers cannot answer.
        askSupportedLanguages(probe, appContext, intentFor(wanted.firstOrNull())) { languages, error ->
            probe?.let { main.post { runCatching { it.destroy() } } }
            checkError = error
            if (languages != null) {
                supportedLanguages = languages
                supported = languages
                if (!over) languagesArrived()
            }
        }
    }

    /** What the recognizer has became known mid-utterance: a retry waiting on its turn uses it. */
    private fun languagesArrived() {
        candidates = buildCandidates()
        if (retrying && !downloading) {
            at = 0
            retry(0L)
        }
    }

    /** This language was listened in and not refused: it goes first from here on. */
    private fun rememberWorking() {
        listeningIn?.let { readyLanguage = it }
    }

    /** Asks the recognizer to listen, in the language at [at]. */
    private fun begin() {
        if (over) return
        started = true
        retrying = false
        downloading = false
        pendingRetry = null
        val language = candidates.getOrNull(at)
        listeningIn = language
        recognizer.startListening(intentFor(language))
    }

    /** Asks again after [delayMs]: at once for another language, a moment later for the microphone. */
    private fun retry(delayMs: Long) {
        pendingRetry?.let { main.removeCallbacks(it) }
        retrying = true
        val again = Runnable {
            pendingRetry = null
            begin()
        }
        pendingRetry = again
        if (delayMs <= 0L) main.post(again) else main.postDelayed(again, delayMs)
    }

    /** A retry waiting on its timer; one at a time, so a new one replaces it. */
    private var pendingRetry: Runnable? = null

    /** The phone's own language, then the app's. */
    private var wanted: List<String> = emptyList()

    /** The language asked for; null when the recognizer was left to its own choice. */
    private var listeningIn: String? = null

    private fun end(result: SpeechResult) {
        if (over) return
        over = true
        pendingRetry?.let { main.removeCallbacks(it) }
        pendingRetry = null
        recognizer.cancel()
        // Freed a moment later, outside the callback that is reporting: it is the recognizer's own.
        Handler(Looper.getMainLooper()).post { recognizer.destroy() }
        onEnd?.invoke(result)
    }

    override fun finish() {
        if (over) return
        // A model being downloaded is the one wait that is not a moment: letting go of the microphone
        // then is not "nothing was said", and the message says so.
        if (downloading) {
            end(silence(SpeechProblem.Recognizer, "the recognizer is still bringing in the model for ${candidates.getOrNull(at) ?: "this language"}; try again in a moment"))
            return
        }
        // Let go before it got as far as listening (a retry was waiting on its timer).
        if (!started || retrying) end(SpeechResult.SILENCE) else recognizer.stopListening()
    }

    override fun cancel() {
        if (over) return
        over = true
        recognizer.cancel()
        recognizer.destroy()
    }
}

/** The microphone did not deliver sound, for the reason given. */
private class MicrophoneFailure(message: String) : Exception(message)

/** The languages the phone's recognizer said it has; null until it answered (and never an empty list). */
@Volatile
private var supportedLanguages: List<String>? = null

/** The language the phone's recognizer last listened in without refusing: asked for first from then on. */
@Volatile
private var readyLanguage: String? = null

/**
 * Asks the phone's recognizer which languages it understands, through [answer], once (null when none
 * answered in time). The list is the same for as long as the recognizer is, so it is asked for once.
 *
 * From Android 13 the recognizer is asked directly, through the same binding it listens on; before that
 * the only way was a broadcast, which newer phones no longer deliver to recognizers, so that answer is
 * often missing and then simply counts as unknown.
 */
private fun askSupportedLanguages(
    recognizer: SpeechRecognizer?,
    context: Context,
    intent: Intent,
    answer: (languages: List<String>?, error: Int?) -> Unit,
) {
    var answered = false
    fun say(languages: List<String>?, error: Int? = null) {
        if (answered) return
        answered = true
        // An empty answer is no answer: it leaves the recognizer to be asked in the phone's own language.
        answer(languages?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }, error)
    }
    Handler(Looper.getMainLooper()).postDelayed({ say(null) }, ASK_TIMEOUT_MS)
    if (Build.VERSION.SDK_INT >= 33) {
        if (recognizer == null) {
            say(null)
            return
        }
        try {
            recognizer.checkRecognitionSupport(
                intent,
                ContextCompat.getMainExecutor(context),
                object : RecognitionSupportCallback {
                    override fun onSupportResult(support: RecognitionSupport) {
                        val all = buildList {
                            addAll(support.installedOnDeviceLanguages)
                            if (Build.VERSION.SDK_INT >= 34) addAll(support.pendingOnDeviceLanguages)
                            addAll(support.supportedOnDeviceLanguages)
                            addAll(support.onlineLanguages)
                        }.distinctBy { it.lowercase() }
                        say(all)
                    }

                    override fun onError(error: Int) {
                        say(null, error)
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "The recognizer could not be asked which languages it has", e)
            say(null)
        }
        return
    }
    context.sendOrderedBroadcast(
        Intent(RecognizerIntent.ACTION_GET_LANGUAGE_DETAILS),
        null,
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // Null when no recognizer put anything there: then the list only counts once one did.
                say(getResultExtras(false)?.getStringArrayList(RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES))
            }
        },
        null,
        Activity.RESULT_OK,
        null,
        null,
    )
}

/** Languages to listen in, the most wanted first: the phone's own, then the one the app is set to. */
private fun wantedLanguages(context: Context): List<String> {
    val locales = LocaleList.getDefault()
    return buildList {
        for (i in 0 until locales.size()) add(locales.get(i).toLanguageTag())
        add(SettingsStore.load(context).language)
    }
}

/** What is tried when the recognizer did not say what it has and the wanted languages did not do. */
private val LAST_RESORT_LANGUAGES = listOf("en-US", "zh-CN")

/**
 * The languages to ask the recognizer for, in the order to ask, until one of them is heard. When what
 * the recognizer has is known, that is the one that fits (any it has beats one it would refuse); when
 * the recognizer did not say, the [wanted] ones come first, then the two the models know, so that one
 * language the recognizer does not have does not end the listening.
 */
internal fun speechLanguageCandidates(wanted: List<String>, supported: List<String>?): List<String> {
    if (!supported.isNullOrEmpty()) {
        val chosen = chooseSpeechLanguage(wanted, supported) ?: supported.first()
        return listOf(chosen)
    }
    return (wanted + LAST_RESORT_LANGUAGES).filter { it.isNotBlank() }.distinctBy { it.lowercase() }
}

/**
 * The language, out of what the recognizer [supported], that best matches [wanted] (most wanted first):
 * the same language and region if it has it, else the same language in another region. A tag exactly as
 * the recognizer gave it, or null when it has none of them.
 */
internal fun chooseSpeechLanguage(wanted: List<String>, supported: List<String>): String? {
    val lower = supported.map { it.lowercase() }
    val same = wanted.map { it.lowercase() }
    val index = lower.indexOfFirst { it in same }
    if (index >= 0) return supported[index]
    val languages = wanted.map { it.lowercase().substringBefore('-') }
    for (language in languages) {
        val byLanguage = lower.indexOfFirst { it == language || it.startsWith("$language-") || it.startsWith("${language}_") }
        if (byLanguage >= 0) return supported[byLanguage]
    }
    return null
}

private const val ASK_TIMEOUT_MS = 2_000L
/** How long a recognizer that refused the microphone despite the app holding it is given to settle. */
private const val PERMISSION_RETRY_MS = 350L
/** How long a model the recognizer is bringing in is waited for before the next language gets a turn. */
private const val DOWNLOAD_TIMEOUT_MS = 30_000L
private const val TAG = "AnchovySpeech"

/** An error in a few words, to show with the message that says what did not work. */
private fun describe(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message.orEmpty().take(160)}"

/**
 * What the model on the phone heard, from the microphone. It reports the wording as it grows and stops by
 * itself at a pause after speech, at 2.4 seconds of silence, or after 20 seconds of one utterance.
 */
private class OnDeviceSpeechListener(private val context: Context) : SpeechListener {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var stopped = false

    @Volatile
    private var cancelled = false

    override fun start(onText: (String) -> Unit, onEnd: (SpeechResult) -> Unit) {
        thread(name = "anchovy-speech", isDaemon = true) {
            val result = try {
                hear { text -> main.post { if (!cancelled) onText(text) } }
            } catch (t: Throwable) {
                Log.w(TAG, "The on-device listening did not work", t)
                // Anything but the microphone itself is the model's doing; what exactly is passed along, so
                // that the message does not blame the microphone for it.
                SpeechResult(null, if (t is MicrophoneFailure) SpeechProblem.Microphone else SpeechProblem.Model, describe(t))
            }
            main.post { if (!cancelled) onEnd(result) }
        }
    }

    /** On the worker thread: records until the model finds the end of the utterance or the user lets go. */
    private fun hear(publish: (String) -> Unit): SpeechResult {
        val recognizer = try {
            OnDeviceRecognizer.get(context)
        } catch (t: Throwable) {
            Log.w(TAG, "The on-device model could not be loaded", t)
            return SpeechResult(null, SpeechProblem.Model, describe(t))
        }
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, SAMPLE_RATE / 2),
            )
        } catch (e: Exception) {
            Log.w(TAG, "The microphone could not be opened", e)
            return SpeechResult(null, SpeechProblem.Microphone, describe(e))
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            val state = recorder.state
            recorder.release()
            return SpeechResult(null, SpeechProblem.Microphone, "AudioRecord state $state (not initialized)")
        }
        val stream = recognizer.createStream()
        try {
            recorder.startRecording()
            val samples = FloatArray(CHUNK)
            val buffer = ShortArray(CHUNK)
            val started = SystemClock.elapsedRealtime()
            var text = ""

            /** Reads a chunk, runs it through the model, and says whether the model heard the utterance end. */
            fun step(): Boolean {
                val n = recorder.read(buffer, 0, buffer.size)
                if (n <= 0) throw MicrophoneFailure("the microphone returned $n instead of sound")
                for (i in samples.indices) samples[i] = if (i < n) buffer[i] / 32768f else 0f
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val heard = tidyTranscript(recognizer.getResult(stream).text)
                if (heard != text) {
                    text = heard
                    publish(heard)
                }
                return recognizer.isEndpoint(stream)
            }

            var ended = false
            while (!ended && !stopped && SystemClock.elapsedRealtime() - started < LIMIT_MS) ended = step()
            if (!ended && !cancelled) {
                // Let go of the button mid-word: the model works on chunks, so the last of what was said
                // is still in them. A moment of silence carries it through.
                samples.fill(0f)
                repeat(TAIL_CHUNKS) {
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                }
                text = tidyTranscript(recognizer.getResult(stream).text)
            }
            return if (text.isEmpty()) SpeechResult.SILENCE else SpeechResult(text, null)
        } finally {
            runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
            recorder.release()
            stream.release()
        }
    }

    override fun finish() {
        stopped = true
    }

    override fun cancel() {
        cancelled = true
        stopped = true
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        /** A tenth of a second; the model works on chunks of a third of a second. */
        const val CHUNK = 1600
        /** Silence to run through the model after the last of the sound, for the end of the utterance. */
        const val TAIL_CHUNKS = 4
        /** Past the model's own limit of 20 seconds for one utterance, in case it never finds the end. */
        const val LIMIT_MS = 30_000L
        const val TAG = "AnchovySpeech"
    }
}

/**
 * The model on the phone, loaded once and kept for as long as the app runs. Loading takes a few seconds
 * and a good deal of memory, so it is not done per utterance.
 */
object OnDeviceRecognizer {
    private val lock = ReentrantReadWriteLock()
    private var loaded: OnlineRecognizer? = null

    /**
     * Runs [block] with the recognizer, loading the model first if need be. Blocking, so not on the main
     * thread. The recognizer is held for the whole of [block]: it cannot be unloaded under a listener.
     */
    fun <T> use(context: Context, block: (OnlineRecognizer) -> T): T {
        lock.readLock().lock()
        try {
            return block(loaded ?: load(context))
        } finally {
            lock.readLock().unlock()
        }
    }

    fun get(context: Context): OnlineRecognizer = use(context) { it }

    /** Unloads the model, once nothing is listening through it. */
    fun release() {
        lock.writeLock().lock()
        try {
            loaded?.release()
            loaded = null
        } finally {
            lock.writeLock().unlock()
        }
    }

    private fun load(context: Context): OnlineRecognizer = synchronized(lock) {
        loaded ?: create(context).also { loaded = it }
    }

    private fun create(context: Context): OnlineRecognizer {
        // The model comes packed in the app: on first use it is put where the recognizer can read it.
        SpeechModel.ensureCopied(context)
        val dir = SpeechModel.dir(context)
        fun file(name: String) = File(dir, name).absolutePath
        return OnlineRecognizer(
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = file("encoder.onnx"),
                        decoder = file("decoder.onnx"),
                        joiner = file("joiner.onnx"),
                    ),
                    tokens = file("tokens.txt"),
                    numThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4),
                    modelType = "zipformer",
                ),
                enableEndpoint = true,
            ),
        )
    }
}
