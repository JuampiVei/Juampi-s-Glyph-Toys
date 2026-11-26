package com.foundfountains.glyphcompass.toolbox

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import com.foundfountains.glyphcompass.R
import android.service.quicksettings.TileService
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

internal data class ToolboxModule(
    val id: String,
    @StringRes val name: Int,
    @StringRes val description: Int,
    @DrawableRes val icon: Int,
    val activity: Class<out Activity>,
    val tile: Class<out TileService>? = null,
    @StringRes val tileLabel: Int = name
) {
    fun openIntent(context: Context) = Intent(context, activity).setAction(Intent.ACTION_VIEW)
    fun tileComponent(context: Context) = tile?.let { ComponentName(context, it) }
}

internal class ModuleSettings(private val context: Context) {
    val preferences = context.getSharedPreferences("toolbox_modules", Context.MODE_PRIVATE)

    fun isEnabled(module: ToolboxModule) = preferences.getBoolean(module.id, false)

    fun setEnabled(module: ToolboxModule, enabled: Boolean) {
        preferences.edit().putBoolean(module.id, enabled).apply()
        syncShortcut(module)
    }

    fun syncShortcut(module: ToolboxModule) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        if (!isEnabled(module)) {
            manager.removeDynamicShortcuts(listOf(module.id))
            manager.disableShortcuts(listOf(module.id), context.getString(R.string.module_disabled))
            return
        }
        val shortcut = ShortcutInfo.Builder(context, module.id)
            .setActivity(ComponentName(context, ToolboxActivity::class.java))
            .setShortLabel(context.getString(module.name))
            .setIcon(Icon.createWithResource(context, module.icon))
            .setIntent(module.openIntent(context))
            .build()
        manager.enableShortcuts(listOf(module.id))
        if (manager.dynamicShortcuts.none { it.id == module.id }) {
            manager.addDynamicShortcuts(listOf(shortcut))
        }
    }
}
