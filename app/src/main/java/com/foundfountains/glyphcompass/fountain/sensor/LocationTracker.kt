package com.foundfountains.glyphcompass.fountain.sensor

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class LocationTracker(context: Context) {

    private val appContext = context.applicationContext
    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(appContext)

    private val _locationFlow = MutableStateFlow<Location?>(null)
    val locationFlow: StateFlow<Location?> = _locationFlow.asStateFlow()

    private var isTracking = false

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val lastLocation = result.lastLocation
            if (lastLocation != null) {
                _locationFlow.value = lastLocation
                Log.d("LocationTracker", "Fused fix: accuracy=${if (lastLocation.hasAccuracy()) lastLocation.accuracy else null}m, ageMs=${android.os.SystemClock.elapsedRealtime() - lastLocation.elapsedRealtimeNanos / 1_000_000L}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (isTracking) return

        try {
            // First: Immediately query system LocationManager for any cached fix (0ms)
            val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val cachedLoc = lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: lm?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)

            if (cachedLoc != null && _locationFlow.value == null) {
                _locationFlow.value = cachedLoc
                Log.i("LocationTracker", "Loaded initial LocationManager fix: ${cachedLoc.latitude}, ${cachedLoc.longitude}")
            }

            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3000L)
                .setMinUpdateIntervalMillis(1500L)
                // Continue receiving fresh fixes even while stationary.
                .setMinUpdateDistanceMeters(0f)
                .setWaitForAccurateLocation(true)
                .build()

            fusedLocationClient.requestLocationUpdates(
                request,
                locationCallback,
                Looper.getMainLooper()
            )

            // Try to get last known location or current fused fix immediately
            fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null) {
                    _locationFlow.value = loc
                }
            }
            fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { loc ->
                    if (loc != null) {
                        _locationFlow.value = loc
                    }
                }

            isTracking = true
            Log.i("LocationTracker", "Location tracking started")
        } catch (e: SecurityException) {
            Log.e("LocationTracker", "Location permission missing", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun getImmediateLocation(): Location? {
        val current = _locationFlow.value
        if (current != null) return current

        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            "fused",
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        for (provider in providers) {
            try {
                val loc = lm.getLastKnownLocation(provider)
                if (loc != null) {
                    _locationFlow.value = loc
                    Log.i("LocationTracker", "getImmediateLocation resolved from provider '$provider': ${loc.latitude}, ${loc.longitude}")
                    return loc
                }
            } catch (e: Throwable) {
                // Ignore SecurityExceptions or unsupported providers
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun getBestAvailableLocation(callback: (Location) -> Unit) {
        val immediate = getImmediateLocation()
        if (immediate != null) {
            callback(immediate)
            return
        }

        // Query fused client as final fallback
        fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    _locationFlow.value = loc
                    callback(loc)
                }
            }
    }

    fun stopTracking() {
        if (!isTracking) return
        fusedLocationClient.removeLocationUpdates(locationCallback)
        isTracking = false
        Log.i("LocationTracker", "Location tracking stopped")
    }
}
