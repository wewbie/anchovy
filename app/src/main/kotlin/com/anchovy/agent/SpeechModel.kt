package com.anchovy.agent

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The speech recognition model Anchovy can run on the phone itself, for phones that have no speech
 * recognizer of their own, or one that does not work. It recognizes English and Chinese. It is packed
 * into the app as assets and copied to the phone's files on first use; [SpeechModelDownload] can still
 * fetch it from the network for a build without it.
 */
object SpeechModel {
    /** The model, as its makers published it: four files, each in its compact form. */
    class Part(val name: String, val remote: String, val size: Long, /** SHA-256 of the file's contents; null for one too small to be fingerprinted. */ val sha256: String?)

    val PARTS = listOf(
        Part("encoder.onnx", "encoder-epoch-99-avg-1.int8.onnx", 181_895_032L, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
        Part("decoder.onnx", "decoder-epoch-99-avg-1.int8.onnx", 13_091_040L, "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa"),
        Part("joiner.onnx", "joiner-epoch-99-avg-1.int8.onnx", 3_228_404L, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
        Part("tokens.txt", "tokens.txt", 56_317L, null),
    )

    internal const val REPO = "csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"

    /**
     * Where the files are fetched from, the most reachable first: the mirror answers where the original
     * is blocked, and the original stands in where the mirror is not.
     */
    internal val HOSTS = listOf("https://hf-mirror.com", "https://huggingface.co")

    /** Written once every file is in place and checked, so a download that was cut short never counts as a model. */
    const val COMPLETE = "complete"

    private const val PARTIAL = ".part"

    /** Where the model sits in the APK's assets. */
    const val ASSET_DIR = "speech-model"

    val totalBytes: Long get() = PARTS.sumOf { it.size }

    fun dir(context: Context): File = File(context.applicationContext.filesDir, "speech-model")

    @Volatile
    private var bundled: Boolean? = null

    /** Whether the model is packed into the app itself. */
    fun isBundled(context: Context): Boolean = bundled ?: synchronized(this) {
        bundled ?: run {
            val names = runCatching { context.applicationContext.assets.list(ASSET_DIR)?.toSet() }.getOrNull()
            val has = names != null && PARTS.all { it.name in names }
            bundled = has
            has
        }
    }

    /** Whether the model is there to be loaded: packed into the app, or in the files, or both. */
    fun isInstalled(context: Context): Boolean = isBundled(context) || File(dir(context), COMPLETE).isFile

    /** How much space the model takes; 0 when there is none. */
    fun bytes(context: Context): Long {
        val files = PARTS.filter { File(dir(context), it.name).isFile }
        if (files.size == PARTS.size) return files.sumOf { File(dir(context), it.name).length() }
        return if (isBundled(context)) totalBytes else 0L
    }

    /**
     * Puts the bundled model into the files the recognizer opens, once: the model is read from files,
     * not from the app's assets. Blocking, so not on the main thread. Nothing to do when the model is
     * already there (copied earlier, or downloaded), or when the app does not carry it.
     */
    fun ensureCopied(context: Context) {
        if (!isBundled(context)) return
        val dir = dir(context)
        if (File(dir, COMPLETE).isFile) return
        synchronized(copyLock) {
            if (File(dir, COMPLETE).isFile) return
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create the model folder")
            val assets = context.applicationContext.assets
            for (part in PARTS) {
                val file = File(dir, part.name)
                if (file.isFile && file.length() == part.size) continue
                val temp = partial(dir, part)
                assets.open("$ASSET_DIR/${part.name}").use { input ->
                    FileOutputStream(temp).use { output -> input.copyTo(output, 1 shl 16) }
                }
                if (!isWhole(part, temp)) {
                    temp.delete()
                    throw IOException("${part.name} did not copy whole")
                }
                file.delete()
                if (!temp.renameTo(file)) throw IOException("could not keep ${part.name}")
            }
            File(dir, COMPLETE).writeText(REPO)
        }
    }

    private val copyLock = Any()

    fun delete(context: Context) {
        // The recognizer keeps the files open, and it must not keep answering from a model that is gone.
        OnDeviceRecognizer.release()
        dir(context).deleteRecursively()
    }

    /** A file as it is while it is still arriving; what is there of it is kept, so a new download goes on from it. */
    internal fun partial(dir: File, part: Part): File = File(dir, part.name + PARTIAL)

    /** The address of a file at one of the [HOSTS]. */
    internal fun address(part: Part, host: String): String = "$host/$REPO/resolve/main/${part.remote}"

    /** Whether a file is the one [part] names: as long as it should be, and with the contents it should have. */
    internal fun isWhole(part: Part, file: File): Boolean {
        if (file.length() != part.size) return false
        val wanted = part.sha256 ?: return true
        return sha256(file) == wanted
    }

    /** The SHA-256 of a file's contents, in lowercase hex. */
    internal fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { HEX[it.toInt() and 0xFF] }
    }

    private val HEX = Array(256) { i -> i.toString(16).padStart(2, '0') }
}

/** Where a download of the speech model stands. Nothing here is a reason to fail anything else. */
data class SpeechModelDownloadState(
    val running: Boolean = false,
    /** Bytes received so far, and the size of the whole model (which is known: it is what is checked against). */
    val received: Long = 0,
    val total: Long = 0,
    /** Why the last download failed, in the words of whatever went wrong. */
    val error: String? = null,
)

/**
 * Downloads the speech model in the background: it is a fifth of a gigabyte, so the Settings screen only
 * starts it and shows how far along it is. Lives in a process-wide scope, so leaving that screen does not
 * stop it. A download that is stopped, or cut off by the app being killed, goes on from where it was.
 */
object SpeechModelDownload {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(SpeechModelDownloadState())
    val state: StateFlow<SpeechModelDownloadState> = _state.asStateFlow()

