package com.aaronzandman.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs the Vehicle odometer diagnostic INSIDE Companion (no force-stop needed): it pauses the van session so
 * the adapter is free, runs the test/drive/console from the ported engine, saves plain-English reports, and
 * turns a passing test into the active vehicle profile. The screen redraws from here, so it survives being
 * closed and reopened.
 */
object VanJob {
    enum class Doing { NOTHING, TEST, DRIVE, CONSOLE }
    @Volatile var doing = Doing.NOTHING; private set
    @Volatile var version = 0; private set
    @Volatile private var stop = false
    val stopping get() = stop && doing != Doing.NOTHING

    class Step(var state: String = "", var note: String = "")
    val steps = List(Tester.STEPS.size) { Step() }
    @Volatile var outcome: Outcome? = null; private set
    @Volatile var drive: DriveCheck? = null; private set
    @Volatile var driveWords = ""; private set
    @Volatile var lastFile: File? = null; private set

    private val lines = ArrayList<String>()
    private var t0 = 0L
    fun touch() { version++ }
    fun tail(n: Int): String = synchronized(lines) { lines.takeLast(n).joinToString("\n") }
    private fun say(s: String) {
        val t = (System.currentTimeMillis() - t0) / 1000.0
        synchronized(lines) { lines.add(if (s.isEmpty()) "" else "%7.2f  %s".format(Locale.US, t, s)) }
        touch()
    }
    private fun fresh() { synchronized(lines) { lines.clear() }; t0 = System.currentTimeMillis() }

    fun dir(c: Context) = File(c.filesDir, "odo-reports").apply { mkdirs() }
    fun reports(c: Context): List<File> = dir(c).listFiles().orEmpty().sortedByDescending { it.lastModified() }

    fun stop() { stop = true; touch(); Thread { Thread.sleep(400); if (doing != Doing.NOTHING) Radio.abort() }.start() }

    private fun begin(d: Doing, body: () -> Unit): Boolean {
        synchronized(this) { if (doing != Doing.NOTHING) return false; doing = d; stop = false }
        touch()
        Thread({
            VanSession.pauseForTest()   // frees the adapter (and stops the voltage thread) before we take Obd.lock
            try { synchronized(Obd.lock) { body() } } catch (e: Exception) { say("Something went wrong: $e") }
            finally { doing = Doing.NOTHING; VanSession.resumeAfterTest(); touch() }
        }, "odo-job").start()
        return true
    }

