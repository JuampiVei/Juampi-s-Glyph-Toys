package com.foundfountains.glyphcompass.pitwall

import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val F1DASH_INTERVAL_MS = 125_000L
private const val TEST_MS = 15 * 60_000L
private const val STALE_MS = 250_000L
private const val UNKNOWN_RESET_MS = 3_600_000L
private const val MAX_BODY_BYTES = 512L * 1024

internal enum class F1DashStatus { ACTIVE, INACTIVE, STALE, ERROR }

internal data class F1DashSample(
    val status: F1DashStatus,
    val session: String? = null,
    val sessionStatus: String? = null,
    val feedAgeMs: Long? = null,
    val error: String? = null,
) {
    fun statusAt(sinceCheckMs: Long): F1DashStatus {
        if (status != F1DashStatus.ACTIVE) return status
        return if (feedAgeMs == null || sinceCheckMs >= STALE_MS - feedAgeMs) F1DashStatus.STALE
        else F1DashStatus.ACTIVE
    }
}

internal data class F1DashTestState(
    val endsAt: Long? = null,
    val simulating: Boolean = false,
    val checking: Boolean = false,
    val sample: F1DashSample? = null,
    val checkedWall: Long? = null,
    val checkedElapsed: Long? = null,
)

private fun f1DashError(message: String) = F1DashSample(F1DashStatus.ERROR, error = message)

internal fun decodeF1Dash(body: String): F1DashSample {
    val root = try { Json.parseToJsonElement(body) as? JsonObject }
    catch (_: SerializationException) { null }
    val live = (root?.get("live") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val success = (root?.get("success") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    if (root == null || success != true || live == null) return f1DashError("Unexpected F1Dash response.")
    val data = root["data"] as? JsonObject
    val info = data?.get("session_info") as? JsonObject
    val meeting = info?.get("Meeting") as? JsonObject
    fun JsonElement?.label(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }
        ?.content?.trim()?.take(100)?.takeIf { it.isNotEmpty() }
    val meetingName = meeting?.get("Name").label() ?: info?.get("Meeting").label()
    val sessionName = info?.get("Name").label() ?: info?.get("Type").label()
    val session = listOfNotNull(meetingName, sessionName).distinct().joinToString(" · ").ifEmpty { null }
    val status = data?.get("session_status")
    val sessionStatus = status.label() ?: (status as? JsonObject)?.get("Status").label()
        ?: (status as? JsonObject)?.get("SessionStatus").label() ?: info?.get("SessionStatus").label()
    val age = (data?.get("feed_age_ms") as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
    return F1DashSample(if (!live) F1DashStatus.INACTIVE else F1DashStatus.ACTIVE, session, sessionStatus, age)
}

// Keep the gate outside any Activity, key, or timed run. Count attempted calls even if cancelled.
internal class F1DashQuota {
    @Volatile var nextAt: Long = 0
        private set

    @Synchronized fun reserve(now: Long): Boolean {
        if (now < nextAt) return false
        extend(now, F1DASH_INTERVAL_MS)
        return true
    }

    @Synchronized fun extend(now: Long, delayMs: Long) {
        nextAt = maxOf(nextAt, now + delayMs.coerceIn(0, Long.MAX_VALUE - now))
    }
}

internal fun f1DashCooldown(code: Int, headers: Headers, wall: Long): Long {
    val exhausted = headers["X-RateLimit-Remaining"]?.trim()?.toLongOrNull() == 0L
    if (code != 429 && !exhausted) return 0
    fun seconds(ms: Long) = ms.coerceIn(0, Long.MAX_VALUE / 1000) * 1000
    fun date(value: String) = try {
        (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - wall)
            .coerceAtLeast(0)
    } catch (_: DateTimeParseException) { null }
    val retry = headers["Retry-After"]?.trim()?.let { value ->
        value.toLongOrNull()?.takeIf { it >= 0 }?.let(::seconds) ?: date(value)
    }
    val reset = headers["X-RateLimit-Reset"]?.trim()?.let { value ->
        value.toLongOrNull()?.takeIf { it >= 0 }?.let {
            when {
                it >= 1_000_000_000_000L -> (it - wall).coerceAtLeast(0) // Unix milliseconds
                it >= 1_000_000_000L -> (seconds(it) - wall).coerceAtLeast(0) // Unix seconds
                else -> seconds(it) // seconds until reset
            }
        } ?: date(value)
    }
    return listOfNotNull(retry, reset).maxOrNull() ?: UNKNOWN_RESET_MS
}

internal fun validF1DashKey(key: String) = key.isNotEmpty() && key.length <= 512 && key.all { it in '!'..'~' }

internal fun f1DashRequest(key: String): Request = Request.Builder()
    .url("https://f1dash.net/api/free/live?type=all")
    .header("X-API-Key", key)
    .header("Accept", "application/json")
    .tag(AtomicBoolean::class.java, AtomicBoolean())
    .get().build()

internal data class F1DashProbe(val sample: F1DashSample, val stop: Boolean = false)

private object F1DashHttp {
    private val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            // Also block HTTP status follow-ups OkHttp can attempt independently of connection retries.
            if (request.tag(AtomicBoolean::class.java)?.compareAndSet(false, true) != true) {
                throw IOException("F1Dash follow-up blocked")
            }
            chain.proceed(request)
        }.build()

    suspend fun probe(key: String, onCooldown: (Long) -> Unit): F1DashProbe = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(f1DashRequest(key))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resume(F1DashProbe(f1DashError("F1Dash connection failed.")))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = response.use {
                    // Record headers even if the panel closes before this response reaches the UI.
                    onCooldown(f1DashCooldown(it.code, it.headers, System.currentTimeMillis()))
                    val sample = when (it.code) {
                        401, 403 -> f1DashError("F1Dash rejected the key or Free access.")
                        429 -> f1DashError("F1Dash rate limit reached.")
                        in 200..299 -> try {
                            val source = it.body?.source()
                            if (source == null || source.request(MAX_BODY_BYTES + 1)) {
                                f1DashError("Missing or oversized F1Dash response.")
                            } else decodeF1Dash(source.readUtf8())
                        } catch (_: IOException) { f1DashError("F1Dash response could not be read.") }
                        else -> f1DashError("F1Dash returned HTTP ${it.code}.")
                    }
                    F1DashProbe(sample, stop = it.code == 401 || it.code == 403)
                }
                continuation.resume(result)
            }
        })
    }
}

