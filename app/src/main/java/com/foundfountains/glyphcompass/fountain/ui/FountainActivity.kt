package com.foundfountains.glyphcompass.fountain.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.app.ForegroundServiceStartNotAllowedException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.fountain.data.api.FoundFountainsApiClient
import com.foundfountains.glyphcompass.fountain.data.repository.FountainRepository
import com.foundfountains.glyphcompass.databinding.ActivityFountainBinding
import com.foundfountains.glyphcompass.fountain.matrix.CompassVisualState
import com.foundfountains.glyphcompass.service.GlyphCompassService
import com.foundfountains.glyphcompass.fountain.fountainModule
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.foundfountains.glyphcompass.toolbox.ToolboxActivity
import com.nothing.ketchum.Common
import kotlinx.coroutines.launch

class FountainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFountainBinding
    private var requestedSession = false
    private val settings by lazy { ModuleSettings(this) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineLocationGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        val coarseLocationGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] ?: false

        if (!settings.isEnabled(fountainModule)) return@registerForActivityResult
        if (fineLocationGranted || coarseLocationGranted) {
            startCompassService()
        } else {
            Toast.makeText(this, R.string.fountain_location_required, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!settings.isEnabled(fountainModule)) {
            Toast.makeText(this, R.string.module_disabled, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, ToolboxActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
            return
        }
        FountainRepository.getInstance(applicationContext)
        binding = ActivityFountainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupUI()
        observeServiceState()
    }

    override fun onStop() {
        super.onStop()
        // Only an explicit start from this screen can own the foreground session.
        // Send the release even if the queued start hasn't reached the service yet.
        if (requestedSession) {
            requestedSession = false
            val intent = Intent(this, GlyphCompassService::class.java).apply {
                action = GlyphCompassService.ACTION_APP_BACKGROUND
            }
            startService(intent)
        }
    }

    private fun setupUI() {
        val matrixLen = try {
            val len = Common.getDeviceMatrixLength()
            if (len > 0) "${len}x${len}" else "25x25 (Phone 3)"
        } catch (e: Throwable) {
            "25x25 (Phone 3)"
        }
        binding.tvDeviceMatrixBadge.text = matrixLen

        // API base URL configuration
        binding.etApiBaseUrl.setText(FoundFountainsApiClient.getBaseUrl())
        binding.etApiBaseUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                s?.toString()?.trim()?.let { url ->
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        FoundFountainsApiClient.setBaseUrl(url)
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Force refresh button
        binding.btnForceRefresh.setOnClickListener {
            if (!GlyphCompassService.isServiceRunning) return@setOnClickListener
            val intent = Intent(this, GlyphCompassService::class.java).apply {
                action = GlyphCompassService.ACTION_REFRESH
            }
            startService(intent)
            Toast.makeText(this, "Buscando fuente más cercana...", Toast.LENGTH_SHORT).show()
        }

        // Toggle service button
        binding.btnToggleService.setOnClickListener {
            if (GlyphCompassService.isServiceRunning) {
                stopCompassService()
            } else {
                checkPermissionsAndStart()
            }
        }

        // Open Nothing Glyph Toys Manager
        binding.btnOpenToysManager.setOnClickListener {
            openNothingToysManager()
        }
        binding.btnToyLocationPermission.setOnClickListener {
            showToyLocationSetup()
        }
    }

    private fun showToyLocationSetup() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.toy_location_title)
            .setMessage(R.string.toy_location_explanation)
            .setNegativeButton(R.string.not_now, null)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                })
            }
            .show()
    }

    private fun checkPermissionsAndStart() {
        if (!settings.isEnabled(fountainModule)) return
        val locationPermissions = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (locationPermissions.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            startCompassService()
        } else {
            permissionLauncher.launch(locationPermissions)
        }
    }

    private fun startCompassService() {
        if (!settings.isEnabled(fountainModule) || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val intent = Intent(this, GlyphCompassService::class.java).setAction(GlyphCompassService.ACTION_START)
        try {
            // Start from a visible Activity so Android can grant while-in-use location.
            // The service promotes itself before starting sensors.
            startService(intent)
            requestedSession = true
        } catch (_: ForegroundServiceStartNotAllowedException) {
            Toast.makeText(this, R.string.fountain_start_failed, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.fountain_start_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopCompassService() {
        val intent = Intent(this, GlyphCompassService::class.java).apply {
            action = GlyphCompassService.ACTION_STOP
        }
        startService(intent)
    }

    private fun openNothingToysManager() {
        try {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.nothing.thirdparty",
                    "com.nothing.thirdparty.matrix.toys.manager.ToysManagerActivity"
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Ajustes de Glyph Toys disponibles exclusivamente en Nothing OS (Phone 3 / Nothing OS 3+)",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    GlyphCompassService.serviceSnapshot.collect { snapshot ->
                        binding.glyphMatrixPreview.updateFrame(snapshot.latestFrame)

                        binding.tvPhoneAzimuth.text = "${snapshot.phoneAzimuth.toInt()}°"
                        val waitingForGps = snapshot.visualState == CompassVisualState.WAITING_FOR_GPS
                        binding.tvFountainBearing.text = if (waitingForGps) "--°" else "${snapshot.fountainBearing.toInt()}°"
                        binding.tvRelativeAngle.text = if (waitingForGps) "--°" else "${snapshot.relativeAngle.toInt()}°"

                        if (snapshot.distanceMeters > 0) {
                            binding.tvDistance.text = "${snapshot.distanceMeters.toInt()} m"
                        } else {
                            binding.tvDistance.text = "-- m"
                        }

                        binding.tvFountainName.text = "Fuente: ${snapshot.fountainName}"

                        // Status badge and toggle button styling
                        if (GlyphCompassService.isServiceRunning) {
                            binding.btnToggleService.text = getString(R.string.btn_stop_service)
                            binding.btnToggleService.setBackgroundColor(ContextCompat.getColor(this@FountainActivity, R.color.nothing_card_stroke))

                            binding.tvStatus.text = when (snapshot.visualState) {
                                CompassVisualState.ARRIVED -> getString(R.string.status_arrived)
                                CompassVisualState.OBSCURED -> getString(R.string.status_pocket)
                                CompassVisualState.WAITING_FOR_GPS -> getString(R.string.status_waiting_for_gps)
                                CompassVisualState.SEARCHING -> getString(R.string.status_searching)
                                CompassVisualState.PROXIMITY_PULSE -> "¡Muy cerca! (< 30m) - Pulso activo"
                                else -> getString(R.string.status_tracking)
                            }
                        } else {
                            binding.btnToggleService.text = getString(R.string.btn_start_service)
                            binding.btnToggleService.setBackgroundColor(ContextCompat.getColor(this@FountainActivity, R.color.nothing_red))
                            binding.tvStatus.text = getString(R.string.status_stopped)
                        }
                    }
                }

                launch {
                    FountainRepository.getInstance().trackingState.collect { tracking ->
                        if (GlyphCompassService.isServiceRunning &&
                            GlyphCompassService.serviceSnapshot.value.visualState != CompassVisualState.WAITING_FOR_GPS) {
                            tracking.error?.let { binding.tvStatus.text = it }
                        }
                    }
                }
            }
        }
    }
}
