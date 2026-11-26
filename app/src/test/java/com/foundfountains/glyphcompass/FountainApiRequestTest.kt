package com.foundfountains.glyphcompass

import com.foundfountains.glyphcompass.fountain.data.api.FoundFountainsApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

class FountainApiRequestTest {
    @Test
    fun nearestRequestUsesDefaultStatusFilter() = runBlocking {
        val contentType = "application/json".toMediaType()
        var requestChecked = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("GET", request.method)
            assertEquals("/api/fountains/nearest", request.url.encodedPath)
            assertEquals(setOf("lat", "lng", "radius", "limit"), request.url.queryParameterNames)
            assertEquals("40.4168", request.url.queryParameter("lat"))
            assertEquals("-3.7038", request.url.queryParameter("lng"))
            assertEquals("5000", request.url.queryParameter("radius"))
            assertEquals("1", request.url.queryParameter("limit"))
            requestChecked = true
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody(contentType))
                .build()
        }.build()
        val api = Retrofit.Builder()
            .baseUrl("https://example.test/")
            .client(client)
            .addConverterFactory(Json.asConverterFactory(contentType))
            .build()
            .create(FoundFountainsApi::class.java)

        assertTrue(api.getNearestFountain(lat = 40.4168, lng = -3.7038).isSuccessful)
        assertTrue(requestChecked)
    }
}
