package com.foundfountains.glyphcompass.pitwall

import android.app.Service
import android.content.Intent
import android.os.*
import com.foundfountains.glyphcompass.service.GlyphMatrixLink
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.nothing.ketchum.Common
import com.nothing.ketchum.GlyphToy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

class PitToyService : Service() {
    private val runtime by lazy { PitRuntime.get(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings by lazy { ModuleSettings(this) }
    private var bound = false
    private var requested = false
    private var sessionJob: Job? = null
    private var previous: IntArray? = null
    private val geometry by lazy { PitPanelGeometry.forLength(Common.getDeviceMatrixLength()) }
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == pitModule.id) reconcile()
    }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what != GlyphToy.MSG_GLYPH_TOY || !bound) false else {
            when (msg.data.getString(GlyphToy.MSG_GLYPH_TOY_DATA)) {
                GlyphToy.STATUS_PREPARE, GlyphToy.STATUS_START -> { requested = true; reconcile() }
                GlyphToy.STATUS_END -> { requested = false; reconcile() }
                GlyphToy.EVENT_CHANGE -> if (sessionJob != null) runtime.cycleFavorite()
                // Short-press events remain OS-owned. No synthetic presses from AOD or timers.
            }
            true
        }
    })

    override fun onCreate() { super.onCreate(); settings.preferences.registerOnSharedPreferenceChangeListener(listener) }
    override fun onBind(intent: Intent): IBinder {
        bound = true
        requested = true
        reconcile()
        return messenger.binder
    }
    override fun onUnbind(intent: Intent?): Boolean { bound = false; requested = false; reconcile(); return false }

    private fun reconcile() {
        if (!bound || !requested || !pitEnabled(this)) { stopToy(); return }
        if (sessionJob != null) return
        runtime.acquire(this)
        sessionJob = scope.launch(start = CoroutineStart.LAZY) {
            runtime.display.collectLatest { display ->
                if (!display.live) {
                    render(display, liveDotOn = true)
                } else {
                    var dotOn = true
                    while (isActive) {
                        render(display, liveDotOn = dotOn)
                        dotOn = !dotOn
                        delay(800L)
                    }
                }
            }
        }
        GlyphMatrixLink.attach(applicationContext, this) { ready ->
            previous = null
            if (ready) render()
        }
        GlyphMatrixLink.activate(this, 2)
        sessionJob?.start()
        render()
    }

    private fun render(display: PitDisplay = runtime.display.value, liveDotOn: Boolean = true) {
        if (sessionJob == null || !pitEnabled(this)) return
        val panel = geometry ?: return
        val pixels = PitMatrix.render(display, panel, liveDotOn)
        val sdk = GlyphMatrixLink.output(this)
        if (sdk != null && previous?.contentEquals(pixels) != true) {
            runCatching { sdk.setMatrixFrame(pixels) }.onSuccess { previous = pixels }
        }
    }

    private fun stopToy() {
        if (sessionJob == null) return
        sessionJob?.cancel(); sessionJob = null
        previous = null
        GlyphMatrixLink.deactivate(this) { sdk ->
            geometry?.let { runCatching { sdk.setMatrixFrame(IntArray(it.length * it.length)) } }
        }
        GlyphMatrixLink.detach(this)
        runtime.release(this)
    }

    override fun onDestroy() {
        settings.preferences.unregisterOnSharedPreferenceChangeListener(listener)
        stopToy(); scope.cancel(); super.onDestroy()
    }
}
