package com.byd.tripstats.util

import android.os.SystemClock
import com.byd.tripstats.data.model.VehicleTelemetry
import com.byd.tripstats.sdk.DiLink5Platform
import kotlin.math.abs

/**
 * The current switch-on of the car, as one shared view for the ABRP uploader and trip recording.
 *
 * At start-up the app first shows the last saved snapshot (for a fast start), so the first
 * readings can be the previous drive's. A session only becomes [ready] once the car has sent live
 * data since the session began and the SoC has held steady for [SETTLE_MS]. The first ready
 * reading is kept as [switchOn]: where this switch-on really started from.
 *
 * DiLink 5 reports no on/off state (isCarOn there needs movement or power), but BYD stops
 * third-party apps within seconds of switch-off, so live events still arriving mean the car is on;
 * the bodywork power level reading 0 (switched off) overrides that.
 *
 * Fed once per tick by VehicleTelemetryService before anything reads it.
 */
object CarSession {
    const val SETTLE_MS = 10_000L
    /** SoC movement allowed during the settle wait (fast DC charging moves ~0.5% in 10 s). */
    private const val SETTLE_SOC_TOLERANCE = 1.0
    /** DiLink 5: live events within this long mean the head unit, and so the car, is on. */
    private const val DI5_AWAKE_EVENT_MS = 60_000L
    /** Go on anyway this long into a session if no live event from the car has arrived. */
    private const val NO_EVENT_FALLBACK_MS = 45_000L

    /** The first settled, live reading of this switch-on, and when it was taken (wall clock). */
    data class SwitchOn(val atMs: Long, val telemetry: VehicleTelemetry)

    @Volatile var active = false; private set
    @Volatile var ready = false; private set
    @Volatile var switchOn: SwitchOn? = null; private set
    /** Bumped at every new session, so a reader can tell a session apart from the last one. */
    @Volatile var sessionNumber = 0; private set

    private var sessionStartElapsedMs = 0L
    private var firstLiveElapsedMs = 0L
    private var settleSoc: Double? = null

    @Synchronized
    fun onTick(t: VehicleTelemetry, lastSdkEventElapsedMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val isActive = t.isCarOn || t.isCharging || di5OnWhileParked(t, lastSdkEventElapsedMs, now)
        if (!isActive) {
            if (active) DiagLogLite.i("session ended")
            active = false
            ready = false
            return
        }
        if (!active) {
            active = true
            ready = false
            switchOn = null
            sessionNumber++
            sessionStartElapsedMs = now
            firstLiveElapsedMs = 0L
            settleSoc = null
        }
        if (ready) return

        // 1. Live data since this session began (not the restored snapshot).
        // DiLink 5's polled power level reading ON counts as live too (the restored snapshot
        // doesn't carry it), so don't wait for an event that platform may not send.
        val di5LiveByPower = DiLink5Platform.isDiLink5 && (t.bodyworkPowerLevel ?: 0) > 0
        if (!di5LiveByPower && lastSdkEventElapsedMs <= sessionStartElapsedMs &&
            now - sessionStartElapsedMs < NO_EVENT_FALLBACK_MS) return
        if (t.soc <= 0.0 && t.socPanel <= 0) return
        val soc = t.soc.takeIf { it > 0 } ?: t.socPanel.toDouble()
        if (firstLiveElapsedMs == 0L) {
            firstLiveElapsedMs = now
            settleSoc = soc
            return
        }
        // 2. SoC steady for SETTLE_MS — a stale value being replaced restarts the wait.
        val held = settleSoc
        if (held == null || abs(soc - held) > SETTLE_SOC_TOLERANCE) {
            firstLiveElapsedMs = now
            settleSoc = soc
            return
        }
        if (now - firstLiveElapsedMs < SETTLE_MS) return

        ready = true
        switchOn = SwitchOn(System.currentTimeMillis(), t)
        DiagLogLite.i("fresh data confirmed ${(now - sessionStartElapsedMs) / 1000}s into session " +
            "(soc=${"%.1f".format(t.soc)} panel=${t.socPanel} odo=${"%.1f".format(t.odometer)})")
    }

    /**
     * DiLink 5, parked: the bodywork power level above 0 (the car reports it is switched on; it is
     * polled every tick, so it is live while the app runs), or — where that isn't readable — live
     * events still arriving. A level of 0 (switched off) always means off.
     */
    private fun di5OnWhileParked(t: VehicleTelemetry, lastSdkEventElapsedMs: Long, now: Long): Boolean {
        if (!DiLink5Platform.isDiLink5) return false
        val level = t.bodyworkPowerLevel
        if (level != null) return level > 0
        return lastSdkEventElapsedMs in 1..now && now - lastSdkEventElapsedMs < DI5_AWAKE_EVENT_MS
    }

    private object DiagLogLite {
        fun i(msg: String) = android.util.Log.i("CarSession", msg)
    }
}
