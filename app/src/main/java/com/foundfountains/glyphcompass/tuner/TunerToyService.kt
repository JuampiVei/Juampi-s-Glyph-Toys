package com.foundfountains.glyphcompass.tuner

import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import com.foundfountains.glyphcompass.pitwall.PitPanelGeometry
import com.foundfountains.glyphcompass.service.GlyphMatrixLink
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.nothing.ketchum.Common
import com.nothing.ketchum.GlyphToy
import kotlinx.coroutines.*

class TunerToyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // The Developer Kit only supports interactive Toys on Phone (3).
    private val panel by lazy { PitPanelGeometry.forLength(Common.getDeviceMatrixLength()).takeIf { it == PitPanelGeometry.PHONE_3 } }
    private val prefs by lazy { TunerPreferences(this) }
    private val modules by lazy { ModuleSettings(this) }
    private val feedback = TunerFeedback()
    private var lastSample: Long? = null
    private var config: TunerConfig? = null
    private var selectionToken: Any? = null
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (selected && !tunerEnabled(this)) deselect()
        else render(TunerCaptureService.reading.value)
    }
    private var bound = false
    private var selected = false
    private var attached = false
    private var previous: IntArray? = null
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (!bound || msg.what != GlyphToy.MSG_GLYPH_TOY) false else {
            when (msg.data.getString(GlyphToy.MSG_GLYPH_TOY_DATA)) {
                GlyphToy.STATUS_PREPARE, GlyphToy.STATUS_START -> select()
                GlyphToy.STATUS_END -> {
                    android.util.Log.d("GlyphTuner", "Nothing OS sent STATUS_END")
                    deselect()
                }
                GlyphToy.EVENT_CHANGE -> if (selected && panel != null && tunerEnabled(this)) {
                    val current = prefs.read()
                    prefs.write(current.copy(mode = current.mode.next()))
                }
            }
            true
        }
    })

    override fun onCreate() {
        super.onCreate()
        prefs.prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        modules.preferences.registerOnSharedPreferenceChangeListener(settingsListener)
        scope.launch { TunerCaptureService.reading.collect(::render) }
    }

    override fun onBind(intent: Intent): IBinder {
        bound = true
        select() // Nothing OS may only signal activation by binding.
        return messenger.binder
    }

    private fun select() {
        selected = true
        if (panel != null && tunerEnabled(this) && selectionToken == null) {
            selectionToken = Any().also(TunerCaptureService::select)
            // Try from the privileged Nothing OS binding even on a cold start after reboot.
            // If this build of Android rejects it, a visible app screen can prepare capture instead.
            prepareTuner(this)
        }
        render(TunerCaptureService.reading.value)
    }

    private fun render(reading: TunerReading) {
        val geometry = panel ?: return
        if (!selected || !tunerEnabled(this)) {
            detachMatrix()
            return
        }
        val current = prefs.read()
        if (current != config || !reading.active) {
            config = current
            feedback.resetNote()
        }
        val note = reading.note.takeIf { reading.active && reading.config == current }
        if (!attached) {
            attached = true
            GlyphMatrixLink.attach(this, this) { ready ->
                previous = null
                if (ready) render(TunerCaptureService.reading.value)
            }
            GlyphMatrixLink.activate(this, 2)
        }
        val sdk = GlyphMatrixLink.output(this) ?: return
        val frame = TunerMatrix.render(note, geometry, current.mode)
        if (previous?.contentEquals(frame) != true) {
            runCatching { sdk.setMatrixFrame(frame) }.onSuccess { previous = frame }
        }
        val sampledAt = reading.sampledAt
        if (sampledAt != null && sampledAt != lastSample) {
            lastSample = sampledAt
            if (feedback.update(note, sampledAt)) vibrateInTune()
        }
    }

    private fun vibrateInTune() {
        runCatching {
            val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
            if (!vibrator.hasVibrator()) return
            val amplitude = if (vibrator.hasAmplitudeControl()) 75 else VibrationEffect.DEFAULT_AMPLITUDE
            vibrator.vibrate(VibrationEffect.createOneShot(28, amplitude),
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
        }
    }

    private fun detachMatrix() {
        if (!attached) return
        attached = false
        previous = null
        GlyphMatrixLink.deactivate(this) { sdk ->
            panel?.let { runCatching { sdk.setMatrixFrame(IntArray(it.length * it.length)) } }
        }
        GlyphMatrixLink.detach(this)
    }

    private fun deselect() {
        selected = false
        feedback.resetNote()
        lastSample = null
        detachMatrix()
        selectionToken?.let(TunerCaptureService::deselect)
        selectionToken = null
    }

    override fun onUnbind(intent: Intent?): Boolean {
        android.util.Log.d("GlyphTuner", "Nothing OS unbound the Toy")
        bound = false
        deselect()
        return false
    }

    override fun onDestroy() {
        prefs.prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        modules.preferences.unregisterOnSharedPreferenceChangeListener(settingsListener)
        deselect()
        scope.cancel()
        super.onDestroy()
    }
}
