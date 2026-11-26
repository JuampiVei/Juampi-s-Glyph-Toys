package com.foundfountains.glyphcompass.fountain.data.model

import kotlinx.serialization.Serializable

@Serializable
data class UserLocation(
    val latitude: Double,
    val longitude: Double
)

@Serializable
data class Fountain(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val state: String = "functional",
    val distanceMeters: Double = 0.0,
    val bearingDegrees: Double = 0.0,
    val avgRating: Double? = null,
    val ratingsCount: Int? = null
)

@Serializable
data class NearestFountainResponse(
    val userLocation: UserLocation? = null,
    val radiusMeters: Int = 5000,
    val count: Int = 0,
    val nearest: Fountain? = null,
    val fountains: List<Fountain> = emptyList()
)
