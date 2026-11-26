package com.foundfountains.glyphcompass.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.os.SystemClock
import android.location.Location
import com.foundfountains.glyphcompass.fountain.sensor.ReliableLocationSelection
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.fountain.data.repository.FountainRepository
import com.foundfountains.glyphcompass.fountain.matrix.CompassVisualState
import com.foundfountains.glyphcompass.fountain.matrix.GlyphCompassRenderer
import com.foundfountains.glyphcompass.fountain.sensor.LocationTracker
import com.foundfountains.glyphcompass.fountain.sensor.RotationSensorManager
import com.foundfountains.glyphcompass.fountain.fountainModule
import com.foundfountains.glyphcompass.fountain.ui.FountainActivity
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.nothing.ketchum.Glyph
import com.nothing.ketchum.GlyphMatrixManager
import com.nothing.ketchum.GlyphToy
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ServiceCompassSnapshot(
    val phoneAzimuth: Float = 0f,
    val fountainBearing: Float = 0f,
    val relativeAngle: Float = 0f,
    val distanceMeters: Double = 0.0,
    val fountainName: String = "--",
    val visualState: CompassVisualState = CompassVisualState.SEARCHING,
    val isObscured: Boolean = false,
    val latestFrame: IntArray? = null
)

class GlyphCompassService : LifecycleService() {

    companion object {
        private const val TAG = "GlyphCompassService"
        private const val NOTIFICATION_ID = 23112
        private const val CHANNEL_ID = "glyph_compass_channel"

        const val ACTION_START = "com.foundfountains.glyphcompass.ACTION_START"
        const val ACTION_STOP = "com.foundfountains.glyphcompass.ACTION_STOP"
        const val ACTION_REFRESH = "com.foundfountains.glyphcompass.ACTION_REFRESH"
        const val ACTION_APP_BACKGROUND = "com.foundfountains.glyphcompass.ACTION_APP_BACKGROUND"

        private val _serviceSnapshot = MutableStateFlow(ServiceCompassSnapshot())
        val serviceSnapshot: StateFlow<ServiceCompassSnapshot> = _serviceSnapshot.asStateFlow()

        @Volatile
        var isServiceRunning = false
            private set

        @Volatile
        var isBoundAsToy = false
            private set

        @Volatile
        var isAppInForeground = false
            private set
    }

    private lateinit var rotationSensorManager: RotationSensorManager
    private lateinit var locationTracker: LocationTracker
    private lateinit var fountainRepository: FountainRepository
    private val glyphRenderer = GlyphCompassRenderer()

    private var glyphMatrixManager: GlyphMatrixManager? = null
    private var isMatrixConnected = false

