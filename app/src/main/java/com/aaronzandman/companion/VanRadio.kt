package com.aaronzandman.companion

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** An OBD adapter the phone knows about. */
class Dongle(val addr: String, val name: String, val le: Boolean, val classic: Boolean) {
    val looksRight get() = Regex("vlink|vgate|v-link|obd|elm|wican|veepeak|carista", RegexOption.IGNORE_CASE).containsMatchIn(name)
}

@SuppressLint("MissingPermission")
object Radio {
    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** Serial services used by OBD adapters: vLinker, then the common FFF0, FFE0 and 18F0 ones. */
    private val SERIAL = listOf("e7810a71", "0000fff0", "0000ffe0", "000018f0")
    private val SKIP = listOf("00001800", "00001801", "0000180a", "0000180f")

    /** The connection being opened or used, so Stop can break it off straight away. */
    @Volatile private var current: (() -> Unit)? = null
    fun abort() { try { current?.invoke() } catch (_: Exception) {} }

    fun perms(): List<String> = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    fun allowed(c: Context) = perms().all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun adapter(c: Context): BluetoothAdapter? = c.getSystemService(BluetoothManager::class.java)?.adapter
    fun isOn(c: Context) = try { adapter(c)?.isEnabled == true } catch (_: Exception) { false }

    fun paired(c: Context): List<Dongle> = try {
        adapter(c)?.bondedDevices.orEmpty().map {
            Dongle(it.address, it.name ?: "(no name)", it.type == BluetoothDevice.DEVICE_TYPE_LE || it.type == BluetoothDevice.DEVICE_TYPE_DUAL, it.type != BluetoothDevice.DEVICE_TYPE_LE)
        }.sortedByDescending { it.looksRight }
    } catch (_: Exception) { emptyList() }

