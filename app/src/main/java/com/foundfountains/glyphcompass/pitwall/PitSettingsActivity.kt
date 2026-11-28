package com.foundfountains.glyphcompass.pitwall

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.nothing.ketchum.Common
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class PitSettingsActivity : ComponentActivity() {
    private val model by viewModels<PitSettingsModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PitPanel(model)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.onVisible()
        model.runtime.acquire(this)
    }

    override fun onStop() {
        model.runtime.release(this)
        super.onStop()
    }

}

class PitSettingsModel(application: Application) : AndroidViewModel(application) {
    internal val runtime = PitRuntime.get(application)
    internal val enabled = MutableStateFlow(pitEnabled(application))
    internal val error = MutableStateFlow<String?>(null)
    internal val published = MutableStateFlow<SessionResult?>(null)
    internal val publishedBusy = MutableStateFlow(false)
    internal val publishedMessage = MutableStateFlow<String?>(null)

    internal fun fetchPublished(window: Window) {
        if (publishedBusy.value) return
        publishedBusy.value = true
        published.value = null
        publishedMessage.value = null
        viewModelScope.launch {
            try {
                published.value = runtime.fetchPublishedSession(window)
                if (published.value == null) publishedMessage.value = "No published F1 classification found for this session."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { publishedMessage.value = "Could not load the F1 classification. Try again later." }
            finally { publishedBusy.value = false }
        }
    }

    internal fun onVisible() {
        val app = getApplication<Application>()
        enabled.value = pitEnabled(app)
    }

    internal fun enable() {
        val app = getApplication<Application>()
        ModuleSettings(app).setEnabled(pitModule, true)
        enabled.value = true
        runtime.moduleEnabled()
    }

    internal fun update(edit: (UserPreferences) -> UserPreferences) {
        viewModelScope.launch {
            try { runtime.editPreferences(edit); error.value = null }
            catch (_: java.io.IOException) { error.value = "Settings could not be saved." }
        }
    }

    internal fun refresh() {
        viewModelScope.launch {
            try { error.value = if (runtime.refresh(force = true)) null else "No schedule returned; kept cached data." }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error.value = "Some data could not be refreshed. Cached data is still available." }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PitPanel(model: PitSettingsModel) {
    val enabled by model.enabled.collectAsStateWithLifecycle()
    val prefs by model.runtime.prefs.collectAsStateWithLifecycle()
    val display by model.runtime.display.collectAsStateWithLifecycle()
    val cache by model.runtime.cache.collectAsStateWithLifecycle()
    val feed by model.runtime.feed.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Pit Wall Matrix", style = MaterialTheme.typography.headlineMedium)
            if (!enabled) {
                Button(onClick = model::enable) { Text("Enable Pit Wall Matrix") }
                return@Column
            }
            val p = prefs ?: return@Column
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().combinedClickable(enabled = display.canCycle,
                    onClick = {}, onLongClickLabel = "Next favorite", onLongClick = model.runtime::cycleFavorite)
                    .padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val sessionLabel = display.sessionKind?.glyph
                    if (display.live || sessionLabel != null) {
                        val badge = if (display.live) {
                            sessionLabel?.let { "●  LIVE · $it" } ?: "●  LIVE"
                        } else sessionLabel.orEmpty()
                        Text(badge, style = MaterialTheme.typography.labelMedium,
                            color = if (display.live) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    display.alert?.let { alert ->
                        val text = when (alert) {
                            Critical.RED -> "RED FLAG (RF)"
                            Critical.SC -> "SAFETY CAR (SC)"
                            Critical.VSC -> "VIRTUAL SAFETY CAR (VSC)"
                            Critical.YELLOW -> "YELLOW FLAG (YF)"
                        }
                        Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
                    }
                    Text(display.rankLabel, fontSize = 72.sp, lineHeight = 80.sp)
                    Text(display.label ?: "No favorite selected", style = MaterialTheme.typography.titleMedium)
                    PitGlyphPreview(display)
                }
            }
            LiveStatus(feed, display)
            if (display.canCycle) {
                Text("Hold the display or the Glyph Button to cycle favorites.")
                OutlinedButton(onClick = model.runtime::cycleFavorite) { Text("Next favorite") }
            }
            HorizontalDivider()
            Text("Ordered favorites", style = MaterialTheme.typography.titleLarge)
            val known = (cache.roster + cache.lastSession?.drivers.orEmpty() + feed.session?.drivers.orEmpty())
                .map { it.copy(id = canonicalDriverId(it.id)) }.distinctBy { it.id }.associateBy { it.id }
            p.favoriteIds.forEachIndexed { index, id ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(known[id]?.code ?: id.substringAfter(':'), Modifier.weight(1f))
                    TextButton(enabled = index > 0, onClick = { model.move(id, -1) }) { Text("Up") }
                    TextButton(enabled = index < p.favoriteIds.lastIndex, onClick = { model.move(id, 1) }) { Text("Down") }
                    TextButton(onClick = { model.update { it.copy(favoriteIds = it.favoriteIds - id) } }) { Text("Remove") }
                }
            }
            val available = known.values.filter { it.id !in p.favoriteIds }.sortedBy { it.code ?: it.id }
            var menu by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(enabled = available.isNotEmpty() && p.favoriteIds.size < 50, onClick = { menu = true }) {
                    Text("Add favorite")
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    available.forEach { driver ->
                        DropdownMenuItem(text = { Text(driver.code ?: driver.id.substringAfter(':')) }, onClick = {
                            model.update { it.copy(favoriteIds = it.favoriteIds + driver.id) }; menu = false
                        })
                    }
                }
            }
            if (known.isEmpty()) Text("Refresh to load drivers from race data.")
            OutlinedButton(onClick = model::refresh) { Text("Refresh race data") }
            error?.let { Text(it) }
            HorizontalDivider()
            PublishedResultsPanel(model, cache.windows)
            HorizontalDivider()
            ReplayPanel(model.runtime)
        }
    }
}

