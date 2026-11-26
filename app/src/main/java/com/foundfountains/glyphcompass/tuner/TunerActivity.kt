package com.foundfountains.glyphcompass.tuner

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import kotlin.math.roundToInt

class TunerActivity : ComponentActivity() {
    private val store by lazy { TunerPreferences(this) }
    private var enabled by mutableStateOf(false)
    private var message by mutableStateOf<Int?>(null)
    private var startPending = false
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startPending = true
            startWhenResumed()
        } else message = R.string.tuner_permission_denied
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enabled = tunerEnabled(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val reading by TunerCaptureService.reading.collectAsStateWithLifecycle()
                var config by remember { mutableStateOf(store.read()) }
                DisposableEffect(Unit) {
                    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> config = store.read() }
                    store.prefs.registerOnSharedPreferenceChangeListener(listener)
                    onDispose { store.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
                }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.tuner_name), style = MaterialTheme.typography.headlineMedium)
                        if (!enabled) {
                            Button(onClick = {
                                ModuleSettings(this@TunerActivity).setEnabled(tunerModule, true)
                                enabled = true
                            }) { Text(stringResource(R.string.tuner_enable)) }
                        } else {
                            TuningOptions(config) { config = it; store.write(it) }
                            Text(stringResource(R.string.tuner_how_to))
                            val note = reading.note.takeIf { reading.config == config }
                            Text(when {
                                message != null -> stringResource(message!!)
                                reading.error -> stringResource(R.string.tuner_error)
                                !reading.armed -> stringResource(R.string.tuner_idle)
                                !reading.active -> stringResource(R.string.tuner_armed)
                                note == null -> stringResource(R.string.tuner_listening)
                                note.inTune -> stringResource(R.string.tuner_in_tune, note.label)
                                else -> stringResource(R.string.tuner_reading, note.label, note.cents.roundToInt())
                            }, style = MaterialTheme.typography.titleMedium)
                            Button(onClick = {
                                message = null
                                if (reading.armed) stopService(captureIntent())
                                else if (hasTunerMic(this@TunerActivity)) {
                                    startPending = true
                                    startWhenResumed()
                                } else microphone.launch(Manifest.permission.RECORD_AUDIO)
                            }) { Text(stringResource(if (reading.armed) R.string.tuner_stop else R.string.tuner_start)) }
                        }
                    }
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        enabled = tunerEnabled(this)
        startWhenResumed()
    }

    private fun captureIntent() = Intent(this, TunerCaptureService::class.java).setAction(TunerCaptureService.ACTION_ARM)

    private fun startWhenResumed() {
        if (!startPending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        startPending = false
        if (!tunerEnabled(this) || !hasTunerMic(this)) return
        try {
            startForegroundService(captureIntent())
        } catch (_: RuntimeException) {
            message = R.string.tuner_error
        }
    }
}

@Composable
private fun TuningOptions(config: TunerConfig, update: (TunerConfig) -> Unit) {
    Text(stringResource(R.string.tuner_mode), style = MaterialTheme.typography.titleMedium)
    Column(Modifier.selectableGroup()) {
        TuningMode.entries.forEach { mode ->
            val selected = mode == config.mode
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected, role = Role.RadioButton) { update(config.copy(mode = mode)) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadioButton(selected, onClick = null)
                Text(stringResource(when (mode) {
                    TuningMode.CHROMATIC -> R.string.tuner_chromatic
                    TuningMode.GUITAR -> R.string.tuner_guitar
                    TuningMode.BASS -> R.string.tuner_bass
                    TuningMode.UKULELE -> R.string.tuner_ukulele
                    TuningMode.VIOLIN -> R.string.tuner_violin
                }))
            }
        }
    }
    val range = TunerConfig.REFERENCE_RANGE
    Text(stringResource(R.string.tuner_reference, config.concertA), style = MaterialTheme.typography.titleMedium)
    Slider(value = config.concertA.toFloat(), onValueChange = { update(config.copy(concertA = it.roundToInt())) },
        valueRange = range.first.toFloat()..range.last.toFloat(), steps = range.last - range.first - 1)
}
