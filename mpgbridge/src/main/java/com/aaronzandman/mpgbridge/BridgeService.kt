package com.aaronzandman.mpgbridge

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Drives the native company MPG app for one day's trips, read from Companion via [Trips].
 *
 * Flow per trip:  Dashboard → tap "Log New Trip" → New Trip form → read the Start odometer the app pre-filled,
 * work out End (Companion's endOdo, or Start + miles), fill Purpose / End / Personal / Date, LEAVE Start alone,
 * then wait for you to tap Save (unless auto-save is on). When MPG returns to the Dashboard the next trip opens.
 * If Start == End (a zero-mile trip) it is cancelled and skipped, never logged.
 *
 * The on-screen labels below come from the MPG screenshots; the exact ids are confirmed with Inspect mode and
 * can be overridden at runtime (prefs "sel") so selectors can be fixed without a rebuild.
 */
class BridgeService : AccessibilityService() {

    // ---- provisional selectors (visible text from the MPG app) ----
    private object Sel {
        val logNewTrip = listOf("Log New Trip")
        val newTripTitle = listOf("New Trip")
        val purposeLabel = listOf("Purpose", "Description")
        val startLabel = listOf("Start")
        val endLabel = listOf("End")
        val personalLabel = listOf("For Personal Use", "Personal Use")
        val dateLabel = listOf("Date Of Trip", "Date of Trip", "Date")
        val save = listOf("Save")
        val cancel = listOf("Cancel")
    }

    private val main = Handler(Looper.getMainLooper())
    private val df = SimpleDateFormat("h:mm:ss a", Locale.US)

    // run state
    @Volatile private var running = false
    private var idx = 0
    private var filledForIdx = -1      // which trip index is filled and awaiting Save (-1 = none)
    private var expectSaveForIdx = -1  // trip to mark "logged" when we next land on the Dashboard
    private var actToken = 0
    @Volatile private var opening = false   // tapped "Log New Trip", waiting for the form to appear

    override fun onServiceConnected() {
        instance = this
        log("Accessibility connected. Ready.")
    }

    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!running && !inspectArmed) return
        // Debounce the flood of content-changed events; act on the settled screen.
        val token = ++actToken
        main.postDelayed({ if (token == actToken) act() }, 350)
    }

    private fun act() {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return
        val pkg = root.packageName?.toString() ?: ""
        if (inspectArmed && pkg != packageName) captureInspect(root, pkg)
        if (!running) return
        if (pkg == packageName) return                 // ignore our own UI
        val target = Trips.targetPkg(this)
        if (target.isNotEmpty() && pkg != target) return
        when {
            // The New Trip form: it has a Purpose field AND the "For Personal Use?" row. (Don't test the title
            // "New Trip" — the Dashboard's "Log New Trip" button contains that substring.)
            findEditableByLabel(root, Sel.purposeLabel) != null && hasText(root, Sel.personalLabel) -> onNewTrip(root)
            hasText(root, Sel.logNewTrip) -> onDashboard(root)
        }
    }

    // ---- Dashboard: advance and open the next trip ----
    private fun onDashboard(root: AccessibilityNodeInfo) {
        if (opening) return   // we already tapped Log New Trip; wait for the form instead of tapping again
        if (expectSaveForIdx >= 0) {
            val t = tripAt(expectSaveForIdx)
            if (t != null) { Trips.markDone(this, t.optString("key")); log("Trip ${expectSaveForIdx + 1} logged.") }
            expectSaveForIdx = -1
        }
        filledForIdx = -1
        idx = nextUnfinished(if (idx < 0) 0 else idx)
        if (idx >= Trips.count(this)) { finish("All trips handled. Check MPG's list."); return }
        val btn = findClickableByText(root, Sel.logNewTrip)
        if (btn != null && click(btn)) { opening = true; log("Opening trip ${idx + 1} of ${Trips.count(this)}\u2026"); notify("Opening trip ${idx + 1}\u2026") }
    }

    // ---- New Trip form: read Start, fill the rest, leave Start ----
    private fun onNewTrip(root: AccessibilityNodeInfo) {
        opening = false
        if (idx >= Trips.count(this)) return
        if (filledForIdx == idx) return                // already handled this screen instance
        val t = tripAt(idx) ?: return

        val startNode = findStartField(root)
        val start = startNode?.text?.toString()?.filter { it.isDigit() }?.toIntOrNull()
        val end: Int? = when {
            !t.isNull("endOdo") -> t.optInt("endOdo")
            start != null -> start + t.optInt("miles", 0)
            else -> null
        }

        // skip-if-zero: a trip with no miles is cancelled, never logged. Mark it handled so it isn't retried.
        if (start != null && end != null && start == end) {
            log("Trip ${idx + 1} is 0 miles (start = end = $start) \u2014 skipping.")
            Trips.markDone(this, t.optString("key"))
            filledForIdx = idx          // don't re-fire on this closing sheet
            expectSaveForIdx = -1
            val cancel = findClickableByText(root, Sel.cancel)
            if (cancel == null || !click(cancel)) performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }

        var filled = "Trip ${idx + 1}: "
        findEditableByLabel(root, Sel.purposeLabel)?.let { setText(it, t.optString("purpose").take(100)); filled += "purpose\u2713 " }
        val endNode = findEndField(root)
        if (end != null && endNode != null) { setText(endNode, end.toString()); filled += "end $end\u2713 " }
        setPersonal(root, t.optBoolean("personal"))
        filled += if (t.optBoolean("personal")) "personal\u2713 " else ""

        // Date is a date-PICKER (not typeable), so read what MPG shows and flag only if it's the wrong day.
        val date = Trips.date(this)
        var dateNote = ""
        val want = String.format(Locale.US, "%02d/%02d/%04d", date.optInt("m"), date.optInt("d"), date.optInt("y"))
        val dn = findEditableByLabel(root, Sel.dateLabel)
        val shown = dn?.text?.toString()?.trim() ?: ""
        if (date.has("m") && shown.isNotEmpty() && shown != want)
            dateNote = " \u26A0 MPG shows $shown \u2014 open its date picker and set $want."
        else if (shown == want) filled += "date\u2713 "

        filledForIdx = idx
        expectSaveForIdx = idx
        val startMsg = if (start != null) "start $start (from MPG)" else "start: left as-is"
        log("Filled trip ${idx + 1}: $startMsg \u2192 end ${end ?: "?"}.$dateNote")

        // sanity check against what Companion expected
        val est = t.opt("estStart")
        if (start != null && est is Number && Math.abs(start - est.toInt()) > 2)
            log("Note: Companion expected ~${est.toInt()} at the start; MPG shows $start. Fix in MPG if its number is wrong.")

        if (Trips.autoSave(this)) {
            val save = findClickableByText(root, Sel.save)
            if (save != null && click(save)) { log("Auto-saved trip ${idx + 1}."); notify("Saved trip ${idx + 1}") }
            else log("Couldn't find Save \u2014 tap it yourself.")
        } else {
            notify("Trip ${idx + 1} filled \u2014 check & tap Save")
            log("$filled\nCheck the fields and tap Save. (Start is left alone.)")
        }
    }

    // ---- public control (called from MainActivity) ----
    fun beginRun(): String {
        val n = Trips.count(this)
        if (n == 0) return "No trips to log. Send a day from Companion first."
        val target = Trips.targetPkg(this)
        if (target.isEmpty()) return "Pick the MPG app first."
        running = true; filledForIdx = -1; expectSaveForIdx = -1; opening = false
        idx = nextUnfinished(0)
        if (idx >= n) { running = false; return "Every trip for this day is already logged." }
        log("Run started: ${n - idx} trip(s) to go. Opening the MPG app\u2026")
        val launch = packageManager.getLaunchIntentForPackage(target)
        if (launch == null) { running = false; return "Can't open that app. Re-pick it in settings." }
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return "Running. Switch to the MPG app if it doesn't come up."
    }

    fun stopRun() { running = false; filledForIdx = -1; expectSaveForIdx = -1; opening = false; log("Stopped."); notify(null) }
    private fun finish(msg: String) { running = false; opening = false; log(msg); notify(null) }

    private fun nextUnfinished(from: Int): Int {
        var i = from
        val list = Trips.list(this)
        while (i < list.length() && Trips.isDone(this, list.getJSONObject(i).optString("key"))) i++
        return i
    }
    private fun tripAt(i: Int): JSONObject? = Trips.list(this).let { if (i in 0 until it.length()) it.getJSONObject(i) else null }

    // ---- Inspect: snapshot the current screen's node tree to a file for tuning ----
    private var lastInspectSig = ""
    private fun captureInspect(root: AccessibilityNodeInfo, pkg: String) {
        val sb = StringBuilder()
        dump(root, 0, sb)
        val body = sb.toString()
        val sig = pkg + "|" + body.length
        if (sig == lastInspectSig) return
        lastInspectSig = sig
        val header = "\n==== ${df.format(System.currentTimeMillis())}  pkg=$pkg ====\n"
        try {
            val dir = File(filesDir, "inspect").apply { mkdirs() }
            File(dir, "inspect.txt").appendText(header + body)
        } catch (_: Exception) {}
        lastInspect = header + body
        log("Captured screen: $pkg (${body.lines().size} nodes).")
    }

    private fun dump(n: AccessibilityNodeInfo?, depth: Int, sb: StringBuilder) {
        if (n == null) return
        val pad = "  ".repeat(depth)
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
        val id = n.viewIdResourceName?.substringAfterLast('/') ?: ""
        val txt = n.text?.toString() ?: ""
        val hint = try { n.hintText?.toString() ?: "" } catch (_: Exception) { "" }
        val desc = n.contentDescription?.toString() ?: ""
        val flags = buildString {
            if (n.isClickable) append("click "); if (n.isEditable) append("edit ")
            if (n.isCheckable) append("checkable "); if (n.isChecked) append("checked ")
        }
        sb.append(pad).append(cls)
        if (id.isNotEmpty()) sb.append(" #").append(id)
        if (txt.isNotEmpty()) sb.append("  text=\"").append(txt.take(60)).append('"')
        if (hint.isNotEmpty()) sb.append("  hint=\"").append(hint.take(40)).append('"')
        if (desc.isNotEmpty()) sb.append("  desc=\"").append(desc.take(40)).append('"')
        if (flags.isNotEmpty()) sb.append("  [").append(flags.trim()).append(']')
        sb.append('\n')
        for (i in 0 until n.childCount) dump(n.getChild(i), depth + 1, sb)
    }

    // ---- node helpers ----
    private fun collect(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) { if (n == null) return; out.add(n); for (i in 0 until n.childCount) walk(n.getChild(i)) }
        walk(root); return out
    }
    private fun textOf(n: AccessibilityNodeInfo): String {
        val t = n.text?.toString() ?: ""; val d = n.contentDescription?.toString() ?: ""
        val h = try { n.hintText?.toString() ?: "" } catch (_: Exception) { "" }
        return "$t \u241F $d \u241F $h"
    }
    private fun matches(s: String, any: List<String>) = any.any { s.contains(it, ignoreCase = true) }
    private fun hasText(root: AccessibilityNodeInfo, any: List<String>) =
        collect(root).any { matches(it.text?.toString() ?: "", any) || matches(it.contentDescription?.toString() ?: "", any) }

    private fun findClickableByText(root: AccessibilityNodeInfo, any: List<String>): AccessibilityNodeInfo? {
        val all = collect(root)
        return all.firstOrNull { (it.isClickable) && matches(textOf(it), any) }
            ?: all.firstOrNull { matches(it.text?.toString() ?: "", any) || matches(it.contentDescription?.toString() ?: "", any) }
    }
    /** This MPG app is Jetpack Compose: each field's floating label (Start / End / Purpose / Date Of Trip) is a
     *  CHILD TextView of the field, not the field's own text/hint. So match on the field plus its descendants. */
    private fun labelText(n: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        for (node in collect(n)) {
            node.text?.let { sb.append(it).append(' ') }
            node.contentDescription?.let { sb.append(it).append(' ') }
            try { node.hintText?.let { sb.append(it).append(' ') } } catch (_: Exception) {}
        }
        return sb.toString()
    }
    private fun editableFields(root: AccessibilityNodeInfo) =
        collect(root).filter { it.isEditable || (it.className?.contains("EditText") == true) }
    private fun findEditableByLabel(root: AccessibilityNodeInfo, label: List<String>): AccessibilityNodeInfo? =
        editableFields(root).firstOrNull { matches(labelText(it), label) }
    /** Start = the field labelled Start; its own text holds the pre-filled odometer. */
    private fun findStartField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        findEditableByLabel(root, Sel.startLabel)?.let { return it }
        return editableFields(root).firstOrNull { it.text?.toString()?.trim()?.toIntOrNull() != null }
    }
    private fun findEndField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // Prefer the field whose label is exactly End (not "Ending Odometer" header, which isn't a field).
        editableFields(root).firstOrNull { it.isEditable && matches(labelText(it), Sel.endLabel) && !matches(labelText(it), Sel.startLabel) }?.let { return it }
        val start = findStartField(root)
        return editableFields(root).firstOrNull { it.isEditable && it != start && it.text?.toString().isNullOrBlank() }
    }
    private fun setPersonal(root: AccessibilityNodeInfo, want: Boolean) {
        val sw = collect(root).firstOrNull { (it.isCheckable || it.className?.contains("Switch") == true) } ?: return
        if (sw.isChecked != want) { if (!click(sw)) sw.parent?.let { click(it) } }
    }
    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle(); args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) { false }
    }
    private fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) { if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK); n = n.parent }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // ---- status / notifications ----
    private fun log(msg: String) {
        val line = "${df.format(System.currentTimeMillis())}  $msg"
        synchronized(lines) { lines.add(line); while (lines.size > 60) lines.removeAt(0) }
        main.post { listener?.invoke() }
        if (running) notify(msg.lines().first().take(80))
    }
    private fun notify(text: String?) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (text == null) { nm.cancel(NOTE_ID); return }
        if (android.os.Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHAN, "MPG Bridge", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHAN)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("MPG Bridge").setContentText(text).setOnlyAlertOnce(true).setOngoing(running).build()
        nm.notify(NOTE_ID, n)
    }

    companion object {
        @Volatile var instance: BridgeService? = null
        @Volatile var inspectArmed = false
        @Volatile var lastInspect = ""
        val lines = ArrayList<String>()
        var listener: (() -> Unit)? = null
        private const val CHAN = "mpgbridge"
        private const val NOTE_ID = 42

        fun isEnabled(c: Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(c.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return flat.split(':').any { it.contains(c.packageName) && it.contains("BridgeService") }
        }
        fun statusText(): String = synchronized(lines) { if (lines.isEmpty()) "Idle." else lines.takeLast(14).joinToString("\n") }
    }
}
