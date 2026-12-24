package com.aaronzandman.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Vehicle profiles: how Companion reads THIS van's odometer, saved as plain data so a user can tune it to
 * their vehicle without a new app build. Each profile has a main and a backup read method; a method is just
 * setup commands + a request + how to read the reply. Profiles import/export as text and accept the
 * "Recipe for Companion" JSON that the Van Link test produces. Several may exist; one is active.
 */

/** One way to read the odometer: send [setup] once, then [request]; the reply's bytes [startByte..+[byteCount]) / [perKm] = km. */
class ReadMethod(
    val setup: List<String>,
    val request: String,
    val reply: String,        // expected reply prefix, e.g. 62F4A6 (informational; parsing goes by the request)
    val startByte: Int,
    val byteCount: Int,
    val perKm: Int            // 1 = whole km, 10 = tenths of a km
) {
    val wide get() = setup.any { val u = it.uppercase(); u.startsWith("ATSP7") || u.startsWith("ATSP9") }

    /** Odometer in km from a raw adapter reply, or null if the value is missing/garbage. */
    fun km(raw: String): Double? {
        val r = Wire.read(request, raw, wide)
        if (r.kind != Kind.ANSWER) return null
        val data = r.data
        val slice = data.drop(startByte * 2).take(byteCount * 2)
        if (slice.length < byteCount * 2) return null
        val v = slice.toLongOrNull(16) ?: return null
        if (v == 0L || v == (1L shl (byteCount * 8)) - 1) return null   // all-zero or all-FF = no value
        val km = v.toDouble() / perKm
        return if (km in 0.0..2_000_000.0) km else null
    }

    fun toJson(): JSONObject = JSONObject()
        .put("setup", JSONArray(setup)).put("request", request).put("reply", reply)
        .put("startByte", startByte).put("byteCount", byteCount).put("perKm", perKm)

    /** A short human label, e.g. "22F4A6 @7E0 · 4 bytes ÷10". */
    fun label(): String {
        val head = setup.firstOrNull { it.uppercase().startsWith("ATSH") }?.drop(4) ?: "default"
        return "$request @$head · $byteCount byte${if (byteCount == 1) "" else "s"} ${if (perKm == 1) "km" else "÷$perKm"}"
    }

    companion object {
        fun from(o: JSONObject?): ReadMethod? {
            o ?: return null
            val setup = o.optJSONArray("setup")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: return null
            val req = o.optString("request").ifEmpty { return null }
            return ReadMethod(setup, req, o.optString("reply"),
                o.optInt("startByte", 0), o.optInt("byteCount", if (req.startsWith("22F4A6")) 4 else 3), o.optInt("perKm", if (req.contains("DD01")) 1 else 10))
        }
    }
}

class Profile(
    val id: String,
    var name: String,
    var linkType: String,          // adapter "way" id: classic, classic-secure, le (or "" = any)
    var main: ReadMethod?,
    var backup: ReadMethod?,
    var offsetMi: Double,          // added to every reading
    var minReadSec: Int,           // don't read more often than this
    var verifiedAt: Long,          // 0 = not yet confirmed against the dashboard
    var detectedMain: ReadMethod?, // what the test detected, kept for "Reset to detected"
    var detectedBackup: ReadMethod?
) {
    val verified get() = verifiedAt > 0L
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("linkType", linkType)
        .put("main", main?.toJson()).put("backup", backup?.toJson())
        .put("offsetMi", offsetMi).put("minReadSec", minReadSec).put("verifiedAt", verifiedAt)
        .put("detectedMain", detectedMain?.toJson()).put("detectedBackup", detectedBackup?.toJson())

    companion object {
        fun from(o: JSONObject): Profile = Profile(
            o.optString("id", System.currentTimeMillis().toString()), o.optString("name", "My vehicle"),
            o.optString("linkType", ""), ReadMethod.from(o.optJSONObject("main")), ReadMethod.from(o.optJSONObject("backup")),
            o.optDouble("offsetMi", 0.0), o.optInt("minReadSec", 20), o.optLong("verifiedAt", 0L),
            ReadMethod.from(o.optJSONObject("detectedMain")), ReadMethod.from(o.optJSONObject("detectedBackup")))
    }
}

