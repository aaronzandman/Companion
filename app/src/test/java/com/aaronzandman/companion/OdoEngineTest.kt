package com.aaronzandman.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs the odometer engine against a SIMULATED adapter and van, with no device. Covers the Dec-24 proven
 * replies, echo + spaces, NO DATA, a negative response (7F 01 11), an adapter reboot mid-read, a Bluetooth
 * drop, and a 2020 Transit that only answers 01A6.
 */
class OdoEngineTest {

    /** A pretend ELM327 + van, like the app's Demo adapter but driven by a scenario. */
    private class FakeAdapter(
        private val mode: String,
        private val echo: Boolean = false,       // ATE0 ignored: the command is echoed back (+ spaces)
        private val dropAfter: Int = -1          // throw once after this many sends, to fake a Bluetooth drop
    ) : TextLink() {
        private var out = ""; private var proto = "0"; private var head = "7DF"; private var h1 = false; private var sends = 0
        override fun close() {}
        override fun clock() = System.currentTimeMillis()
        override fun take(ms: Long): String { val s = out; out = ""; return s }
        override fun put(text: String) {
            val c = text.trim().uppercase().filter { !it.isWhitespace() }
            if (c.isEmpty()) return
            sends++
            if (dropAfter in 0 until sends && sends == dropAfter + 1) throw java.io.IOException("bluetooth dropped")
            val body = answer(c)
            val pre = if (echo && !c.startsWith("AT")) c + "\r" else ""
            out = pre + body + "\r\r>"
        }
        private fun answer(c: String): String = when {
            c == "ATZ" -> { h1 = false; "ELM327 v2.2" }
            c == "ATI" -> "ELM327 v2.2"
            c == "STI" -> "STN1151 v4.3.2"
            c == "STDI" -> "OBDLink"
            c == "ATRV" -> "14.1V"
            c == "ATDPN" -> proto
            c.startsWith("ATH") -> { h1 = c == "ATH1"; "OK" }
            c.startsWith("ATSP") -> { proto = c.drop(4); "OK" }
            c.startsWith("ATSH") -> { head = c.drop(4); "OK" }
            c.startsWith("AT") -> "OK"
            proto == "8" || proto == "9" -> "CANERROR"
            proto != "6" -> "NODATA"
            else -> reply("$head $c")
        }
        /** The van's answers at 500 kbps. */
        private fun reply(hc: String): String = when (mode) {
            "real" -> when (hc) {
                "7E0 22F4A6", "7DF 22F4A6" -> r("7E8", "62F4A6000130F0")   // 4 bytes, tenths km → 7806.4 km = 4850.7 mi
                "7E0 22DD01" -> r("7E8", "62DD01001E7E"); "760 22DD01" -> r("768", "62DD01001E7E")  // 3 bytes, km → 7806
                "7DF 22F400" -> r("7E8", "62F400BFBEA893"); "7E0 3E00" -> r("7E8", "7E00"); "7E0 22F40C" -> r("7E8", "62F40C0AF0")
                else -> "NODATA"
            }
            "a6only" -> when (hc) {   // a 2020 Transit: only the old PID A6 answers
                "7E0 01A6", "7DF 01A6" -> r("7E8", "41A6000130F0")
                else -> "NODATA"
            }
            else -> "NODATA"           // "silent": right speed, nobody answers
        }
        private fun r(id: String, b: String) = if (h1) id + "%02X".format(b.length / 2) + b else b
    }

    private fun way(mode: String, echo: Boolean = false, dropAfter: Int = -1) =
        Way("classic", "Fake adapter") { FakeAdapter(mode, echo, dropAfter) }

    private fun tester(mode: String, dash: Double?, echo: Boolean = false, dropAfter: Int = -1) =
        Tester(listOf(way(mode, echo, dropAfter)), dash, {}, { _, _, _ -> }, { false }, System::currentTimeMillis, { })

