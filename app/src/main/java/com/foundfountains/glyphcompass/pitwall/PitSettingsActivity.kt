package com.foundfountains.glyphcompass.pitwall

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.nothing.ketchum.Common
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class PitSettingsActivity : ComponentActivity() {
    private val model by viewModels<PitSettingsModel>()
    private val f1DashVisible = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val resumed by f1DashVisible.collectAsState()
                PitPanel(model, ::startVisibleSync, ::stopSync, resumed, this)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.onVisible()
        model.runtime.acquire(this)
    }

    override fun onResume() {
        super.onResume()
        f1DashVisible.value = true
    }

    override fun onPause() {
        f1DashVisible.value = false
        model.runtime.f1DashTest.stop(this)
        super.onPause()
    }

    override fun onStop() {
        model.runtime.release(this)
        super.onStop()
    }

    private fun stopSync() { stopService(Intent(this, PitSyncService::class.java)) }

    private fun startVisibleSync(): Boolean {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || model.runtime.currentWindow(System.currentTimeMillis()) == null) return false
        return try {
            startForegroundService(Intent(this, PitSyncService::class.java).setAction(PitSyncService.ACTION_START))
            true
        } catch (_: IllegalStateException) { false }
        catch (_: SecurityException) { false }
    }
}

class PitSettingsModel(application: Application) : AndroidViewModel(application) {
    internal val runtime = PitRuntime.get(application)
    internal val enabled = MutableStateFlow(pitEnabled(application))
    internal val error = MutableStateFlow<String?>(null)

    internal fun onVisible() {
        val app = getApplication<Application>()
        enabled.value = pitEnabled(app)
        if (enabled.value) PitSchedule.refresh(app)
    }

    internal fun enable() {
        val app = getApplication<Application>()
        ModuleSettings(app).setEnabled(pitModule, true)
        enabled.value = true
        PitSchedule.enable(app)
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
private fun PitPanel(model: PitSettingsModel, start: () -> Boolean, stop: () -> Unit,
                     resumed: Boolean, activity: PitSettingsActivity) {
    val enabled by model.enabled.collectAsStateWithLifecycle()
    val prefs by model.runtime.prefs.collectAsStateWithLifecycle()
    val display by model.runtime.display.collectAsStateWithLifecycle()
    val cache by model.runtime.cache.collectAsStateWithLifecycle()
    val feed by model.runtime.feed.collectAsStateWithLifecycle()
    val error by model.error.collectAsStateWithLifecycle()
    var advanced by remember { mutableStateOf(false) }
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
                    if (display.live) Text("●  LIVE", color = MaterialTheme.colorScheme.primary)
                    Text(display.rankLabel, fontSize = 72.sp, lineHeight = 80.sp)
                    Text(display.label ?: "No favorite selected", style = MaterialTheme.typography.titleMedium)
                    if (!display.live && display.favoriteId != null) Text("Latest Grand Prix")
                    PitGlyphPreview(display)
                }
            }
            if (display.canCycle) {
                Text("Hold the display or the Glyph Button to cycle favorites.")
                OutlinedButton(onClick = model.runtime::cycleFavorite) { Text("Next favorite") }
            }
            HorizontalDivider()
            Text("Ordered favorites", style = MaterialTheme.typography.titleLarge)
            val known = (cache.roster + feed.session?.drivers.orEmpty()).distinctBy { it.id }.associateBy { it.id }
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
            TextButton(onClick = {
                if (advanced) model.runtime.f1DashTest.stop(activity)
                advanced = !advanced
            }) { Text(if (advanced) "Hide advanced settings" else "Advanced settings") }
            if (advanced) {
                AdvancedLive(model.runtime, start, stop)
                if (resumed) F1DashDiagnostics(model.runtime.f1DashTest, activity)
            }
        }
    }
}

