package com.foundfountains.glyphcompass.service

/** Binding keeps the service alive; only visibility or an active Toy owns tracking. */
internal class CompassOwnership {
    var appVisible = false
        private set
    var toyActive = false
        private set
    private var stoppedByUser = false

    val shouldRun: Boolean
        get() = !stoppedByUser && (appVisible || toyActive)

    fun showApp() {
        appVisible = true
    }

    fun hideApp() {
        appVisible = false
        if (!toyActive) stoppedByUser = false
    }

    fun startByUser() {
        appVisible = true
        stoppedByUser = false
    }

    fun startToy() {
        toyActive = true
        stoppedByUser = false
    }

    fun endToy() {
        toyActive = false
        if (!appVisible) stoppedByUser = false
    }

    fun stopByUser() {
        stoppedByUser = true
    }
}
