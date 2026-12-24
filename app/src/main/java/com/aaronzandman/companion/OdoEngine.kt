package com.aaronzandman.companion

import kotlin.math.abs
import kotlin.math.roundToLong

/*
 * The test itself. No Android calls in this file, so it can be run on a computer against a simulated
 * adapter and van. Everything it sends to the van is a READ (see Guard): it never writes a setting,
 * clears a code, unlocks a module or changes its session.
 */

/** One open connection to the OBD adapter. send() returns the text before the adapter's ">" prompt, or "" if it never came. */
interface Link {
    fun send(cmd: String, timeoutMs: Long = 4000): String
    /** Starts a listening command, collects for [ms], then stops it. */
    fun listen(cmd: String, ms: Long): String
    fun close()
}

/** The "send a line, collect until the prompt" conversation every ELM-type adapter uses. Subclasses only move text. */
abstract class TextLink : Link {
    protected abstract fun put(text: String)
    /** Text that has arrived, waiting up to [ms] for some; "" if none. Throws if the connection is gone. */
    protected abstract fun take(ms: Long): String
    protected open fun clock() = System.currentTimeMillis()

    private fun collect(sb: StringBuilder, ms: Long): Boolean {
        val end = clock() + ms
        while (true) {
            val left = end - clock(); if (left <= 0) return false
            val s = take(minOf(left, 200L)); if (s.isEmpty()) continue
            val i = s.indexOf('>')
            if (i >= 0) { sb.append(s, 0, i); return true }
            sb.append(s)
        }
    }

    /** A space interrupts whatever the adapter is still doing, so the next command starts clean. */
    private fun settle() { put(" "); collect(StringBuilder(), 800) }

    override fun send(cmd: String, timeoutMs: Long): String {
        while (take(0).isNotEmpty()) { /* drop anything left over */ }
        put(cmd + "\r")
        val sb = StringBuilder()
        if (!collect(sb, timeoutMs)) settle()
        return sb.toString()
    }

    override fun listen(cmd: String, ms: Long): String {
        while (take(0).isNotEmpty()) { /* drop anything left over */ }
        put(cmd + "\r")
        val sb = StringBuilder()
        if (!collect(sb, ms)) { put(" "); collect(sb, 1500) }
        return sb.toString()
    }
}

/** A way for the phone to reach the adapter (regular Bluetooth, Bluetooth LE...). */
class Way(val id: String, val label: String, val open: () -> Link)

class Stopped : Exception("Stopped by you")

enum class Kind(val words: String) {
    ANSWER("answered"),
    REFUSED("answered, but refused this request"),
    SILENT("no answer (the speed is right, nobody replied)"),
    BUS_ERROR("signal error (wrong speed, or a signal this adapter can't follow)"),
    NO_CONNECT("the adapter's auto-search found nothing"),
    BAD_CMD("the adapter doesn't know this command"),
    GARBLED("a reply that couldn't be read"),
    DEAD("the adapter itself didn't respond")
}

class Reply(val kind: Kind, val raw: String, val ms: Long, val from: String = "", val data: String = "", val nrc: String = "") {
    val spoke get() = kind == Kind.ANSWER || kind == Kind.REFUSED
}

/** Only reads may be sent to the van. */
object Guard {
    private val READ = setOf("01", "02", "03", "06", "07", "09", "0A", "19", "22", "3E")
    private val ST_OK = listOf("STI", "STDI", "STP", "STM", "STCAF", "STCSEGR", "STVR")

    /** Null if the command is allowed, otherwise the reason it isn't. */
    fun why(cmd: String): String? {
        val c = cmd.uppercase().filter { !it.isWhitespace() }
        if (c.isEmpty()) return "Type a command first."
        if (c.startsWith("AT")) return when {
            c.startsWith("ATPP") -> "That changes the adapter's permanent settings, so it's blocked."
            c.startsWith("ATCAF0") -> "That turns off message framing, which this app needs to check that only reads are sent."
            c.startsWith("AT@3") || c.startsWith("ATSD") -> "That writes to the adapter's memory, so it's blocked."
            else -> null
        }
        if (c.startsWith("ST")) return if (ST_OK.any { c.startsWith(it) }) null else "Only read-only ST commands are allowed here."
        if (c.any { it !in "0123456789ABCDEF" }) return "That isn't an AT command or a hex request."
        if (c.length % 2 != 0) return "Hex requests need an even number of digits."
        if (c.length > 14) return "That request is too long."
        return if (c.take(2) in READ) null else "Service ${c.take(2)} can change something in the van. This app only sends reads."
    }
}

object Wire {
    fun squash(s: String) = s.uppercase().filter { !it.isWhitespace() && it != '\u0000' }

    fun nrc(code: String) = when (code) {
        "10" -> "general refusal"; "11" -> "this type of request isn't supported"; "12" -> "sub-function not supported"
        "13" -> "wrong length"; "14" -> "reply too long"; "21" -> "busy, try again"; "22" -> "conditions not right (engine off?)"
        "31" -> "this item doesn't exist here"; "33" -> "locked, needs security access"; "78" -> "still working on it"
        "7E", "7F" -> "not available in this session"; else -> "code $code"
    }

    private class Msg(val id: String, val body: String)

