package com.aaronzandman.linktest

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Van Link Test: finds the best way to read this van's odometer through the OBD adapter.
 * It only ever reads (see Guard), and nothing leaves the phone unless you share a report.
 */
@SuppressLint("SetTextI18n", "MissingPermission")
class MainActivity : Activity() {
    private val NAVY = Color.parseColor("#1F3A5F"); private val INK = Color.parseColor("#1B1F24"); private val MUTED = Color.parseColor("#56616E")
    private val LINE = Color.parseColor("#D3DAE2"); private val PAPER = Color.parseColor("#F1F4F7")
    private val GREEN = Color.parseColor("#1B6E3C"); private val AMBER = Color.parseColor("#8A5300"); private val RED = Color.parseColor("#A32222")

    private val h = Handler(Looper.getMainLooper())
    private lateinit var scroll: ScrollView
    private lateinit var adapterBox: LinearLayout; private lateinit var findBtn: Button; private lateinit var dashIn: EditText
    private lateinit var runBtn: Button; private lateinit var runNote: TextView
    private lateinit var stepsCard: LinearLayout; private val stepRows = ArrayList<Pair<TextView, TextView>>()
    private lateinit var resultCard: LinearLayout
    private lateinit var driveBtn: Button; private lateinit var driveText: TextView
    private lateinit var logBtn: Button; private lateinit var logView: TextView
    private lateinit var consoleBox: LinearLayout; private lateinit var consoleBtn: Button; private lateinit var sendBtn: Button
    private lateinit var reportsBox: LinearLayout
    private val picked = HashSet<String>(); private var pickedOnce = false
    private var dongles: List<Dongle> = emptyList()
    private var drawn = -1; private var shownOutcome: Outcome? = null; private var shownDongles = ""; private var showLog = false; private var showConsole = false; private var shownReports = ""

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = NAVY
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(PAPER) }
        root.addView(text("Van Link Test", 20f, Color.WHITE, true).apply { setBackgroundColor(NAVY); setPadding(dp(16), dp(14), dp(16), dp(14)) })
        scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(40)) }
        scroll.addView(col); root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f)); setContentView(root)

        // ---------- set up ----------
        col.addView(card().apply {
            addView(text("Before you start", 16f, NAVY, true))
            addView(text("1. Start the engine and leave it running.\n2. Force-stop Companion. Only one app can use the adapter at a time.", 15f, INK).apply { setPadding(0, dp(4), 0, dp(4)) })
            if (installed(Job.COMPANION)) addView(btn("Open Companion's settings page", false) { appInfo(Job.COMPANION) })
        })
        col.addView(card().apply {
            addView(text("Adapter", 16f, NAVY, true))
            adapterBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }; addView(adapterBox)
            findBtn = btn("Find Bluetooth LE adapters nearby", false) { if (ready()) Job.scan(this@MainActivity) }; addView(findBtn)
            addView(text("Dashboard odometer, in miles", 16f, NAVY, true).apply { setPadding(0, dp(14), 0, 0); id = View.generateViewId() })
            addView(text("Recommended. It lets the test prove the number is right.", 14f, MUTED))
            dashIn = EditText(this@MainActivity).apply {
                hint = "e.g. 312"; textSize = 20f; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setSingleLine(); setTextColor(INK)
                contentDescription = "Dashboard odometer in miles"
            }
            addView(dashIn, LinearLayout.LayoutParams(-1, -2))
        })
        runBtn = btn("Run full test", true) { onRun() }.apply { textSize = 18f; minHeight = dp(56) }
        col.addView(runBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        runNote = text("Takes one to three minutes. It only reads and never changes anything in the van.", 14f, MUTED).apply { setPadding(dp(2), dp(6), 0, 0) }
        col.addView(runNote)

        // ---------- progress and result ----------
        stepsCard = card().apply {
            Tester.STEPS.forEach { s ->
                val mark = text("○", 17f, MUTED, true).apply { gravity = Gravity.CENTER_HORIZONTAL }
                val label = text(s, 15f, INK)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4))
                    addView(mark, LinearLayout.LayoutParams(dp(28), -2)); addView(label, LinearLayout.LayoutParams(0, -2, 1f))
                }); stepRows.add(mark to label)
            }; visibility = View.GONE
        }
        col.addView(stepsCard)
        resultCard = card().apply { visibility = View.GONE }; col.addView(resultCard)

        // ---------- drive check ----------
        col.addView(card().apply {
            addView(text("Drive check", 16f, NAVY, true))
            driveText = text("", 15f, INK).apply { setPadding(0, dp(4), 0, dp(4)) }; addView(driveText)
            driveBtn = btn("Start drive check", false) { onDrive() }; addView(driveBtn)
        })

        // ---------- log, console, reports ----------
        logBtn = btn("Show the live log", false) { showLog = !showLog; drawn = -1; draw() }
        col.addView(logBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        logView = text("", 12f, INK).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(dp(10), dp(10), dp(10), dp(10)); background = box(Color.WHITE, LINE); visibility = View.GONE }
        col.addView(logView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        consoleBtn = btn("Send one request by hand", false) { showConsole = !showConsole; drawn = -1; draw() }
        col.addView(consoleBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        consoleBox = console(); col.addView(consoleBox)
        col.addView(card().apply {
            addView(text("Saved reports", 16f, NAVY, true))
            reportsBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }; addView(reportsBox)
        })
        if (!Radio.allowed(this)) requestPermissions(wanted(), 1)
    }

    override fun onResume() { super.onResume(); shownDongles = ""; drawn = -1; h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }
    private val tick = object : Runnable { override fun run() { draw(); h.postDelayed(this, 250) } }

    // ---------- drawing ----------
    private fun draw() {
        val busy = Job.doing != Job.Doing.NOTHING
        drawAdapters()
        if (drawn == Job.version) return
        drawn = Job.version
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val testing = Job.doing == Job.Doing.TEST
        runBtn.text = if (testing) (if (Job.stopping) "Stopping…" else "Stop the test") else "Run full test"
        enable(runBtn, testing && !Job.stopping || !busy); enable(findBtn, !busy)
        findBtn.text = if (Job.doing == Job.Doing.SCAN) "Looking…" else "Find Bluetooth LE adapters nearby"
        stepsCard.visibility = if (Job.steps.any { it.state.isNotEmpty() }) View.VISIBLE else View.GONE
        Job.steps.forEachIndexed { i, s ->
            val (mark, label) = stepRows[i]
            val (sym, color) = when (s.state) { "run" -> "●" to NAVY; "ok" -> "✓" to GREEN; "warn" -> "!" to AMBER; "bad" -> "✕" to RED; "skip" -> "–" to MUTED; else -> "○" to MUTED }
            mark.text = sym; mark.setTextColor(color)
            label.text = Tester.STEPS[i] + if (s.note.isNotEmpty()) "\n${s.note}" else if (s.state == "run") "…" else ""
            label.setTextColor(if (s.state.isEmpty() || s.state == "skip") MUTED else INK)
        }
        val o = Job.outcome
        if (o !== shownOutcome) { shownOutcome = o; drawResult(o) }

        val win = Job.winner(this); val d = Job.drive; val driving = Job.doing == Job.Doing.DRIVE
        driveBtn.text = if (driving) (if (Job.stopping) "Stopping…" else "Stop and save") else "Start drive check"
        enable(driveBtn, driving && !Job.stopping || !busy && win != null)
        driveText.text = when {
            driving && d != null && d.reads > 0 -> "${d.lastKm?.let { "%.1f mi on the odometer\n".format(it / MI) } ?: ""}%.1f miles so far · ${d.good} of ${d.reads} reads · ${d.drops} dropped".format(d.miles)
            driving -> "Connecting…"
            Job.driveWords.isNotEmpty() -> "Last drive: ${Job.driveWords}"
            win != null -> "Reads the odometer every 10 seconds on a real trip, to confirm it climbs and the connection holds. Start it before you pull out. It keeps going while your map is open."
            else -> "Run the full test first. This uses the method that wins."
        }

        logBtn.text = if (showLog) "Hide the live log" else "Show the live log"; logView.visibility = if (showLog) View.VISIBLE else View.GONE
        if (showLog) logView.text = Job.tail(250).ifEmpty { "Nothing yet." }
        consoleBtn.text = if (showConsole) "Hide the request box" else "Send one request by hand"; consoleBox.visibility = if (showConsole) View.VISIBLE else View.GONE
        enable(sendBtn, !busy)
        drawReports()
    }

    private fun drawAdapters() {
        val on = Radio.isOn(this); val ok = Radio.allowed(this)
        val sig = "$on$ok" + Job.found.joinToString { it.addr } + picked.joinToString()
        if (sig == shownDongles) return
        val list = if (ok && on) (Radio.paired(this) + Job.found).distinctBy { it.addr } else emptyList()
        dongles = list
        if (!pickedOnce && list.isNotEmpty()) {
            pickedOnce = true; val last = Job.prefs(this).getStringSet("picked", null)
            picked.addAll(list.filter { if (last != null) it.addr in last else it.looksRight }.map { it.addr })
        }
        shownDongles = "$on$ok" + Job.found.joinToString { it.addr } + picked.joinToString()
        adapterBox.removeAllViews()
        when {
            !ok -> { adapterBox.addView(text("This app needs the Nearby devices permission to reach the adapter.", 15f, INK)); adapterBox.addView(btn("Allow", false) { askOrOpen() }) }
            !on -> adapterBox.addView(text("Bluetooth is off. Turn it on and come back.", 15f, RED))
            list.isEmpty() -> adapterBox.addView(text("No paired devices. Pair the adapter in Android's Bluetooth settings, or look for a Bluetooth LE one below.", 15f, INK))
            else -> {
                val (likely, rest) = list.partition { it.looksRight || it.addr in picked }
                likely.forEach { adapterBox.addView(check(it)) }
                if (likely.isEmpty()) adapterBox.addView(text("None of your paired devices looks like an OBD adapter. Tick it if it has a different name.", 15f, INK))
                if (rest.isNotEmpty()) {
                    val more = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = if (likely.isEmpty()) View.VISIBLE else View.GONE; rest.forEach { addView(check(it)) } }
                    if (likely.isNotEmpty()) adapterBox.addView(text("Other paired devices (${rest.size})", 14f, NAVY, true).apply { setPadding(dp(6), dp(12), dp(6), dp(12)); setOnClickListener { more.visibility = if (more.visibility == View.GONE) View.VISIBLE else View.GONE } })
                    adapterBox.addView(more)
                }
            }
        }
    }

    private fun check(d: Dongle) = CheckBox(this).apply {
        text = d.name + if (d.le && !d.classic) " (Bluetooth LE)" else ""; textSize = 16f; setTextColor(INK); isChecked = d.addr in picked; minHeight = dp(48)
        setOnCheckedChangeListener { _, on ->
            if (on) picked.add(d.addr) else picked.remove(d.addr)
            shownDongles = "${Radio.isOn(context)}${Radio.allowed(context)}" + Job.found.joinToString { it.addr } + picked.joinToString()
            Job.prefs(context).edit().putStringSet("picked", HashSet(picked)).apply()
        }
    }

    private fun drawResult(o: Outcome?) {
        resultCard.removeAllViews(); resultCard.visibility = if (o == null) View.GONE else View.VISIBLE
        if (o == null) return
        val tone = when (o.verdict) { Verdict.WORKS -> GREEN; Verdict.NO_ADAPTER, Verdict.NO_SIGNAL, Verdict.WRONG_VALUE -> RED; Verdict.STOPPED -> MUTED; else -> AMBER }
        resultCard.background = box(Color.WHITE, tone, 2)
        resultCard.addView(text(o.title, 19f, tone, true))
        resultCard.addView(text(o.meaning, 15f, INK).apply { setPadding(0, dp(6), 0, dp(8)) })
        resultCard.addView(text("Next", 15f, NAVY, true))
        resultCard.addView(text(o.next.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n"), 15f, INK).apply { setPadding(0, dp(2), 0, dp(6)) })
        Job.lastFile?.let { f -> resultCard.addView(pair(btn("Copy report", true) { copy(f) }, btn("Share report", false) { share(f) })) }
        resultCard.post { scroll.smoothScrollTo(0, stepsCard.top) }
    }

    private fun drawReports() {
        val list = Job.reports(this).take(8); val sig = list.joinToString { it.name }
        if (sig == shownReports && reportsBox.childCount > 0) return
        shownReports = sig; reportsBox.removeAllViews()
        if (list.isEmpty()) { reportsBox.addView(text("None yet. Every test and drive check is saved here.", 15f, MUTED)); return }
        for (f in list) reportsBox.addView(text((if (f.name.startsWith("drive")) "Drive check" else "Full test") + ", " + SimpleDateFormat("EEE MMM d, h:mm a", Locale.US).format(Date(f.lastModified())), 16f, NAVY).apply {
            setPadding(dp(4), dp(13), dp(4), dp(13)); setOnClickListener { openReport(f) }
        })
    }

    private fun openReport(f: File) {
        val all = f.readText()
        val v = ScrollView(this).apply { addView(text(all.substringBefore("--- everything").trim(), 13f, INK).apply { setPadding(dp(20), dp(12), dp(20), dp(12)); setTextIsSelectable(true) }) }
        AlertDialog.Builder(this).setView(v).setPositiveButton("Copy all") { _, _ -> copy(f) }.setNeutralButton("Share") { _, _ -> share(f) }.setNegativeButton("Close", null).show()
    }

    // ---------- console ----------
    private val targets = listOf(
        Triple("Engine computer (7E0)", "7E0", "7E8"), Triple("Brakes (760)", "760", "768"), Triple("Steering (730)", "730", "738"),
        Triple("Body (726)", "726", "72E"), Triple("Dashboard (720)", "720", "728"), Triple("Transmission (7E1)", "7E1", "7E9"),
        Triple("Everyone (7DF)", "7DF", ""), Triple("Adapter only", "", "")
    )
    private fun console() = card().apply {
        addView(text("Only reads are allowed, such as 22DD01 or ATRV. Anything that could change the van is blocked.", 14f, MUTED))
        val who = Spinner(this@MainActivity).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, targets.map { it.first }); minimumHeight = dp(48) }
        val pr = Spinner(this@MainActivity).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, PROTOS.map { it.label }); minimumHeight = dp(48) }
        addView(who); addView(pr)
        val cmd = EditText(this@MainActivity).apply { hint = "22DD01"; textSize = 18f; typeface = Typeface.MONOSPACE; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS }
        addView(cmd)
        sendBtn = btn("Send", false) {
            val c = Wire.squash(cmd.text.toString()); val bad = Guard.why(c); val p = PROTOS[pr.selectedItemPosition]; val t = targets[who.selectedItemPosition]
            val way = Job.winner(this@MainActivity)?.way ?: dongles.firstOrNull { it.addr in picked }?.let { Radio.ways(this@MainActivity, it).firstOrNull() }
            when {
                bad != null -> toast(bad)
                way == null -> toast("Tick your adapter first.")
                ready() -> { val wide = p.wide && t.second.isNotEmpty(); showLog = true
                    val n = if (t.second.isEmpty() || t.second == "7DF") "" else t.second
                    if (wide && n != "7E0" && t.second != "7DF") toast("With 29-bit addresses, only the engine computer and Everyone are supported.")
                    else Job.console(this@MainActivity, way, p.code, if (!wide) t.second else if (n == "7E0") "DA10F1" else "DB33F1", if (!wide) t.third else if (n == "7E0") "18DAF110" else "", c) }
            }
        }
        addView(sendBtn); visibility = View.GONE
    }

    // ---------- actions ----------
    private fun ready(): Boolean {
        if (!Radio.allowed(this)) { askOrOpen(); return false }
        if (!Radio.isOn(this)) { toast("Turn Bluetooth on first."); return false }
        return true
    }

    private fun onRun() {
        if (Job.doing == Job.Doing.TEST) { Job.stop(); return }
        if (!ready()) return
        val use = dongles.filter { it.addr in picked }
        if (use.isEmpty()) { toast("Tick the adapter you want to test."); return }
        val typed = dashIn.text.toString().trim(); val dash = typed.toDoubleOrNull()
        if (typed.isNotEmpty() && (dash == null || dash <= 0)) { toast("Check the odometer number."); return }
        dashIn.clearFocus(); getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(dashIn.windowToken, 0)
        if (Job.test(this, use, dash)) scroll.post { scroll.smoothScrollTo(0, runBtn.top) }
    }

    private fun onDrive() {
        if (Job.doing == Job.Doing.DRIVE) { Job.stop(); return }
        if (!ready()) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && !Job.prefs(this).getBoolean("askedNote", false)) {
            Job.prefs(this).edit().putBoolean("askedNote", true).apply(); requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2); return
        }
        startDrive()
    }
    private fun startDrive() { try { startForegroundService(Intent(this, DriveService::class.java)) } catch (e: Exception) { toast("Couldn't start: ${e.message}") } }

    private fun wanted() = Radio.perms().toTypedArray()
    private fun askOrOpen() { if (Job.prefs(this).getBoolean("denied", false) && wanted().none { shouldShowRequestPermissionRationale(it) }) appInfo(packageName) else requestPermissions(wanted(), 1) }
    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (code == 2) { startDrive(); return }
        if (!Radio.allowed(this)) Job.prefs(this).edit().putBoolean("denied", true).apply()
        shownDongles = ""; draw()
    }

    private fun copy(f: File) {
        var t = f.readText(); val cut = t.length > 180_000; if (cut) t = t.take(180_000) + "\n(cut here; share the file for the rest)"
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Van Link Test", t))
        toast(if (cut) "Copied the first part. Share the file for all of it." else "Report copied. Paste it to Claude.")
    }
    private fun share(f: File) = try {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, f.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share the report"))
    } catch (e: Exception) { toast("Couldn't share: ${e.message}") }

    private fun installed(pkg: String) = try { packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }
    private fun appInfo(pkg: String) = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- building blocks ----------
    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply { text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD); setLineSpacing(dp(2).toFloat(), 1f) }
    private fun box(fill: Int, edge: Int, w: Int = 1) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(10).toFloat(); setStroke(dp(w), edge) }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)); background = box(Color.WHITE, LINE)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }
    private fun btn(t: String, primary: Boolean, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f; minHeight = dp(48); stateListAnimator = null; setOnClickListener { on() }
        setTextColor(if (primary) Color.WHITE else NAVY); background = box(if (primary) NAVY else Color.WHITE, NAVY)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }
    private fun enable(b: Button, on: Boolean) { b.isEnabled = on; b.alpha = if (on) 1f else 0.45f }
    private fun pair(a: View, b: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(a, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4); topMargin = dp(8) }); addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); topMargin = dp(8) })
    }
}
