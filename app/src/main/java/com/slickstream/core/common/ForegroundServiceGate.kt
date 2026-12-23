package com.slickstream.core.common

/**
 * Orders start and stop of a foreground service. Android kills the app when a service is stopped
 * between startForegroundService() and its startForeground() call, so a stop that lands in that gap is
 * held here and carried out by the service itself once it is in the foreground.
 *
 * One lock covers both sides: with separate atomics a stop could be recorded just after the service
 * had checked for one, and the service would then never stop.
 */
class ForegroundServiceGate {
    private var pendingStarts = 0
    private var stopRequested = false

    /** Runs [launch] (the startForegroundService call) and remembers that a startForeground is owed. */
    @Synchronized
    fun start(launch: () -> Unit) {
        pendingStarts++
        stopRequested = false
        try {
            launch()
        } catch (t: Throwable) {
            pendingStarts--
            throw t
        }
    }

    /** Runs [stopNow] (the stopService call), or leaves the stop to the service if a start is pending. */
    @Synchronized
    fun stop(stopNow: () -> Unit) {
        if (pendingStarts == 0) stopNow() else stopRequested = true
    }

    /** Call from onStartCommand after startForeground. True means a stop arrived meanwhile: stopSelf now. */
    @Synchronized
    fun onStarted(): Boolean {
        pendingStarts = (pendingStarts - 1).coerceAtLeast(0)
        if (pendingStarts > 0 || !stopRequested) return false
        stopRequested = false
        return true
    }
}
