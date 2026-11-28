package com.foundfountains.glyphcompass.pitwall

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal val pitJson = Json { ignoreUnknownKeys = true }

internal class PitSerializer<T>(override val defaultValue: T, private val codec: kotlinx.serialization.KSerializer<T>) : Serializer<T> {
    override suspend fun readFrom(input: InputStream): T = try {
        pitJson.decodeFromString(codec, input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Invalid Pit Wall store", e)
    }

    override suspend fun writeTo(t: T, output: OutputStream) {
        output.write(pitJson.encodeToString(codec, t).encodeToByteArray())
    }
}

internal val Context.pitPreferences by dataStore(
    "pit-preferences.json", PitSerializer(UserPreferences(), UserPreferences.serializer()),
    ReplaceFileCorruptionHandler { UserPreferences() }
)

internal fun canonicalDriverId(id: String): String = when (id) {
    "name:andrea-kimi-antonelli" -> "name:kimi-antonelli"
    else -> id
}

internal fun UserPreferences.normalized(): UserPreferences {
    val ids = favoriteIds.filter { it.isNotBlank() }.map(::canonicalDriverId).distinct().take(50)
    return copy(favoriteIds = ids, selectedFavoriteId = selectedFavoriteId?.let(::canonicalDriverId)
        ?.takeIf { it in ids } ?: ids.firstOrNull(),
        returnSeconds = returnSeconds.coerceIn(5, 120))
}

internal fun UserPreferences.nextFavorite(): UserPreferences {
    val preferences = normalized()
    val ids = preferences.favoriteIds
    if (ids.isEmpty()) return preferences
    return preferences.copy(selectedFavoriteId = ids[(ids.indexOf(preferences.selectedFavoriteId) + 1) % ids.size])
}
