package com.aaronzandman.linktest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Debug builds only: runs the test against a pretend adapter and van, to check the screens without a van. */
class DemoReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val silent = i.getBooleanExtra("silent", false)
        val w = Way("classic", "Demo adapter, regular Bluetooth") { DemoAdapter(silent) }
        Job.testWays(c, listOf(w), mapOf(w to Dongle("00:11:22:33:44:55", "Demo adapter", le = false, classic = true)), 312.0)
    }
}

private class DemoAdapter(private val silent: Boolean) : TextLink() {
    private var out = ""; private var proto = "0"; private var head = "7DF"; private var h1 = false
    override fun close() {}
    override fun take(ms: Long): String { if (out.isEmpty()) { if (ms > 0) Thread.sleep(minOf(ms, 5L)); return "" }; val s = out; out = ""; return s }
    override fun put(text: String) {
        val c = text.trim(); if (c.isEmpty()) return
        Thread.sleep(8)
        out = answer(c) + "\r\r>"
    }
    private fun answer(c: String): String = when {
        c == "ATZ" -> { h1 = false; "ELM327 v2.2" }
        c == "ATI" -> "ELM327 v2.2"
        c == "STI" -> "STN1151 v4.3.2"
        c == "ATRV" -> if (silent) "12.3V" else "14.1V"
        c.startsWith("ATH") -> { h1 = c == "ATH1"; "OK" }
        c.startsWith("ATSP") -> { proto = c.drop(4); "OK" }
        c.startsWith("ATSH") -> { head = c.drop(4); "OK" }
        c.startsWith("AT") -> "OK"
        proto == "8" || proto == "9" -> "CAN ERROR"
        silent || proto != "6" -> "NO DATA"
        else -> when ("$head $c") {
            "7E0 22DD01" -> r("7E8", "62DD010001F6"); "760 22DD01" -> r("768", "62DD010001F6")
            "7E0 22F4A6", "7DF 22F4A6" -> r("7E8", "62F4A60000139D")
            "7DF 22F400" -> r("7E8", "62F400BFBEA893"); "7E0 3E00" -> r("7E8", "7E00"); "7E0 22F40C" -> r("7E8", "62F40C0AF0")
            "730 22DD01" -> r("738", "7F2231")
            else -> "NO DATA"
        }
    }
    private fun r(id: String, body: String) = if (h1) id + "%02X".format(body.length / 2) + body else body
}