@Composable
private fun PitGlyphPreview(display: PitDisplay) {
    val detected = remember { PitPanelGeometry.forLength(Common.getDeviceMatrixLength()) }
    val panel = detected ?: PitPanelGeometry.PHONE_3
    val frame = remember(display, panel) { PitMatrix.render(display, panel) }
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
private fun AdvancedLive(runtime: PitRuntime, start: () -> Boolean, stop: () -> Unit) {
    val paid by runtime.paid.collectAsStateWithLifecycle()
    val running by PitSyncService.running.collectAsStateWithLifecycle()
    var token by remember { mutableStateOf("") }
    var startError by remember { mutableStateOf(false) }
    Text("Authorized live · OpenF1", style = MaterialTheme.typography.titleLarge)
    Text("Requires a token with live access and explicit opt-in. The token is kept only in memory.")
    OutlinedTextField(token, { token = it }, label = { Text("OpenF1 live access token") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = token.isNotBlank(), onClick = { runtime.setToken(token); token = "" }) { Text("Use token") }
        TextButton(onClick = { token = ""; runtime.setToken(""); stop() }) { Text("Clear token") }
    }
    Text(if (paid.hasToken) "Token set in memory" else "No live token set")
    if (paid.optedIn) Button(onClick = { runtime.setPaidOptIn(false); stop(); startError = false }) { Text("Disable live") }
    else Button(enabled = paid.hasToken, onClick = { runtime.setPaidOptIn(true) }) { Text("Enable live") }
    if (paid.allowed) {
        Text("The open app or active Toy can follow a session. To keep syncing after leaving, start live sync here during a scheduled session.")
        if (running) OutlinedButton(onClick = stop) { Text("Stop live sync") }
        else OutlinedButton(onClick = { startError = !start() }) { Text("Start live sync") }
        if (startError) Text("Live sync can only start from the visible app during an eligible session and when Android permits it.")
    }
}

@Composable
private fun F1DashDiagnostics(test: F1DashTest, activity: PitSettingsActivity) {
    val state by test.readout.collectAsStateWithLifecycle()
    var key by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    val end = state.endsAt
    val nextAt = test.nextAt
    val remaining = (nextAt - now).coerceAtLeast(0)
    fun seconds(ms: Long) = ms / 1000 + if (ms % 1000 == 0L) 0 else 1
    HorizontalDivider()
    Text("Experimental · F1Dash Free status test", style = MaterialTheme.typography.titleLarge)
    Text("Companion only. No running positions or Glyph indicator. Leaving this panel stops either test.")
    if (end == null) {
        OutlinedTextField(key, { key = it.take(512) }, label = { Text("F1Dash Free API key (memory only)") },
            singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        val credential = key.trim()
        Button(enabled = validF1DashKey(credential) && remaining == 0L, onClick = {
            if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                pitEnabled(activity) && test.start(activity, credential)) key = ""
        }) { Text("Start 15-minute test") }
        OutlinedButton(onClick = {
            if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && pitEnabled(activity)) {
                test.startSimulation(activity)
            }
        }) { Text("Simulate race (offline)") }
        Text("Synthetic samples only. No API key or F1Dash requests.")
    } else if (state.simulating) {
        Text("SIMULATION · Offline · Synthetic data", style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = { test.stop(activity) }) { Text("Stop simulation") }
        Text("Simulation ends in ${seconds((end - now).coerceAtLeast(0))} s")
    } else {
        OutlinedButton(onClick = { test.stop(activity) }) { Text("Stop F1Dash test") }
        Text("Test ends in ${seconds((end - now).coerceAtLeast(0))} s")
    }
    val sample = state.sample
    val checked = state.checkedElapsed
    val status = if (sample != null && checked != null) sample.statusAt((now - checked).coerceAtLeast(0)) else null
    Text("Feed status: ${when (status) {
        F1DashStatus.ACTIVE -> "Active"
        F1DashStatus.INACTIVE -> "Inactive"
        F1DashStatus.STALE -> "Stale"
        F1DashStatus.ERROR -> "Error"
        null -> "Not checked"
    }}${if (end == null && sample != null) " (last check)" else ""}")
    sample?.error?.let { Text(it) }
    Text("Session: ${sample?.session ?: "—"}")
    sample?.sessionStatus?.let { Text("${if (state.simulating) "Simulated" else "Provider"} session status: $it") }
    Text("Feed age at check: ${sample?.feedAgeMs?.let { "$it ms" } ?: "—"}")
    val checkLabel = if (state.simulating) "Last simulated check" else "Last check"
    Text("$checkLabel: ${state.checkedWall?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "—"}")
    when {
        state.simulating -> Unit // No polling or provider cooldown countdown during simulation.
        state.checking -> Text("Checking F1Dash…")
        end != null && nextAt >= end -> Text("No more checks in this run (cooldown).")
        remaining > 0 -> Text("${if (end != null) "Next check" else "Cooldown ends"} in ${seconds(remaining)} s")
        end == null -> Text("Test off. No background F1Dash requests.")
    }
}

private fun PitSettingsModel.move(id: String, offset: Int) = update { p ->
    val ids = p.favoriteIds.toMutableList()
    val i = ids.indexOf(id)
    if (i >= 0 && i + offset in ids.indices) { ids.removeAt(i); ids.add(i + offset, id) }
    p.copy(favoriteIds = ids)
}
