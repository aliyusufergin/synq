package dev.synq.app

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small on-device log of connection events (never message contents), so a night's behavior
 * can be read back later: `adb shell run-as dev.synq.app cat files/events.log`.
 */
object EventLog {
    private const val MAX_BYTES = 256 * 1024
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    private var file: File? = null

    fun init(context: Context) {
        if (file == null) file = File(context.filesDir, "events.log")
    }

    @Synchronized
    fun add(line: String) {
        Log.i("synq", line)
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                // Keep the newer half.
                val text = f.readText()
                f.writeText(text.substring(text.length / 2).substringAfter('\n'))
            }
            f.appendText("${format.format(Date())} $line\n")
        } catch (_: Exception) {
        }
    }
}
