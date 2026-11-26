package com.foundfountains.glyphcompass.fountain.data.api

import com.foundfountains.glyphcompass.fountain.data.model.NearestFountainResponse
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Query

interface FoundFountainsApi {

    /**
     * Endpoint: GET /api/fountains/nearest?lat={lat}&lng={lng}&radius=5000&limit=1
     * Uses the default state filter: functional and unknown, excluding out_of_service.
     */
    @GET("api/fountains/nearest")
    suspend fun getNearestFountain(
        @Query("lat") lat: Double,
        @Query("lng") lng: Double,
        @Query("radius") radius: Int = 5000,
        @Query("limit") limit: Int = 1
    ): Response<NearestFountainResponse>
}
