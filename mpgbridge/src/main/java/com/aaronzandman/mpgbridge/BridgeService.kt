package com.aaronzandman.mpgbridge

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
        val ok = listOf("OK")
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
    private var dateTarget: IntArray? = null    // [y,m,d] we're steering the date picker toward
    private var awaitFinalizeForIdx = -1        // form filled, came back from the date picker: still need to save/wait
    private var dateNavSteps = 0                // guard against looping in the month picker

    private val MONTHS = listOf("January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December")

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
            // Date picker open (we steered it there): navigate month + day + OK.
            dateTarget != null && isDatePicker(root) -> onDatePicker(root)
            // The New Trip form: it has a Purpose field AND the "For Personal Use?" row. (Don't test the title
            // "New Trip" — the Dashboard's "Log New Trip" button contains that substring.)
            findEditableByLabel(root, Sel.purposeLabel) != null && hasText(root, Sel.personalLabel) -> onNewTrip(root)
            hasText(root, Sel.logNewTrip) -> onDashboard(root)
        }
    }

    private fun isDatePicker(root: AccessibilityNodeInfo): Boolean =
        hasText(root, listOf("Select date")) || collect(root).any { it.contentDescription?.toString()?.contains("Change to next month") == true }

    // ---- Dashboard: advance and open the next trip ----
    private fun onDashboard(root: AccessibilityNodeInfo) {
        if (opening) return   // we already tapped Log New Trip; wait for the form instead of tapping again
        if (expectSaveForIdx >= 0) {
            val t = tripAt(expectSaveForIdx)
            if (t != null) { Trips.markDone(this, t.optString("key")); log("Trip ${expectSaveForIdx + 1} logged.") }
            expectSaveForIdx = -1
        }
        filledForIdx = -1; awaitFinalizeForIdx = -1; dateTarget = null
        idx = nextUnfinished(if (idx < 0) 0 else idx)
        if (idx >= Trips.count(this)) { finish("All trips handled. Check MPG's list."); return }
        val btn = findClickableByText(root, Sel.logNewTrip)
        if (btn != null && click(btn)) { opening = true; log("Opening trip ${idx + 1} of ${Trips.count(this)}\u2026"); notify("Opening trip ${idx + 1}\u2026") }
    }

    // ---- New Trip form: read Start, fill the rest, leave Start, drive the date picker ----
    private fun onNewTrip(root: AccessibilityNodeInfo) {
        opening = false
        if (idx >= Trips.count(this)) return
        val t = tripAt(idx) ?: return
        if (filledForIdx == idx) {   // already filled; finalize once the date picker (if any) is done
            if (awaitFinalizeForIdx == idx && dateTarget == null) { awaitFinalizeForIdx = -1; finalize(root, t) }
            return
        }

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
            filledForIdx = idx
            expectSaveForIdx = -1
            val cancel = findClickableByText(root, Sel.cancel)
            if (cancel == null || !click(cancel)) performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }

        findEditableByLabel(root, Sel.purposeLabel)?.let { setText(it, t.optString("purpose").take(100)) }
        findEndField(root)?.let { if (end != null) setText(it, end.toString()) }
        setPersonal(root, t.optBoolean("personal"))
        filledForIdx = idx
        val startMsg = if (start != null) "start $start" else "start left as-is"
        log("Filled trip ${idx + 1}: $startMsg \u2192 end ${end ?: "?"}, ${if (t.optBoolean("personal")) "personal" else "business"}.")

        val est = t.opt("estStart")
        if (start != null && est is Number && Math.abs(start - est.toInt()) > 2)
            log("Note: Companion expected ~${est.toInt()} at start; MPG shows $start.")

        // Date: if MPG shows the wrong day and we know the day, drive its date picker; otherwise finalize.
        val date = Trips.dateOf(this, t)
        val want = dateStr(date)
        val shown = findEditableByLabel(root, Sel.dateLabel)?.text?.toString()?.trim() ?: ""
        if (date.has("m") && want.isNotEmpty() && shown.isNotEmpty() && shown != want) {
            dateTarget = intArrayOf(date.optInt("y"), date.optInt("m"), date.optInt("d"))
            dateNavSteps = 0; awaitFinalizeForIdx = idx
            log("Setting date to $want\u2026")
            if (!tapPickDate(root)) { dateTarget = null; awaitFinalizeForIdx = -1; finalize(root, t) }
            return
        }
        finalize(root, t)
    }

    private fun dateStr(date: JSONObject): String =
        if (date.has("m")) String.format(Locale.US, "%02d/%02d/%04d", date.optInt("m"), date.optInt("d"), date.optInt("y")) else ""

    /** Save (or wait for the user to Save). Won't auto-save while the date is still wrong. */
    private fun finalize(root: AccessibilityNodeInfo, t: JSONObject) {
        val date = Trips.dateOf(this, t)
        val want = dateStr(date)
        val shown = findEditableByLabel(root, Sel.dateLabel)?.text?.toString()?.trim() ?: ""
        val dateOk = want.isEmpty() || shown.isEmpty() || shown == want
        val note = if (!dateOk) " \u26A0 MPG shows $shown \u2014 set $want in the date picker." else ""
        expectSaveForIdx = idx
        if (Trips.autoSave(this) && dateOk) {
            val save = findClickableByText(root, Sel.save)
            if (save != null && click(save)) { log("Auto-saved trip ${idx + 1}."); notify("Saved trip ${idx + 1}") }
            else log("Couldn't find Save on trip ${idx + 1} \u2014 tap it yourself.")
        } else {
            notify("Trip ${idx + 1} filled \u2014 check & tap Save")
            log("Trip ${idx + 1} ready. Check it and tap Save.$note")
        }
    }

    private fun tapPickDate(root: AccessibilityNodeInfo): Boolean {
        collect(root).firstOrNull { it.contentDescription?.toString()?.contains("Pick date") == true }?.let { return click(it) }
        return findEditableByLabel(root, Sel.dateLabel)?.let { click(it) } ?: false
    }
    private fun clickByDesc(root: AccessibilityNodeInfo, desc: String): Boolean {
        val n = collect(root).firstOrNull { it.contentDescription?.toString()?.contains(desc) == true } ?: return false
        return click(n)
    }

    // ---- Material date picker: step months, click the day, tap OK ----
    private fun onDatePicker(root: AccessibilityNodeInfo) {
        val tgt = dateTarget ?: return
        if (++dateNavSteps > 40) { log("Couldn't reach the month \u2014 set the date yourself."); dateTarget = null; findClickableByText(root, Sel.cancel)?.let { click(it) }; return }
        val ty = tgt[0]; val tm = tgt[1]; val td = tgt[2]
        // month header e.g. "December 2026"
        val header = collect(root).mapNotNull { it.text?.toString() }
            .firstOrNull { val p = it.trim().split(" "); p.size == 2 && MONTHS.contains(p[0]) && p[1].length == 4 && p[1].all { c -> c.isDigit() } }
        if (header != null) {
            val p = header.trim().split(" "); val sIdx = p[1].toInt() * 12 + MONTHS.indexOf(p[0]); val tIdx = ty * 12 + (tm - 1)
            if (sIdx != tIdx) { clickByDesc(root, if (tIdx < sIdx) "Change to previous month" else "Change to next month"); return }
        }
        val wantCell = "${MONTHS[tm - 1]} $td, $ty"   // e.g. "December 16, 2026" (unique within the month)
        val cell = collect(root).firstOrNull { it.text?.toString()?.contains(wantCell) == true } ?: return
        if (cell.isChecked) {
            findClickableByText(root, Sel.ok)?.let { click(it) }
            dateTarget = null
            log("Date set to ${dateStr(Trips.date(this))}.")
        } else click(cell)
    }

    // ---- public control (called from MainActivity) ----
    fun beginRun(): String {
        val n = Trips.count(this)
        if (n == 0) return "No trips to log. Send a day from Companion first."
        val target = Trips.targetPkg(this)
        if (target.isEmpty()) return "Pick the MPG app first."
        running = true; filledForIdx = -1; expectSaveForIdx = -1; opening = false
        awaitFinalizeForIdx = -1; dateTarget = null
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
        while (i < list.length() && (list.getJSONObject(i).optBoolean("skip") || Trips.isDone(this, list.getJSONObject(i).optString("key")))) i++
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
        val b = Notification.Builder(this, CHAN)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("MPG Bridge").setContentText(text).setOnlyAlertOnce(true).setOngoing(running)
        if (running) {
            val stop = PendingIntent.getBroadcast(this, 1, Intent(this, StopReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            @Suppress("DEPRECATION")
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
        }
        nm.notify(NOTE_ID, b.build())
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