    /** Splits "7E80662DD010001DA" style lines (headers on, spaces off) into whole messages per sender. */
    private fun messages(raw: String, wide: Boolean): List<Msg> {
        val out = ArrayList<Msg>()
        class Part(var want: Int, val sb: StringBuilder)
        val open = HashMap<String, Part>()
        for (l0 in raw.uppercase().split('\r', '\n')) {
            val l = l0.filter { !it.isWhitespace() && it != '\u0000' }
            if (l.isEmpty() || l.any { it !in "0123456789ABCDEF" }) continue
            val idLen = if (wide) 8 else 3
            if (l.length < idLen + 4 || (l.length - idLen) % 2 != 0) continue
            val id = l.take(idLen)
            if (wide) { if (!id.startsWith("18DA") && !id.startsWith("18DB")) continue } else if (!id.startsWith("7")) continue
            val d = l.drop(idLen)
            when (d[0]) {
                '0' -> { val n = d.substring(1, 2).toInt(16); if (n in 1..7 && d.length >= 2 + n * 2) out.add(Msg(id, d.substring(2, 2 + n * 2))) }
                '1' -> if (d.length >= 4) open[id] = Part(d.substring(1, 4).toInt(16), StringBuilder(d.drop(4)))
                '2' -> open[id]?.sb?.append(d.drop(2))
            }
            open[id]?.let { p -> if (p.sb.length >= p.want * 2) { out.add(Msg(id, p.sb.substring(0, p.want * 2))); open.remove(id) } }
        }
        return out
    }

    /** Works out what a raw reply to [req] means. [wide] = 29-bit addresses. */
    fun read(req: String, raw: String, wide: Boolean, ms: Long = 0): Reply {
        val r = squash(req)
        val okHead = "%02X".format(r.take(2).toInt(16) + 0x40) + r.drop(2)
        val badHead = "7F" + r.take(2)
        val flat = squash(raw)
        if (flat.isEmpty()) return Reply(Kind.DEAD, raw, ms)

        val msgs = messages(raw, wide)
        msgs.filter { it.body.startsWith(okHead) }.minByOrNull { if (it.id == "7E8" || it.id == "18DAF110") 0 else 1 }
            ?.let { return Reply(Kind.ANSWER, raw, ms, it.id, it.body.drop(okHead.length)) }
        msgs.filter { it.body.startsWith(badHead) && it.body.length >= 6 }.let { bad ->
            (bad.firstOrNull { it.body.substring(4, 6) != "78" } ?: bad.firstOrNull())
                ?.let { return Reply(Kind.REFUSED, raw, ms, it.id, nrc = it.body.substring(4, 6)) }
        }
        // Headers off (or an adapter that ignores ATH1): the reply starts with the data itself.
        for (l0 in raw.split('\r', '\n')) {
            val l = squash(l0).removePrefix("SEARCHING...")
            if (l.any { it !in "0123456789ABCDEF" }) continue
            if (l.startsWith(okHead)) return Reply(Kind.ANSWER, raw, ms, "", l.drop(okHead.length))
            if (l.startsWith(badHead) && l.length >= 6 && l.substring(4, 6) != "78") return Reply(Kind.REFUSED, raw, ms, "", nrc = l.substring(4, 6))
        }
        val k = when {
            "UNABLETOCONNECT" in flat -> Kind.NO_CONNECT
            "CANERROR" in flat || "BUSERROR" in flat || "FBERROR" in flat || "BUSBUSY" in flat || Regex("BUSINIT.*ERROR").containsMatchIn(flat) -> Kind.BUS_ERROR
            "NODATA" in flat -> Kind.SILENT
            "RXERROR" in flat || "DATAERROR" in flat || "BUFFERFULL" in flat -> Kind.GARBLED
            "LVRESET" in flat || "LPALERT" in flat || "ACTALERT" in flat || Regex("ERR[0-9]{2}").containsMatchIn(flat) -> Kind.DEAD
            flat == "?" || flat.endsWith("?") -> Kind.BAD_CMD
            else -> Kind.GARBLED
        }
        return Reply(k, raw, ms)
    }
}

