package com.aaronzandman.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * The MPG Bridge app sends one of these each time it actually saves a trip in the native MPG app. Companion
 * marks that trip's key as logged (the same mpgDone store the web filler uses), so a day sent through the
 * Bridge stops showing as "not logged" — but only for trips that really went through, not just handed off.
 */
class MpgLoggedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val c = context ?: return
        val key = intent?.getStringExtra("key")?.takeIf { it.isNotEmpty() } ?: return
        val o = try { JSONObject(Store.get(c, "mpgDone", "{}")) } catch (_: Exception) { JSONObject() }
        o.put(key, System.currentTimeMillis())
        val cut = System.currentTimeMillis() - 60L * 86_400_000L
        o.keys().asSequence().toList().forEach { if (o.optLong(it) < cut) o.remove(it) }
        Store.put(c, "mpgDone", o.toString())
    }
}
