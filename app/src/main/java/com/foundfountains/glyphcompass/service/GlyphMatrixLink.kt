package com.foundfountains.glyphcompass.service

import android.content.ComponentName
import android.content.Context
import com.nothing.ketchum.Glyph
import com.nothing.ketchum.GlyphMatrixManager

/** One SDK binding per process; the most recently activated Toy owns the display. Main-thread only. */
internal object GlyphMatrixLink {
    private data class Client(val changed: (Boolean) -> Unit, var priority: Int = 0, var order: Long = 0)
    private val clients = linkedMapOf<Any, Client>()
    private var manager: GlyphMatrixManager? = null
    private var connected = false
    private var generation = 0
    private var order = 0L
    private val owner get() = clients.entries.filter { it.value.priority > 0 }
        .maxWithOrNull(compareBy({ it.value.priority }, { it.value.order }))?.key

    fun attach(context: Context, key: Any, changed: (Boolean) -> Unit) {
        clients[key] = Client(changed)
        if (manager != null) { changed(connected); return }
        val sdk = GlyphMatrixManager.getInstance(context.applicationContext)
        manager = sdk
        val epoch = ++generation
        try {
            sdk.init(object : GlyphMatrixManager.Callback {
                override fun onServiceConnected(componentName: ComponentName?) {
                    if (epoch != generation) return
                    connected = runCatching { sdk.register(Glyph.DEVICE_23112) }.getOrDefault(false)
                    clients.values.toList().forEach { it.changed(connected) }
                }
                override fun onServiceDisconnected(componentName: ComponentName?) {
                    if (epoch != generation) return
                    connected = false
                    clients.values.toList().forEach { it.changed(false) }
                }
            })
        } catch (e: Exception) { android.util.Log.w("GlyphMatrixLink", "SDK binding failed", e) }
    }

    fun activate(key: Any, priority: Int) {
        val client = clients[key] ?: return
        if (client.priority != priority) { client.priority = priority; client.order = ++order }
    }

    fun output(key: Any) = manager.takeIf { connected && owner === key }

    fun deactivate(key: Any, clear: (GlyphMatrixManager) -> Unit) {
        val sdk = output(key)
        clients[key]?.priority = 0
        if (sdk != null) {
            if (owner == null) clear(sdk)
            else clients[owner]?.changed(true)
        }
    }

    fun detach(key: Any) {
        clients.remove(key)
        if (clients.isNotEmpty()) return
        ++generation
        connected = false
        runCatching { manager?.unInit() }
        manager = null
    }
}
