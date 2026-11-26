package com.foundfountains.glyphcompass.tuner

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.SystemClock
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

internal data class TunerReading(
    val armed: Boolean = false,
    val active: Boolean = false,
    val note: TunedNote? = null,
    val error: Boolean = false,
    val sampledAt: Long? = null,
    val config: TunerConfig? = null
)

/** Only the visible activity can arm this service. An inactive Toy never opens AudioRecord. */
class TunerCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val modules by lazy { ModuleSettings(this) }
    private val prefs by lazy { TunerPreferences(this) }
    private var session: Job? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == tunerModule.id && !tunerEnabled(this)) stopSelf()
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        modules.preferences.registerOnSharedPreferenceChangeListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_ARM || !tunerEnabled(this) || !hasTunerMic(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (session != null) return START_NOT_STICKY
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.tuner_name),
                NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 0, tunerModule.openIntent(this), PendingIntent.FLAG_IMMUTABLE)
            val disarm = PendingIntent.getService(this, 0, Intent(this, TunerCaptureService::class.java)
                .setAction(ACTION_DISARM), PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_tuner)
                .setContentTitle(getString(R.string.tuner_name))
                .setContentText(getString(R.string.tuner_notification))
                .setContentIntent(open)
                .addAction(0, getString(R.string.tuner_stop), disarm)
                .setOngoing(true)
                .build()
            ServiceCompat.startForeground(this, 742, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: RuntimeException) {
            state.value = TunerReading(error = true)
            stopSelf()
            return START_NOT_STICKY
        }
        state.value = TunerReading(armed = true)
        session = scope.launch {
            selection.collectLatest { selected ->
                if (selected == null || !tunerEnabled(this@TunerCaptureService)) {
                    state.value = TunerReading(armed = true)
                    return@collectLatest
                }
                try {
                    check(hasTunerMic(this@TunerCaptureService))
                    withTimeoutOrNull(5 * 60_000L) { withContext(Dispatchers.Default) { listen() } }
                    state.value = TunerReading(armed = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    android.util.Log.w("GlyphTuner", "Unable to capture audio for the selected Toy", e)
                    state.value = TunerReading(armed = true, error = true)
                }
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission") // Checked on service entry; AudioRecord also enforces it.
    private fun openRecorder(rate: Int): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, WINDOW * (rate / RATE) * 4))
        if (recorder.state == AudioRecord.STATE_INITIALIZED) return recorder
        recorder.release()
        return null
    }

    private suspend fun listen() {
        val recorder = openRecorder(48_000) ?: openRecorder(RATE) ?: error("Audio input unavailable")
        try {
            val stride = recorder.sampleRate / RATE
            val detector = PitchDetector(RATE, WINDOW)
            val pcm = ShortArray(WINDOW * stride)
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            withContext(Dispatchers.Main.immediate) { state.value = TunerReading(armed = true, active = true) }
            var filled = 0
            while (currentCoroutineContext().isActive) {
                check(hasTunerMic(this) && tunerEnabled(this))
                val count = recorder.read(pcm, filled, pcm.size - filled, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0)
                filled += count
                if (filled == pcm.size) {
                    val frequency = detector.estimate(pcm, stride)
                    withContext(Dispatchers.Main.immediate) {
                        val config = prefs.read()
                        state.value = TunerReading(armed = true, active = true, note = frequency?.let { tune(it, config) },
                            sampledAt = SystemClock.elapsedRealtime(), config = config)
                    }
                    filled = 0
                }
                delay(10)
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    override fun onDestroy() {
        modules.preferences.unregisterOnSharedPreferenceChangeListener(listener)
        scope.cancel()
        state.value = TunerReading(error = !state.value.armed && state.value.error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    internal companion object {
        const val ACTION_ARM = "com.foundfountains.glyphcompass.tuner.ARM"
        private const val ACTION_DISARM = "com.foundfountains.glyphcompass.tuner.DISARM"
        private val selection = MutableStateFlow<Any?>(null)

        // Distinct tokens preserve a new activation even after a rapid deselect/reselect.
        fun select(token: Any) { selection.value = token }
        fun deselect(token: Any) { selection.compareAndSet(token, null) }
        private const val CHANNEL = "tuner_microphone"
        private const val RATE = 16_000
        private const val WINDOW = 1_365
        private val state = MutableStateFlow(TunerReading())
        val reading = state.asStateFlow()
    }
}
