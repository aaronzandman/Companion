package com.aaronzandman.companion

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Reads the vehicle odometer through an ELM327-compatible adapter (Vgate vLinker FD+ and similar), over
 * regular Bluetooth (paired, SPP) or Bluetooth LE. HOW it reads is a vehicle Profile (see Profiles.kt): a
 * main and backup method, each = setup commands + a request + how to read the reply. Setup is sent once per
 * connection, then only the request. With no profile yet, it probes the known Ford methods and saves the
 * first that works as an unverified profile for you to confirm against the dash.
 */
object Obd {
    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    // Known adapter characteristics (Vgate vLinker, common FFF0/FFE0 clones).
    private val KNOWN = listOf(
        "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
        "0000fff1-0000-1000-8000-00805f9b34fb", "0000fff2-0000-1000-8000-00805f9b34fb",
        "0000ffe1-0000-1000-8000-00805f9b34fb"
    )
    /** One conversation with the adapter at a time (odometer reads and the van session's voltage checks). */
    val lock = Any()

    interface Link { fun send(cmd: String, timeoutMs: Long = 4000): String; fun close() }

    // ---------------- regular Bluetooth (SPP) ----------------
    @SuppressLint("MissingPermission")
    private class Classic(dev: BluetoothDevice) : Link {
        private val sock = dev.createRfcommSocketToServiceRecord(SPP)
        private val inp: InputStream; private val out: OutputStream
        init {
            BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
            sock.connect(); inp = sock.inputStream; out = sock.outputStream
        }
        override fun send(cmd: String, timeoutMs: Long): String {
            while (inp.available() > 0) inp.read()
            out.write((cmd + "\r").toByteArray()); out.flush()
            val sb = StringBuilder(); val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (inp.available() > 0) { val ch = inp.read().toChar(); if (ch == '>') break; sb.append(ch) }
                else Thread.sleep(15)
            }
            return sb.toString()
        }
        override fun close() { try { sock.close() } catch (_: Exception) {} }
    }

    /** A connection someone else opened and keeps (the van session); closing it is theirs to do. */
    class SockLink(private val sock: android.bluetooth.BluetoothSocket) : Link {
        private val inp = sock.inputStream; private val out = sock.outputStream
        override fun send(cmd: String, timeoutMs: Long): String {
            while (inp.available() > 0) inp.read()
            out.write((cmd + "\r").toByteArray()); out.flush()
            val sb = StringBuilder(); val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (inp.available() > 0) { val ch = inp.read().toChar(); if (ch == '>') break; sb.append(ch) }
                else Thread.sleep(15)
            }
            return sb.toString()
        }
        override fun close() { try { sock.close() } catch (_: Exception) {} }
    }

    // ---------------- Bluetooth LE ----------------
    @SuppressLint("MissingPermission")
    private class Ble(ctx: Context, dev: BluetoothDevice) : Link {
        private val q = LinkedBlockingQueue<String>()
        private val ready = LinkedBlockingQueue<Boolean>()
        private var tx: BluetoothGattCharacteristic? = null
        private val gatt: BluetoothGatt
        private val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) g.discoverServices() else ready.offer(false)
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val chars = g.services.flatMap { it.characteristics }
                fun can(c: BluetoothGattCharacteristic, p: Int) = c.properties and p != 0
                val notify = chars.sortedBy { k -> KNOWN.indexOf(k.uuid.toString()).let { if (it < 0) 99 else it } }
                    .firstOrNull { can(it, BluetoothGattCharacteristic.PROPERTY_NOTIFY) || can(it, BluetoothGattCharacteristic.PROPERTY_INDICATE) }
                val write = (listOfNotNull(notify) + chars.sortedBy { k -> KNOWN.indexOf(k.uuid.toString()).let { if (it < 0) 99 else it } })
                    .firstOrNull { can(it, BluetoothGattCharacteristic.PROPERTY_WRITE) || can(it, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) }
                if (notify == null || write == null) { ready.offer(false); return }
                tx = write
                g.setCharacteristicNotification(notify, true)
                val d = notify.getDescriptor(CCCD)
                if (d == null) { ready.offer(true); return }
                val v = if (can(notify, BluetoothGattCharacteristic.PROPERTY_NOTIFY)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v)
                else { @Suppress("DEPRECATION") run { d.value = v; g.writeDescriptor(d) } }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { ready.offer(true) }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { q.offer(String(value)) }
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION") q.offer(String(c.value ?: ByteArray(0))) }
            }
        }
        init {
            gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
            if (ready.poll(15, TimeUnit.SECONDS) != true) { close(); throw IllegalStateException("Couldn't open the adapter over Bluetooth LE") }
        }
        override fun send(cmd: String, timeoutMs: Long): String {
            q.clear()
            val ch = tx ?: return ""
            val bytes = (cmd + "\r").toByteArray()
            val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            for (i in bytes.indices step 20) {
                val part = bytes.copyOfRange(i, minOf(bytes.size, i + 20))
                if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(ch, part, type)
                else { @Suppress("DEPRECATION") run { ch.writeType = type; ch.value = part; gatt.writeCharacteristic(ch) } }
                Thread.sleep(30)
            }
            val sb = StringBuilder(); val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val s = q.poll(100, TimeUnit.MILLISECONDS) ?: continue
                sb.append(s); if (s.contains('>')) break
            }
            return sb.toString().substringBefore('>')
        }
        override fun close() { try { gatt.disconnect(); gatt.close() } catch (_: Exception) {} }
    }

    // ---------------- reading the odometer ----------------
    private fun hex(s: String) = s.uppercase().replace(Regex("[^0-9A-F]"), "")
    private fun clean(s: String) = s.trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }

    @SuppressLint("MissingPermission")
    private fun open(ctx: Context): Link {
        val addr = Store.get(ctx, "obdAddr", "")
        require(addr.isNotEmpty()) { "No adapter chosen" }
        val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: error("Bluetooth is not available")
        require(bt.isEnabled) { "Bluetooth is off" }
        val dev = bt.getRemoteDevice(addr)
        val type = Store.get(ctx, "obdType", "auto")
        if (type != "ble") {
            try { return Classic(dev) } catch (e: Exception) { if (type == "classic") throw e }
        }
        return Ble(ctx, dev)
    }

    // Setup is sent once per connection: we remember which link+method was last configured and skip re-sending.
    @Volatile private var setupLink: Link? = null
    @Volatile private var setupSig: String? = null

    private fun applySetup(link: Link, setup: List<String>, fresh: Boolean, log: StringBuilder?) {
        val sig = setup.joinToString("|")
        if (!fresh && setupLink === link && setupSig == sig) return   // already configured on this held connection
        if (fresh) { link.send("ATZ", 3000); log?.append("ATZ (new connection)\n"); Thread.sleep(300) }
        for (c in setup) { val r = link.send(c, 1500); log?.append("$c → ${clean(r)}\n") }
        setupLink = link; setupSig = sig
    }

    /** The adapter rebooted on its own (brown-out, etc.): it echoes its banner when we didn't ask for it. */
    private fun restarted(raw: String) = raw.uppercase().contains("ELM327")

    /** Sends one method's request (after its setup) and returns odometer miles, or null. Retries once if the adapter rebooted. */
    private fun tryMethod(link: Link, m: ReadMethod, fresh: Boolean, log: StringBuilder?): Double? {
        Safe.check(m.setup, m.request)?.let { log?.append("skipped (not allowed): $it\n"); return null }
        applySetup(link, m.setup, fresh, log)
        var raw = link.send(m.request, 5000); log?.append("${m.request} → ${clean(raw)}\n")
        if (restarted(raw)) {
            log?.append("adapter rebooted — redoing setup, retrying once\n"); setupSig = null
            applySetup(link, m.setup, true, log)
            raw = link.send(m.request, 5000); log?.append("${m.request} → ${clean(raw)}\n")
        }
        val km = m.km(raw) ?: return null
        return km / MI
    }

    /** Accept a reading only if it agrees with earlier ADAPTER readings from the same profile (never typed mileage). */
    private fun accept(ctx: Context, pid: String, mi: Double, log: StringBuilder?): Boolean {
        val last = lastForProfile(ctx, pid) ?: return true
        val m0 = last.second; val dtH = (System.currentTimeMillis() - last.first).coerceAtLeast(1L) / 3_600_000.0
        if (mi < m0 - 0.2) { log?.append("rejected %.1f: below the last reading %.1f (went backwards)\n".format(mi, m0)); return false }
        val maxJump = maxOf(5.0, dtH * 100.0)   // nothing travels faster than ~100 mph for the time passed
        if (mi - m0 > maxJump) { log?.append("rejected %.1f: jumped %.1f in %.2f h (too far)\n".format(mi, mi - m0, dtH)); return false }
        return true
    }

    /** The newest earlier reading from the same profile, as (timeMs, miles). */
    private fun lastForProfile(ctx: Context, pid: String): Pair<Long, Double>? {
        val a = JSONArray(Store.get(ctx, "odoLog", "[]")); var best: Pair<Long, Double>? = null
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i); if (o.optString("p") != pid) continue
            val t = o.optLong("t"); if (best == null || t > best!!.first) best = t to o.optDouble("mi")
        }
        return best
    }

    private val BASE = listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP6")

    /** No profile yet: try the known Ford methods in order, and save the first that works as an unverified profile. */
    private fun probe(ctx: Context, link: Link, fresh: Boolean, log: StringBuilder?): Double? {
        val probes = listOf(
            ReadMethod(BASE + listOf("ATSH7E0", "ATCRA7E8"), "22F4A6", "62F4A6", 0, 4, 10),
            ReadMethod(BASE + listOf("ATSH7E0", "ATCRA7E8"), "22DD01", "62DD01", 0, 3, 1),
            ReadMethod(BASE + listOf("ATSH760", "ATCRA768"), "22DD01", "62DD01", 0, 3, 1),
            ReadMethod(BASE + listOf("ATSH7DF", "ATAR"), "01A6", "41A6", 0, 4, 10)   // 2020 Transit answers this
        )
        for (m in probes) {
            val mi = tryMethod(link, m, fresh, log) ?: continue
            val p = Profile(System.currentTimeMillis().toString(), "My vehicle (detected)", "",
                m, null, 0.0, 20, 0L, m, null)
            Profiles.upsert(ctx, p)
            log?.append("found a method that works (${m.label()}) \u2014 saved as an unverified profile. Confirm it against the dash.\n")
            return mi
        }
        if (log != null) log.append("No odometer value from any known method. Run the Vehicle odometer test for a full diagnosis.\n")
        return null
    }

    /** Returns the odometer in miles (profile's main, then backup), or null. [log] collects what happened. */
    fun readMiles(ctx: Context, log: StringBuilder? = null, deep: Boolean = false): Double? {
      synchronized(lock) {
        val shared = VanSession.link()   // the van session already holds the adapter: read through it
        val fresh = shared == null
        var link: Link? = null
        try {
            link = shared ?: open(ctx)
            log?.append(if (shared != null) "(using the held van connection)\n" else "(opened a connection)\n")
            val prof = Profiles.active(ctx)
            if (prof?.main == null && prof?.backup == null) return probe(ctx, link, fresh, log)

            for (m in listOfNotNull(prof.main, prof.backup)) {
                val mi0 = tryMethod(link, m, fresh, log) ?: continue
                val mi = mi0 + prof.offsetMi
                if (!accept(ctx, prof.id, mi, log)) continue
                return mi
            }
            return null
        } catch (e: Exception) { log?.append("Error: ${e.message}\n"); setupLink = null; setupSig = null; return null }
        finally { if (shared == null) { link?.close(); setupLink = null; setupSig = null } }
      }
    }

    // ---------------- odometer log ----------------
    /** Saves a reading taken at time t (ms). Kept about 60 days. */
    fun record(ctx: Context, t: Long, miles: Double) {
        val a = JSONArray(Store.get(ctx, "odoLog", "[]")); val out = JSONArray()
        val cut = System.currentTimeMillis() - 60L * 86_400_000L
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optLong("t") >= cut) out.put(o) }
        val mi = Math.round(miles * 10) / 10.0
        val pid = Profiles.activeId(ctx)
        out.put(JSONObject().put("t", t).put("mi", mi).put("p", pid))
        Store.put(ctx, "odoLog", out.toString())
        Store.put(ctx, "odoLast", JSONObject().put("t", t).put("mi", mi).toString())
    }

    fun log(ctx: Context): JSONArray = JSONArray(Store.get(ctx, "odoLog", "[]"))
    fun enabled(ctx: Context) = Tier.obd(ctx) && Store.get(ctx, "obdAddr", "").isNotEmpty()

    /** For automatic mileage logging: reads only when the active profile has been confirmed against the dash.
     *  An unverified or changed method is still readable via readMiles (for the confirm screen) but never logged. */
    fun readForLog(ctx: Context): Double? {
        val mi = readMiles(ctx, null) ?: return null
        return if (Profiles.active(ctx)?.verified == true) mi else null
    }
}
