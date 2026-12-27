package com.foundfountains.glyphcompass.pitwall

import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.POST
import retrofit2.http.Header
import retrofit2.http.Url

private interface JsonApi {
    @GET suspend fun get(@Url url: String): JsonElement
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
internal fun stableName(first: String?, last: String?): String? {
    if (first.isNullOrBlank() || last.isNullOrBlank()) return null
    return java.text.Normalizer.normalize("$first $last", java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "").lowercase(java.util.Locale.ROOT)
        .replace(Regex("[^a-z]+"), "-").trim('-').takeIf { it.isNotEmpty() }?.let { canonicalDriverId("name:$it") }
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

    suspend fun venue(window: Window): List<String> {
        val race = table("${window.season}/${window.round}").arr("Races").singleOrNull()
            ?.takeIf { it.int("season") == window.season && it.int("round") == window.round }
            ?: return emptyList()
        val location = race.child("Circuit").child("Location")
        return listOfNotNull(race.str("raceName")?.removeSuffix(" Grand Prix"), location.str("locality"), location.str("country"))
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

private fun openF1Roster(rows: List<JsonObject>, known: List<Driver>): List<Driver> = rows.mapNotNull { row ->
    val number = row.int("driver_number") ?: return@mapNotNull null
    val acronym = code(row.str("name_acronym"))
    val name = stableName(row.str("first_name"), row.str("last_name"))
        ?: row.str("full_name")?.trim()?.split(Regex("\\s+"), limit = 2)?.takeIf { it.size == 2 }
            ?.let { stableName(it[0], it[1]) }
    val canonical = known.firstOrNull { canonicalDriverId(it.id) == name } ?: acronym?.let { c ->
        known.filter { it.code == c && (name == null || !it.id.startsWith("name:")) }.singleOrNull()
    }
    val id = canonical?.id?.let(::canonicalDriverId) ?: name ?: return@mapNotNull null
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

private const val F1_ORIGIN = "https://www.formula1.com"
private val f1Hub = "https://livetiming.formula1.com/signalrcore".toHttpUrl()
private val negotiateUrl = f1Hub.newBuilder().addPathSegment("negotiate")
    .addQueryParameter("negotiateVersion", "1").build()
private const val SIGNALR_SEPARATOR = '\u001e'
private const val SIGNALR_WATCHDOG_MS = 20_000L
private val f1Topics = listOf("TimingData", "DriverList", "SessionInfo", "RaceControlMessages", "SessionStatus",
    "ExtrapolatedClock")
private val signalRClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .callTimeout(12, TimeUnit.SECONDS).build()

private interface F1Negotiation {
    @HTTP(method = "OPTIONS")
    suspend fun preflight(@Url url: String, @Header("Origin") origin: String,
        @Header("Access-Control-Request-Method") method: String,
        @Header("Access-Control-Request-Headers") headers: String): retrofit2.Response<Unit>

    @POST
    suspend fun connect(@Url url: String, @Header("Origin") origin: String, @Header("Cookie") cookie: String,
        @Header("X-SignalR-User-Agent") agent: String): retrofit2.Response<JsonObject>
}

private val f1Negotiation = Retrofit.Builder().baseUrl("https://livetiming.formula1.com/").client(signalRClient)
    .addConverterFactory(pitJson.asConverterFactory("application/json".toMediaType()))
    .build().create(F1Negotiation::class.java)

private fun retrofit2.Response<*>.checkSignalRHttp() {
    if (!isSuccessful) {
        errorBody()?.close()
        throw retrofit2.HttpException(this)
    }
}

private suspend fun f1SocketRequest(): Request {
    val url = negotiateUrl.toString()
    val options = f1Negotiation.preflight(url, F1_ORIGIN, "POST", "x-signalr-user-agent")
    options.checkSignalRHttp()
    fun affinity(headers: okhttp3.Headers) = Cookie.parseAll(negotiateUrl, headers)
        .lastOrNull { it.name == "AWSALBCORS" && it.expiresAt > System.currentTimeMillis() }
        ?.let { "${it.name}=${it.value}" }
    val cookie = affinity(options.headers()) ?: throw IOException("Missing F1 affinity cookie")
    val negotiation = f1Negotiation.connect(url, F1_ORIGIN, cookie, "Microsoft SignalR/8.0")
    negotiation.checkSignalRHttp()
    val token = negotiation.body()?.str("connectionToken")?.takeIf { it.isNotBlank() }
        ?: throw IOException("Missing F1 connection token")
    // OkHttp accepts HTTPS URLs for WebSocket upgrades and encodes the token as a query value.
    return Request.Builder().url(f1Hub.newBuilder().addQueryParameter("id", token).build())
        .header("Origin", F1_ORIGIN).header("Cookie", affinity(negotiation.headers()) ?: cookie).build()
}

internal sealed interface SignalRMessage {
    data object Handshake : SignalRMessage
    data object Ping : SignalRMessage
    data class Snapshot(val topics: JsonObject) : SignalRMessage
    data class Delta(val topic: String, val patch: JsonObject, val at: Instant) : SignalRMessage
}

/** One parser per socket; OkHttp already reassembles WebSocket fragments. */
internal class F1SignalRParser {
    private var awaitingHandshake = true

    fun parse(text: String): List<SignalRMessage> {
        if (!text.endsWith(SIGNALR_SEPARATOR)) throw IOException("Incomplete SignalR frame")
        return text.split(SIGNALR_SEPARATOR).filter { it.isNotEmpty() }.mapNotNull { record ->
            val message = pitJson.parseToJsonElement(record) as? JsonObject ?: throw IOException("Invalid SignalR frame")
            if (awaitingHandshake) {
                if (message.isNotEmpty()) throw IOException("SignalR handshake rejected")
                awaitingHandshake = false
                return@mapNotNull SignalRMessage.Handshake
            }
            when (message.int("type")) {
                1 -> {
                    val args = message["arguments"] as? JsonArray
                    val topic = (args?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
                    val patch = args?.getOrNull(1) as? JsonObject
                    val at = instant((args?.getOrNull(2) as? JsonPrimitive)?.contentOrNull)
                    if (message.str("target").equals("feed", ignoreCase = true) && topic in f1Topics && patch != null && at != null)
                        SignalRMessage.Delta(topic!!, patch, at) else null
                }
                3 -> if (message.str("invocationId") == "1") {
                    val result = message["result"] as? JsonObject ?: throw IOException("F1 Subscribe failed")
                    SignalRMessage.Snapshot(result)
                } else null
                6 -> SignalRMessage.Ping
                7 -> throw IOException("SignalR hub closed")
                else -> null
            }
        }
    }
}

internal class F1DirectLive {
    fun messages() = callbackFlow {
        val request = f1SocketRequest()
        val parser = F1SignalRParser()
        val activity = AtomicLong(System.nanoTime())
        val subscribe = buildJsonObject {
            put("type", 1); put("invocationId", "1"); put("target", "Subscribe")
            put("arguments", JsonArray(listOf(JsonArray(f1Topics.map { JsonPrimitive(it) }))))
        }
        val socket = signalRClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send("""{"protocol":"json","version":1}""" + SIGNALR_SEPARATOR))
                    channel.close(IOException("Could not send SignalR handshake"))
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    for (message in parser.parse(text)) {
                        activity.set(System.nanoTime())
                        when (message) {
                            SignalRMessage.Handshake -> if (!webSocket.send("$subscribe$SIGNALR_SEPARATOR"))
                                throw IOException("Could not subscribe to F1 timing")
                            SignalRMessage.Ping -> Unit
                            else -> if (trySend(message).isFailure) throw IOException("F1 timing stream buffer closed or full")
                        }
                    }
                } catch (e: Exception) { channel.close(e) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                channel.close(IOException("F1 WebSocket closed"))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.close()
                channel.close(t)
            }
        })
        val watchdog = launch {
            while (true) {
                delay(5_000)
                if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - activity.get()) >= SIGNALR_WATCHDOG_MS) {
                    channel.close(IOException("F1 timing heartbeat timed out"))
                    break
                }
            }
        }
        val keepAlive = launch {
            while (true) {
                delay(15_000)
                if (!socket.send("""{"type":6}""" + SIGNALR_SEPARATOR)) {
                    channel.close(IOException("Could not send SignalR heartbeat"))
                    break
                }
            }
        }
        awaitClose {
            watchdog.cancel()
            keepAlive.cancel()
            if (!socket.close(1000, null)) socket.cancel()
        }
    }
}