    /** Looks for Bluetooth LE adapters nearby (they don't need pairing). Blocks for [ms]. */
    fun findLe(c: Context, ms: Long): List<Dongle> {
        val scanner = adapter(c)?.bluetoothLeScanner ?: return emptyList()
        val seen = LinkedHashMap<String, Dongle>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val n = r.scanRecord?.deviceName ?: r.device.name ?: return
                synchronized(seen) { seen[r.device.address] = Dongle(r.device.address, n, le = true, classic = false) }
            }
        }
        scanner.startScan(cb)
        try { Thread.sleep(ms) } finally { try { scanner.stopScan(cb) } catch (_: Exception) {} }
        return synchronized(seen) { seen.values.filter { it.looksRight } }
    }

    fun ways(c: Context, d: Dongle): List<Way> {
        val app = c.applicationContext
        return listOfNotNull(
            if (d.classic) way(app, "classic", d.addr, d.name) else null,
            if (d.classic) way(app, "classic-secure", d.addr, d.name) else null,
            if (d.le) way(app, "le", d.addr, d.name) else null
        )
    }

    fun way(c: Context, kind: String, addr: String, name: String): Way {
        val label = "$name, " + when (kind) { "le" -> "Bluetooth LE"; "classic-secure" -> "regular Bluetooth (secure)"; else -> "regular Bluetooth" }
        return Way(kind, label) {
            val ad = adapter(c) ?: throw IOException("Bluetooth isn't available")
            if (!isOn(c)) throw IOException("Bluetooth is off")
            val dev = ad.getRemoteDevice(addr)
            try { ad.cancelDiscovery() } catch (_: Exception) {}
            if (kind == "le") Le(c, dev) else Classic(if (kind == "classic") dev.createInsecureRfcommSocketToServiceRecord(SPP) else dev.createRfcommSocketToServiceRecord(SPP))
        }
    }

    private class Classic(private val sock: BluetoothSocket) : TextLink() {
        init {
            current = { sock.close() }
            try { sock.connect() } catch (e: IOException) { try { sock.close() } catch (_: Exception) {}; throw e }
        }
        private val inp = sock.inputStream; private val out = sock.outputStream
        override fun put(text: String) { out.write(text.toByteArray()); out.flush() }
        override fun take(ms: Long): String {
            val end = System.currentTimeMillis() + ms
            while (true) {
                val n = inp.available()
                if (n > 0) { val b = ByteArray(n); val got = inp.read(b); if (got < 0) throw IOException("connection closed"); return String(b, 0, got, Charsets.ISO_8859_1) }
                if (!sock.isConnected) throw IOException("connection closed")
                if (System.currentTimeMillis() >= end) return ""
                Thread.sleep(4)
            }
        }
        override fun close() { try { sock.close() } catch (_: Exception) {} }
    }

    private class Le(c: Context, dev: BluetoothDevice) : TextLink() {
        private val q = LinkedBlockingQueue<String>()
        private val ready = LinkedBlockingQueue<String>()      // "" = ready, otherwise what went wrong
        private val wrote = LinkedBlockingQueue<Int>()
        @Volatile private var tx: BluetoothGattCharacteristic? = null
        @Volatile private var gone = false
        private val gatt: BluetoothGatt

        private val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
                else if (state == BluetoothProfile.STATE_DISCONNECTED) { gone = true; ready.offer("disconnected (code $status)"); wrote.offer(-1) }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                fun can(ch: BluetoothGattCharacteristic, p: Int) = ch.properties and p != 0
                val writes = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                val tells = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
                val svc = g.services.filter { s -> SKIP.none { s.uuid.toString().startsWith(it) } }
                    .filter { s -> s.characteristics.any { can(it, writes) } && s.characteristics.any { can(it, tells) } }
                    .minByOrNull { s -> SERIAL.indexOfFirst { s.uuid.toString().startsWith(it) }.let { if (it < 0) 99 else it } }
                if (svc == null) { ready.offer("no serial service on this device"); return }
                val rx = svc.characteristics.first { can(it, tells) }
                tx = svc.characteristics.firstOrNull { it !== rx && can(it, writes) && !can(it, tells) } ?: svc.characteristics.first { can(it, writes) }
                g.setCharacteristicNotification(rx, true)
                val d = rx.getDescriptor(CCCD); if (d == null) { ready.offer(""); return }
                val v = if (can(rx, BluetoothGattCharacteristic.PROPERTY_NOTIFY)) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v)
                else { @Suppress("DEPRECATION") run { d.value = v; g.writeDescriptor(d) } }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { ready.offer(if (status == 0) "" else "couldn't turn on replies (code $status)") }
            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) { wrote.offer(status) }
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) { q.offer(String(value, Charsets.ISO_8859_1)) }
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION") q.offer(String(ch.value ?: ByteArray(0), Charsets.ISO_8859_1)) }
            }
        }

        init {
            val g = dev.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE) ?: throw IOException("Bluetooth LE isn't available")
            gatt = g; current = { ready.offer("stopped"); gone = true; g.disconnect(); g.close() }
            val why = ready.poll(12, TimeUnit.SECONDS) ?: "no answer in 12 seconds"
            if (why.isNotEmpty()) { close(); throw IOException(why) }
        }
        override fun put(text: String) {
            val ch = tx ?: throw IOException("not connected"); if (gone) throw IOException("connection closed")
            val quick = ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
            val type = if (quick) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            for (part in text.toByteArray().toList().chunked(20)) {
                val b = part.toByteArray(); wrote.clear()
                if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(ch, b, type)
                else { @Suppress("DEPRECATION") run { ch.writeType = type; ch.value = b; gatt.writeCharacteristic(ch) } }
                wrote.poll(1000, TimeUnit.MILLISECONDS)
                if (gone) throw IOException("connection closed")
            }
        }
        override fun take(ms: Long): String {
            val s = if (ms <= 0) q.poll() else q.poll(ms, TimeUnit.MILLISECONDS)
            if (s == null && gone) throw IOException("connection closed")
            return s ?: ""
        }
        override fun close() { gone = true; try { gatt.disconnect() } catch (_: Exception) {}; try { gatt.close() } catch (_: Exception) {} }
    }
}