    private val ownership = CompassOwnership()
    private val moduleSettings by lazy { ModuleSettings(this) }
    private val moduleListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == fountainModule.id && !moduleSettings.isEnabled(fountainModule)) {
            ownership.hideApp()
            reconcileTracking()
        }
    }
    private var sessionJob: Job? = null
    private val reliableLocations = ReliableLocationSelection<Location>(
        fixTimeMs = { it.elapsedRealtimeNanos / 1_000_000L },
        accuracyMeters = { if (it.hasAccuracy()) it.accuracy else null }
    )
    private var lastSubmittedFixNanos: Long? = null

    private fun readyLocation(): Location? {
        if (!isServiceRunning) return null
        return reliableLocations.select(
            SystemClock.elapsedRealtime(), locationTracker.locationFlow.value
        )
    }

    private fun refreshWithReliableLocation() {
        val location = readyLocation() ?: return
        fountainRepository.forceRefreshNearestFountain(location)
    }
    private var lastNotificationUpdateMs = 0L
    private var refreshAnimationUntilMs = 0L

    // Handler to process Glyph Toy interactions from Nothing OS (e.g., button long press, start, end)
    private val toyHandler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            GlyphToy.MSG_GLYPH_TOY -> {
                val bundle: Bundle? = msg.data
                val event = bundle?.getString(GlyphToy.MSG_GLYPH_TOY_DATA)
                Log.i(TAG, "Glyph Toy event received: $event")
                when (event) {
                    GlyphToy.STATUS_START, GlyphToy.STATUS_PREPARE -> {
                        ownership.startToy()
                        reconcileTracking()
                    }
                    GlyphToy.EVENT_CHANGE -> if (isServiceRunning) {
                        // Long press on Glyph Button: Force refresh the nearest fountain from API
                        Log.i(TAG, "Glyph Toy EVENT_CHANGE (button hold): Force refreshing nearest fountain...")
                        triggerHapticFeedback()
                        refreshAnimationUntilMs = System.currentTimeMillis() + 650L
                        refreshWithReliableLocation()
                    }
                    GlyphToy.EVENT_AOD -> {
                        // Periodic update for AOD mode
                        renderSingleFrame()
                    }
                    GlyphToy.STATUS_END -> {
                        ownership.endToy()
                        reconcileTracking()
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun triggerHapticFeedback() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(android.os.VibrationEffect.createOneShot(100L, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(100L)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to trigger haptic feedback", e)
        }
    }

    private val toyMessenger = Messenger(toyHandler)

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "GlyphCompassService onCreate")

        moduleSettings.preferences.registerOnSharedPreferenceChangeListener(moduleListener)
        fountainRepository = FountainRepository.getInstance(applicationContext)
        rotationSensorManager = RotationSensorManager(this)
        locationTracker = LocationTracker(this)

        createNotificationChannel()
        initGlyphMatrix()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            ACTION_STOP -> ownership.stopByUser()
            ACTION_APP_BACKGROUND -> ownership.hideApp()
            ACTION_START -> if (moduleSettings.isEnabled(fountainModule) && hasLocationPermission() &&
                startForegroundNotification()) {
                ownership.startByUser()
            }
            ACTION_REFRESH -> {
                if (isServiceRunning) {
                    refreshWithReliableLocation()
                }
            }
        }
        reconcileTracking()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        Log.i(TAG, "GlyphCompassService onBind (Toy binding)")
        isBoundAsToy = true
        // Nothing OS can activate a Toy by binding without sending STATUS_START.
        // Treat this binding as activation; STATUS_END/onUnbind relinquish ownership.
        ownership.startToy()
        reconcileTracking()
        return toyMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "GlyphCompassService onUnbind")
        isBoundAsToy = false
        ownership.endToy()
        reconcileTracking()
        return super.onUnbind(intent)
    }

    private fun initGlyphMatrix() {
        try {
            glyphMatrixManager = GlyphMatrixManager.getInstance(applicationContext)
            glyphMatrixManager?.init(object : GlyphMatrixManager.Callback {
                override fun onServiceConnected(componentName: ComponentName?) {
                    Log.i(TAG, "GlyphMatrixManager connected")
                    // Phone (3) target device identifier
                    glyphMatrixManager?.register(Glyph.DEVICE_23112)
                    isMatrixConnected = true
                    // Push frame the millisecond the hardware connection is established
                    renderSingleFrame()
                }

                override fun onServiceDisconnected(componentName: ComponentName?) {
                    Log.w(TAG, "GlyphMatrixManager disconnected")
                    isMatrixConnected = false
                }
            })
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to initialize GlyphMatrixManager", e)
        }
    }

    private fun hasLocationPermission() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun reconcileTracking() {
        isAppInForeground = ownership.appVisible
        if (moduleSettings.isEnabled(fountainModule) && ownership.shouldRun && hasLocationPermission()) {
            // A system Toy binding alone does not provide while-in-use location access.
            // With the optional background grant, promote before requesting fixes.
            if (ownership.appVisible || (ownership.toyActive &&
                checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                startForegroundNotification()
            }
            startCompass()
        } else {
            stopCompass()
            stopForeground(STOP_FOREGROUND_REMOVE)
            locationForegroundStarted = false
            if (!isBoundAsToy) stopSelf()
        }
    }

    private fun startCompass() {
        if (isServiceRunning) {
            renderSingleFrame()
            return
        }
        reliableLocations.start(SystemClock.elapsedRealtime())
        lastSubmittedFixNanos = null
        isServiceRunning = true

        rotationSensorManager.start()
        locationTracker.startTracking()

        // Push immediate frame so the matrix lights up with zero delay
        renderSingleFrame()

        // The render loop belongs to this tracking session. Rendering and SDK calls stay
        // on Main, serialized with Toy callbacks, connection callbacks and teardown.
        sessionJob = lifecycleScope.launch {
            launch {
                while (isActive) {
                    renderSingleFrame()
                    delay(70)
                }
            }
        }

        Log.i(TAG, "Glyph Compass tracking started")
    }

    private fun renderSingleFrame() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            toyHandler.post { renderSingleFrame() }
            return
        }
        if (!isServiceRunning) return
        val location = readyLocation()
        if (location != null && lastSubmittedFixNanos != location.elapsedRealtimeNanos) {
            fountainRepository.onLocationUpdate(location)
            lastSubmittedFixNanos = location.elapsedRealtimeNanos
        }
        val phoneAzimuth = rotationSensorManager.azimuthFlow.value
        val isObscured = rotationSensorManager.isObscuredFlow.value
        val trackingState = fountainRepository.trackingState.value

        // Never display persisted distance/bearing before accepting this session's GPS.
        val fountain = trackingState.cachedFountain.takeIf { location != null }
        val hasFountain = fountain != null
        // Recalculate from the accepted fix, never from persisted or in-flight query vectors.
        val targetLocation = fountain?.let {
            Location("fountain").apply {
                latitude = it.latitude
                longitude = it.longitude
            }
        }
        val distance = if (location != null && targetLocation != null)
            location.distanceTo(targetLocation).toDouble() else 0.0
        val fountainBearing = if (location != null && targetLocation != null)
            (location.bearingTo(targetLocation) + 360f) % 360f else 0f

        // Formula: relativeAngle = (fountainBearing - phoneAzimuth + 360f) % 360f
        val relativeAngle = (fountainBearing - phoneAzimuth + 360f) % 360f

        // Desactivado por defecto: no se apaga la matriz por sensor de proximidad
        val visualState = if (location == null) CompassVisualState.WAITING_FOR_GPS else glyphRenderer.resolveVisualState(
            isObscured = isObscured,
            hasFountain = hasFountain,
            distanceMeters = distance,
            enableProximitySleep = false
        )
        val now = System.currentTimeMillis()
        val isForceRefreshingVisual = now < refreshAnimationUntilMs
        val actualVisualState = if (isForceRefreshingVisual && location != null) CompassVisualState.ARRIVED else visualState

        // Generate frame buffer [0..4095]
        val frame = glyphRenderer.renderFrame(relativeAngle, distance, actualVisualState, now)

        // Push frame to physical Glyph Matrix if connected
        if (isMatrixConnected && glyphMatrixManager != null) {
            try {
                if (isBoundAsToy) {
                    try {
                        glyphMatrixManager?.setMatrixFrame(frame)
                    } catch (e: Throwable) {
                        // Fallback in case Nothing OS toy service accepts setAppMatrixFrame
                        glyphMatrixManager?.setAppMatrixFrame(frame)
                    }
                } else {
                    glyphMatrixManager?.setAppMatrixFrame(frame)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error pushing frame to Glyph Matrix", e)
            }
        }

        // Publish snapshot for UI mirror
        _serviceSnapshot.value = ServiceCompassSnapshot(
            phoneAzimuth = phoneAzimuth,
            fountainBearing = fountainBearing,
            relativeAngle = relativeAngle,
            distanceMeters = if (location != null) distance else 0.0,
            fountainName = fountain?.name ?: if (location == null) "Esperando GPS preciso..." else "Buscando...",
            visualState = visualState,
            isObscured = isObscured,
            latestFrame = frame
        )

        // Throttled notification updates (every 2.5 seconds)
        if (now - lastNotificationUpdateMs > 2500L) {
            updateNotification(fountain?.name, distance, relativeAngle, visualState)
            lastNotificationUpdateMs = now
        }
    }

    private fun stopCompass() {
        isServiceRunning = false
        sessionJob?.cancel()
        sessionJob = null

        rotationSensorManager.stop()
        locationTracker.stopTracking()

        try {
            glyphMatrixManager?.turnOff()
            if (!isBoundAsToy) {
                glyphMatrixManager?.closeAppMatrix()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error turning off Glyph Matrix", e)
        }

        _serviceSnapshot.value = ServiceCompassSnapshot(visualState = CompassVisualState.SEARCHING)
        Log.i(TAG, "Glyph Compass tracking stopped")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private var locationForegroundStarted = false

    private fun startForegroundNotification(): Boolean {
        if (locationForegroundStarted) return true
        try {
            val notification = buildNotification("Iniciando brújula...", 0.0, 0f, CompassVisualState.SEARCHING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            locationForegroundStarted = true
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Foreground notification start skipped or not allowed in current state", e)
            return false
        }
    }

    private fun updateNotification(
        fountainName: String?,
        distance: Double,
        relativeAngle: Float,
        state: CompassVisualState
    ) {
        val notification = buildNotification(fountainName, distance, relativeAngle, state)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(
        fountainName: String?,
        distance: Double,
        relativeAngle: Float,
        state: CompassVisualState
    ): Notification {
        val openAppIntent = Intent(this, FountainActivity::class.java)
        val openAppPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, GlyphCompassService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = when (state) {
            CompassVisualState.ARRIVED -> "¡Has llegado a la fuente potable!"
            CompassVisualState.OBSCURED -> "Dispositivo cubierto (modo reposo)"
            CompassVisualState.WAITING_FOR_GPS -> "Esperando ubicación precisa (GPS ≤ 35 m)..."
            CompassVisualState.SEARCHING -> "Buscando fuente de agua..."
            else -> {
                val dirCard = getCardinalDirection(relativeAngle)
                "${fountainName ?: "Fuente"} a ${distance.toInt()}m ($dirCard, ${relativeAngle.toInt()}°)"
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FoundFountains Glyph Matrix")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_compass)
            .setOngoing(true)
            .setContentIntent(openAppPendingIntent)
            .addAction(R.drawable.ic_stat_compass, "Detener", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun getCardinalDirection(angle: Float): String {
        val sector = (((angle + 22.5f) % 360f) / 45f).toInt()
        return when (sector) {
            0 -> "Frente"
            1 -> "Frente-Der"
            2 -> "Derecha"
            3 -> "Atrás-Der"
            4 -> "Atrás"
            5 -> "Atrás-Izq"
            6 -> "Izquierda"
            7 -> "Frente-Izq"
            else -> "Frente"
        }
    }

    override fun onDestroy() {
        moduleSettings.preferences.unregisterOnSharedPreferenceChangeListener(moduleListener)
        isBoundAsToy = false
        isAppInForeground = false
        stopCompass()
        try {
            glyphMatrixManager?.unInit()
            glyphMatrixManager = null
        } catch (e: Throwable) {
            Log.e(TAG, "Error uninitializing GlyphMatrixManager", e)
        }
        super.onDestroy()
        Log.i(TAG, "GlyphCompassService onDestroy")
    }
}