object Profiles {
    fun all(c: Context): MutableList<Profile> {
        val out = ArrayList<Profile>()
        try { val a = JSONArray(Store.get(c, "vehicleProfiles", "[]")); for (i in 0 until a.length()) out.add(Profile.from(a.getJSONObject(i))) } catch (_: Exception) {}
        return out
    }
    fun saveAll(c: Context, list: List<Profile>) = Store.put(c, "vehicleProfiles", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())
    fun activeId(c: Context): String = Store.get(c, "activeProfile", "")
    fun active(c: Context): Profile? = all(c).firstOrNull { it.id == activeId(c) } ?: all(c).firstOrNull()
    fun setActive(c: Context, id: String) = Store.put(c, "activeProfile", id)

    fun upsert(c: Context, p: Profile) {
        val list = all(c); val i = list.indexOfFirst { it.id == p.id }
        if (i >= 0) list[i] = p else list.add(p)
        saveAll(c, list); if (activeId(c).isEmpty()) setActive(c, p.id)
    }
    fun delete(c: Context, id: String) {
        val list = all(c).filter { it.id != id }; saveAll(c, list)
        if (activeId(c) == id) setActive(c, list.firstOrNull()?.id ?: "")
    }

    /** Builds (or updates) a profile from the Van Link "Recipe for Companion" JSON. */
    fun fromRecipe(json: String, name: String, existingId: String? = null): Profile? {
        val o = try { JSONObject(json) } catch (_: Exception) { return null }
        val main = ReadMethod.from(o.optJSONObject("best")) ?: return null
        val backup = ReadMethod.from(o.optJSONObject("backup"))
        return Profile(existingId ?: System.currentTimeMillis().toString(), name, o.optString("link", ""),
            main, backup, 0.0, 20, 0L, main, backup)
    }

    fun exportText(p: Profile): String = JSONObject().put("companionVehicleProfile", 1).put("profile", p.toJson()).toString()
    fun importText(text: String): Profile? {
        val t = text.trim()
        return try {
            val o = JSONObject(t)
            when {
                o.has("profile") -> Profile.from(o.getJSONObject("profile"))
                o.has("best") -> fromRecipe(t, "Imported vehicle")   // a raw recipe
                o.has("main") || o.has("name") -> Profile.from(o)
                else -> null
            }?.also { it.verifiedAt = 0L }   // imported = must be re-confirmed against the dashboard
        } catch (_: Exception) { null }
    }
}

/**
 * The ONE place that decides whether a custom or imported method is safe to send. Read-only: a request may
 * only use services 01, 09 or 22, and setup lines are limited to the harmless ELM config commands. Called
 * right before sending anything that came from a profile the user edited or imported.
 */
object Safe {
    private val SERVICES = setOf("01", "09", "22")
    // Allowed AT setup lines (checked case-insensitively, whitespace removed).
    private val AT = listOf(
        Regex("^ATE[01]$"), Regex("^ATL[01]$"), Regex("^ATS[01]$"), Regex("^ATH[01]$"),
        Regex("^ATSP[6-9]$"), Regex("^ATSH[0-9A-F]{3,8}$"), Regex("^ATCRA[0-9A-F]{3,8}$"),
        Regex("^ATAR$"), Regex("^ATAT[0-2]$"), Regex("^ATST[0-9A-F]{1,2}$")
    )

    /** Null if everything is allowed, otherwise the reason it isn't. */
    fun check(setup: List<String>, request: String): String? {
        for (line in setup) {
            val c = line.uppercase().filter { !it.isWhitespace() }
            if (c.isEmpty()) continue
            if (AT.none { it.matches(c) }) return "Setup line \u201C$line\u201D isn't on the allowed list."
        }
        val r = request.uppercase().filter { !it.isWhitespace() }
        if (r.any { it !in "0123456789ABCDEF" } || r.length % 2 != 0 || r.length < 2) return "The request must be hex."
        if (r.take(2) !in SERVICES) return "Service ${r.take(2)} isn't a read. Only 01, 09 and 22 are allowed."
        if (r.length > 14) return "The request is too long."
        // Never read 22DD01 while aimed at 720: on Transits that header's DD01 is trip distance, not the odometer.
        if (r == "22DD01" && setup.any { it.uppercase().filter { ch -> !ch.isWhitespace() } == "ATSH720" }) return "22DD01 at 720 is trip distance on Transits, not the odometer."
        return null
    }
}