/** One way of asking the van for its odometer. */
class Method(
    val id: String, val name: String, val module: String,
    val header: String, val filter: String,        // filter "" = accept any reply (broadcast)
    val request: String, val bytes: Int, val perKm: Int,   // perKm: 1 = whole km, 10 = tenths of a km
    val wide: Boolean = false
) {
    fun km(data: String): Double? {
        if (data.length < bytes * 2) return null
        val v = data.take(bytes * 2).toLongOrNull(16) ?: return null
        // All zeros or all ones means "no value", and nothing real is above 2 million km.
        if (v == 0L || v == (1L shl (bytes * 8)) - 1) return null
        val km = v.toDouble() / perKm
        return if (km > 2_000_000) null else km
    }

    companion object {
        /** 11-bit addresses. Scaling checked against recorded 2024-2027 Ford replies. */
        val NARROW = listOf(
            Method("PCM-DD01", "Ford odometer, engine computer", "engine", "7E0", "7E8", "22DD01", 3, 1),
            Method("PCM-F4A6", "New-standard odometer, engine computer", "engine", "7E0", "7E8", "22F4A6", 4, 10),
            Method("ABS-DD01", "Ford odometer, brake module", "brakes", "760", "768", "22DD01", 3, 1),
            Method("PSCM-DD01", "Ford odometer, steering module", "steering", "730", "738", "22DD01", 3, 1),
            Method("BCM-DD01", "Ford odometer, body module", "body", "726", "72E", "22DD01", 3, 1),
            Method("TCM-DD01", "Ford odometer, transmission", "transmission", "7E1", "7E9", "22DD01", 3, 1),
            Method("IPC-404C", "Dashboard odometer", "dashboard", "720", "728", "22404C", 3, 10),
            Method("IPC-6180", "Dashboard odometer (other code)", "dashboard", "720", "728", "226180", 3, 10),
            Method("PCM-A6", "Old-standard odometer, engine computer", "engine", "7E0", "7E8", "01A6", 4, 10),
            Method("ALL-F4A6", "New-standard odometer, broadcast", "engine", "7DF", "", "22F4A6", 4, 10),
            Method("ALL-A6", "Old-standard odometer, broadcast", "engine", "7DF", "", "01A6", 4, 10)
        )
        /** 29-bit addresses. */
        val WIDE = listOf(
            Method("PCM29-DD01", "Ford odometer, engine computer (29-bit)", "engine", "DA10F1", "18DAF110", "22DD01", 3, 1, true),
            Method("PCM29-F4A6", "New-standard odometer, engine computer (29-bit)", "engine", "DA10F1", "18DAF110", "22F4A6", 4, 10, true),
            Method("PCM29-A6", "Old-standard odometer, engine computer (29-bit)", "engine", "DA10F1", "18DAF110", "01A6", 4, 10, true),
            Method("ALL29-F4A6", "New-standard odometer, broadcast (29-bit)", "engine", "DB33F1", "", "22F4A6", 4, 10, true),
            Method("ALL29-A6", "Old-standard odometer, broadcast (29-bit)", "engine", "DB33F1", "", "01A6", 4, 10, true)
        )
    }
}

class Proto(val code: String, val label: String, val wide: Boolean)

val PROTOS = listOf(
    Proto("6", "CAN 500 kbps, 11-bit", false), Proto("7", "CAN 500 kbps, 29-bit", true),
    Proto("8", "CAN 250 kbps, 11-bit", false), Proto("9", "CAN 250 kbps, 29-bit", true)
)

const val MI = 1.609344

class WayResult(val way: Way, val ok: Boolean, val connectMs: Long, val pingMs: Long, val note: String)

class BusResult(val proto: Proto, val oldStyle: Reply, val newStyle: Reply?, val ping: Reply?) {
    private val all get() = listOfNotNull(oldStyle, newStyle, ping)
    val spoke get() = all.any { it.spoke }
    val silent get() = !spoke && all.any { it.kind == Kind.SILENT }
    val state get() = when { spoke -> "the van answered"; silent -> "right speed, but no answer"; else -> all.first().kind.words }
}

class MethodResult(val m: Method, val proto: Proto, val first: Reply, val km: Double?) {
    var tries = 0; var good = 0; var medMs = 0L; var lastKm = km
    var coldTries = 0; var coldGood = 0; var coldMs = 0L
    /** true = agrees with the dashboard (or with the other modules), false = doesn't, null = unknown. */
    var agrees: Boolean? = null
    val miles get() = lastKm?.let { it / MI }
    val steady get() = tries > 0 && good == tries
    val setup get() = listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP${proto.code}", "ATSH${m.header}") + if (m.filter.isEmpty()) emptyList() else listOf("ATCRA${m.filter}")
}

enum class Verdict { WORKS, WRONG_VALUE, UNRELIABLE, REFUSED, SILENT, NO_SIGNAL, NO_ADAPTER, DROPPED, STOPPED }

private class LinkLost(why: String) : Exception(why)

class Outcome(
    val verdict: Verdict, val title: String, val meaning: String, val next: List<String>,
    val best: MethodResult?, val backup: MethodResult?, val way: Way?
)

