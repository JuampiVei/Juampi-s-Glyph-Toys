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
    private val refreshLock = Mutex()
    private val consumers = mutableSetOf<Any>()
    private var poller: Job? = null
    private var publicRefresh: Job? = null
    private val _replay = MutableStateFlow(ReplayUi())
    val replay = _replay.asStateFlow()
    private val _replayFrame = MutableStateFlow<Session.Replay?>(null)
    val replayFrame = _replayFrame.asStateFlow()
    private var replayRequest: Job? = null
    private var playback: Job? = null
    private var timeline: ReplayTimeline? = null
    val replayRoster get() = timeline?.roster.orEmpty()
    val cache = store.data.catch { if (it is IOException) emit(PitCache()) else throw it }
        .stateIn(scope, SharingStarted.Eagerly, PitCache())
    private val latestSession = MutableStateFlow<SessionResult?>(null)
    private val _feed = MutableStateFlow(Feed())
    val feed = _feed.asStateFlow()
    private val preferences = context.pitPreferences
    val prefs = preferences.data.catch { if (it is IOException) emit(UserPreferences()) else throw it }
        .map { it.normalized() }.stateIn(scope, SharingStarted.Eagerly, null)

    // One clock and projection for both surfaces. Expire a frame even if no poll arrives.
    @OptIn(ExperimentalCoroutinesApi::class)
    val display = combine(prefs, cache, feed, replayFrame, latestSession) { p, data, snapshot, replay, result ->
        DisplayInput(p, data, snapshot, replay, result)
    }.transformLatest { (p, data, snapshot, replay, result) ->
        if (p == null) { emit(PitDisplay()); return@transformLatest }
        if (replay != null) { emit(replayDisplay(p, replay.recorded)); return@transformLatest }
        fun project(wall: Long, elapsed: Long) = favoriteDisplay(p, data.currentGrandPrix(), data.roster,
            snapshot.window?.takeIf { it.contains(wall) }, snapshot, elapsed, newerSessionResult(data.lastSession, result))
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val frame = project(wall, elapsed)
        emit(frame)
        if (frame.live) {
            val until = minOf(snapshot.receivedElapsed!! + FRESH_MS - elapsed, snapshot.window!!.end - wall)
            delay(until.coerceAtLeast(1))
            emit(project(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), PitDisplay())

    private data class DisplayInput(val preferences: UserPreferences?, val cache: PitCache, val feed: Feed,
        val replay: Session.Replay?, val result: SessionResult?)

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

    fun acquire(owner: Any) {
        if (consumers.add(owner) && consumers.size == 1) refreshPublicWhileActive()
        reconcile()
    }

    fun release(owner: Any) {
        consumers.remove(owner)
        if (consumers.isEmpty()) {
            publicRefresh?.cancel(); publicRefresh = null
            replayRequest?.cancel()
            stopReplay()
        }
        reconcile()
    }

    fun moduleEnabled() { refreshPublicWhileActive(); reconcile() }

    private fun refreshPublicWhileActive() {
        if (consumers.isEmpty() || !pitEnabled(context) || publicRefresh?.isActive == true) return
        publicRefresh = scope.launch { refreshOutcome { refresh() } }
    }

    fun disableModule() {
        resetPoller()
        publicRefresh?.cancel(); publicRefresh = null
        replayRequest?.cancel()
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
        resetPoller()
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
        reconcile()
    }

    private fun resetPoller() {
        poller?.cancel(); poller = null
        _feed.value = Feed()
    }

    private fun reconcile() {
        if (consumers.isEmpty() || !pitEnabled(context) || playback != null) resetPoller()
        else if (poller == null) poller = scope.launch { streamDirect() }
    }

    private suspend fun streamDirect() {
        val client = F1DirectLive()
        var failures = 0
        _feed.value = Feed(status = FeedStatus.WAITING)
        while (currentCoroutineContext().isActive) {
            val state = F1DirectState()
            try {
                client.messages().map { state.accept(it, Instant.now(), cache.value.roster) }
                    .flowOn(Dispatchers.Default).collect { frame ->
                        failures = 0
                        if (frame == null) {
                            if (_feed.value.window?.contains(System.currentTimeMillis()) != true)
                                _feed.value = Feed(status = FeedStatus.WAITING)
                            return@collect
                        }
                        val lastCompleted = newerSessionResult(cache.value.lastSession, latestSession.value)
                        val age = (System.currentTimeMillis() - frame.evidenceAt.toEpochMilli()).coerceAtLeast(0)
                        val fresh = frame.state.started && !frame.state.finished && age < FRESH_MS &&
                            (frame.drivers.any { it.position != null } || frame.state.alerts.isNotEmpty() || frame.hasRunningClock)
                        if (!frame.state.finished && lastCompleted != null && frame.window.start <= lastCompleted.window.start &&
                            !canResumeCachedQualifying(frame.window, lastCompleted.window, fresh)) return@collect
                        val status = when {
                            frame.state.finished -> FeedStatus.FINISHED
                            fresh -> FeedStatus.LIVE
                            else -> FeedStatus.WAITING
                        }
                        val progress = frame.state.lap?.takeIf { frame.window.kind in setOf(RaceKind.RACE, RaceKind.SPRINT) }
                            ?.let { Progress.Laps(it, null) }
                        if (frame.state.finished) rememberResult(frame)
                        _feed.value = Feed(frame.window, Session.Live(frame.key, fresh, frame.drivers, progress,
                            frame.state.alerts), SystemClock.elapsedRealtime() - age, status, frame.state.started)
                    }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val http = e as? HttpException
                val status = when (http?.code()) {
                    401, 403 -> FeedStatus.UNAUTHENTICATED
                    429 -> FeedStatus.RATE_LIMITED
                    else -> if (_feed.value.session != null) FeedStatus.STALE else FeedStatus.UNAVAILABLE
                }
                if (_feed.value.status != FeedStatus.FINISHED) _feed.value = _feed.value.copy(status = status)
                delay(retryDelayMillis(http?.response()?.headers()?.get("Retry-After"), failures++, System.currentTimeMillis()))
            }
        }
    }

    suspend fun fetchPublishedSession(window: Window): SessionResult? {
        if (!pitEnabled(context) || window.start > System.currentTimeMillis()) return null
        val result = F1PublishedResults().classification(window) ?: return null
        rememberResult(result)
        return result
    }

    private suspend fun rememberResult(frame: F1DirectFrame) =
        rememberResult(SessionResult(frame.window, frame.drivers.take(30)))

    private suspend fun rememberResult(incoming: SessionResult) {
        val current = newerSessionResult(cache.value.lastSession, latestSession.value)
        // The calendar and live timing can disagree by a few minutes for the same session.
        val result = if (current != null && current.window.id == incoming.window.id)
            incoming.copy(window = current.window) else incoming
        if (newerSessionResult(current, result) == current) return
        latestSession.value = result
        try {
            store.updateData { saved -> saved.copy(lastSession = newerSessionResult(saved.lastSession, result)) }
        } catch (_: IOException) { /* Keep the result in memory if disk is unavailable. */ }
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
