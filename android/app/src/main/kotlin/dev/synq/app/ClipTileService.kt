package dev.synq.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile "Send clipboard": opens [ClipActivity], which can read the clipboard. */
class ClipTileService : TileService() {
    private val refresh = { qsTile?.let { t -> t.state = if (LinkState.connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE; t.updateTile() }; Unit }

    override fun onStartListening() = LinkState.observe(refresh)

    override fun onStopListening() = LinkState.forget(refresh)

    override fun onClick() {
        val open = { launch() }
        if (isLocked) unlockAndRun(open) else open()
    }

    private fun launch() {
        val intent = Intent(this, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(intent)
        }
    }
}
