package com.foundfountains.glyphcompass.fountain

import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.fountain.ui.FountainActivity
import com.foundfountains.glyphcompass.toolbox.ToolboxModule

internal val fountainModule = ToolboxModule(
    id = "fountain_compass",
    name = R.string.fountain_module_name,
    description = R.string.toy_summary,
    icon = R.drawable.ic_stat_compass,
    activity = FountainActivity::class.java,
    tile = FountainTileService::class.java,
    tileLabel = R.string.fountain_tile_name
)
