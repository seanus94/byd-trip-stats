package com.byd.tripstats.connections

import android.content.Context
import android.net.Uri
import com.byd.tripstats.data.config.CarConfig
import com.byd.tripstats.data.model.VehicleTelemetry
import com.byd.tripstats.data.preferences.PreferencesManager
import com.byd.tripstats.data.preferences.SocSource
import com.byd.tripstats.sdk.DiLink5Platform
import com.byd.tripstats.util.Geoid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class AbrpConnectionManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = PreferencesManager(appContext)
    private val inFlight = AtomicBoolean(false)
    @Volatile private var lastUploadAtMs: Long = 0L

    companion object {
        private const val TAG = "AbrpConnectionManager"
        /** How long the SoC must hold steady after the first live reading before uploads start. */
        private const val SETTLE_MS = 10_000L
        /** SoC movement allowed during the settle wait (fast DC charging moves ~0.5% in 10 s). */
        private const val SETTLE_SOC_TOLERANCE = 1.0
        /** DiLink 5: live events within this long mean the head unit, and so the car, is on. */
        private const val DI5_AWAKE_EVENT_MS = 60_000L
        /** Start anyway this long into a session if no live event from the car has arrived. */
        private const val NO_EVENT_FALLBACK_MS = 45_000L

        /**
         * The state of charge to send in ABRP's `soc` field: the reading chosen under Settings →
         * Preferences → Battery (Panel by default), as the dashboard, trip history and Telegram
         * summaries already show it.
         *
         * This used to be the BMS reading regardless, so ABRP sat a few points below the car's own
         * display — 2–3 points on a Sealion 7 at 80–90% (issue #24). ABRP's telemetry API asks
         * for "what's displayed on the dashboard of the vehicle", which is the Panel figure. A car
         * that reports no Panel figure (0) falls back to the BMS one rather than sending 0%.
         */
        internal fun socForAbrp(source: SocSource, socPanel: Int, socBms: Double): Double =
            if (source == SocSource.PANEL && socPanel > 0) socPanel.toDouble() else socBms
    }

    init { CalculatedRangeHolder.init(appContext) }

    // ── Start-of-session gate ────────────────────────────────────────────────
    // At start-up the app shows the last saved snapshot for a fast start, so the first readings
    // can be the previous drive's SoC. Sending those makes ABRP see a sudden SoC drop once the
    // live value arrives, which it learns as consumption. So nothing is sent until the car has
    // delivered live data this session, the SoC has held steady, and a range has been
    // calculated from it.
    @Volatile private var sessionActive = false
    @Volatile private var sessionStartElapsedMs = 0L
    @Volatile private var firstLiveElapsedMs = 0L
    @Volatile private var settleSoc: Double? = null
    @Volatile private var ready = false

    private fun sessionReady(telemetry: VehicleTelemetry, carConfig: CarConfig?, lastSdkEventElapsedMs: Long): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val active = telemetry.isCarOn || telemetry.isCharging ||
            di5OnWhileParked(telemetry, lastSdkEventElapsedMs, now)
        if (!active) {
            if (sessionActive) Log.i(TAG, "Session ended — ABRP uploads paused until fresh data")
            sessionActive = false
            ready = false
            return false
        }
        if (!sessionActive) {
            sessionActive = true
            ready = false
            sessionStartElapsedMs = now
            firstLiveElapsedMs = 0L
            settleSoc = null
            lastUploadAtMs = 0L // first upload goes as soon as the data is fresh
        }
        if (ready) return true

        // 1. Live data from the car since this session began (not the restored snapshot). If the
        //    car's event feed never fires, the service's regular polling has replaced the
        //    snapshot well within NO_EVENT_FALLBACK_MS, so go on from there.
        if (lastSdkEventElapsedMs <= sessionStartElapsedMs &&
            now - sessionStartElapsedMs < NO_EVENT_FALLBACK_MS) return false
        // The SoC ABRP will be sent, and the BMS one the range uses, must both be live.
        val soc = socForAbrp(prefs.getCachedSocSource(), telemetry.socPanel, telemetry.soc)
        if (soc <= 0.0 || (telemetry.soc <= 0.0 && telemetry.socPanel <= 0)) return false
        if (firstLiveElapsedMs == 0L) {
            firstLiveElapsedMs = now
            settleSoc = soc
            return false
        }
        // 2. SoC steady for SETTLE_MS — a stale value being replaced restarts the wait.
        val held = settleSoc
        if (held == null || kotlin.math.abs(soc - held) > SETTLE_SOC_TOLERANCE) {
            firstLiveElapsedMs = now
            settleSoc = soc
            return false
        }
        if (now - firstLiveElapsedMs < SETTLE_MS) return false
        // 3. A range calculated from that SoC.
        if (CalculatedRangeHolder.calculatedRangeKm(telemetry, carConfig) == null) return false

        ready = true
        Log.i(TAG, "Fresh data confirmed ${(now - sessionStartElapsedMs) / 1000}s into session — ABRP uploads start")
        return true
    }

    /**
     * DiLink 5 reports no on/off state, and isCarOn there only turns true once the car moves or
     * draws power — so a parked, switched-on car read as off and ABRP got nothing until the drive
     * began. But BYD stops third-party apps within seconds of switch-off, so live events still
     * arriving mean the car is on. The bodywork power level reading 0 (switched off) overrides it
     * for those last seconds before the app is stopped.
     */
    private fun di5OnWhileParked(telemetry: VehicleTelemetry, lastSdkEventElapsedMs: Long, now: Long): Boolean =
        DiLink5Platform.isDiLink5 &&
            lastSdkEventElapsedMs in 1..now &&
            now - lastSdkEventElapsedMs < DI5_AWAKE_EVENT_MS &&
            telemetry.bodyworkPowerLevel != 0

    fun onTelemetry(
        telemetry: VehicleTelemetry,
        carConfig: CarConfig?,
        scope: CoroutineScope,
        lastSdkEventElapsedMs: Long = Long.MAX_VALUE,
    ) {
        val config = AbrpConnectionStore.load(appContext)
        if (!config.enabled || config.userToken.isBlank()) return
        if (!sessionReady(telemetry, carConfig, lastSdkEventElapsedMs)) return
        // Skip uploads while the car is turned off and not charging — ABRP only cares about
        // active driving/charging telemetry, and the foreground service stays alive 24/7
        // (keepServiceAliveWhenOff defaults to true), so without this gate the loop
        // would burn ~140 MB/day on idle uploads (a fresh TLS handshake per request
        // dominates the byte count) even when nothing about the car is changing.
        // (Off and not charging is already refused by sessionReady above, which also counts a
        // parked, switched-on DiLink-5 car as on.)
        val intervalMs = config.uploadIntervalSeconds.coerceIn(5, 120) * 1000L
        val now = System.currentTimeMillis()
        if (lastUploadAtMs > 0L && now - lastUploadAtMs < intervalMs) return
        if (!inFlight.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                val payload = buildPayload(telemetry, carConfig)
                val ok = upload(payload, config)
                val status = if (ok) "ABRP upload ok" else "ABRP upload failed"
                lastUploadAtMs = now
                AbrpConnectionStore.updateStatus(appContext, status, if (ok) now else 0L)
            } catch (e: Exception) {
                Log.w("AbrpConnectionManager", "upload error: ${e.message}")
            } finally {
                inFlight.set(false)
            }
        }
    }

    fun testUpload(
        telemetry: VehicleTelemetry,
        carConfig: CarConfig?
    ): Pair<Boolean, String> {
        val config = AbrpConnectionStore.load(appContext)
        if (!config.enabled || config.userToken.isBlank()) {
            return false to "ABRP is not configured"
        }
        val payload = buildPayload(telemetry, carConfig)
        val ok = upload(payload, config)
        val status = if (ok) "ABRP test upload ok" else "ABRP test upload failed"
        AbrpConnectionStore.updateStatus(appContext, status, if (ok) System.currentTimeMillis() else 0L)
        return ok to status
    }

    fun testUpload(
        telemetry: VehicleTelemetry,
        carConfig: CarConfig?,
        configOverride: AbrpConnectionConfig
    ): Pair<Boolean, String> {
        if (!configOverride.enabled || configOverride.userToken.isBlank()) {
            return false to "ABRP is not configured"
        }
        val payload = buildPayload(telemetry, carConfig)
        val ok = upload(payload, configOverride)
        val status = if (ok) "ABRP test upload ok" else "ABRP test upload failed"
        // save() writes only the settings; the result goes through updateStatus, as on every upload.
        AbrpConnectionStore.save(appContext, configOverride)
        AbrpConnectionStore.updateStatus(appContext, status, if (ok) System.currentTimeMillis() else 0L)
        return ok to status
    }

    private fun buildPayload(telemetry: VehicleTelemetry, carConfig: CarConfig?): JSONObject {
        val payload = JSONObject()
        val utcSeconds = System.currentTimeMillis() / 1000
        payload.put("utc", utcSeconds)
        payload.put("soc", socForAbrp(prefs.getCachedSocSource(), telemetry.socPanel, telemetry.soc))
        payload.put("power", when {
            telemetry.isCharging && telemetry.chargingPower > 0.0 -> -telemetry.chargingPower
            telemetry.enginePower != 0 -> telemetry.enginePower.toDouble()
            else -> 0.0
        })
        payload.put("speed", telemetry.locationGpsSpeed?.takeIf { it > 0.1 } ?: telemetry.speed)
        telemetry.locationLatitude.takeIf { it != 0.0 }?.let { payload.put("lat", it) }
        telemetry.locationLongitude.takeIf { it != 0.0 }?.let { payload.put("lon", it) }
        telemetry.locationAltitude.takeIf { it != 0.0 && it.isFinite() }?.let {
            payload.put("elevation", Geoid.aboveSeaLevel(it, telemetry.locationLatitude, telemetry.locationLongitude))
        }
        telemetry.locationOrientation?.takeIf { it.isFinite() }?.let { payload.put("heading", it) }
        telemetry.instrumentOutCarTemperature?.let { payload.put("ext_temp", it) }
        // HV pack voltage + signed current (positive = discharge, negative = regen/charge) — matches
        // ABRP's convention. Available on DiLink-5 via the collectdata events.
        telemetry.batteryTotalVoltage.takeIf { it > 0 }?.let { payload.put("voltage", it) }
        telemetry.batteryTotalCurrent?.let { payload.put("current", it) }
        payload.put("is_charging", if (telemetry.isCharging) 1 else 0)
        payload.put("is_parked", if (telemetry.gear == "P") 1 else 0)
        payload.put("odometer", telemetry.odometer)
        // Range: by default the app's own projection (SoC × capacity ÷ rolling consumption, as on
        // the dashboard's Range Projection chart). Falls back to the car's OEM estimate
        // (statisticElecDrivingRangeValue) when the setting is off or no fresh projection exists,
        // so ABRP never keeps showing a stale range from another source.
        val calculated = if (AbrpConnectionStore.load(appContext).sendCalculatedRange)
            CalculatedRangeHolder.calculatedRangeKm(telemetry, carConfig) else null
        val range = calculated ?: telemetry.electricDrivingRangeKm.takeIf { it > 0 }?.toDouble()
        range?.let { payload.put("est_battery_range", Math.round(it * 10.0) / 10.0) }
        telemetry.soh.takeIf { it > 0 }?.let { payload.put("soh", it) }
        val capacity = carConfig?.batteryKwh?.takeIf { it > 0.0 }
            ?: run {
                // Always the BMS SoC here, whatever `soc` above sends: the remaining kWh is a BMS
                // figure too, and dividing it by the dashboard percentage would skew the result.
                val soc = telemetry.soc.takeIf { it > 0.0 } ?: 0.0
                val remain = telemetry.batteryRemainPowerEV?.takeIf { it > 0.0 } ?: 0.0
                if (soc > 0.0 && remain > 0.0) remain / (soc / 100.0) else null
            }
        capacity?.let { payload.put("capacity", it) }
        return payload
    }

    private fun upload(payload: JSONObject, config: AbrpConnectionConfig): Boolean {
        val url = Uri.parse("https://api.iternio.com/1/tlm/send").buildUpon()
            .appendQueryParameter("token", config.userToken.trim())
            .appendQueryParameter("api_key", config.apiKey.trim().ifBlank { AbrpConnectionStore.DEFAULT_PUBLIC_API_KEY })
            .build().toString()
        val body = "tlm=" + URLEncoder.encode(payload.toString(), "UTF-8")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        }
        // Note: we deliberately do NOT call conn.disconnect() on the success path.
        // HttpURLConnection's connection pool keeps the underlying TCP/TLS socket
        // alive for reuse once the response stream has been fully drained, which
        // is what we do below (~5–8 KB TLS handshake saved per request). disconnect()
        // forces the socket closed and disables that reuse. We only force-close on
        // exception paths where the connection is in an unknown state.
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.use { input ->
                BufferedReader(InputStreamReader(input)).use { reader -> reader.readText() }
            }
            responseCode in 200..299
        } catch (e: IOException) {
            Log.w("AbrpConnectionManager", "upload failed (network): ${e.message}")
            runCatching { conn.disconnect() }
            false
        }
    }
}