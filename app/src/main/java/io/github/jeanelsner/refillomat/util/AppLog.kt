/*
 * Tiny append-only activity log, the counterpart of the desktop app's log
 * window. Lives in a file so it survives process death between worker
 * runs; trimmed to a bounded number of lines so it can never grow
 * indefinitely.
 */
package io.github.jeanelsner.refillomat.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {

    private const val FILE_NAME = "app.log"
    private const val TRIM_SIZE_BYTES = 64_000L
    private const val KEEP_LINES = 400

    @Synchronized
    fun log(context: Context, message: String) {
        try {
            val file = File(context.filesDir, FILE_NAME)
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("$stamp $message\n")
            if (file.length() > TRIM_SIZE_BYTES) {
                val kept = file.readLines().takeLast(KEEP_LINES)
                file.writeText(kept.joinToString("\n") + "\n")
            }
        } catch (e: Exception) {
            // Logging must never break the app.
        }
    }

    @Synchronized
    fun read(context: Context): List<String> = try {
        File(context.filesDir, FILE_NAME).takeIf { it.exists() }?.readLines() ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    fun clear(context: Context) {
        File(context.filesDir, FILE_NAME).delete()
    }
}
