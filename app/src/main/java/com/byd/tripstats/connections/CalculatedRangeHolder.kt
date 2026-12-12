package com.byd.tripstats.connections

import android.content.Context

/**
 * The consumption rate (Wh/km) the dashboard's range projection is using, shared with the ABRP
 * uploader so it can send a range calculated from the car's *current* SoC:
 *
 *     range = usable kWh × SoC ÷ rate
 *
 * which is how DashboardViewModel.projectRange turns energy into km. The rate is kept on disk, so
 * the uploader can calculate the range right after start-up without waiting for the dashboard;
 * it is never a range from an earlier drive.
 */
object CalculatedRangeHolder {
    private const val PREFS = "abrp_calculated_range"
    private const val KEY_RATE = "wh_per_km"

    @Volatile private var whPerKm: Double? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        if (whPerKm == null) p.getFloat(KEY_RATE, -1f).takeIf { it > 0f }?.let { whPerKm = it.toDouble() }
    }

    /** Called by the dashboard after each projection with the rate it used (null = no projection). */
    fun publishRate(rate: Double?) {
        if (rate == null || !rate.isFinite() || rate <= 0.0) return
        val changed = whPerKm?.let { kotlin.math.abs(it - rate) >= 0.5 } ?: true
        whPerKm = rate
        if (changed) prefs?.edit()?.putFloat(KEY_RATE, rate.toFloat())?.apply()
    }

    /** The newest rate from the dashboard, or the saved one; null if no projection has ever run. */
    fun rate(): Double? = whPerKm

    /**
     * The calculated range for this telemetry: the car's usable kWh × its current SoC ÷ the
     * dashboard's rate, or ÷ the car's rated consumption if no projection has ever run (as the
     * dashboard does before it has driving data — its "Baseline").
     */
    fun calculatedRangeKm(
        telemetry: com.byd.tripstats.data.model.VehicleTelemetry,
        car: com.byd.tripstats.data.config.CarConfig?,
    ): Double? {
        car ?: return null
        val usableKwh = if (car.isPhev) car.phevUsableBatteryKwh ?: car.batteryKwh else car.batteryKwh
        val soc = telemetry.soc.takeIf { it > 0 } ?: telemetry.socPanel.toDouble()
        val rate = rate() ?: car.referenceConsumptionKwhPer100km * 10.0
        return rangeKm(usableKwh, soc, rate)
    }

    /** Range in km for [socPct] of [usableKwh] at [rateWhPerKm]. */
    fun rangeKm(usableKwh: Double, socPct: Double, rateWhPerKm: Double): Double? {
        if (usableKwh <= 0.0 || socPct <= 0.0 || rateWhPerKm <= 0.0) return null
        return usableKwh * 1000.0 * (socPct / 100.0) / rateWhPerKm
    }
}
