package com.aaronzandman.mpgbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * MPG Bridge home screen. Receives the day's trips from Companion (intent extra "data"), lets you pick the
 * target MPG app, turn on accessibility, inspect a screen for tuning, and run the auto-fill.
 */
class MainActivity : Activity() {

    private val green = Color.parseColor("#1F6B4F")
    private val amber = Color.parseColor("#B45309")
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var targetLine: TextView
    private lateinit var a11yLine: TextView
    private lateinit var inspectBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntake(intent)
        buildUi()
        Thread { try { Updater.check(this, 6 * 3600_000L) } catch (_: Exception) {}; runOnUiThread { refresh() } }.start()
    }

    override fun onNewIntent(intent: Intent?) { super.onNewIntent(intent); handleIntake(intent); refresh() }

    override fun onResume() {
        super.onResume()
        BridgeService.listener = { runOnUiThread { refresh() } }
        refresh()
    }
    override fun onPause() { super.onPause(); BridgeService.listener = null }

    /** Companion sends the same trips JSON it builds for its own MPG filler. */
    private fun handleIntake(intent: Intent?) {
        val data = intent?.getStringExtra("data") ?: return
        Trips.save(this, data)
        Toast.makeText(this, "Received ${Trips.count(this)} trip(s) from Companion.", Toast.LENGTH_LONG).show()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(green); setPadding(dp(16), dp(18), dp(16), dp(14))
        }
        header.addView(TextView(this).apply { text = "MPG Bridge"; setTextColor(Color.WHITE); textSize = 22f; setTypeface(typeface, Typeface.BOLD) })
        header.addView(TextView(this).apply { text = "Fills the MPG app from Companion's day log"; setTextColor(Color.parseColor("#D7EFE4")); textSize = 13f })
        root.addView(header)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(24)) }

        summary = body(""); col.addView(card("The day's trips", summary))
        targetLine = body(""); a11yLine = body("")
        val setup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setup.addView(a11yLine)
        setup.addView(btn("Turn on accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        setup.addView(space())
        setup.addView(targetLine)
        setup.addView(btn("Pick the MPG app") { pickApp() })
        col.addView(card("Setup", setup))

        val runBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        runBox.addView(btn("Run \u2014 fill the day's trips") { run() }.apply { setBackgroundColor(green); setTextColor(Color.WHITE) })
        runBox.addView(btn("Stop") { BridgeService.instance?.stopRun(); refresh() })
        runBox.addView(toggleRow("Auto-save each trip (off = you tap Save)", Trips.autoSave(this)) { Trips.setAutoSave(this, it) })
        col.addView(card("Run", runBox))

        val insBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        insBox.addView(body("For tuning: arm inspect, open the MPG Dashboard and a New Trip screen, then share the dump."))
        inspectBtn = btn("Arm inspect") { toggleInspect() }
        insBox.addView(inspectBtn)
        insBox.addView(btn("Share the dump") { shareDump() })
        insBox.addView(btn("Clear the dump") { File(File(filesDir, "inspect"), "inspect.txt").delete(); BridgeService.lastInspect = ""; toast("Cleared.") })
        col.addView(card("Inspect (tuning)", insBox))

        status = body(""); status.typeface = Typeface.MONOSPACE; status.textSize = 12f
        col.addView(card("Status", status))

        val sv = ScrollView(this); sv.addView(col)
        root.addView(sv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun refresh() {
        summary.text = Trips.summary(this)
        val tp = Trips.targetPkg(this)
        targetLine.text = if (tp.isEmpty()) "No app picked yet." else "Target app: ${labelFor(tp)}  ($tp)"
        val on = BridgeService.isEnabled(this)
        a11yLine.text = if (on) "\u2713 Accessibility is on." else "\u26A0 Accessibility is off \u2014 turn it on for \u201CMPG Bridge.\u201D"
        a11yLine.setTextColor(if (on) green else amber)
        inspectBtn.text = if (BridgeService.inspectArmed) "Disarm inspect" else "Arm inspect"
        status.text = BridgeService.statusText()
    }

    private fun run() {
        if (!BridgeService.isEnabled(this)) { toast("Turn on accessibility first."); return }
        val svc = BridgeService.instance
        if (svc == null) { toast("Accessibility service not connected yet. Toggle it off/on."); return }
        toast(svc.beginRun()); refresh()
    }

    private fun toggleInspect() {
        BridgeService.inspectArmed = !BridgeService.inspectArmed
        if (BridgeService.inspectArmed && !BridgeService.isEnabled(this)) toast("Turn on accessibility too.")
        toast(if (BridgeService.inspectArmed) "Inspect armed \u2014 open the MPG screens." else "Inspect off.")
        refresh()
    }

    private fun shareDump() {
        val f = File(File(filesDir, "inspect"), "inspect.txt")
        if (!f.exists() || f.length() == 0L) { toast("Nothing captured yet. Arm inspect and open the MPG screens."); return }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share inspect dump"))
    }

    private fun pickApp() {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
            .map { it.activityInfo.packageName to (it.loadLabel(pm)?.toString() ?: it.activityInfo.packageName) }
            .distinctBy { it.first }
        val hint = listOf("mpg", "mileage", "field force", "fieldforce", "publix")
        val sorted = apps.sortedWith(compareByDescending<Pair<String, String>> { (p, l) -> hint.any { (p + l).contains(it, true) } }.thenBy { it.second.lowercase() })
        val labels = sorted.map { "${it.second}\n${it.first}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Pick the MPG app")
            .setItems(labels) { _, i -> Trips.setTargetPkg(this, sorted[i].first); refresh() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun labelFor(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    // ---- tiny view helpers ----
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun body(t: String) = TextView(this).apply { text = t; textSize = 14f; setTextColor(Color.parseColor("#222222")); setPadding(0, dp(2), 0, dp(6)) }
    private fun btn(t: String, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        setOnClickListener { on() }
    }
    private fun space() = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(8)) }
    private fun card(title: String, content: View): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#F4F6F5")); cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#E1E5E3"))
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        box.addView(TextView(this).apply { text = title; textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(green); setPadding(0, 0, 0, dp(6)) })
        box.addView(content)
        return box
    }
    private fun toggleRow(label: String, initial: Boolean, on: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, 0) }
        row.addView(TextView(this).apply { text = label; textSize = 14f; setTextColor(Color.parseColor("#222222")); layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) })
        val sw = android.widget.Switch(this).apply { isChecked = initial; setOnCheckedChangeListener { _, v -> on(v) } }
        row.addView(sw)
        return row
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
}
