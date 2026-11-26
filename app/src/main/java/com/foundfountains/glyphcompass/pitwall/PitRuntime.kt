package com.foundfountains.glyphcompass.pitwall

import android.content.Context
import android.os.SystemClock
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

private val Context.pitCache by dataStore("pit-cache.json", PitSerializer(PitCache(), PitCache.serializer()),
    ReplaceFileCorruptionHandler { PitCache() })

/** Main-thread leases: a bound Toy and dataSync service share one polling job. */
internal class PitRuntime private constructor(private val context: Context) {
    private val store = context.pitCache
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val f1DashTest = F1DashTest(scope, SystemClock::elapsedRealtime)
    private val refreshLock = Mutex()
    private val consumers = mutableSetOf<Any>()
    private var poller: Job? = null
    private var token: String? = null // session-only, never persisted or logged
    private val _paid = MutableStateFlow(PaidAccess())
    val paid = _paid.asStateFlow()
    private val _replay = MutableStateFlow(ReplayUi())
    val replay = _replay.asStateFlow()
    private val _replayFrame = MutableStateFlow<Session.Replay?>(null)
    val replayFrame = _replayFrame.asStateFlow()
    private var replayRequest: Job? = null
    private var playback: Job? = null
    private var timeline: ReplayTimeline? = null
    val replayRoster get() = timeline?.roster.orEmpty()
    private var retryUntil = 0L
    private val finished = mutableSetOf<String>()
    val cache = store.data.catch { if (it is IOException) emit(PitCache()) else throw it }
        .stateIn(scope, SharingStarted.Eagerly, PitCache())
    private val _feed = MutableStateFlow(Feed())
    val feed = _feed.asStateFlow()
    private val preferences = context.pitPreferences
    val prefs = preferences.data.catch { if (it is IOException) emit(UserPreferences()) else throw it }
        .map { it.normalized() }.stateIn(scope, SharingStarted.Eagerly, null)

