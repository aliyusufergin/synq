package dev.synq.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Build
import android.util.Log

/**
 * "Find my phone": plays the alarm sound at full alarm volume for [DURATION_MS]. The alarm
 * stream plays in silent and vibrate mode, while Do Not Disturb's "total silence" still mutes it.
 * Main thread only. [onChange] reports every start and stop, whoever caused it.
 */
class Ringer(private val context: Context, private val onChange: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private var player: MediaPlayer? = null
    @Volatile private var active = false  // also read by the connector thread
    /** The alarm volume before ringing, kept on disk so a crash or kill can't leave it at max. */
    private val prefs = context.getSharedPreferences("synq", Context.MODE_PRIVATE)
    private val timeout = Runnable { stop() }

    val ringing: Boolean get() = active

    fun start() {
        if (active) return
        active = true
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val p = try {
            MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(context, uri)
                isLooping = true
                setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
                prepare()
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot play the alarm sound: $e")
            null
        }
        try {
            if (!prefs.contains(SAVED_VOLUME)) {
                prefs.edit().putInt(SAVED_VOLUME, audio.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            }
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot raise the alarm volume: $e")
        }
        p?.start()  // without a sound, vibration alone still counts as ringing
        player = p
        try {
            val pattern = VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0)
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator().vibrate(pattern, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_ALARM))
            } else {
                @Suppress("DEPRECATION") vibrator().vibrate(pattern, attrs)
            }
        } catch (e: Exception) {
            Log.w(TAG, "cannot vibrate: $e")
        }
        showNotification()
        main.postDelayed(timeout, DURATION_MS)
        EventLog.add("ring start")
        onChange(true)
    }

    fun stop() {
        if (!active) return
        active = false
        main.removeCallbacks(timeout)
        player?.let { p ->
            try { p.stop() } catch (_: IllegalStateException) {}
            p.release()
        }
        player = null
        try { vibrator().cancel() } catch (_: Exception) {}
        restoreVolume()
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        EventLog.add("ring stop")
        onChange(false)
    }

    /** Puts back the alarm volume saved by an earlier ring, if any. Called at stop and at service start. */
    fun restoreVolume() {
        val v = prefs.getInt(SAVED_VOLUME, -1)
        if (v < 0) return
        try { audio.setStreamVolume(AudioManager.STREAM_ALARM, v, 0) } catch (_: SecurityException) {}
        prefs.edit().remove(SAVED_VOLUME).commit()
    }

    private fun vibrator(): Vibrator =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    private fun showNotification() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Ringing", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shown while your Mac rings this phone"
                setSound(null, null)  // the ringer plays the sound itself
                enableVibration(false)
            },
        )
        val stop = PendingIntent.getService(
            context, 2, Intent(context, SynqService::class.java).setAction(SynqService.ACTION_STOP_RING),
            PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Your Mac is ringing this phone")
                .setContentText("Tap to stop")
                .setContentIntent(stop)
                .setDeleteIntent(stop)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .setCategory(Notification.CATEGORY_ALARM)
                .build(),
        )
    }

    companion object {
        private const val TAG = "synq"
        private const val CHANNEL = "ring"
        private const val NOTIFICATION_ID = 2
        const val DURATION_MS = 30_000L
        private const val SAVED_VOLUME = "ring.savedAlarmVolume"
    }
}