class Tester(
    private val ways: List<Way>,
    /** What the dashboard shows, in miles, if it was typed in. */
    private val dash: Double?,
    private val log: (String) -> Unit,
    private val step: (Int, String, String) -> Unit,   // step number, state (run/ok/warn/bad), note
    private val stopped: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    private val nap: (Long) -> Unit = { Thread.sleep(it) }
) {
    companion object {
        val STEPS = listOf("Connect to the adapter", "Check the adapter", "Find the van's network", "Ask for the odometer every known way", "Repeat the ones that worked", "Prove the winner from a cold start")
    }

    val wayResults = ArrayList<WayResult>(); val buses = ArrayList<BusResult>(); val methods = ArrayList<MethodResult>()
    var chip = ""; var firmware = ""; var volts: Double? = null; var rpm: Int? = null
    var trafficNote = ""; var reconnects = 0; var reconnectTries = 0
    /** Times Bluetooth dropped during the test (the test reconnects and carries on). */
    var drops = 0
    private var link: Link? = null
    private var way: Way? = null
    private val settings = LinkedHashMap<String, String>()   // what the adapter was told, so it can be told again after a drop
    private var deadInARow = 0

    private fun check() { if (stopped()) throw Stopped() }

    private fun remember(cmd: String) {
        if (cmd == "ATZ" || cmd == "ATD") { settings.clear(); return }
        val k = listOf("ATSP", "ATSH", "ATCRA", "ATAR", "ATCAF", "ATAT", "ATST", "ATE", "ATL", "ATS", "ATH").firstOrNull { cmd.startsWith(it) } ?: return
        if (k == "ATCRA" || k == "ATAR") { settings.remove("ATCRA"); settings.remove("ATAR") }
        settings.remove(k); settings[k] = cmd
    }

    /** Sends a command. If Bluetooth has dropped, reconnects, puts the adapter's settings back and sends it again. */
    private fun send(cmd: String, t: Long): String {
        while (true) {
            var why: String
            try {
                val r = link!!.send(cmd, t)
                deadInARow = if (r.isBlank()) deadInARow + 1 else 0
                if (deadInARow < 4) { remember(cmd); return r }
                why = "the adapter stopped responding"
            } catch (e: Stopped) { throw e } catch (e: Exception) { why = e.message ?: "connection lost" }
            revive(why)
        }
    }

    private fun revive(why: String) {
        val w = way ?: throw LinkLost(why)
        while (true) {
            check()
            if (++drops > 4) throw LinkLost(why)
            log("   !! Bluetooth dropped ($why). Reconnecting ($drops)"); deadInARow = 0
            try { link?.close() } catch (_: Exception) {}
            nap(2500)
            try {
                val l = w.open(); link = l
                l.send("ATZ", 4000); nap(300); settings.values.toList().forEach { l.send(it, 1500) }
                return
            } catch (e: Stopped) { throw e } catch (_: Exception) {}
        }
    }

    /** Sends one command and logs it with its timing. */
    private fun at(cmd: String, t: Long = 2000): String {
        check(); Guard.why(cmd)?.let { error("blocked: $it") }
        val t0 = now(); val r = send(cmd, t)
        log("   $cmd → ${r.trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }}  [${now() - t0} ms]")
        return r
    }

    private fun ask(req: String, wide: Boolean, t: Long = 5000): Reply {
        check(); Guard.why(req)?.let { error("blocked: $it") }
        val t0 = now(); val raw = send(req, t); val ms = now() - t0
        val r = Wire.read(req, raw, wide, ms)
        val extra = when (r.kind) { Kind.REFUSED -> ": ${Wire.nrc(r.nrc)}"; Kind.ANSWER -> if (r.from.isEmpty()) "" else " by ${r.from}"; else -> "" }
        log("   $req → ${raw.trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }}  [$ms ms]  ${r.kind.words}$extra")
        return r
    }

    private fun aim(header: String, filter: String) {
        at("ATSH$header", 1000)
        if (filter.isEmpty()) at("ATAR", 1000) else at("ATCRA$filter", 1000)
    }

    private fun openWay(w: Way): Link { check(); return w.open() }

    private fun reset() {
        at("ATZ", 4000); nap(300)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATCAF1", "ATAT1", "ATST96")) at(c, 1500)
    }

    fun run(): Outcome {
        val t0 = now()
        try {
            val out = go()
            log(""); log("RESULT: ${out.title}"); log(out.meaning)
            return out
        } catch (e: Stopped) {
            log("Stopped by you.")
            return Outcome(Verdict.STOPPED, "Test stopped", "The test was stopped before it finished, so there's no verdict.", listOf("Run the full test again when you're ready."), null, null, null)
        } catch (e: LinkLost) {
            log("Gave up: ${e.message}")
            val sofar = methods.count { it.km != null }
            return Outcome(Verdict.DROPPED, "Bluetooth to the adapter kept dropping",
                "The phone lost the adapter $drops times, so the test couldn't finish." + if (sofar > 0) " Before that, $sofar odometer method${if (sofar == 1) "" else "s"} did get an answer from the van, which is a good sign." else "",
                listOf("Force-stop Companion and any other OBD app, because they can take the adapter over.", "Keep the phone near the adapter and run the test again.", "If it keeps dropping, send the log to Claude."), null, null, way)
        } finally {
            try { link?.let { it.send("ATSP0", 1000); it.send("ATD", 1000) } } catch (_: Exception) {}
            try { link?.close() } catch (_: Exception) {}
            link = null
            log("Test took ${(now() - t0) / 1000} seconds.")
        }
    }

    private fun go(): Outcome {
        // ---------- 1: phone to adapter ----------
        step(0, "run", ""); log("== 1. Connect to the adapter")
        for (w in ways) {
            check()
            var res: WayResult? = null
            for (attempt in 1..2) {
                val t = now()
                try {
                    val l = openWay(w); val cms = now() - t
                    try {
                        l.send("ATE0", 2500)
                        val pings = (1..5).map { val a = now(); val r = l.send("ATI", 2000); (now() - a) to r }
                        val alive = pings.count { it.second.isNotBlank() }
                        res = if (alive >= 4) WayResult(w, true, cms, pings.map { it.first }.sorted()[2], "ok")
                        else WayResult(w, false, cms, 0, "connected, but it doesn't behave like an OBD adapter")
                    } finally { l.close() }
                } catch (e: Stopped) { throw e } catch (e: Exception) { res = WayResult(w, false, now() - t, 0, e.message ?: "couldn't connect") }
                if (res!!.ok) break
                nap(1500)
            }
            val got = res!!; wayResults.add(got)
            log("   ${w.label}: " + if (got.ok) "connected in ${got.connectMs} ms, replies in ${got.pingMs} ms" else "failed (${got.note})")
            nap(1200)
        }
        val way = wayResults.filter { it.ok }.minWithOrNull(compareBy({ it.pingMs / 40 }, { it.connectMs / 1500 }))?.way
        if (way == null) {
            step(0, "bad", "No connection")
            return Outcome(Verdict.NO_ADAPTER, "Couldn't reach the adapter",
                "The phone couldn't open a working connection to the OBD adapter, so the van was never asked anything. This says nothing about the van.",
                listOf("Force-stop Companion and any other OBD app. Only one app can use the adapter at a time.", "Unplug the adapter, wait 10 seconds and plug it back in.", "Check that you picked the right device, then run the test again."), null, null, null)
        }
        this.way = way
        try { link = openWay(way) } catch (e: Stopped) { throw e } catch (e: Exception) { revive(e.message ?: "couldn't reopen") }
        step(0, "ok", way.label)

        // ---------- 2: the adapter ----------
        step(1, "run", ""); log(""); log("== 2. Check the adapter (using ${way.label})")
        reset()
        firmware = at("ATI").trim().replace(Regex("[\\r\\n]+"), " ")
        val sti = at("STI"); at("STDI")
        chip = Regex("STN[0-9]{4}").find(sti.uppercase())?.value ?: ""
        volts = Regex("(\\d{1,2}\\.\\d)").find(at("ATRV"))?.value?.toDoubleOrNull()
        val low = volts != null && volts!! < 13.0
        step(1, if (low) "warn" else "ok", listOfNotNull(chip.ifEmpty { firmware }.ifEmpty { null }, volts?.let { "%.1f V".format(it) + if (low) ", engine may be off" else "" }).joinToString(" · "))

        // ---------- 3: the van's network ----------
        step(2, "run", ""); log(""); log("== 3. Find the van's network")
        for (p in PROTOS) {
            // Skip the 250 kbps protocols once something answered at 500 kbps — some adapters reboot on a 250 k request.
            if (p.code in listOf("8", "9") && buses.any { it.proto.code in listOf("6", "7") && it.spoke }) {
                log("-- ${p.label}: skipped (500 kbps already answered)"); continue
            }
            log("-- ${p.label} (protocol ${p.code})")
            at("ATSP${p.code}", 1500)
            aim(if (p.wide) "DB33F1" else "7DF", "")
            var old = ask("0100", p.wide)
            if (!old.spoke) old = ask("0100", p.wide)      // the first request can be lost while the network wakes up
            val noSignal = old.kind == Kind.BUS_ERROR
            val new = if (noSignal) null else ask("22F400", p.wide)
            val ping = if (noSignal) null else { if (p.wide) aim("DA10F1", "18DAF110") else aim("7E0", "7E8"); ask("3E00", p.wide) }
            val b = BusResult(p, old, new, ping); buses.add(b)
            log("   → ${p.label}: ${b.state}")
        }
        val live = buses.filter { it.spoke }; val quiet = buses.filter { it.silent }
        if (live.isEmpty()) listenIn()
        step(2, if (live.isNotEmpty()) "ok" else "warn", when {
            live.isNotEmpty() -> live.joinToString(" and ") { it.proto.label }
            quiet.isNotEmpty() -> "Right speed, but no answer to the general questions"
            else -> "No clean signal"
        })

        // ---------- 4: every odometer method ----------
        step(3, "run", ""); log(""); log("== 4. Ask for the odometer every known way")
        // Ask even where the general questions got no answer: a 2026 van can ignore those and still answer Ford's own.
        val rounds = listOf(live.map { it.proto }, quiet.map { it.proto }, if (live.isEmpty() && quiet.isEmpty()) PROTOS.take(2) else emptyList())
        for (round in rounds) {
            for (p in round) {
                log("-- ${p.label}"); at("ATSP${p.code}", 1500)
                var head = ""
                for (m in if (p.wide) Method.WIDE else Method.NARROW) {
                    if (m.header + m.filter != head) { aim(m.header, m.filter); head = m.header + m.filter }
                    var r = ask(m.request, p.wide)
                    if (r.kind == Kind.SILENT || r.kind == Kind.GARBLED || (r.kind == Kind.REFUSED && r.nrc in listOf("21", "78"))) r = ask(m.request, p.wide)
                    val km = if (r.kind == Kind.ANSWER) m.km(r.data) else null
                    methods.add(MethodResult(m, p, r, km))
                    if (km != null) log("   → ${m.name}: %.1f km = %.1f miles".format(km, km / MI))
                    else if (r.kind == Kind.ANSWER) log("   → ${m.name}: answered, but with no usable value")
                }
                if (rpm == null) {
                    aim(if (p.wide) "DA10F1" else "7E0", if (p.wide) "18DAF110" else "7E8")
                    val r = ask("22F40C", p.wide).let { if (it.kind == Kind.ANSWER) it else ask("010C", p.wide) }
                    if (r.kind == Kind.ANSWER && r.data.length >= 4) rpm = r.data.take(4).toInt(16) / 4
                }
            }
            if (methods.any { it.km != null }) break
        }
        val found = methods.filter { it.km != null }
        val spoke = methods.filter { it.first.spoke }
        step(3, if (found.isNotEmpty()) "ok" else "bad", if (found.isNotEmpty()) "${found.size} of ${methods.size} worked" else "None of ${methods.size} worked")
        if (found.isEmpty()) { step(4, "skip", ""); step(5, "skip", ""); return noValue(live, quiet, spoke, way) }

        // ---------- 5: repeat ----------
        step(4, "run", ""); log(""); log("== 5. Repeat the ones that worked (10 reads each)")
        for (r in found) {
            at("ATSP${r.proto.code}", 1500); aim(r.m.header, r.m.filter)
            val times = ArrayList<Long>()
            repeat(10) {
                val a = ask(r.m.request, r.proto.wide); r.tries++
                val km = if (a.kind == Kind.ANSWER) r.m.km(a.data) else null
                if (km != null && km >= r.lastKm!! - 0.2 && km - r.km!! < 5) { r.good++; r.lastKm = km; times.add(a.ms) }
            }
            r.medMs = if (times.isEmpty()) 0 else times.sorted()[times.size / 2]
            log("   → ${r.m.name}: ${r.good} of ${r.tries} good, about ${r.medMs} ms each")
        }
        judge(found)
        val ranked = found.filter { it.agrees != false && it.good >= 8 }.sortedWith(order())
        step(4, if (ranked.isNotEmpty()) "ok" else "warn", if (ranked.isNotEmpty()) "${ranked.count { it.steady }} fully reliable" else "None passed")
        if (ranked.isEmpty()) {
            step(5, "skip", "")
            val wrong = found.filter { it.agrees == false && it.good >= 8 }
            return if (wrong.isNotEmpty()) Outcome(Verdict.WRONG_VALUE, "The van answers, but the number doesn't match the dashboard",
                "Your adapter can talk to this van. The mileage it returned doesn't match the ${"%.0f".format(dash ?: 0.0)} miles you typed, so it isn't safe to log yet.",
                listOf("Check the odometer you typed (not a trip meter) and run the test again.", "If it still doesn't match, send the log to Claude. The scaling for this van may be different."), null, null, way)
            else Outcome(Verdict.UNRELIABLE, "The van answers, but not every time",
                "At least one odometer request worked, but it failed too often to trust.",
                listOf("Push the adapter in firmly, keep the phone close, and run the test again with the engine running.", "If it stays unreliable, send the log to Claude."), null, null, way)
        }

        // ---------- 6: cold start ----------
        step(5, "run", ""); log(""); log("== 6. Prove the winner from a cold start")
        for (r in ranked.take(3)) {
            val times = ArrayList<Long>()
            repeat(3) {
                val t = now(); at("ATZ", 4000); nap(300); r.setup.forEach { at(it, 1500) }
                val a = ask(r.m.request, r.proto.wide); r.coldTries++
                val km = if (a.kind == Kind.ANSWER) r.m.km(a.data) else null
                if (km != null && abs(km - r.lastKm!!) < 5) { r.coldGood++; r.lastKm = km; times.add(now() - t) }
            }
            r.coldMs = if (times.isEmpty()) 0 else times.sorted()[times.size / 2]
            log("   → ${r.m.name}: ${r.coldGood} of ${r.coldTries} cold starts worked, about ${r.coldMs} ms")
        }
        val fin = ranked.sortedWith(compareByDescending<MethodResult> { it.coldTries > 0 && it.coldGood == it.coldTries }.then(order()))
        val best = fin.first()
        val backup = fin.drop(1).firstOrNull { it.m.module != best.m.module } ?: fin.drop(1).firstOrNull()
        repeat(2) {
            reconnectTries++
            log("-- Drop Bluetooth and reconnect"); link!!.close(); nap(2500)
            val l = try { openWay(way) } catch (e: Stopped) { throw e } catch (e: Exception) { log("   reconnect failed: ${e.message}"); null }
            if (l == null) revive("didn't reopen") else {
                link = l; at("ATZ", 4000); nap(300); best.setup.forEach { at(it, 1500) }
                val a = ask(best.m.request, best.proto.wide)
                if (a.kind == Kind.ANSWER && best.m.km(a.data) != null) reconnects++
            }
        }
        val solid = best.coldGood == best.coldTries && best.steady && reconnects == reconnectTries && drops == 0
        step(5, if (solid) "ok" else "warn", "%.1f miles".format(best.miles))

        val checked = when {
            dash != null -> "It matches the ${"%.0f".format(dash)} miles you typed."
            found.count { it.agrees == true && it.m.request != best.m.request } > 0 -> "Other methods returned the same mileage. Compare it with your dashboard to be sure."
            else -> "Compare it with your dashboard before you rely on it."
        }
        val oldDead = buses.filter { it.proto.code == best.proto.code }.all { !it.oldStyle.spoke }
        val why = if (oldDead) " The van ignores the old-style questions that most OBD apps start with, which is why they say \"unable to connect\"." else ""
        val shaky = if (solid) "" else " It wasn't perfect: ${best.good} of ${best.tries} repeats, ${best.coldGood} of ${best.coldTries} cold starts and $reconnects of $reconnectTries reconnects worked" + (if (drops > 0) ", and Bluetooth dropped $drops time${if (drops == 1) "" else "s"}" else "") + "."
        return Outcome(Verdict.WORKS, "It works with the adapter you have: %.1f miles".format(best.miles),
            "Best method: ${best.m.name}, over ${way.label}. $checked$why$shaky",
            listOf("Run the Drive check on your next trip to confirm the mileage climbs and the connection holds.", "Copy the report and send it to Claude so Companion can be set to this exact method."), best, backup, way)
    }

    private fun order() = compareByDescending<MethodResult> { it.steady }.thenByDescending { it.m.perKm }.thenBy { it.m.filter.isEmpty() }.thenBy { it.medMs }

    /** Marks each value as right or wrong: against the dashboard if it was typed in, otherwise against each other. */
    private fun judge(found: List<MethodResult>) {
        val good = found.filter { it.good > 0 }
        if (dash != null) { good.forEach { it.agrees = abs(it.miles!! - dash) <= 1.5 + dash * 0.0005 }; return }
        fun near(a: MethodResult, b: MethodResult) = abs(a.lastKm!! - b.lastKm!!) <= 3
        val top = good.maxByOrNull { a -> good.count { near(a, it) } * 10 + if (a.m.module == "engine") 1 else 0 } ?: return
        if (good.count { near(top, it) } < 2) return          // only one opinion: can't say
        good.forEach { it.agrees = near(top, it) }
    }

    /** Listens without sending. Errors at 500 kbps while a normal frame gets no reply can point to CAN FD traffic. */
    private fun listenIn() {
        log("-- Listen without sending (protocol 6)")
        at("ATSP6", 1500); at("ATAR", 1000); check()
        val raw = try { link!!.listen("ATMA", 1500) } catch (e: Exception) { revive(e.message ?: "lost"); "" }
        val lines = raw.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() && it != "STOPPED" }
        val bad = lines.count { "ERROR" in it.uppercase() }
        trafficNote = when {
            lines.isEmpty() -> "The OBD port was quiet, which is normal behind a gateway."
            bad > lines.size / 3 -> "The OBD port carries traffic this adapter can't decode ($bad of ${lines.size} lines had errors)."
            else -> "The OBD port carries normal CAN traffic (${lines.size} lines)."
        }
        log("   ATMA → ${lines.take(6).joinToString(" | ").ifEmpty { "(quiet)" }}"); log("   → $trafficNote")
        reset()                                                 // clears anything left over from listening
    }

    private fun noValue(live: List<BusResult>, quiet: List<BusResult>, spoke: List<MethodResult>, way: Way): Outcome {
        val engine = if (volts != null && volts!! < 13.0) "The battery read %.1f V, so the engine may have been off. Start it and run the test again before anything else.".format(volts) else "Run it once more with the engine running, to rule out a fluke."
        if (spoke.isNotEmpty() || live.isNotEmpty()) {
            val why = methods.filter { it.first.kind == Kind.REFUSED }.groupingBy { Wire.nrc(it.first.nrc) }.eachCount().entries.sortedByDescending { it.value }.joinToString("; ") { "${it.key} (${it.value})" }
            return Outcome(Verdict.REFUSED, "Your adapter can talk to this van, but none of the odometer codes worked",
                "The connection itself is fine, so a new adapter probably isn't the answer. The van needs a different odometer code." + if (why.isEmpty()) "" else " Reasons given: $why.",
                listOf(engine, "Copy the report and send it to Claude. The replies show which modules answered and where to look next."), null, null, way)
        }
        if (quiet.isNotEmpty()) return Outcome(Verdict.SILENT, "Right speed, but the van won't answer this adapter",
            "The adapter's signal is accepted at ${quiet.first().proto.label.substringBefore(',')}, but nothing replied to any of ${methods.size} odometer requests. The gateway may be blocking them, or it may only answer CAN FD messages, which this adapter can't send. $trafficNote".trim(),
            listOf(engine, "Send the log to Claude before buying anything.", "If a second run is the same, an adapter that states CAN FD support becomes worth trying. Buy it somewhere with easy returns."), null, null, way)
        return Outcome(Verdict.NO_SIGNAL, "No usable signal at the OBD port",
            "Every speed gave a signal error. The adapter may not be fully plugged in, the van may be off, or the port may use a signal this adapter can't follow, such as CAN FD. $trafficNote".trim(),
            listOf("Push the adapter in firmly.", engine, "Send the log to Claude before buying anything."), null, null, way)
    }

    /** Everything Companion would need to read the odometer the winning way. */
    fun recipe(o: Outcome): String {
        fun one(r: MethodResult?) = if (r == null) "null" else
            """{"method":"${r.m.id}","setup":[${r.setup.joinToString(",") { "\"$it\"" }}],"request":"${r.m.request}","reply":"${"%02X".format(r.m.request.take(2).toInt(16) + 0x40)}${r.m.request.drop(2)}","bytes":${r.m.bytes},"unitsPerKm":${r.m.perKm},"medianMs":${r.medMs}}"""
        return """{"link":"${o.way?.id ?: ""}","best":${one(o.best)},"backup":${one(o.backup)}}"""
    }

    /** The summary at the top of the report. */
    fun summary(o: Outcome): String = buildString {
        appendLine(o.title.uppercase()); appendLine(o.meaning); appendLine()
        appendLine("Next:"); o.next.forEachIndexed { i, s -> appendLine("${i + 1}. $s") }; appendLine()
        appendLine("Adapter: ${chip.ifEmpty { "no STN chip reported" }}${if (firmware.isEmpty()) "" else " ($firmware)"}")
        appendLine("Battery: ${volts?.let { "%.1f V".format(it) } ?: "not read"} · Engine speed: ${rpm?.let { "$it rpm" } ?: "not read"} · Dashboard typed: ${dash?.let { "%.1f mi".format(it) } ?: "no"}")
        appendLine(); appendLine("Phone to adapter:")
        wayResults.forEach { appendLine("- ${it.way.label}: " + if (it.ok) "OK, connects in ${it.connectMs} ms, replies in ${it.pingMs} ms" else "failed (${it.note})") }
        if (drops > 0) appendLine("- Bluetooth dropped $drops time${if (drops == 1) "" else "s"} during the test")
        appendLine(); appendLine("Van network:")
        buses.forEach { b -> appendLine("- ${b.proto.label}: ${b.state}" + if (b.spoke) " (old-style: ${b.oldStyle.kind.words}; new-style: ${b.newStyle?.kind?.words ?: "not asked"})" else "") }
        if (trafficNote.isNotEmpty()) appendLine("- $trafficNote")
        appendLine(); appendLine("Odometer methods:")
        methods.sortedBy { if (it.km != null) 0 else if (it.first.spoke) 1 else 2 }.forEach { r ->
            append("- ${r.m.id} @${r.proto.code} (${r.m.request} to ${r.m.header}): ")
            appendLine(if (r.km != null) "%.1f mi, ${r.good}/${r.tries} good, ${r.medMs} ms".format(r.miles) + when (r.agrees) { true -> ", matches"; false -> ", DOES NOT MATCH"; null -> "" }
                else r.first.kind.words + if (r.first.kind == Kind.REFUSED) " (${Wire.nrc(r.first.nrc)})" else "")
        }
        if (o.best != null) { appendLine(); appendLine("Recipe for Companion:"); appendLine(recipe(o)) }
    }
}