    // One clock and projection for both surfaces. Expire a frame even if no poll arrives.
    @OptIn(ExperimentalCoroutinesApi::class)
    val display = combine(prefs, cache, feed, paid) { p, data, snapshot, _ -> Triple(p, data, snapshot) }
        .transformLatest { (p, data, snapshot) ->
            if (p == null) { emit(PitDisplay()); return@transformLatest }
            fun project(wall: Long, elapsed: Long) = favoriteDisplay(p, data.currentGrandPrix(),
                data.roster, currentWindow(wall), snapshot, elapsed)
            val wall = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val frame = project(wall, elapsed)
            emit(frame)
            if (frame.live) {
                val until = minOf(snapshot.receivedElapsed!! + FRESH_MS - elapsed,
                    snapshot.window!!.end - wall, data.updated + 36 * 3_600_000L + 1 - wall)
                delay(until.coerceAtLeast(1))
                emit(project(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
            }
        }.stateIn(scope, SharingStarted.Eagerly, PitDisplay())

    suspend fun editPreferences(edit: (UserPreferences) -> UserPreferences) {
        preferences.updateData { edit(it.normalized()).normalized() }
    }

    fun cycleFavorite() {
        if (!pitEnabled(context)) return
        scope.launch {
            try { editPreferences { it.nextFavorite() } }
            catch (_: IOException) { /* Keep the current selection if it could not be saved. */ }
        }
    }

    fun acquire(owner: Any) { consumers.add(owner); reconcile() }
    fun release(owner: Any) { consumers.remove(owner); reconcile() }
    fun setToken(value: String) {
        token = value.trim().takeIf { it.isNotEmpty() }
        _paid.value = PaidAccess(_paid.value.optedIn && token != null, token != null)
        if (_feed.value.status == FeedStatus.UNAUTHENTICATED) retryUntil = 0
        resetPoller()
        reconcile()
    }

    fun setPaidOptIn(enabled: Boolean) {
        _paid.value = _paid.value.copy(optedIn = enabled && token != null && playback == null && pitEnabled(context))
        reconcile()
    }

    fun disableModule() {
        f1DashTest.stop()
        setPaidOptIn(false)
        replayRequest?.cancel(); replayRequest = null
        stopReplay()
        timeline = null
        _replay.value = ReplayUi(retryAt = _replay.value.retryAt)
    }

    fun loadReplaySessions(year: Int) {
        if (!canRequestReplay()) return
        timeline = null
        _replay.value = _replay.value.copy(loadingSessions = true, sessions = emptyList(), selected = null,
            phase = ReplayPhase.IDLE, message = null)
        archiveRequest {
            val sessions = OpenF1Archive().sessions(year, Instant.now())
            _replay.value = _replay.value.copy(sessions = sessions,
                message = "No completed historical sessions found.".takeIf { sessions.isEmpty() })
        }
    }

    fun selectReplay(session: HistoricalSession) {
        if (replayRequest != null || playback != null || session !in _replay.value.sessions) return
        if (_replay.value.selected == session) return
        timeline = null
        _replay.value = _replay.value.copy(selected = session, phase = ReplayPhase.IDLE, message = null)
    }

    fun downloadReplay() {
        val session = _replay.value.selected ?: return
        if (!canRequestReplay() || timeline != null) return
        _replay.value = _replay.value.copy(phase = ReplayPhase.DOWNLOADING, message = null)
        archiveRequest {
            val known = cache.value.roster
            timeline = withContext(Dispatchers.Default) { OpenF1Archive().download(session, Instant.now(), known) }
            if (timeline == null) _replay.value = _replay.value.copy(message = "No recorded positions available for this session.")
            else _replay.value = _replay.value.copy(phase = ReplayPhase.READY)
        }
    }

    private fun canRequestReplay() = replayRequest == null && playback == null && pitEnabled(context) &&
        SystemClock.elapsedRealtime() >= _replay.value.retryAt

    private fun archiveRequest(action: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is HttpException && e.code() == 429) {
                    val delay = retryDelayMillis(e.response()?.headers()?.get("Retry-After"), 0,
                        System.currentTimeMillis()).coerceAtMost(86_400_000)
                    _replay.value = _replay.value.copy(retryAt = SystemClock.elapsedRealtime() + delay,
                        message = "OpenF1 archive rate limited. Retry manually after the cooldown.")
                } else _replay.value = _replay.value.copy(message = "OpenF1 archive request failed. Try again manually.")
            } finally {
                replayRequest = null
                val state = _replay.value
                _replay.value = state.copy(loadingSessions = false,
                    phase = if (state.phase == ReplayPhase.DOWNLOADING) ReplayPhase.IDLE else state.phase)
            }
        }
        replayRequest = job
        job.start()
    }

    fun setReplaySpeed(speed: ReplaySpeed) {
        if (playback == null) _replay.value = _replay.value.copy(speed = speed)
    }

    fun startReplay() {
        val downloaded = timeline ?: return
        if (playback != null || !pitEnabled(context)) return
        // Do not resume paid access at replay end. It requires a new explicit opt-in.
        setPaidOptIn(false)
        context.stopService(android.content.Intent(context, PitSyncService::class.java))
        val speed = _replay.value.speed
        val start = SystemClock.elapsedRealtime()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            while (isActive) {
                val offset = downloaded.timeAt(start, SystemClock.elapsedRealtime(), speed)
                _replayFrame.value = downloaded.frame(offset)
                if (offset >= downloaded.durationMs) {
                    delay(1500) // Leave the final recorded frame readable before returning off-track.
                    break
                }
                delay(100)
            }
            if (isActive) endReplay()
        }
        playback = job
        _replay.value = _replay.value.copy(phase = ReplayPhase.PLAYING)
        job.start()
    }

    fun stopReplay() {
        playback?.cancel()
        if (playback != null) endReplay()
    }

    private fun endReplay() {
        playback = null
        _replayFrame.value = null
        _replay.value = _replay.value.copy(phase = ReplayPhase.ENDED)
    }

    private fun resetPoller() {
        poller?.cancel(); poller = null
        _feed.value = Feed()
    }

    fun currentWindow(wall: Long): Window? {
        if (!paid.value.allowed || !pitEnabled(context)) return null
        val data = cache.value
        // Do not authorize polling with expired or future-dated calendar metadata.
        if (wall - data.updated !in 0..(36 * 3_600_000L)) return null
        return data.candidate(wall)?.takeUnless { it.id in finished || it.id in data.completedIds ||
            data.classifications.any { result -> result.windowId == it.id } }
    }

    private fun reconcile() {
        val credential = token
        if (consumers.isEmpty() || !pitEnabled(context) || !paid.value.allowed || credential == null) {
            resetPoller()
        } else if (poller == null) {
            poller = scope.launch {
                var previous: Window? = null
                while (isActive && pitEnabled(context)) {
                    val wall = System.currentTimeMillis()
                    val window = currentWindow(wall)
                    if (window == null) {
                        if (previous != null && _feed.value.status != FeedStatus.FINISHED) _feed.value = Feed()
                        previous = null
                        val nextStart = cache.value.windows.firstOrNull { it.start > wall }?.start
                        delay(((nextStart ?: wall + 30_000) - wall).coerceIn(1, 30_000))
                        continue
                    }
                    previous = window
                    withTimeoutOrNull(window.end - wall) { poll(window, OpenF1(credential)) }
                }
            }
        }
    }

    suspend fun refresh(force: Boolean = false): Boolean = refreshLock.withLock {
        if (!pitEnabled(context)) return@withLock true
        val wall = System.currentTimeMillis()
        val saved = store.data.first()
        supervisorScope {
            val jolpica = Jolpica()
            val now = Instant.ofEpochMilli(wall)
            val grandPrix = async {
                if (!force && saved.grandPrixUpdated?.let { wall - it in 0 until 30 * 60_000L } == true) return@async
                val result = jolpica.latestGrandPrix(now)
                store.updateData { data ->
                    (result?.let { data.withResult(it).copy(latestGrandPrix = it) } ?: data)
                        .copy(grandPrixUpdated = wall)
                }
            }
            val calendar = async {
                val windows = if (!force && wall - saved.updated in 0 until 30 * 60_000L) saved.windows
                    else jolpica.calendar(now).also { fresh ->
                        if (fresh.isNotEmpty()) store.updateData { it.copy(windows = fresh, updated = wall) }
                    }
                // Classifications for other sessions only help gate polling and populate the roster.
                val last = windows.filter { it.kind != RaceKind.RACE && it.kind.resultsPath != null &&
                    (it.end <= wall || it.id in saved.completedIds) }.maxByOrNull { it.start }
                if (last != null && saved.classifications.none { it.windowId == last.id }) {
                    jolpica.classification(last)?.let { result -> store.updateData { it.withResult(result) } }
                }
                windows.isNotEmpty()
            }
            // Await both before propagating a failure, so one provider path cannot cancel the other.
            val raceOutcome = refreshOutcome { grandPrix.await() }
            val calendarOutcome = refreshOutcome { calendar.await() }
            raceOutcome.getOrThrow()
            calendarOutcome.getOrThrow()
        }
    }

    private suspend fun poll(window: Window, provider: OpenF1) {
        var key: String? = null
        var roster = emptyList<Driver>()
        val controls = linkedSetOf<Control>()
        var positionCursor: Instant? = null
        val positions = mutableMapOf<Int, PositionSample>()
        var failures = 0
        var lastEvidence: Instant? = null
        if (_feed.value.window != window) _feed.value = Feed(window, status = FeedStatus.WAITING)
        fun valid(at: Instant) = at.toEpochMilli() in window.start - 900_000 until minOf(window.end, System.currentTimeMillis() + 15_000)
        while (currentWindow(System.currentTimeMillis()) == window && pitEnabled(context)) {
            val wait = retryUntil - SystemClock.elapsedRealtime()
            if (wait > 0) { delay(minOf(wait, 30_000)); continue }
            try {
                val sessionKey = key ?: provider.resolve(window)?.also { key = it }
                if (sessionKey == null) { delay(60_000); continue }
                if (roster.isEmpty()) roster = provider.roster(sessionKey, cache.value.roster)
                val controlRows = provider.control(sessionKey, controls.maxOfOrNull { it.at }).filter { valid(it.at) }
                controls.addAll(controlRows)
                val state = interpretControl(controls, window.kind)
                if (state.finished) {
                    finished.add(window.id)
                    _feed.value = Feed(window, status = FeedStatus.FINISHED)
                    store.updateData { data ->
                        data.copy(completedIds = (listOf(window.id) + data.completedIds).distinct().take(50),
                            grandPrixUpdated = if (window.kind == RaceKind.RACE) null else data.grandPrixUpdated)
                    }
                    if (window.kind == RaceKind.RACE) PitSchedule.refresh(context)
                    return
                }
                if (state.started) {
                    val updates = provider.positions(sessionKey, positionCursor).filter { valid(it.at) }
                    for (sample in updates.sortedBy { it.at }) {
                        val previous = positions[sample.number]
                        if (previous == null || sample.at > previous.at) positions[sample.number] = sample
                        if (positionCursor?.let { sample.at > it } != false) positionCursor = sample.at
                    }
                    lastEvidence = listOfNotNull(lastEvidence, positionCursor, controlRows.maxOfOrNull { it.at }).maxOrNull()
                    val elapsed = SystemClock.elapsedRealtime()
                    val age = lastEvidence?.let { (System.currentTimeMillis() - it.toEpochMilli()).coerceAtLeast(0) }
                    val drivers = roster.map { it.copy(position = positions[it.number]?.rank) }
                    val fresh = age != null && age < FRESH_MS && drivers.any { it.position != null }
                    _feed.value = Feed(window, Session.Live(sessionKey, fresh, drivers,
                        state.lap?.takeIf { window.kind in setOf(RaceKind.RACE, RaceKind.SPRINT) }?.let { Progress.Laps(it, null) },
                        state.alerts), age?.let { elapsed - it }, if (fresh) FeedStatus.LIVE else FeedStatus.STALE)
                } else _feed.value = Feed(window, status = FeedStatus.WAITING)
                failures = 0
                delay(POLL_MS)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (window.id in finished) return
                val http = e as? HttpException
                val status = when (http?.code()) {
                    401, 403 -> FeedStatus.UNAUTHENTICATED
                    429 -> FeedStatus.RATE_LIMITED
                    else -> if (_feed.value.session != null) FeedStatus.STALE else FeedStatus.UNAVAILABLE
                }
                _feed.value = _feed.value.copy(status = status)
                val backoff = if (status == FeedStatus.UNAUTHENTICATED) 300_000L else
                    retryDelayMillis(http?.response()?.headers()?.get("Retry-After"), failures++, System.currentTimeMillis())
                retryUntil = SystemClock.elapsedRealtime() + backoff
            }
        }
    }

    private suspend fun <T> refreshOutcome(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { Result.failure(e) }

    private fun PitCache.withResult(result: Classification) = copy(
        classifications = (listOf(result) + classifications).distinctBy { it.windowId }.take(20),
        roster = (roster + result.drivers).distinctBy { it.id }.take(200)
    )

    companion object {
        @Volatile private var instance: PitRuntime? = null
        fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: PitRuntime(context.applicationContext).also { instance = it }
        }
    }
}