/** Main-thread only; only the resumed Advanced companion panel can own this timed test. */
internal class F1DashTest(
    private val scope: CoroutineScope,
    private val elapsed: () -> Long,
    private val wall: () -> Long = System::currentTimeMillis,
    private val simulationDelay: suspend (Long) -> Unit = { delay(it) },
    private val probe: suspend (String, (Long) -> Unit) -> F1DashProbe = { key, cooldown ->
        F1DashHttp.probe(key, cooldown)
    },
) {
    private val quota = F1DashQuota()
    private val state = MutableStateFlow(F1DashTestState())
    val readout = state.asStateFlow()
    val nextAt get() = quota.nextAt
    private var run: Job? = null
    private var owner: Any? = null

    fun start(owner: Any, key: String): Boolean {
        if (run != null || !validF1DashKey(key)) return false
        val now = elapsed()
        if (now < quota.nextAt) return false // Don't queue a new opt-in behind a previous run's cooldown.
        val end = now + TEST_MS
        return launchRun(owner, end) {
            withTimeoutOrNull(TEST_MS) {
                while (elapsed() < end) {
                    val start = elapsed()
                    if (!quota.reserve(start)) {
                        if (quota.nextAt >= end) break
                        delay(quota.nextAt - start)
                        continue
                    }
                    state.value = state.value.copy(checking = true)
                    val result = try { probe(key) { quota.extend(elapsed(), it) } } finally {
                        // Space actual HTTP attempts even if dispatch, connection or cancellation takes time.
                        quota.extend(elapsed(), F1DASH_INTERVAL_MS)
                    }
                    val checked = elapsed()
                    state.value = state.value.copy(checking = false,
                        sample = result.sample, checkedWall = wall(), checkedElapsed = checked)
                    if (result.stop) break
                    if (quota.nextAt >= end) delay(end - checked)
                }
            }
        }
    }

    fun startSimulation(owner: Any): Boolean {
        if (run != null) return false
        val stepMs = 3_000L
        val steps = listOf(
            Triple(false, "Not started", null),
            Triple(true, "Started", 1_200L),
            Triple(true, "Started", 260_000L),
            Triple(false, "Finished", 800L),
        )
        return launchRun(owner, elapsed() + stepMs * steps.size, simulating = true) {
            for ((live, sessionStatus, ageMs) in steps) {
                val body = """{"success":true,"live":$live,"data":{
                    "session_info":{"Meeting":{"Name":"Simulated Grand Prix"},"Name":"Race"},
                    "session_status":"$sessionStatus","feed_age_ms":$ageMs}}"""
                state.value = state.value.copy(sample = decodeF1Dash(body),
                    checkedWall = wall(), checkedElapsed = elapsed())
                simulationDelay(stepMs)
            }
        }
    }

    private fun launchRun(owner: Any, end: Long, simulating: Boolean = false, block: suspend () -> Unit): Boolean {
        val previous = state.value
        this.owner = owner
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                state.value = F1DashTestState(endsAt = end, simulating = simulating)
                block()
            } finally {
                run = null
                this@F1DashTest.owner = null
                // Synthetic readings must never be left behind as the real test's last check.
                state.value = if (simulating) previous else state.value.copy(endsAt = null, checking = false)
            }
        }
        run = job
        job.start()
        return true
    }

    fun stop(owner: Any) { if (this.owner === owner) stop() }
    fun stop() { run?.cancel() }
}