@Composable
private fun PitGlyphPreview(display: PitDisplay) {
    val detected = remember { PitPanelGeometry.forLength(Common.getDeviceMatrixLength()) }
    val panel = detected ?: PitPanelGeometry.PHONE_3
    var liveDotOn by remember(display.live) { mutableStateOf(true) }
    LaunchedEffect(display.live) {
        if (display.live) {
            while (true) {
                delay(800L)
                liveDotOn = !liveDotOn
            }
        } else {
            liveDotOn = true
        }
    }
    val frame = remember(display, panel, liveDotOn) { PitMatrix.render(display, panel, liveDotOn) }
    val color = MaterialTheme.colorScheme.onSurface
    Spacer(Modifier.height(8.dp))
    Canvas(Modifier.size(144.dp)) {
        val step = size.minDimension / panel.length
        for (y in 0 until panel.length) for (x in 0 until panel.length) {
            if (panel.contains(x, y)) {
                val lit = frame[y * panel.length + x] != 0
                drawCircle(color.copy(alpha = if (lit) 1f else 0.12f), step * 0.36f,
                    Offset((x + 0.5f) * step, (y + 0.5f) * step))
            }
        }
    }
    Text(if (detected != null) "Glyph preview" else "Glyph preview · Phone (3)",
        style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun LiveStatus(feed: Feed, display: PitDisplay) {
    if (display.source == PitDisplaySource.REPLAY) { Text("Historical replay"); return }
    Text(when (display.source) {
        PitDisplaySource.LIVE -> "Receiving live F1 timing"
        PitDisplaySource.LIVE_WITHOUT_RANK -> "Session in progress · timing unavailable"
        PitDisplaySource.LAST_SESSION -> "Last completed session"
        PitDisplaySource.PUBLISHED -> "Latest published Grand Prix"
        else -> "No result available"
    })
    val status = when (feed.status) {
        FeedStatus.IDLE, FeedStatus.WAITING -> "Waiting for live F1 timing"
        FeedStatus.STALE, FeedStatus.UNAVAILABLE -> "F1 timing unavailable · reconnecting"
        FeedStatus.UNAUTHENTICATED -> "F1 timing access denied · reconnecting"
        FeedStatus.RATE_LIMITED -> "F1 timing rate limited · reconnecting"
        else -> null
    }
    status?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
}

@Composable
private fun PublishedResultsPanel(model: PitSettingsModel, windows: List<Window>) {
    val busy by model.publishedBusy.collectAsStateWithLifecycle()
    val result by model.published.collectAsStateWithLifecycle()
    val message by model.publishedMessage.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val sessions = windows.filter { it.start <= System.currentTimeMillis() }.sortedByDescending { it.start }
    fun label(window: Window): String {
        val date = java.time.Instant.ofEpochMilli(window.start).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        return "${window.kind.glyph} · Round ${window.round} · $date"
    }
    OutlinedButton(onClick = { expanded = !expanded }) { Text("Published session results") }
    if (!expanded) return
    if (sessions.isEmpty()) Text("Refresh race data to load the session calendar.")
    Box {
        OutlinedButton(enabled = !busy && sessions.isNotEmpty(), onClick = { menu = true }) {
            Text(if (busy) "Fetching F1 results…" else "Choose session and fetch")
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            sessions.forEach { window ->
                DropdownMenuItem(text = { Text(label(window)) }, onClick = {
                    menu = false
                    model.fetchPublished(window)
                })
            }
        }
    }
    message?.let { Text(it) }
    result?.let { classification ->
        Text("${label(classification.window)} · Formula 1", style = MaterialTheme.typography.titleSmall)
        classification.drivers.forEach { driver ->
            Text("${driver.position?.let { "P$it" } ?: "—"} · ${driver.code ?: driver.id.substringAfter(':')}")
        }
    }
}

@Composable
private fun ReplayPanel(runtime: PitRuntime) {
    val replay by runtime.replay.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    val currentYear = java.time.Year.now(java.time.Clock.systemUTC()).value
    var year by remember { mutableIntStateOf(currentYear) }
    var menu by remember { mutableStateOf(false) }
    val playing = replay.phase == ReplayPhase.PLAYING
    val busy = replay.loadingSessions || replay.phase == ReplayPhase.DOWNLOADING || playing
    OutlinedButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide historical replay" else "Historical replay")
    }
    if (!expanded) return
    Text("Replay completed sessions on demand. Playback pauses live timing.")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = !busy && year > 2023, onClick = { year-- }) { Text("−") }
        Text(year.toString())
        OutlinedButton(enabled = !busy && year < currentYear, onClick = { year++ }) { Text("+") }
    }
    OutlinedButton(enabled = !busy, onClick = { runtime.loadReplaySessions(year) }) { Text("Find sessions") }
    Box {
        OutlinedButton(enabled = !busy && replay.sessions.isNotEmpty(), onClick = { menu = true }) {
            Text(replay.selected?.label ?: "Choose a session")
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            replay.sessions.forEach { session ->
                DropdownMenuItem(text = { Text(session.label) }, onClick = {
                    runtime.selectReplay(session)
                    menu = false
                })
            }
        }
    }
    if (replay.loadingSessions) Text("Loading sessions…")
    when (replay.phase) {
        ReplayPhase.IDLE -> if (replay.selected != null) Button(enabled = !busy, onClick = runtime::downloadReplay) { Text("Download replay") }
        ReplayPhase.DOWNLOADING -> Text("Downloading replay…")
        ReplayPhase.READY, ReplayPhase.ENDED -> {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ReplaySpeed.entries.forEach { speed ->
                    FilterChip(selected = replay.speed == speed, onClick = { runtime.setReplaySpeed(speed) },
                        label = { Text("${speed.multiplier}×") })
                }
            }
            Button(onClick = runtime::startReplay) { Text("Play replay") }
        }
        ReplayPhase.PLAYING -> Button(onClick = runtime::stopReplay) { Text("Stop replay") }
    }
    replay.message?.let { Text(it) }
}

private fun PitSettingsModel.move(id: String, offset: Int) = update { p ->
    val ids = p.favoriteIds.toMutableList()
    val i = ids.indexOf(id)
    if (i >= 0 && i + offset in ids.indices) { ids.removeAt(i); ids.add(i + offset, id) }
    p.copy(favoriteIds = ids)
}