    private fun head(c: Context, what: String): String {
        val v = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "?" }
        return "COMPANION $v — VEHICLE ODOMETER: $what\n${SimpleDateFormat("EEE yyyy-MM-dd h:mm a", Locale.US).format(Date())} · ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n"
    }
    private fun save(c: Context, kind: String, text: String) {
        val f = File(dir(c), "$kind-${SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date())}.txt")
        f.writeText(text); lastFile = f
        reports(c).drop(20).forEach { it.delete() }
    }

    /** Refuse the full test while the van is moving (odometer climbs mid-test would look like a jump). GPS first; OBD speed is read inside the test. */
    fun movingNote(c: Context): String? {
        val mph = Tracker.lastSpeedMph(c)
        return if (mph != null && mph > 3.0) "The van is moving (%.0f mph by GPS). Park first for the full test \u2014 the Drive check is the one to run while moving.".format(mph) else null
    }

    fun adapters(c: Context): List<Dongle> = Radio.paired(c)

    fun test(c: Context, dash: Double?): Boolean {
        val app = c.applicationContext
        val dongles = Radio.paired(app)
        if (dongles.isEmpty()) return false
        val addrOf = HashMap<Way, Dongle>()
        val ways = dongles.flatMap { d -> Radio.ways(app, d).onEach { addrOf[it] = d } }
        return begin(Doing.TEST) {
            fresh(); outcome = null; steps.forEach { it.state = ""; it.note = "" }
            val t = Tester(ways, dash, ::say, { i, st, n -> steps[i].state = st; if (n.isNotEmpty()) steps[i].note = n; touch() }, { stop })
            val o = t.run()
            steps.forEach { if (it.state == "run") it.state = if (o.verdict == Verdict.STOPPED) "skip" else "bad" }
            val b = o.best; val w = o.way
            if (b != null && w != null) addrOf[w]?.let { d ->
                prefs(app).edit().putString("wKind", w.id).putString("wAddr", d.addr).putString("wName", d.name)
                    .putString("wMethod", b.m.id).putString("wSetup", b.setup.joinToString(","))
                    .putString("recipe", t.recipe(o)).apply()
            }
            save(app, "test", head(app, "full test") + "\n" + t.summary(o) + "\n--- everything sent and received ---\n" + synchronized(lines) { lines.joinToString("\n") } + "\n")
            outcome = o
        }
    }

    fun prefs(c: Context) = c.getSharedPreferences("vanlink", Context.MODE_PRIVATE)

    /** Turn the last passing test into the active vehicle profile (or update the one with this name). */
    fun useDetected(c: Context, name: String): Boolean {
        val recipe = prefs(c).getString("recipe", null) ?: return false
        val existing = Profiles.active(c)?.takeIf { it.name == name }?.id
        val p = Profiles.fromRecipe(recipe, name, existing) ?: return false
        Profiles.upsert(c, p); Profiles.setActive(c, p.id)
        return true
    }

    class Winner(val way: Way, val method: Method, val setup: List<String>)
    fun winner(c: Context): Winner? {
        val p = prefs(c); val id = p.getString("wMethod", null) ?: return null
        val m = (Method.NARROW + Method.WIDE).firstOrNull { it.id == id } ?: return null
        return Winner(Radio.way(c.applicationContext, p.getString("wKind", "classic")!!, p.getString("wAddr", "")!!, p.getString("wName", "Adapter")!!), m, p.getString("wSetup", "")!!.split(","))
    }

    fun drive(c: Context, ended: () -> Unit): Boolean {
        val app = c.applicationContext; val w = winner(app) ?: return false
        return begin(Doing.DRIVE) {
            try {
                fresh()
                val d = DriveCheck(w.way, w.setup, w.method, ::say, { stop }); drive = d; driveWords = ""
                say("drive: started with ${w.method.name} over ${w.way.label}")
                d.run { touch() }
                driveWords = d.words()
                save(app, "drive", head(app, "drive check") + "\n${d.words()}\nLongest gap between good reads: ${d.longestGapMs / 1000} seconds\nMethod: ${w.method.id} over ${w.way.label}\n\n" + synchronized(lines) { lines.joinToString("\n") } + "\n")
            } finally { ended() }
        }
    }

    /** One read-only request typed by hand (or a profile method's "Try it"). Blocked unless Safe allows it. */
    fun console(c: Context, setup: List<String>, request: String): Boolean {
        Safe.check(setup, request)?.let { return false }
        val app = c.applicationContext
        val dongles = Radio.paired(app); val w = dongles.flatMap { Radio.ways(app, it) }.firstOrNull() ?: return false
        return begin(Doing.CONSOLE) {
            fresh(); say("== Try it: $request"); say("setup: ${setup.joinToString(" ")}")
            val l = try { w.open() } catch (e: Exception) { say("couldn't open the adapter: ${e.message}"); return@begin }
            try {
                l.send("ATZ", 3000); Thread.sleep(300)
                for (x in setup) { if (stop) break; say("   $x \u2192 ${l.send(x, 1500).trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }}") }
                if (!stop) {
                    val raw = l.send(request, 5000)
                    val wide = setup.any { it.uppercase().startsWith("ATSP7") || it.uppercase().startsWith("ATSP9") }
                    val r = Wire.read(request, raw, wide)
                    say("   $request \u2192 ${raw.trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }}  [${r.kind.words}]")
                }
                l.send("ATSP0", 1000)
            } finally { l.close() }
        }
    }
}

/** Keeps the drive check alive with the screen off or another app in front. */
class OdoDriveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop") { VanJob.stop(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("odo-drive", "Odometer drive check", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, OdoDriveService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "odo-drive").setSmallIcon(R.drawable.ic_notify).setContentTitle("Odometer drive check")
            .setContentText("Reading the odometer every 10 seconds").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "Stop", end).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1037, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1037, n)
        if (wake == null) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "companion:odo-drive").apply { acquire(4 * 60 * 60 * 1000L) }
        if (VanJob.doing != VanJob.Doing.DRIVE && !VanJob.drive(this) { stopSelf() }) stopSelf()
        return START_NOT_STICKY
    }
    override fun onDestroy() { try { wake?.release() } catch (_: Exception) {}; wake = null; if (VanJob.doing == VanJob.Doing.DRIVE) VanJob.stop(); super.onDestroy() }
}
