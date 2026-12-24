package com.aaronzandman.companion

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * When you leave home and reach your FIRST Publix of the day, Companion opens the Publix weekly timesheet so you can
 * clock in — once per day — and records it in the day's log (which goes out in your time email). On by default;
 * turn it off with the "Open time tracking at my first store" switch in Settings.
 */
object ClockIn {
    const val URL = Notify.CLOCK_IN_URL   // https://timetracking.publix.org/app/associateweeklytimesheets
    private const val EDGE = "com.microsoft.emmx"
    private fun dayKey(t: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t))

    fun enabled(c: Context) = Store.get(c, "autoClockIn", "1") == "1"
    fun clockedInToday(c: Context, now: Long = System.currentTimeMillis()): Boolean =
        try { JSONObject(Store.get(c, "clockIns", "{}")).has(dayKey(now)) } catch (_: Exception) { false }

    /** Called when the first store of the day is reached. Opens time tracking once and logs it. */
    fun onFirstStore(c: Context, store: String, arrival: Long) {
        if (!enabled(c) || clockedInToday(c, arrival)) return
        val key = dayKey(arrival)
        val log = try { JSONObject(Store.get(c, "clockIns", "{}")) } catch (_: Exception) { JSONObject() }
        if (log.has(key)) return
        val city = Stores.byNum(c, store)?.city ?: ""
        log.put(key, JSONObject().put("t", arrival).put("store", store).put("city", city))
        // Keep it small: drop all but the 60 most recent days.
        val keys = log.keys().asSequence().toList().sortedDescending()
        if (keys.size > 60) keys.drop(60).forEach { log.remove(it) }
        Store.put(c, "clockIns", log.toString())
        DiagLog.w(c, "CLOCK", "auto clock-in opened at first store #$store ${city}".trim())
        openTimesheet(c)
    }

    /** Opens the weekly timesheet in Edge when installed, else the default browser. */
    fun openTimesheet(c: Context) {
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (c.packageManager.getLaunchIntentForPackage(EDGE) != null) i.setPackage(EDGE)
            c.startActivity(i)
        } catch (_: Exception) {
            try { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        }
    }
}
