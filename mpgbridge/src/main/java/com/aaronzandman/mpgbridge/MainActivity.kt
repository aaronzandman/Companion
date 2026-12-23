package com.aaronzandman.mpgbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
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
    private lateinit var tripsBox: LinearLayout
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

        tripsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tripsWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tripsWrap.addView(body("Tap a trip to edit it before sending. \u2713 Logged trips can be resent."))
        tripsWrap.addView(tripsBox)
        tripsWrap.addView(btn("Clear all \u2018logged\u2019 marks") { Trips.clearDone(this); renderTrips(); toast("All marked not-logged.") })
        col.addView(card("Preview & edit", tripsWrap))

        val impBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        impBox.addView(body("Import a batch of trips from a CSV log \u2014 each row is one trip. Replaces the current list."))
        impBox.addView(btn("Import CSV file") { pickCsvFile() })
        impBox.addView(btn("Paste CSV") { pasteCsv() })
        impBox.addView(btn("Show the CSV format") { showCsvFormat() })
        col.addView(card("Import a log (CSV)", impBox))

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
        renderTrips()
        val tp = Trips.targetPkg(this)
        targetLine.text = if (tp.isEmpty()) "No app picked yet." else "Target app: ${labelFor(tp)}  ($tp)"
        val on = BridgeService.isEnabled(this)
        a11yLine.text = if (on) "\u2713 Accessibility is on." else "\u26A0 Accessibility is off \u2014 turn it on for \u201CMPG Bridge.\u201D"
        a11yLine.setTextColor(if (on) green else amber)
        inspectBtn.text = if (BridgeService.inspectArmed) "Disarm inspect" else "Arm inspect"
        status.text = BridgeService.statusText()
    }

    // ---- CSV import ----
    private val reqCsv = 7001
    private fun pickCsvFile() {
        val it = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
        try { startActivityForResult(it, reqCsv) } catch (e: Exception) { toast("No file picker available \u2014 use Paste CSV.") }
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCsv && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            val text = try { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } } catch (e: Exception) { null }
            if (text == null) { toast("Couldn't read that file."); return }
            doImport(text)
        }
    }
    private fun pasteCsv() {
        val input = EditText(this).apply { hint = "Paste CSV here, including the header row"; minLines = 6; gravity = Gravity.TOP }
        AlertDialog.Builder(this).setTitle("Paste CSV").setView(wrap(input))
            .setPositiveButton("Import") { _, _ -> doImport(input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }
    private fun doImport(text: String) {
        try {
            val payload = CsvImport.parse(text)
            Trips.save(this, payload.toString())
            refresh()
            toast("Imported ${Trips.count(this)} trip(s). Review below, then Run.")
        } catch (e: CsvImport.CsvError) {
            AlertDialog.Builder(this).setTitle("Import failed").setMessage(e.message).setPositiveButton("OK", null).show()
        } catch (e: Exception) {
            AlertDialog.Builder(this).setTitle("Import failed").setMessage("Couldn't parse that CSV. Check the header row and try again.").setPositiveButton("OK", null).show()
        }
    }
    private fun showCsvFormat() {
        val fmt = "Header row required; column order doesn't matter; extra columns are ignored.\n\n" +
            "\u2022 date \u2014 MM/DD/YYYY (or YYYY-MM-DD)\n" +
            "\u2022 purpose \u2014 text; put \u201Cstore #SO\u201D here\n" +
            "\u2022 end \u2014 ending odometer (number)\n" +
            "\u2022 personal \u2014 yes/no (blank = business)\n" +
            "\u2022 start \u2014 optional (the Bridge reads MPG\u2019s live Start and leaves it alone)\n\n" +
            "Rows must be in the order you drove them.\n\nExample:\n" +
            "date,purpose,end,personal\n" +
            "12/16/2026,1596 #801652797,4237,no\n" +
            "12/16/2026,2025 #801652149,4266,no\n" +
            "12/16/2026,End of day,4270,yes"
        val tv = TextView(this).apply { text = fmt; typeface = Typeface.MONOSPACE; textSize = 12f; setTextColor(Color.parseColor("#222222")) }
        AlertDialog.Builder(this).setTitle("CSV format").setView(wrap(tv)).setPositiveButton("OK", null).show()
    }
    private fun wrap(v: View): View = ScrollView(this).apply { setPadding(dp(18), dp(8), dp(18), 0); addView(v) }

    // ---- preview list ----
    private fun renderTrips() {
        tripsBox.removeAllViews()
        val list = Trips.list(this)
        if (list.length() == 0) { tripsBox.addView(body("No trips yet. Send a day from Companion.")); return }
        for (i in 0 until list.length()) tripsBox.addView(tripRow(i, list.getJSONObject(i)))
    }

    private fun tripRow(i: Int, t: JSONObject): View {
        val key = t.optString("key")
        val done = Trips.isDone(this, key)
        val skip = t.optBoolean("skip")
        val personal = t.optBoolean("personal")
        val start = if (t.has("estStart")) t.optInt("estStart").toString() else "?"
        val end = Trips.previewEnd(t)?.toString() ?: "?"
        val miles = t.optInt("miles", 0)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (skip) Color.parseColor("#ECECEC") else Color.WHITE); cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#E1E5E3"))
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener { editTrip(i) }
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply {
            text = t.optString("purpose").ifEmpty { "(no purpose)" }
            textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#1A1A1A"))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        val statusTxt = if (done) "\u2713 Logged" else if (skip) "Skipped" else "Pending"
        val statusCol = if (done) green else if (skip) Color.parseColor("#999999") else amber
        head.addView(TextView(this).apply { text = statusTxt; textSize = 12f; setTypeface(typeface, Typeface.BOLD); setTextColor(statusCol) })
        row.addView(head)
        row.addView(TextView(this).apply {
            text = "$start \u2192 $end  \u00B7  $miles mi  \u00B7  ${if (personal) "Personal" else "Business"}"
            textSize = 13f; setTextColor(Color.parseColor("#5A5A5A")); setPadding(0, dp(2), 0, 0)
        })
        if (done) row.addView(Button(this).apply {
            text = "Resend this day"; isAllCaps = false; textSize = 13f
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) }
            setOnClickListener { Trips.undoDone(this@MainActivity, key); renderTrips(); toast("Will log again on the next run.") }
        })
        return row
    }

    private fun editTrip(i: Int) {
        val t = Trips.tripAt(this, i) ?: return
        val pad = dp(18)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, 0) }
        box.addView(TextView(this).apply { text = "Purpose / Description"; textSize = 12f; setTextColor(green) })
        val purpose = EditText(this).apply { setText(t.optString("purpose")); setSingleLine() }
        box.addView(purpose)
        box.addView(TextView(this).apply { text = "End odometer (blank = start + ${t.optInt("miles", 0)} mi)"; textSize = 12f; setTextColor(green); setPadding(0, dp(10), 0, 0) })
        val end = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(if (!t.isNull("endOdo")) t.optInt("endOdo").toString() else "")
            hint = Trips.previewEnd(t)?.toString() ?: ""
        }
        box.addView(end)
        val personalSw = android.widget.Switch(this).apply { text = "For personal use"; isChecked = t.optBoolean("personal"); setPadding(0, dp(12), 0, 0) }
        box.addView(personalSw)
        val skipCb = CheckBox(this).apply { text = "Skip this trip (don't send)"; isChecked = t.optBoolean("skip") }
        box.addView(skipCb)

        val b = AlertDialog.Builder(this).setTitle("Edit trip").setView(box)
            .setPositiveButton("Save") { _, _ ->
                Trips.updateTrip(this, i) { o ->
                    o.put("purpose", purpose.text.toString().trim())
                    val e = end.text.toString().trim().toIntOrNull()
                    if (e != null) o.put("endOdo", e) else o.put("endOdo", JSONObject.NULL)
                    o.put("personal", personalSw.isChecked)
                    o.put("skip", skipCb.isChecked)
                }
                renderTrips()
            }
            .setNegativeButton("Cancel", null)
        if (Trips.isDone(this, t.optString("key")))
            b.setNeutralButton("Resend") { _, _ -> Trips.undoDone(this, t.optString("key")); renderTrips() }
        b.show()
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
