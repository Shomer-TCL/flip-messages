package com.shomer.messages.util

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

/**
 * A tiny on-device diagnostic log. Records crashes and key send/receive events
 * so a problem on a user's phone can be diagnosed from a saved file instead of
 * guesswork. Capped small; no network; saved only when the user asks.
 */
object DiagLog {

    private const val MAX_BYTES = 64 * 1024

    // Do not export old files that may contain raw addresses.
    fun file(context: Context): File = File(context.filesDir, "messages-log-v2.txt")

    // writes happen off the calling thread — the diagnostics must not add
    // the very main-thread I/O jank they exist to find. Crashes still write
    // synchronously (the process is about to die; a posted write would be
    // lost).
    private val writer = android.os.HandlerThread("nova-diaglog")
        .apply { isDaemon = true; start() }
    private val writeHandler = android.os.Handler(writer.looper)

    fun log(context: Context, tag: String, message: String) {
        val app = context.applicationContext
        val safe = DiagnosticRedaction.clean(message)
        writeHandler.post { writeSafe(app, tag, safe) }
    }

    fun logSync(context: Context, tag: String, message: String) =
        writeSafe(context, tag, DiagnosticRedaction.clean(message))

    @Synchronized
    private fun writeSafe(context: Context, tag: String, message: String) {
        try {
            val f = file(context)
            val stamp = android.text.format.DateFormat.format(
                "MM-dd HH:mm:ss", System.currentTimeMillis()
            )
            f.appendText("[$stamp] $tag: $message\n")
            if (f.length() > MAX_BYTES) {
                val newest = RandomAccessFile(f, "r").use { input ->
                    input.seek((input.length() - MAX_BYTES / 2).coerceAtLeast(0))
                    ByteArray((input.length() - input.filePointer).toInt()).also { input.readFully(it) }
                }
                val nextLine = newest.indexOf(10.toByte())
                f.writeBytes(if (nextLine >= 0) newest.copyOfRange(nextLine + 1, newest.size) else byteArrayOf())
            }
        } catch (_: Exception) {
        }
    }

    /** Uncaught crashes land in the log before the app dies. */
    fun installCrashHandler(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                logSync(appContext, "CRASH", "${thread.name}: " +
                    android.util.Log.getStackTraceString(throwable).take(4000))
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
