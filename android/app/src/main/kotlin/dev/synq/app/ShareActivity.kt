package dev.synq.app

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/** "Share → synq": hands files, links or text to the service and closes at once. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The typed getters are API 33+; minSdk is 29.
        @Suppress("DEPRECATION")
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        when {
            Store(this).host == null -> Toast.makeText(this, "Pair synq with your Mac first", Toast.LENGTH_LONG).show()
            Store(this).paused -> Toast.makeText(this, "synq is paused. Resume it in the app.", Toast.LENGTH_LONG).show()
            !LinkState.connected -> Toast.makeText(this, "synq isn't connected to your Mac", Toast.LENGTH_LONG).show()
            uris.isNotEmpty() || text != null -> {
                val forward = Intent(this, SynqService::class.java).setAction(SynqService.ACTION_SHARE)
                if (uris.isNotEmpty()) {
                    // Pass our read access to the shared files on to the service.
                    forward.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
                    forward.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    forward.putExtra(Intent.EXTRA_TEXT, text)
                }
                startForegroundService(forward)
                Toast.makeText(this, "Sending to your Mac…", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }
}