    // ---------- parsing / scaling ----------
    @Test fun readMethod_scales_the_proven_van() {
        val main = ReadMethod(listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP6", "ATSH7E0", "ATCRA7E8"), "22F4A6", "62F4A6", 0, 4, 10)
        assertEquals(7806.4, main.km("62F4A6000130F0")!!, 0.01)
        assertEquals(4850.7, main.km("62F4A6000130F0")!! / MI, 0.1)
        val backup = ReadMethod(listOf("ATSH760", "ATCRA768"), "22DD01", "62DD01", 0, 3, 1)
        assertEquals(7806.0, backup.km("62DD01001E7E")!!, 0.01)
    }
    @Test fun readMethod_rejects_zero_and_ff() {
        val m = ReadMethod(listOf(), "22F4A6", "62F4A6", 0, 4, 10)
        assertNull(m.km("62F4A600000000"))      // all zero
        assertNull(m.km("62F4A6FFFFFFFF"))      // all FF
        assertNull(m.km("NO DATA"))
    }
    @Test fun readMethod_handles_headers_on_frame() {
        val m = ReadMethod(listOf(), "22F4A6", "62F4A6", 0, 4, 10)
        assertEquals(7806.4, m.km("7E80762F4A6000130F0")!!, 0.01)   // ISO-TP single frame with 7E8 header
    }
    @Test fun wire_handles_echo_and_spaces() {
        val r = Wire.read("22F4A6", "22F4A6\r62 F4 A6 00 01 30 EC", false)
        assertEquals(Kind.ANSWER, r.kind); assertEquals("000130EC", r.data)
    }
    @Test fun wire_no_data_is_silent() { assertEquals(Kind.SILENT, Wire.read("22F4A6", "NO DATA", false).kind) }
    @Test fun wire_negative_response_is_refused() {
        val r = Wire.read("01A6", "7F0111", false)
        assertEquals(Kind.REFUSED, r.kind); assertEquals("11", r.nrc)
    }
    @Test fun wire_sees_adapter_reboot_as_not_an_answer() {
        assertTrue(Wire.read("22F4A6", "ELM327 v2.2", false).kind != Kind.ANSWER)
    }

    // ---------- safety (services 01/09/22, AT allow-list, 22DD01@720) ----------
    @Test fun safe_allows_reads_blocks_everything_else() {
        val setup = listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP6", "ATSH7E0", "ATCRA7E8")
        assertNull(Safe.check(setup, "22F4A6"))
        assertNull(Safe.check(setup, "01A6"))
        assertNull(Safe.check(setup, "0902"))
        assertNotNull(Safe.check(setup, "2EF4A6"))              // write service
        assertNotNull(Safe.check(setup, "31010203"))           // routine control
        assertNotNull(Safe.check(listOf("ATMA"), "22F4A6"))    // monitor-all not allowed
        assertNotNull(Safe.check(listOf("ATSP5"), "22F4A6"))   // non-CAN protocol not allowed
        assertNotNull(Safe.check(listOf("ATSH720"), "22DD01")) // DD01 at 720 is trip distance, blocked
        assertNull(Safe.check(listOf("ATSH7E0"), "22DD01"))    // DD01 elsewhere is fine
    }

    // ---------- end to end ----------
    @Test fun tester_finds_the_proven_method() {
        val o = tester("real", 4850.0).run()
        assertEquals(Verdict.WORKS, o.verdict)
        assertNotNull(o.best)
        assertEquals(4850.7, o.best!!.miles!!, 1.0)
    }
    @Test fun tester_recipe_is_importable_as_a_profile() {
        val t = tester("real", 4850.0); val o = t.run()
        val p = Profiles.fromRecipe(t.recipe(o), "Test van")
        assertNotNull(p); assertNotNull(p!!.main)
        assertEquals("22F4A6", p.main!!.request)
    }
    @Test fun tester_2020_transit_only_a6() {
        val o = tester("a6only", 4850.0).run()
        assertEquals(Verdict.WORKS, o.verdict)
        assertTrue(o.best!!.m.request == "01A6")
    }
    @Test fun tester_silent_van_does_not_claim_success() {
        val o = tester("silent", null).run()
        assertTrue(o.verdict != Verdict.WORKS)
    }
    @Test fun tester_survives_a_bluetooth_drop() {
        val o = tester("real", 4850.0, dropAfter = 30).run()   // drop mid-test; it should reconnect and finish
        assertTrue(o.verdict == Verdict.WORKS || o.verdict == Verdict.DROPPED)
    }

    // ---------- drive check ----------
    @Test fun drivecheck_counts_backwards_and_misses() {
        val replies = ArrayDeque(listOf("62F4A6000130F0", "ELM327 v2.2", "62F4A6000130E0"))  // good, reboot, backwards
        val m = Method("t", "test", "engine", "7E0", "7E8", "22F4A6", 4, 10)
        var ticks = 0
        val link = object : Link {
            override fun send(cmd: String, timeoutMs: Long) = if (cmd == m.request) (replies.removeFirstOrNull() ?: "NO DATA") else "OK"
            override fun listen(cmd: String, ms: Long) = ""
            override fun close() {}
        }
        val dc = DriveCheck(Way("c", "c") { link }, listOf("ATSP6"), m, {}, { ticks++ >= 3 }, System::currentTimeMillis, {}, 0L)
        dc.run { }
        assertTrue(dc.good >= 1)
        assertTrue(dc.backwards >= 1)
    }
}
