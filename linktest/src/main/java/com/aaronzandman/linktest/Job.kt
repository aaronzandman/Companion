package com.aaronzandman.linktest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What's running now, and everything it has said. The screen redraws from here, so it survives being closed and reopened. */
object Job {
    enum class Doing { NOTHING, TEST, DRIVE, SCAN, CONSOLE }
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
    @Volatile var found: List<Dongle> = emptyList(); private set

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

    fun prefs(c: Context) = c.getSharedPreferences("linktest", Context.MODE_PRIVATE)
    fun dir(c: Context) = File(c.filesDir, "reports").apply { mkdirs() }
    fun reports(c: Context): List<File> = dir(c).listFiles().orEmpty().sortedByDescending { it.lastModified() }

    fun stop() { stop = true; touch(); Thread { Thread.sleep(400); if (doing != Doing.NOTHING) Radio.abort() }.start() }

    private fun begin(d: Doing, body: () -> Unit): Boolean {
        synchronized(this) { if (doing != Doing.NOTHING) return false; doing = d; stop = false }
        touch()
        Thread({ try { body() } catch (e: Exception) { say("Something went wrong: $e") } finally { doing = Doing.NOTHING; touch() } }, "job").start()
        return true
    }

    private fun head(c: Context, what: String): String {
        val v = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "?" }
        val comp = try { c.packageManager.getPackageInfo(COMPANION, 0).versionName } catch (_: PackageManager.NameNotFoundException) { "not installed" }
        return "VAN LINK TEST $v: $what\n${SimpleDateFormat("EEE yyyy-MM-dd h:mm a", Locale.US).format(Date())} · ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} · Companion $comp\n"
    }
    private fun save(c: Context, kind: String, text: String) {
        val f = File(dir(c), "$kind-${SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date())}.txt")
        f.writeText(text); lastFile = f
        reports(c).drop(20).forEach { it.delete() }
    }

    fun test(c: Context, dongles: List<Dongle>, dash: Double?): Boolean {
        val addrOf = HashMap<Way, Dongle>()
        return testWays(c, dongles.flatMap { d -> Radio.ways(c.applicationContext, d).onEach { addrOf[it] = d } }, addrOf, dash)
    }

    fun testWays(c: Context, ways: List<Way>, addrOf: Map<Way, Dongle>, dash: Double?): Boolean {
        val app = c.applicationContext
        return begin(Doing.TEST) {
            fresh(); outcome = null; steps.forEach { it.state = ""; it.note = "" }
            val t = Tester(ways, dash, ::say, { i, st, n -> steps[i].state = st; if (n.isNotEmpty()) steps[i].note = n; touch() }, { stop })
            val o = t.run()
            steps.forEach { if (it.state == "run") it.state = if (o.verdict == Verdict.STOPPED) "skip" else "bad" }
            val b = o.best; val w = o.way
            if (b != null && w != null) addrOf[w]?.let { d ->
                prefs(app).edit().putString("wKind", w.id).putString("wAddr", d.addr).putString("wName", d.name)
                    .putString("wMethod", b.m.id).putString("wSetup", b.setup.joinToString(",")).apply()
            }
            save(app, "test", head(app, "full test") + "\n" + t.summary(o) + "\n--- everything sent and received ---\n" + synchronized(lines) { lines.joinToString("\n") } + "\n")
            outcome = o
        }
    }

    /** The winning method from the last good test, if there is one. */
    class Winner(val way: Way, val method: Method, val setup: List<String>)
    fun winner(c: Context): Winner? {
        val p = prefs(c); val id = p.getString("wMethod", null) ?: return null
        val m = (Method.NARROW + Method.WIDE).firstOrNull { it.id == id } ?: return null
        return Winner(Radio.way(c.applicationContext, p.getString("wKind", "classic")!!, p.getString("wAddr", "")!!, p.getString("wName", "Adapter")!!), m, p.getString("wSetup", "")!!.split(","))
    }

    /** Runs inside DriveService so it keeps going while a map is on screen. */
    fun drive(c: Context, ended: () -> Unit): Boolean {
        val app = c.applicationContext; val w = winner(app) ?: return false
        return begin(Doing.DRIVE) {
            try {
                fresh()
                val d = DriveCheck(w.way, w.setup, w.method, ::say, { stop }); drive = d; driveWords = ""
                say("drive: started with ${w.method.name} over ${w.way.label}")
                d.run { touch() }
                driveWords = d.words()
                save(app, "drive", head(app, "drive check") + "\n${d.words()}\nLongest gap between good reads: ${d.longestGapMs / 1000} seconds\nMethod: ${w.method.id} over ${w.way.label}\nSetup: ${w.setup.joinToString(" ")} then ${w.method.request}\n\n" + synchronized(lines) { lines.joinToString("\n") } + "\n")
            } finally { ended() }
        }
    }

    fun scan(c: Context): Boolean { val app = c.applicationContext; return begin(Doing.SCAN) { found = Radio.findLe(app, 7000) } }

    /** One read-only request typed by hand. */
    fun console(c: Context, way: Way, proto: String, header: String, filter: String, cmd: String): Boolean {
        Guard.why(cmd)?.let { return false }
        return begin(Doing.CONSOLE) {
            if (synchronized(lines) { lines.isEmpty() }) t0 = System.currentTimeMillis()
            say(""); say("== By hand: $cmd to ${header.ifEmpty { "(default)" }} on protocol $proto")
            val l = way.open()
            try {
                val pre = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATST96", "ATSP$proto") + (if (header.isEmpty()) emptyList() else listOf("ATSH$header")) + if (filter.isEmpty()) emptyList() else listOf("ATCRA$filter")
                for (x in pre + cmd) {
                    if (stop) break
                    val r = l.send(x, 5000).trim().replace(Regex("[\\r\\n]+"), " | ").ifEmpty { "(nothing)" }
                    if (x == cmd || "OK" !in r) say("   $x → $r")
                    if (x == "ATZ") Thread.sleep(300)
                }
                l.send("ATSP0", 1000)
            } finally { l.close() }
        }
    }

    const val COMPANION = "com.aaronzandman.companion"
}

/** Keeps the drive check alive with the screen off or another app in front. */
class DriveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == "stop") { Job.stop(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("drive", "Drive check", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getService(this, 1, Intent(this, DriveService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "drive").setSmallIcon(R.drawable.ic_note).setContentTitle("Drive check running")
            .setContentText("Reading the odometer every 10 seconds").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", end).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, n)
        if (wake == null) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "linktest:drive").apply { acquire(4 * 60 * 60 * 1000L) }
        if (Job.doing != Job.Doing.DRIVE && !Job.drive(this) { stopSelf() }) stopSelf()
        return START_NOT_STICKY
    }
    override fun onDestroy() { try { wake?.release() } catch (_: Exception) {}; wake = null; if (Job.doing == Job.Doing.DRIVE) Job.stop(); super.onDestroy() }
}
