package dev.synq.app

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Phone → Mac text, one tap: started by the Quick Settings tile (sends the clipboard) or by the
 * text-selection menu (sends the selection). Android 10+ lets only the focused app read the
 * clipboard, so this invisible activity reads it once its window has focus, then closes.
 */
class ClipActivity : Activity() {
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_PROCESS_TEXT) {
            send(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString() else null
        send(text)
    }

    private fun send(text: String?) {
        if (done) return
        done = true
        val problem = when {
            Store(this).host == null -> "Pair synq with your Mac first"
            Store(this).paused -> "synq is paused. Resume it in the app."
            !LinkState.connected -> "synq isn't connected to your Mac"
            text.isNullOrEmpty() -> "Nothing to send: the clipboard is empty"
            else -> null
        }
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
        } else {
            // Always as text for the Mac's clipboard, links too: the user wants to paste it there.
            startForegroundService(
                Intent(this, SynqService::class.java).setAction(SynqService.ACTION_SHARE)
                    .putExtra(Intent.EXTRA_TEXT, text).putExtra(SynqService.EXTRA_AS_CLIP, true),
            )
            Toast.makeText(this, "Sent to your Mac's clipboard", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
