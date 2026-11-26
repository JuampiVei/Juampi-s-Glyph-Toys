package com.foundfountains.glyphcompass.pitwall

import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Url

private interface JsonApi {
    @GET suspend fun get(@Url url: String, @Header("Authorization") authorization: String? = null): JsonElement
}

private val api: JsonApi = Retrofit.Builder().baseUrl("https://api.openf1.org/")
    .client(OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build())
    .addConverterFactory(pitJson.asConverterFactory("application/json".toMediaType()))
    .build().create(JsonApi::class.java)

private interface ArchiveApi {
    @GET suspend fun get(@Url url: String): JsonElement
}

private val archiveApi: ArchiveApi = Retrofit.Builder().baseUrl("https://api.openf1.org/")
    .client(OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.body?.source()?.request(2_000_001) == true) {
                response.close()
                throw java.io.IOException("OpenF1 archive response exceeds size limit")
            }
            response
        }.build())
    .addConverterFactory(pitJson.asConverterFactory("application/json".toMediaType()))
    .build().create(ArchiveApi::class.java)

internal fun archiveCatalogUrl(year: Int, now: Instant): String {
    require(year in 2023..now.atOffset(ZoneOffset.UTC).year)
    return archiveUrl("sessions", "year" to year.toString(), "date_end<" to historyCutoff(now).toString())
}

internal enum class ArchiveData(val path: String) { DRIVERS("drivers"), CONTROL("race_control"), POSITION("position") }

internal fun archiveDataUrl(data: ArchiveData, session: HistoricalSession, now: Instant): String {
    require(session.eligible(now))
    val key = "session_key" to session.key.toString()
    return if (data == ArchiveData.DRIVERS) archiveUrl(data.path, key) else archiveUrl(data.path, key,
        "date>" to session.start.minusMillis(1).toString(), "date<" to session.end.plusMillis(1).toString())
}

private fun archiveUrl(endpoint: String, vararg params: Pair<String, String>) =
    "https://api.openf1.org/v1/$endpoint".toHttpUrl().newBuilder().apply {
        params.forEach { (key, value) -> addQueryParameter(key, value) }
    }.build().toString()

internal class OpenF1Archive(private val get: suspend (String) -> JsonElement = { archiveApi.get(it) }) {
    private suspend fun rows(url: String): List<JsonObject> {
        val result = try { get(url) } catch (e: retrofit2.HttpException) {
            // OpenF1 can return 404 for an empty filter result.
            if (e.code() == 404) return emptyList() else throw e
        }
        require(result is JsonArray) { "Unexpected OpenF1 archive response" }
        return result.map { it.obj() }
    }