/** F1 uses full arrays in keyframes and numeric object keys for subsequent array edits. */
internal fun mergeF1Timing(base: JsonElement?, patch: JsonElement): JsonElement {
    if (patch is JsonArray) return JsonArray(patch.map { mergeF1Timing(null, it) })
    if (patch !is JsonObject) return patch
    val keyframe = patch.str("_kf") == "true"
    if (base is JsonArray && !keyframe) {
        val indices = patch.keys.filter { it != "_kf" }.map { it.toIntOrNull() }
        if (indices.all { it != null && it in 0..10_000 }) {
            val result = base.toMutableList()
            for ((key, value) in patch) {
                if (key == "_kf") continue
                val index = key.toInt()
                while (index >= result.size) result.add(JsonNull)
                result[index] = mergeF1Timing(result[index], value)
            }
            return JsonArray(result)
        }
    }
    val result = if (base is JsonObject && !keyframe) base.toMutableMap() else mutableMapOf()
    for ((key, value) in patch) if (key != "_kf") result[key] = mergeF1Timing(result[key], value)
    return JsonObject(result)
}

internal data class F1DirectFrame(val window: Window, val key: String, val drivers: List<Driver>, val state: RaceState,
    val evidenceAt: Instant, val hasRunningClock: Boolean)

/** Holds a single subscription's snapshot plus deltas. Do not carry state across reconnects. */
internal class F1DirectState {
    private val topics = mutableMapOf<String, JsonObject>()
    private var timingAt: Instant? = null
    private var controlAt: Instant? = null

