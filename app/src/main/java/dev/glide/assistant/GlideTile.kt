package dev.glide.assistant

import android.content.Intent
import android.graphics.drawable.Icon
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: swipe down, tap "Jarvis" to put the assistant to sleep or wake it up. */
class GlideTile : TileService() {

    override fun onStartListening() = refresh()

    companion object {
        /** Ask the system to refresh the tile (after the service starts, sleeps or wakes). */
        fun update(ctx: android.content.Context) =
            requestListeningState(ctx, android.content.ComponentName(ctx, GlideTile::class.java))
    }

    override fun onClick() {
        val svc = GlideService.instance
        if (svc == null) { // accessibility service is off: take the user to switch it on
            startActivityAndCollapse(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        svc.toggleListening()
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val svc = GlideService.instance
        t.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        t.label = "Jarvis"
        when {
            svc == null -> { t.state = Tile.STATE_INACTIVE; t.subtitle = "Tap to set up" }
            svc.isHidden -> { t.state = Tile.STATE_ACTIVE; t.subtitle = "Hidden: tap to show" }
            svc.isAwake -> { t.state = Tile.STATE_ACTIVE; t.subtitle = "Listening" }
            else -> { t.state = Tile.STATE_INACTIVE; t.subtitle = "Sleeping" }
        }
        t.updateTile()
    }
}
