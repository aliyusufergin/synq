package dev.synq.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import dev.synq.link.Connector
import dev.synq.link.FileTransfer
import dev.synq.link.LocalIdentity
import dev.synq.protocol.FileName
import dev.synq.protocol.Message
import dev.synq.protocol.frame
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Files, links and text between the phone and the Mac (PROTOCOL.md sections 7.3 and 8).
 * Transfers run one at a time on their own thread; every outcome ends in a notification, so
 * nothing fails silently.
 */
class Transfers(
    private val context: Context,
    private val identity: () -> LocalIdentity?,
    private val hostFingerprint: () -> String?,
    private val connector: () -> Connector?,
) {
    private val pool = Executors.newSingleThreadExecutor()
    /** Runs [task] in order on the transfer thread; dropped once [shutdown] has run. */
    private val worker = java.util.concurrent.Executor { task ->
        try { pool.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }
    private val main = Handler(Looper.getMainLooper())
    private val nm = context.getSystemService(NotificationManager::class.java)
    /** `file.result` answers for our pushes, by id. */
    private val results = ConcurrentHashMap<String, LinkedBlockingQueue<Message.FileResult>>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val nextNotification = AtomicInteger(100)

    init {
        nm.createNotificationChannel(NotificationChannel(PROGRESS, "Transfers", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(RECEIVED, "Received from your Mac", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun shutdown() { pool.shutdownNow() }

    // From the share sheet

    /** Sends shared files; each gets its own notification with the outcome. */
    fun sendFiles(uris: List<Uri>) = uris.forEach { uri -> worker.execute { sendFile(uri) } }

    /**
     * Shared text: a single http(s) link goes as `url` (the Mac opens it), anything else as `clip`.
     * [asClip] (clipboard tile, text selection) always sends `clip`, for pasting on the Mac.
     */
    fun sendText(text: String, asClip: Boolean = false) = worker.execute {
        val trimmed = text.trim()
        val m = if (!asClip && isWebLink(trimmed)) Message.Url(trimmed) else Message.Clip(text)
        val ok = connector()?.send(m) == true
        when {
            ok -> if (!asClip) notify("Sent to your Mac", null, brief = true)  // the tile already showed a toast
            runCatching { m.frame() }.isSuccess -> notify("Couldn't send: not connected to your Mac", null)
            else -> notify("Couldn't send: the text is too large", null)
        }
    }

    private fun sendFile(uri: Uri) {
        val (name, size) = describe(uri) ?: return notify("Couldn't read the shared file", null)
        val c = connector()
        val id = identity()
        val fp = hostFingerprint()
        val address = c?.address
        if (c == null || id == null || fp == null || address == null || !c.isConnected) {
            return notify("Couldn't send $name: not connected to your Mac", null)
        }
        val fid = FileTransfer.newId()
        val answer = LinkedBlockingQueue<Message.FileResult>().also { results[fid] = it }
        val n = nextNotification.getAndIncrement()
        try {
            if (!c.send(Message.FileOffer(fid, name, size))) throw IOException("not connected")
            progress(n, "Sending $name", 0, size)
            val started = android.os.SystemClock.elapsedRealtime()
            context.contentResolver.openInputStream(uri).use { input ->
                input ?: throw IOException("can't open the file")
                var last = 0L
                FileTransfer.push(id, fp, address, fid, size, input, progress = { sent ->
                    if (sent - last >= PROGRESS_STEP) { last = sent; progress(n, "Sending $name", sent, size) }
                }, cancelled = { fid in cancelled })
            }
            // A refusal (e.g. no space) may come before or instead of the data; it is final.
            val r = answer.poll(RESULT_TIMEOUT_S, TimeUnit.SECONDS) ?: throw IOException("the Mac didn't answer")
            if (!r.ok) throw IOException(reasonText(r.reason))
            logRate("sent", size, started)
            notify("Sent $name to your Mac", null, n)
        } catch (e: IOException) {
            val early = answer.poll()  // the Mac may have refused before we finished
            val why = if (early != null && !early.ok) reasonText(early.reason) else e.message ?: "connection lost"
            EventLog.add("send failed: $why")
            notify("Couldn't send $name: $why", null, n)
        } finally {
            results.remove(fid)
            cancelled.remove(fid)
        }
    }

    private fun describe(uri: Uri): Pair<String, Long>? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
            if (!cur.moveToFirst()) return null
            val name = cur.getString(0) ?: "file"
            val size = if (cur.isNull(1)) -1L else cur.getLong(1)
            if (size < 0) null else name to size
        }
    } catch (e: Exception) {
        null
    }

    // From the Mac (connector thread)

    fun onMessage(m: Message): Boolean {
        when (m) {
            is Message.FileOffer -> worker.execute { receiveFile(m) }
            is Message.FileResult -> results[m.id]?.offer(m)
            is Message.FileCancel -> cancelled += m.id
            is Message.Url -> if (isWebLink(m.url)) linkNotification(m.url)
            is Message.Clip -> main.post { putClip(m.text) }
            else -> return false
        }
        return true
    }

    /** Main thread. Never logs the text itself. */
    private fun putClip(text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val now = android.os.SystemClock.elapsedRealtime()
        if (text.isNotEmpty()) {
            val clip = ClipData.newPlainText("synq", text)
            if (android.os.Build.VERSION.SDK_INT >= 33 && Store(context).sensitiveClips) {
                clip.description.extras = android.os.PersistableBundle().apply { putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            cm.setPrimaryClip(clip)
            clipSetAt = now
            EventLog.add("text from the Mac put on the clipboard")
        } else if (clipSetAt != 0L && now - clipSetAt < CLEAR_WINDOW_MS) {
            // The Mac's clipboard was cleared (a password manager's timeout). An app in the
            // background can't see whether the phone's still holds our text; within this window
            // it most likely does.
            cm.clearPrimaryClip()
            clipSetAt = 0L
            EventLog.add("clipboard cleared, as on the Mac")
        }
    }
    private var clipSetAt = 0L

    private fun receiveFile(offer: Message.FileOffer) {
        val c = connector()
        val id = identity()
        val fp = hostFingerprint()
        val address = c?.address
        val name = FileName.sanitize(offer.name)
        if (c == null || id == null || fp == null || address == null) return  // the offer expires on the Mac
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (offer.size >= free) {
            c.send(Message.FileResult(offer.id, false, "space"))
            return notify("Not enough space for $name", null)
        }
        val resolver = context.contentResolver
        // A pending entry is invisible to other apps until it is complete and verified; MediaStore
        // picks a free name ("name (1).ext") instead of replacing a file.
        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.IS_PENDING, 1)
            },
        ) ?: run {
            c.send(Message.FileResult(offer.id, false, "write"))
            return notify("Couldn't save $name", null)
        }
        val n = nextNotification.getAndIncrement()
        try {
            progress(n, "Receiving $name", 0, offer.size)
            val started = android.os.SystemClock.elapsedRealtime()
            (resolver.openOutputStream(uri) ?: throw IOException("can't write")).use { out ->
                var last = 0L
                FileTransfer.pull(id, fp, address, offer.id, offer.size, out, progress = { got ->
                    if (got - last >= PROGRESS_STEP) { last = got; progress(n, "Receiving $name", got, offer.size) }
                }, cancelled = { offer.id in cancelled })
            }
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1) {
                throw FileTransfer.StreamException("write")
            }
            c.send(Message.FileResult(offer.id, true))
            logRate("received", offer.size, started)
            notify("Received $name", open(uri, name), n)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            val reason = (e as? FileTransfer.StreamException)?.reason ?: "connection"
            c.send(Message.FileResult(offer.id, false, reason))
            EventLog.add("receive failed: $reason")
            notify("Couldn't receive $name: ${reasonText(reason)}", null, n)
        } finally {
            cancelled.remove(offer.id)
        }
    }

    /** Sizes and speeds only, never names (the log may be shared when reporting a problem). */
    private fun logRate(what: String, bytes: Long, startedMs: Long) {
        val s = (android.os.SystemClock.elapsedRealtime() - startedMs) / 1000.0
        EventLog.add("$what $bytes bytes in ${"%.1f".format(s)} s (${"%.1f".format(bytes / 1e6 / maxOf(s, 0.001))} MB/s)")
    }

    // Notifications

    private fun open(uri: Uri, name: String): PendingIntent {
        val ext = name.substringAfterLast('.', "").lowercase()
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, nextNotification.getAndIncrement(), Intent.createChooser(view, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
    }

    private fun linkNotification(url: String) {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val n = nextNotification.getAndIncrement()
        nm.notify(n, Notification.Builder(context, RECEIVED)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("Link from your Mac")
            .setContentText(url)
            .setContentIntent(PendingIntent.getActivity(context, n, view, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build())
    }

    private fun progress(n: Int, title: String, done: Long, total: Long) {
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        nm.notify(n, Notification.Builder(context, PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build())
    }

    /** [brief]: a success the user doesn't need to keep; it goes away by itself. */
    private fun notify(text: String, tap: PendingIntent?, n: Int = nextNotification.getAndIncrement(), brief: Boolean = false) {
        nm.notify(n, Notification.Builder(context, RECEIVED)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(text)
            .apply { if (tap != null) setContentIntent(tap) }
            .apply { if (brief) setTimeoutAfter(BRIEF_MS) }
            .setAutoCancel(true)
            .build())
    }

    private fun reasonText(reason: String?) = when (reason) {
        "space" -> "not enough space"
        "hash" -> "the data was damaged on the way"
        "expired", "connection", "connection closed" -> "connection lost"
        "cancelled" -> "cancelled"
        null -> "refused"
        else -> reason
    }

    companion object {
        private const val PROGRESS = "progress"
        private const val RECEIVED = "received"
        private const val PROGRESS_STEP = 4L * 1024 * 1024
        private const val RESULT_TIMEOUT_S = 30L
        private const val BRIEF_MS = 5_000L
        /** Longer than password managers' longest clear-after time (Bitwarden: 5 min). */
        private const val CLEAR_WINDOW_MS = 10 * 60_000L

        fun isWebLink(s: String): Boolean {
            if (s.any { it.isWhitespace() }) return false
            val u = Uri.parse(s)
            return (u.scheme == "http" || u.scheme == "https") && !u.host.isNullOrEmpty()
        }
    }
}
