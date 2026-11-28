package com.foundfountains.glyphcompass.pitwall

import android.content.Context
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.foundfountains.glyphcompass.toolbox.ToolboxModule

internal val pitModule = ToolboxModule("pit-wall", R.string.pit_name, R.string.pit_summary,
    R.drawable.ic_pit_wall, PitSettingsActivity::class.java)
internal fun pitEnabled(context: Context) = ModuleSettings(context).isEnabled(pitModule)