    private var job: Job? = null

    /** The connection and its stream, to close from [cancel]: that is what interrupts a blocked read. */
    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var stream: InputStream? = null

    /** Raised by every start and every cancel, so that a download that was cancelled cannot report any more. */
    private val attempt = AtomicInteger()

    /** Starts the download unless one is running, or the model is already there. */
    fun start(context: Context) {
        if (job?.isActive == true || SpeechModel.isInstalled(context)) return
        val appContext = context.applicationContext
        val mine = attempt.incrementAndGet()
        val total = SpeechModel.totalBytes
        _state.value = SpeechModelDownloadState(running = true, total = total)
        job = scope.launch {
            var whole = false
            try {
                fetch(appContext, mine, total)
                whole = true
                report(mine, total, total, done = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A cancelled download surfaces as its read failing: that is the cancel, not an error.
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "The speech model did not download", e)
                _state.value = SpeechModelDownloadState(error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Stops the download at once, as far as the screen can tell, whether or not the network has noticed yet. */
    fun cancel() {
        attempt.incrementAndGet()
        job?.cancel()
        // Closing the stream is what wakes a read that is waiting for the network; the connection is
        // closed as well, for a read that has not begun yet. What arrived is kept, to go on from.
        runCatching { stream?.close() }
        runCatching { connection?.disconnect() }
        stream = null
        connection = null
        _state.value = SpeechModelDownloadState()
    }

    private fun fetch(context: Context, mine: Int, total: Long) {
        val dir = SpeechModel.dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create the model folder")
        // Smallest first: the three little files done make plain that the big one is the only one left.
        var before = 0L
        for (part in SpeechModel.PARTS.sortedBy { it.size }) {
            val file = File(dir, part.name)
            if (!file.exists() || !SpeechModel.isWhole(part, file)) {
                file.delete()
                fetchPart(dir, part, mine, before, total)
            }
            before += part.size
        }
        File(dir, SpeechModel.COMPLETE).writeText(SpeechModel.REPO)
    }

    /** Brings one file in, going on from what is there of it, and checks it; each host gets two tries. */
    private fun fetchPart(dir: File, part: SpeechModel.Part, mine: Int, before: Long, total: Long) {
        val file = SpeechModel.partial(dir, part)
        var failure: IOException? = null
        for (host in SpeechModel.HOSTS) {
            // A second try, because one that ends in a file which is not the right one starts over clean.
            for (round in 0..1) {
                try {
                    receive(SpeechModel.address(part, host), part, file, mine, before, total)
                    if (!SpeechModel.isWhole(part, file)) {
                        // Not what was asked for, whatever came: it is not used, and is not gone on from.
                        file.delete()
                        throw IOException("${part.name} did not arrive whole")
                    }
                    if (!file.renameTo(File(dir, part.name))) throw IOException("could not keep ${part.name}")
                    return
                } catch (e: IOException) {
                    Log.w(TAG, "${part.name} did not download from $host", e)
                    failure = e
                }
            }
        }
        throw failure ?: IOException("${part.name} did not download")
    }

    private fun receive(address: String, part: SpeechModel.Part, file: File, mine: Int, before: Long, total: Long) {
        // What an earlier download left of the file is gone on from, as the server allows it.
        val have = file.length().coerceIn(0L, part.size)
        val link = URL(address).openConnection() as HttpURLConnection
        connection = link
        try {
            link.connectTimeout = 20_000
            link.readTimeout = 30_000
            link.setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) link.setRequestProperty("Range", "bytes=$have-")
            val code = link.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            // Only "partial content" of exactly the rest means the server went on from what is there;
            // the whole file instead starts over, and overwrites it.
            val resume = have > 0 && code == 206 && link.contentLengthLong == part.size - have
            val start = if (resume) have else 0L
            val counted = CountingInputStream(link.inputStream) { read -> report(mine, before + start + read, total) }
            stream = counted
            report(mine, before + start, total)
            FileOutputStream(file, resume).use { counted.copyTo(it) }
        } finally {
            stream = null
            connection = null
            link.disconnect()
        }
    }

    /** Tells the screen how far [mine] is; a download that was cancelled or replaced since keeps quiet. */
    private fun report(mine: Int, received: Long, total: Long, done: Boolean = false) {
        if (mine != attempt.get()) return
        _state.value = SpeechModelDownloadState(running = !done, received = received, total = total)
    }

    private const val TAG = "AnchovySpeech"
}

/**
 * An input stream that reports how much has been read through it, roughly every quarter of a megabyte: on
 * a slow link the file grows by little, and the progress has to show that it grows at all.
 */
private class CountingInputStream(inner: InputStream, private val onProgress: (Long) -> Unit) : FilterInputStream(inner) {
    private var count = 0L
    private var reported = 0L

    override fun read(): Int {
        val b = `in`.read()
        if (b >= 0) count++
        return b
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = `in`.read(buffer, offset, length)
        if (n > 0) {
            count += n
            if (count - reported >= REPORT_EVERY) {
                reported = count
                onProgress(count)
            }
        }
        return n
    }

    private companion object {
        val REPORT_EVERY = 1L shl 18
    }
}