    fun accept(message: SignalRMessage, now: Instant, known: List<Driver>): F1DirectFrame? {
        when (message) {
            is SignalRMessage.Snapshot -> {
                topics.clear()
                for (topic in f1Topics) message.topics[topic]?.let { merge(topic, it) }
                timingAt = null
                controlAt = null
            }
            is SignalRMessage.Delta -> {
                val start = sessionStart()
                if (message.at > now.plusSeconds(15) ||
                    (start != null && message.topic != "SessionInfo" && message.at < start)) return null
                if (message.topic == "SessionInfo") {
                    val before = topics["SessionInfo"]
                    val changed = listOf("Key", "StartDate", "GmtOffset").any { key ->
                        val old = before?.str(key)
                        val next = message.patch.str(key)
                        old != null && next != null && old != next
                    }
                    if (changed) {
                        topics.clear()
                        timingAt = null
                        controlAt = null
                    }
                }
                merge(message.topic, message.patch)
                if (message.topic == "TimingData" && message.patch.child("Lines").isNotEmpty())
                    timingAt = maxOf(timingAt ?: message.at, message.at)
                if (message.topic == "RaceControlMessages") controlAt = maxOf(controlAt ?: message.at, message.at)
            }
            else -> return null
        }
        val info = topics["SessionInfo"] ?: return null
        val start = sessionStart() ?: return null
        val kind = when (info.str("Name")) {
            "Practice 1" -> RaceKind.FP1
            "Practice 2" -> RaceKind.FP2
            "Practice 3" -> RaceKind.FP3
            "Sprint Qualifying", "Sprint Shootout" -> RaceKind.SPRINT_QUALIFYING
            "Qualifying" -> RaceKind.QUALIFYING
            "Sprint" -> RaceKind.SPRINT
            "Race" -> RaceKind.RACE
            else -> return null
        }
        val meeting = info.child("Meeting")
        val window = Window(start.atOffset(ZoneOffset.UTC).year, meeting.int("Number") ?: meeting.int("Key") ?: 0,
            kind, start.toEpochMilli())
        if (now < start) return null
        val messages = when (val records = topics["RaceControlMessages"]?.get("Messages")) {
            is JsonArray -> records
            is JsonObject -> records.values
            else -> emptyList()
        }
        val controls = messages.mapNotNull { value ->
            val row = value.obj()
            val utc = row.str("Utc") ?: return@mapNotNull null
            val at = instant(utc) ?: instant("${utc}Z") ?: return@mapNotNull null
            if (at < start || at > now.plusSeconds(15)) return@mapNotNull null
            Control(at, row.str("Category").orEmpty().uppercase(Locale.ROOT), row.str("Flag").orEmpty().uppercase(Locale.ROOT),
                row.str("Scope").orEmpty().uppercase(Locale.ROOT), row.str("Message").orEmpty().trim().uppercase(Locale.ROOT),
                row.int("Lap"), row.int("Sector"))
        }
        val control = interpretControl(controls, kind)
        // The dedicated status is updated between qualifying segments; SessionInfo can lag it.
        val status = (topics["SessionStatus"]?.str("Status") ?: info.str("SessionStatus"))?.uppercase(Locale.ROOT)
        val timing = topics["TimingData"]
        val segmented = kind == RaceKind.QUALIFYING || kind == RaceKind.SPRINT_QUALIFYING
        val terminalStatus = status == "FINALISED" || status == "FINALIZED"
        val ended = status == "FINISHED" || status == "ENDS"
        val finished = terminalStatus || if (segmented) {
            // Q1/Q2 (including SQ1/SQ2) end without ending the whole classification.
            ended && timing?.int("SessionPart") == 3 || controls.any { it.message == "SESSION ABORTED" }
        } else ended || control.finished
        if (!finished && !window.contains(now.toEpochMilli())) return null
        // Generic control history latches a finish. In qualifying, interpret alerts past
        // per-segment finish messages so they still reflect the current segment.
        val activeControl = if (segmented) interpretControl(controls.filterNot {
            it.message == "SESSION FINISHED" || it.message == "SESSION ENDED"
        }, kind) else control
        val state = activeControl.copy(started = control.started || activeControl.started || status == "STARTED" ||
            status == "SUSPENDED" || segmented && ended, finished = finished,
            alerts = if (finished) emptyList() else activeControl.alerts)
        val lines = timing?.child("Lines").orEmpty()
        val roster = topics["DriverList"].orEmpty()
        val drivers = (roster.keys + lines.keys).mapNotNull { numberKey ->
            val row = roster[numberKey]?.obj().orEmpty()
            val number = row["RacingNumber"]?.let { (it as? JsonPrimitive)?.intOrNull } ?: numberKey.toIntOrNull()
                ?: return@mapNotNull null
            val driver = JsonObject(row)
            val acronym = code(driver.str("Tla"))
            val name = stableName(driver.str("FirstName"), driver.str("LastName"))
            val canonical = known.firstOrNull { canonicalDriverId(it.id) == name } ?: acronym?.let { c ->
                known.filter { it.code == c && (name == null || !it.id.startsWith("name:")) }.singleOrNull()
            }
            val rank = lines[numberKey]?.obj()?.int("Position")?.takeIf { it > 0 }
            Driver(canonical?.id?.let(::canonicalDriverId) ?: name ?: "num:$number", acronym ?: canonical?.code, number, rank)
        }.sortedBy { it.position ?: Int.MAX_VALUE }
        // A recent running clock is evidence of an active feed, even before standings arrive.
        val clockEvidence = topics["ExtrapolatedClock"]?.takeIf { it.str("Extrapolating") == "true" }
            ?.let { instant(it.str("Utc")) }?.takeIf { it in start..now }
        val evidence = listOfNotNull(timingAt, controlAt, clockEvidence, controls.maxOfOrNull { it.at }).maxOrNull() ?: start
        return F1DirectFrame(window, "f1-direct:${info.str("Key") ?: start}", drivers, state, evidence,
            hasRunningClock = clockEvidence?.let { now.toEpochMilli() - it.toEpochMilli() < FRESH_MS } == true)
    }

    private fun merge(topic: String, patch: JsonElement) {
        if (patch is JsonObject) topics[topic] = mergeF1Timing(topics[topic], patch).obj()
    }

    private fun sessionStart(): Instant? {
        val info = topics["SessionInfo"] ?: return null
        val start = info.str("StartDate") ?: return null
        val offset = info.str("GmtOffset")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = if (offset.startsWith('+') || offset.startsWith('-') || offset == "Z") offset else "+$offset"
        return runCatching { LocalDateTime.parse(start).toInstant(ZoneOffset.of(normalized)) }.getOrNull()
    }
}