    suspend fun sessions(year: Int, now: Instant): List<HistoricalSession> = rows(archiveCatalogUrl(year, now))
        .mapNotNull { row ->
            if (row.str("is_cancelled") == "true") return@mapNotNull null
            val start = instant(row.str("date_start")) ?: return@mapNotNull null
            val end = instant(row.str("date_end")) ?: return@mapNotNull null
            val key = row.int("session_key") ?: return@mapNotNull null
            val name = row.str("session_name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val place = listOfNotNull(row.str("country_name"), row.str("circuit_short_name"))
                .filter { it.isNotBlank() }.distinct().joinToString(" / ").ifEmpty { "Unknown venue" }
            HistoricalSession(key, name, place, start, end).takeIf { it.eligible(now) }
        }.distinctBy { it.key }.sortedByDescending { it.start }.take(200)

    suspend fun download(session: HistoricalSession, now: Instant, known: List<Driver>): ReplayTimeline? {
        suspend fun data(type: ArchiveData) = rows(archiveDataUrl(type, session, now))
            .filter { it.int("session_key") == session.key }
        val roster = openF1Roster(data(ArchiveData.DRIVERS), known)
        if (roster.isEmpty()) return null
        val positions = data(ArchiveData.POSITION).mapNotNull(::positionSample)
        if (positions.isEmpty()) return null
        return ReplayTimeline.build(session, roster, positions, data(ArchiveData.CONTROL).mapNotNull(::controlSample))
    }
}

private fun JsonElement.obj() = this as? JsonObject ?: JsonObject(emptyMap())
private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(key: String) = str(key)?.toIntOrNull()
private fun JsonObject.arr(key: String) = (get(key) as? JsonArray).orEmpty().map { it.obj() }
private fun JsonObject.child(key: String) = get(key)?.obj() ?: JsonObject(emptyMap())
private fun instant(text: String?) = text?.let { runCatching { Instant.parse(it) }.getOrNull() }
private fun code(value: String?) = value?.uppercase(java.util.Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{3}")) }
private fun stableName(first: String?, last: String?): String? {
    if (first.isNullOrBlank() || last.isNullOrBlank()) return null
    return java.text.Normalizer.normalize("$first $last", java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "").lowercase(java.util.Locale.ROOT)
        .replace(Regex("[^a-z]+"), "-").trim('-').takeIf { it.isNotEmpty() }?.let { "name:$it" }
}

internal class Jolpica(private val get: suspend (String) -> JsonElement = { api.get(it) }) {
    private suspend fun table(path: String): JsonObject {
        val result = try { get("https://api.jolpi.ca/ergast/f1/$path/?limit=100") }
        catch (e: retrofit2.HttpException) {
            if (e.code() != 404) throw e
            return JsonObject(emptyMap())
        }
        return result.obj().child("MRData").child("RaceTable")
    }

    suspend fun latestGrandPrix(now: Instant): Classification? {
        val year = now.atOffset(ZoneOffset.UTC).year
        for (season in listOf(year, year - 1)) {
            val race = table("$season/last/results").arr("Races").singleOrNull() ?: continue
            val round = race.int("round")?.takeIf { it > 0 } ?: continue
            if (race.int("season") != season) continue
            val date = race.str("date") ?: continue
            val start = instant("${date}T${race.str("time") ?: "00:00:00Z"}") ?: continue
            if (start > now) continue
            val window = Window(season, round, RaceKind.RACE, start.toEpochMilli())
            val drivers = resultDrivers(race, "Results")
            if (drivers.isNotEmpty()) return Classification(window.id, drivers)
        }
        return null
    }

    suspend fun calendar(now: Instant): List<Window> {
        val year = now.atOffset(ZoneOffset.UTC).year
        val current = table("$year").arr("Races").flatMap(::jolpicaWindows)
        val nextYear = if (now.atOffset(ZoneOffset.UTC).monthValue == 12 && current.none { it.start > now.toEpochMilli() })
            table("${year + 1}").arr("Races").flatMap(::jolpicaWindows) else emptyList()
        return (current + nextYear).distinctBy { it.id }.sortedBy { it.start }
    }

    suspend fun classification(window: Window): Classification? {
        val path = window.kind.resultsPath ?: return null
        val race = table("${window.season}/${window.round}/$path").arr("Races").firstOrNull() ?: return null
        val field = when (window.kind) {
            RaceKind.RACE -> "Results"
            RaceKind.SPRINT -> "SprintResults"
            else -> "QualifyingResults"
        }
        return resultDrivers(race, field).takeIf { it.isNotEmpty() }?.let { Classification(window.id, it) }
    }

    private fun resultDrivers(race: JsonObject, field: String) = race.arr(field).mapNotNull { row ->
        val driver = row.child("Driver")
        val id = driver.str("driverId") ?: return@mapNotNull null
        // Jolpica also assigns ordering numbers to unclassified entries (e.g. R, D, W).
        val rank = row.int("position")?.takeIf { it > 0 }
        val position = rank?.takeIf { row.str("positionText") == null || row.int("positionText") == it }
        Driver(stableName(driver.str("givenName"), driver.str("familyName")) ?: "j:$id",
            code(driver.str("code")), row.int("number") ?: driver.int("permanentNumber"), position)
    }.sortedBy { it.position ?: Int.MAX_VALUE }
}

internal fun jolpicaWindows(race: JsonObject): List<Window> {
    val season = race.int("season") ?: return emptyList()
    val round = race.int("round") ?: return emptyList()
    val parts = mapOf("FirstPractice" to RaceKind.FP1, "SecondPractice" to RaceKind.FP2,
        "ThirdPractice" to RaceKind.FP3, "SprintQualifying" to RaceKind.SPRINT_QUALIFYING,
        "SprintShootout" to RaceKind.SPRINT_QUALIFYING, "Qualifying" to RaceKind.QUALIFYING, "Sprint" to RaceKind.SPRINT)
    fun window(kind: RaceKind, data: JsonObject): Window? {
        val date = data.str("date") ?: return null
        val time = data.str("time")?.takeIf { it.endsWith('Z') } ?: return null
        return instant("${date}T$time")?.let { Window(season, round, kind, it.toEpochMilli()) }
    }
    return (parts.mapNotNull { (name, kind) -> window(kind, race.child(name)) } + listOfNotNull(window(RaceKind.RACE, race))).distinctBy { it.id }
}

internal class OpenF1(private val token: String) {
    private suspend fun rows(endpoint: String, vararg params: Pair<String, String>): List<JsonObject> {
        val url = "https://api.openf1.org/v1/$endpoint".toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val raw = api.get(url.toString(), "Bearer $token")
        require(raw is JsonArray) { "Unexpected OpenF1 response" }
        return raw.map { it.obj() }
    }

    suspend fun resolve(window: Window): String? {
        val names = when (window.kind) {
            RaceKind.FP1 -> setOf("Practice 1")
            RaceKind.FP2 -> setOf("Practice 2")
            RaceKind.FP3 -> setOf("Practice 3")
            RaceKind.SPRINT_QUALIFYING -> setOf("Sprint Qualifying", "Sprint Shootout")
            RaceKind.QUALIFYING -> setOf("Qualifying")
            RaceKind.SPRINT -> setOf("Sprint")
            RaceKind.RACE -> setOf("Race")
        }
        val date = Instant.ofEpochMilli(window.start).atOffset(ZoneOffset.UTC).toLocalDate()
        return rows("sessions", "year" to window.season.toString(), "date_start>" to "${date}T00:00:00Z",
            "date_start<" to "${date.plusDays(1)}T00:00:00Z")
            .filter { it.str("session_name") in names }
            .filter { val t = instant(it.str("date_start")) ?: return@filter false
                t.toEpochMilli() in (window.start - 15 * 60_000L) until window.end }
            .mapNotNull { it.int("session_key")?.toString() }.distinct().singleOrNull()
    }

    suspend fun roster(key: String, known: List<Driver>): List<Driver> =
        openF1Roster(rows("drivers", "session_key" to key), known)

    private fun query(key: String, since: Instant?) = listOf("session_key" to key) +
        listOfNotNull(since?.minusSeconds(90)?.let { "date>" to it.toString() })

    suspend fun control(key: String, since: Instant?) =
        rows("race_control", *query(key, since).toTypedArray()).mapNotNull(::controlSample)

    suspend fun positions(key: String, since: Instant?) =
        rows("position", *query(key, since).toTypedArray()).mapNotNull(::positionSample)

}

private fun openF1Roster(rows: List<JsonObject>, known: List<Driver>): List<Driver> = rows.mapNotNull { row ->
    val number = row.int("driver_number") ?: return@mapNotNull null
    val acronym = code(row.str("name_acronym"))
    val name = stableName(row.str("first_name"), row.str("last_name"))
        ?: row.str("full_name")?.trim()?.split(Regex("\\s+"), limit = 2)?.takeIf { it.size == 2 }
            ?.let { stableName(it[0], it[1]) }
    val canonical = known.firstOrNull { it.id == name } ?: acronym?.let { c ->
        known.filter { it.code == c && (name == null || !it.id.startsWith("name:")) }.singleOrNull()
    }
    val id = canonical?.id ?: name ?: return@mapNotNull null
    Driver(id, acronym, number, null)
}.distinctBy { it.number }

private fun controlSample(row: JsonObject): Control? {
    val at = instant(row.str("date")) ?: return null
    return Control(at, row.str("category").orEmpty().uppercase(), row.str("flag").orEmpty().uppercase(),
        row.str("scope").orEmpty().uppercase(), row.str("message").orEmpty().trim().uppercase(), row.int("lap_number"))
}

private fun positionSample(row: JsonObject): PositionSample? {
    val at = instant(row.str("date")) ?: return null
    val number = row.int("driver_number") ?: return null
    val position = row.int("position")?.takeIf { it > 0 } ?: return null
    return PositionSample(at, number, position)
}

internal data class PositionSample(val at: Instant, val number: Int, val rank: Int)
