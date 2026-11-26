package com.foundfountains.glyphcompass.pitwall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.work.*
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.toolbox.ModuleSettings
import com.foundfountains.glyphcompass.toolbox.ToolboxModule
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine

internal val pitModule = ToolboxModule("pit-wall", R.string.pit_name, R.string.pit_summary,
    R.drawable.ic_pit_wall, PitSettingsActivity::class.java)
internal fun pitEnabled(context: Context) = ModuleSettings(context).isEnabled(pitModule)

internal object PitSchedule {
    private const val PERIODIC = "pit-calendar"
    private const val IMMEDIATE = "pit-calendar-now"
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun enable(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PitCalendarWorker>(6, TimeUnit.HOURS).setConstraints(network).build())
        refresh(context)
    }

    fun refresh(context: Context) {
        if (pitEnabled(context)) WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<PitCalendarWorker>().setConstraints(network).build())
    }

    fun disable(context: Context) {
        PitRuntime.get(context).disableModule()
        WorkManager.getInstance(context).apply { cancelUniqueWork(PERIODIC); cancelUniqueWork(IMMEDIATE) }
        context.stopService(Intent(context, PitSyncService::class.java))
    }
}

/** Calendar/results only. This worker never attempts to start a foreground service. */
class PitCalendarWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (PitRuntime.get(applicationContext).refresh()) Result.success() else Result.retry()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
}

class PitSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime by lazy { PitRuntime.get(this) }
    private val settings by lazy { ModuleSettings(this) }
    private var monitor: Job? = null
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == pitModule.id && !pitEnabled(this)) stopSelf()
    }

    override fun onCreate() { super.onCreate(); settings.preferences.registerOnSharedPreferenceChangeListener(listener) }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val window = runtime.currentWindow(System.currentTimeMillis())
        if (intent?.action != ACTION_START || !pitEnabled(this) || window == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(2003, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: IllegalStateException) { stopSelf(startId); return START_NOT_STICKY }
        catch (_: SecurityException) { stopSelf(startId); return START_NOT_STICKY }
        running.value = true
        runtime.acquire(this)
        monitor?.cancel()
        monitor = scope.launch {
            launch {
                delay((window.end - System.currentTimeMillis()).coerceAtLeast(1))
                stopSelf()
            }
            kotlinx.coroutines.flow.combine(runtime.feed, runtime.cache, runtime.paid) { _, _, _ ->
                runtime.currentWindow(System.currentTimeMillis())
            }
                .collect { if (it != window) stopSelf() }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("pit-sync", "Pit Wall live sync", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 2003, pitModule.openIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2004, Intent(this, PitSyncService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "pit-sync").setContentTitle(getString(R.string.pit_name))
            .setContentText("Following the scheduled session").setSmallIcon(R.drawable.ic_pit_wall)
            .setContentIntent(open).addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true).build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() {
        running.value = false
        settings.preferences.unregisterOnSharedPreferenceChangeListener(listener)
        runtime.release(this)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.foundfountains.glyphcompass.pitwall.START"
        internal val running = kotlinx.coroutines.flow.MutableStateFlow(false)
    }
}
