package com.foundfountains.glyphcompass.tuner

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.foundfountains.glyphcompass.toolbox.ToolboxModule

internal val tunerModule = ToolboxModule("tuner", R.string.tuner_name, R.string.tuner_summary,
    R.drawable.ic_tuner, TunerActivity::class.java)

internal fun tunerEnabled(context: Context) = ModuleSettings(context).isEnabled(tunerModule)
internal fun hasTunerMic(context: Context) = ContextCompat.checkSelfPermission(context,
    Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

internal fun prepareTuner(context: Context): Boolean {
    if (!tunerEnabled(context) || !hasTunerMic(context)) return false
    if (TunerCaptureService.reading.value.armed) return true
    return try {
        context.startForegroundService(Intent(context, TunerCaptureService::class.java)
            .setAction(TunerCaptureService.ACTION_ARM))
        true
    } catch (e: RuntimeException) {
        android.util.Log.w("GlyphTuner", "Android did not allow the tuner microphone service to start", e)
        false
    }
}

internal class TunerPreferences(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("tuner", Context.MODE_PRIVATE)

    fun read() = TunerConfig(
        mode = TuningMode.entries.firstOrNull { it.name == prefs.getString("mode", null) }
            ?: TuningMode.CHROMATIC,
        concertA = prefs.getInt("concert_a", 440).coerceIn(TunerConfig.REFERENCE_RANGE)
    )

    fun write(config: TunerConfig) {
        prefs.edit().putString("mode", config.mode.name).putInt("concert_a", config.concertA).apply()
    }
}
