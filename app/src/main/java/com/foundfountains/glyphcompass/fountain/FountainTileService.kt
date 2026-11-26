package com.foundfountains.glyphcompass.fountain

import android.app.PendingIntent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.foundfountains.glyphcompass.toolbox.ModuleSettings

/** A location session is always initiated from visible UI, never from this service. */
class FountainTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (ModuleSettings(this@FountainTileService).isEnabled(fountainModule)) {
                Tile.STATE_INACTIVE
            } else {
                Tile.STATE_UNAVAILABLE
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (!ModuleSettings(this).isEnabled(fountainModule)) return
        val open = PendingIntent.getActivity(
            this, 0, fountainModule.openIntent(this), PendingIntent.FLAG_IMMUTABLE
        )
        startActivityAndCollapse(open)
    }
}
