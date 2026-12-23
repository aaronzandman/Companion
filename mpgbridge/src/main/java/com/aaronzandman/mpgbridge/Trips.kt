package com.aaronzandman.mpgbridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The day's trips handed over from Companion, in the exact shape Companion already builds for its own
 * MPG web filler:  { date:{y,m,d,today}, trips:[ {key,purpose,estStart,endOdo,miles,personal,label}, ... ] }
 *  - estStart : the starting odometer Companion expects (for a sanity check only; the Bridge never types Start).
 *  - endOdo   : the ending odometer when Companion measured it (adapter/Ford). null = use MPG's own Start + miles.
 *  - miles    : whole miles for the trip (used when endOdo is null, and for the skip-if-zero rule).
 * Persisted so a run survives app switches and the accessibility service can read it.
 */
object Trips {
    private const val PREFS = "mpgbridge"
    private const val KEY_PAYLOAD = "payload"
    private const val KEY_DONE = "done"

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun save(c: Context, json: String) {
        // Validate before storing so a bad handoff doesn't wedge a run.
        try { JSONObject(json) } catch (e: Exception) { return }
        prefs(c).edit().putString(KEY_PAYLOAD, json).apply()
    }

    fun payload(c: Context): JSONObject? =
        try { JSONObject(prefs(c).getString(KEY_PAYLOAD, "") ?: "") } catch (_: Exception) { null }

    fun date(c: Context): JSONObject = payload(c)?.optJSONObject("date") ?: JSONObject()
    /** A trip's own date (CSV rows can each have one), else the payload's day. */
    fun dateOf(c: Context, t: JSONObject): JSONObject = t.optJSONObject("date") ?: date(c)
    fun list(c: Context): JSONArray = payload(c)?.optJSONArray("trips") ?: JSONArray()

    fun count(c: Context): Int = list(c).length()

    fun summary(c: Context): String {
        val d = date(c); val n = count(c)
        if (n == 0) return "No trips received yet. In Companion, open a day and tap \u201COpen in MPG Bridge.\u201D"
        val dateStr = if (d.has("m")) "${d.optInt("m")}/${d.optInt("d")}/${d.optInt("y")}" else "a day"
        val doneN = (0 until n).count { isDone(c, list(c).getJSONObject(it).optString("key")) }
        return "$n trip${if (n == 1) "" else "s"} for $dateStr" + if (doneN > 0) " \u00B7 $doneN already logged" else ""
    }

    // ---- editing the working copy (from the preview screen) ----
    fun tripAt(c: Context, i: Int): JSONObject? = list(c).let { if (i in 0 until it.length()) it.getJSONObject(i) else null }
    fun updateTrip(c: Context, i: Int, mut: (JSONObject) -> Unit) {
        val p = payload(c) ?: return
        val arr = p.optJSONArray("trips") ?: return
        if (i !in 0 until arr.length()) return
        mut(arr.getJSONObject(i))
        prefs(c).edit().putString(KEY_PAYLOAD, p.toString()).apply()
    }
    /** The end odometer shown in the preview: explicit endOdo, else Companion's expected start + miles. */
    fun previewEnd(t: JSONObject): Int? = when {
        !t.isNull("endOdo") -> t.optInt("endOdo")
        t.has("estStart") -> t.optInt("estStart") + t.optInt("miles", 0)
        else -> null
    }

    // ---- per-trip "logged" marks (same idea as Companion's mpgDone), 60-day cleanup ----
    private fun doneObj(c: Context) = try { JSONObject(prefs(c).getString(KEY_DONE, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
    fun isDone(c: Context, key: String) = key.isNotEmpty() && doneObj(c).has(key)
    fun markDone(c: Context, key: String) {
        if (key.isEmpty()) return
        val o = doneObj(c); o.put(key, System.currentTimeMillis())
        val cut = System.currentTimeMillis() - 60L * 86_400_000L
        o.keys().asSequence().toList().forEach { if (o.optLong(it) < cut) o.remove(it) }
        prefs(c).edit().putString(KEY_DONE, o.toString()).apply()
    }
    fun undoDone(c: Context, key: String) {   // "resend this day again"
        if (key.isEmpty()) return
        val o = doneObj(c); o.remove(key); prefs(c).edit().putString(KEY_DONE, o.toString()).apply()
    }
    fun clearDone(c: Context) = prefs(c).edit().remove(KEY_DONE).apply()

    // ---- settings ----
    // Default to the known Publix MPG app; the user can still re-pick in settings.
    const val DEFAULT_MPG = "com.publix.mileagetracking"
    fun targetPkg(c: Context): String = prefs(c).getString("targetPkg", DEFAULT_MPG) ?: DEFAULT_MPG
    fun setTargetPkg(c: Context, p: String) = prefs(c).edit().putString("targetPkg", p).apply()
    fun autoSave(c: Context): Boolean = prefs(c).getBoolean("autoSave", false)
    fun setAutoSave(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoSave", v).apply()
}
