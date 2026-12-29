package com.anchovy.agent

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/**
 * Keeps the most recent crash on disk, because some phones offer no way to read the system log.
 * The next launch shows it in the chat screen with a Copy button.
 */
object CrashLog {
    private const val DIR = "crash"
    private const val FILE = "last-crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val systemHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                write(appContext, thread, throwable)
            } catch (e: Exception) {
                Log.w(TAG, "Could not save the crash log", e)
            }
            // Still let the system close the app and show its own dialog.
            systemHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun write(context: Context, thread: Thread, throwable: Throwable) {
        val text = buildString {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            appendLine("Anchovy ${info.versionName} (${if (Build.VERSION.SDK_INT >= 28) (info.longVersionCode and 0xffffffffL) else @Suppress("DEPRECATION") info.versionCode})")
            appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(Log.getStackTraceString(throwable))
        }
        File(context.filesDir, DIR).apply { mkdirs() }
        File(context.filesDir, "$DIR/$FILE").writeText(text)
    }

    fun read(context: Context): String? {
        val file = File(context.applicationContext.filesDir, "$DIR/$FILE")
        if (!file.exists()) return null
        return runCatching { file.readText() }.getOrNull()
    }

    fun clear(context: Context) {
        File(context.applicationContext.filesDir, "$DIR/$FILE").delete()
    }

    private const val TAG = "AnchovyCrash"
}

class AnchovyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        // The speech model packed into the app is put in place while the app starts, so that the first
        // time the microphone falls back to it there is nothing to wait for.
        if (SpeechModel.isBundled(this)) {
            thread(name = "anchovy-model-copy", isDaemon = true) {
                runCatching { SpeechModel.ensureCopied(this) }
                    .onFailure { Log.w("AnchovySpeech", "The bundled speech model could not be put in place", it) }
            }
        }
    }
}
