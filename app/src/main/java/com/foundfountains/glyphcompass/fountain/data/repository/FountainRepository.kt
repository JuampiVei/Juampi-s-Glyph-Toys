package com.foundfountains.glyphcompass.fountain.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.util.Log
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import com.foundfountains.glyphcompass.fountain.data.api.FoundFountainsApiClient
import com.foundfountains.glyphcompass.fountain.data.model.Fountain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class FountainTrackingState(
    val cachedFountain: Fountain? = null,
    val distanceMeters: Double = 0.0,
    val bearingDegrees: Double = 0.0,
    val lastQueryLocation: Location? = null,
    val lastQueryTimestamp: Long = 0L,
    val isLoading: Boolean = false,
    val error: String? = null
)

class FountainRepository private constructor() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()

    private val _trackingState = MutableStateFlow(FountainTrackingState())
    val trackingState: StateFlow<FountainTrackingState> = _trackingState.asStateFlow()

    private val requestPolicy = FountainRequestPolicy()
    private var prefs: SharedPreferences? = null
    private var lastKnownUserLocation: Location? = null

    companion object {
        private const val TAG = "FountainRepository"
        private const val PREFS_NAME = "found_fountains_cache"

        @Volatile
        private var instance: FountainRepository? = null

        fun getInstance(context: Context? = null): FountainRepository {
            return instance ?: synchronized(this) {
                instance ?: FountainRepository().also { repo ->
                    if (context != null) {
                        repo.initPersistence(context)
                    }
                    instance = repo
                }
            }
        }
    }

    fun initPersistence(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadFromCache()
    }

    private fun loadFromCache() {
        val sp = prefs ?: return

        // Restore last known user coordinates
        val userLat = sp.getFloat("cached_user_lat", 0f).toDouble()
        val userLng = sp.getFloat("cached_user_lng", 0f).toDouble()
        if (userLat != 0.0 && userLng != 0.0) {
            lastKnownUserLocation = Location("cached").apply {
                latitude = userLat
                longitude = userLng
            }
            _trackingState.value = _trackingState.value.copy(lastQueryLocation = lastKnownUserLocation)
            Log.i(TAG, "Loaded cached user location: $userLat, $userLng")
        }

        val id = sp.getString("cached_id", null) ?: return
        val name = sp.getString("cached_name", "Fuente potable") ?: "Fuente potable"
        val lat = sp.getFloat("cached_lat", 0f).toDouble()
        val lng = sp.getFloat("cached_lng", 0f).toDouble()
        val dist = sp.getFloat("cached_dist", 0f).toDouble()
        val bearing = sp.getFloat("cached_bearing", 0f).toDouble()

        if (lat != 0.0 && lng != 0.0) {
            val fountain = Fountain(
                id = id,
                name = name,
                latitude = lat,
                longitude = lng,
                distanceMeters = dist,
                bearingDegrees = bearing
            )
            _trackingState.value = _trackingState.value.copy(
                cachedFountain = fountain,
                distanceMeters = dist,
                bearingDegrees = bearing
            )
            Log.i(TAG, "Instant load from cache: $name at ${dist.toInt()}m, bearing ${bearing.toInt()}°")
        }
    }

    private fun saveToCache(fountain: Fountain, userLoc: Location? = null) {
        val sp = prefs ?: return
        val editor = sp.edit()
            .putString("cached_id", fountain.id)
            .putString("cached_name", fountain.name)
            .putFloat("cached_lat", fountain.latitude.toFloat())
            .putFloat("cached_lng", fountain.longitude.toFloat())
            .putFloat("cached_dist", fountain.distanceMeters.toFloat())
            .putFloat("cached_bearing", fountain.bearingDegrees.toFloat())

        if (userLoc != null) {
            lastKnownUserLocation = userLoc
            editor.putFloat("cached_user_lat", userLoc.latitude.toFloat())
            editor.putFloat("cached_user_lng", userLoc.longitude.toFloat())
        }
        editor.apply()
    }

    fun forceRefreshNearestFountain(providedLocation: Location? = null) {
        scope.launch {
            mutex.withLock {
                val now = SystemClock.elapsedRealtime()
                val currentState = _trackingState.value
                val locToUse = providedLocation
                    ?: lastKnownUserLocation
                    ?: currentState.lastQueryLocation

                if (locToUse != null) {
                    Log.i(TAG, "Force refreshing nearest fountain for (${locToUse.latitude}, ${locToUse.longitude})")
                    requestOrRecalculate(locToUse, now, forceRefresh = true)
                } else {
                    Log.w(TAG, "Cannot force refresh: No user location available")
                }
            }
        }
    }

    /**
     * Called whenever a new location fix arrives from FusedLocationProviderClient.
     * Evaluates cache refresh policy or recalculates vector locally.
     */
    fun onLocationUpdate(currentLocation: Location, forceRefresh: Boolean = false) {
        scope.launch {
            mutex.withLock {
                requestOrRecalculate(currentLocation, SystemClock.elapsedRealtime(), forceRefresh)
            }
        }
    }

    private suspend fun requestOrRecalculate(location: Location, now: Long, forceRefresh: Boolean) {
        lastKnownUserLocation = Location(location)
        val state = _trackingState.value
        val distanceMoved = state.lastQueryLocation?.let { location.distanceTo(it) } ?: Float.MAX_VALUE
        if (requestPolicy.canRequest(now, forceRefresh, state.cachedFountain != null, distanceMoved)) {
            requestPolicy.recordAttempt(now)
            queryNearestFountain(location, now)
        } else {
            updateLocalCalculations(location, state.cachedFountain)
        }
    }

    private suspend fun queryNearestFountain(location: Location, queryTimestamp: Long) {
        _trackingState.value = _trackingState.value.copy(isLoading = true, error = null)

        try {
            val api = FoundFountainsApiClient.getApi()
            val response = api.getNearestFountain(
                lat = location.latitude,
                lng = location.longitude,
                radius = 5000,
                limit = 1
            )

            if (response.isSuccessful) {
                val body = response.body()
                val nearest = body?.nearest ?: body?.fountains?.firstOrNull()

                if (nearest != null) {
                    // Compute accurate local distance and bearing
                    val (dist, bearing) = calculateGeoVector(
                        location.latitude, location.longitude,
                        nearest.latitude, nearest.longitude
                    )

                    val updatedFountain = nearest.copy(
                        distanceMeters = dist,
                        bearingDegrees = bearing
                    )

                    _trackingState.value = _trackingState.value.copy(
                        cachedFountain = updatedFountain,
                        distanceMeters = dist,
                        bearingDegrees = bearing,
                        lastQueryLocation = location,
                        lastQueryTimestamp = queryTimestamp,
                        isLoading = false,
                        error = null
                    )
                    saveToCache(updatedFountain, location)
                    Log.i(TAG, "Fetched nearest fountain: ${nearest.name} at ${dist.toInt()}m, bearing ${bearing.toInt()}°")
                } else {
                    _trackingState.value = _trackingState.value.copy(
                        cachedFountain = null,
                        distanceMeters = 0.0,
                        bearingDegrees = 0.0,
                        lastQueryLocation = location,
                        lastQueryTimestamp = queryTimestamp,
                        isLoading = false,
                        error = "No se encontraron fuentes funcionales en 5km"
                    )
                }
            } else if (response.code() == 429) {
                // Rate limited HTTP 429
                val retryAfter = response.headers()["Retry-After"]
                val retryAfterHeader = retryAfter?.toLongOrNull()?.coerceIn(0L, 86_400L)
                    ?: runCatching {
                        val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                            .parse(retryAfter.orEmpty())
                        ((date!!.time - System.currentTimeMillis()) / 1000L).coerceIn(0L, 86_400L)
                    }.getOrDefault(5L)
                requestPolicy.deferUntil(SystemClock.elapsedRealtime() + retryAfterHeader * 1000L)
                Log.w(TAG, "HTTP 429 Rate limited. Retry-After: $retryAfterHeader seconds")

                _trackingState.value = _trackingState.value.copy(
                    isLoading = false,
                    error = "Límite de API alcanzado. Reintentando en ${retryAfterHeader}s"
                )
                updateLocalCalculations(location, _trackingState.value.cachedFountain)
            } else {
                val errMsg = "Error del servidor: HTTP ${response.code()}"
                Log.e(TAG, errMsg)
                _trackingState.value = _trackingState.value.copy(
                    isLoading = false,
                    error = errMsg
                )
                updateLocalCalculations(location, _trackingState.value.cachedFountain)
            }
        } catch (e: CancellationException) {
            _trackingState.value = _trackingState.value.copy(isLoading = false)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error querying FoundFountains API", e)
            _trackingState.value = _trackingState.value.copy(
                isLoading = false,
                error = e.localizedMessage ?: "Fallo de conexión"
            )
            updateLocalCalculations(location, _trackingState.value.cachedFountain)
        }
    }

    private fun updateLocalCalculations(currentLocation: Location, cachedFountain: Fountain?) {
        if (cachedFountain != null) {
            val (dist, bearing) = calculateGeoVector(
                currentLocation.latitude, currentLocation.longitude,
                cachedFountain.latitude, cachedFountain.longitude
            )
            _trackingState.value = _trackingState.value.copy(
                distanceMeters = dist,
                bearingDegrees = bearing
            )
        }
    }

    /**
     * Calculates distance (in meters) and initial bearing (in degrees, 0..360)
     * between two coordinates using spherical geodesics.
     */
    private fun calculateGeoVector(
        lat1: Double, lon1: Double,
        lat2: Double, lon2: Double
    ): Pair<Double, Double> {
        val results = FloatArray(2)
        Location.distanceBetween(lat1, lon1, lat2, lon2, results)
        val distance = results[0].toDouble()

        // Bearing calculation: forward azimuth
        val lat1Rad = Math.toRadians(lat1)
        val lat2Rad = Math.toRadians(lat2)
        val dLonRad = Math.toRadians(lon2 - lon1)

        val y = sin(dLonRad) * cos(lat2Rad)
        val x = cos(lat1Rad) * sin(lat2Rad) - sin(lat1Rad) * cos(lat2Rad) * cos(dLonRad)
        val initialBearing = (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0

        return Pair(distance, initialBearing)
    }

    fun clearCache() {
        _trackingState.value = FountainTrackingState()
    }
}