/** Reads the odometer over and over on a real drive with the winning method, reconnecting if the link drops. */
class DriveCheck(
    private val way: Way, private val setup: List<String>, private val m: Method,
    private val log: (String) -> Unit, private val stopped: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis, private val nap: (Long) -> Unit = { Thread.sleep(it) },
    private val everyMs: Long = 10_000
) {
    var reads = 0; var good = 0; var drops = 0; var startKm: Double? = null; var lastKm: Double? = null; var lastGoodAt = 0L; var longestGapMs = 0L
    var backwards = 0; var volts: Double? = null
    val miles get() = if (startKm == null || lastKm == null) 0.0 else (lastKm!! - startKm!!) / MI

    fun run(tick: () -> Unit) {
        var link: Link? = null; var misses = 0
        fun rest() { var left = everyMs; while (left > 0 && !stopped()) { val n = minOf(left, 250L); nap(n); left -= n } }
        try {
            while (!stopped()) {
                try {
                    val l = link ?: way.open().also { n ->
                        link = n; n.send("ATZ", 4000); nap(300); setup.forEach { n.send(it, 1500) }
                        log("drive: connected")
                    }
                    if (reads % 6 == 0) volts = Regex("(\\d{1,2}\\.\\d)").find(l.send("ATRV", 1500))?.value?.toDoubleOrNull() ?: volts
                    val t = now(); val raw = l.send(m.request, 5000); val r = Wire.read(m.request, raw, m.wide, now() - t); reads++
                    val km = if (r.kind == Kind.ANSWER) m.km(r.data) else null
                    if (km != null) {
                        good++; misses = 0
                        if (lastKm != null && km < lastKm!! - 0.2) { backwards++; log("drive: value went BACKWARDS") }
                        if (startKm == null) startKm = km
                        if (lastGoodAt > 0) longestGapMs = maxOf(longestGapMs, now() - lastGoodAt)
                        lastKm = km; lastGoodAt = now()
                        log("drive: %.1f mi (+%.1f)  ${r.ms} ms${volts?.let { "  %.1f V".format(it) } ?: ""}".format(km / MI, miles))
                    } else {
                        misses++; log("drive: missed: ${raw.trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }}")
                        if (misses >= 3) throw IllegalStateException("3 misses in a row")
                    }
                } catch (e: Exception) {
                    if (stopped()) break
                    drops++; misses = 0; log("drive: reconnecting (${e.message})")
                    try { link?.close() } catch (_: Exception) {}; link = null
                }
                tick(); rest()
            }
        } finally { try { link?.send("ATSP0", 800) } catch (_: Exception) {}; try { link?.close() } catch (_: Exception) {}; log("drive: ended. " + words()) }
    }

    fun words(): String {
        if (reads == 0) return "No reads yet."
        val base = "$good of $reads reads worked, %.1f miles logged, ".format(miles) + if (drops == 0) "no dropped connections" else "$drops dropped connection${if (drops == 1) "" else "s"}"
        return base + when {
            backwards > 0 -> ". The value went backwards, so don't rely on it yet."
            good < reads * 0.9 -> ". That's too many misses to rely on yet."
            miles < 1 -> ". Drive at least a mile to prove the value climbs."
            else -> ". The mileage climbs and the connection holds."
        }
    }
}
