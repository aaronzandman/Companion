package com.aaronzandman.companion

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File

/**
 * Snap or import a receipt, read it with on-device OCR, auto-name it, and save it to the OneDrive folder the
 * user picks once. Register receipts → MMDD_Business_Total; gas receipts → MMDD_Gas_Vehicle_Odomi_Total (the
 * vehicle number and latest odometer come from the app). Every field is editable before saving.
 */
class ReceiptActivity : Activity() {
    private val green = Color.parseColor("#1F6B4F")
    private val REQ_CAM = 1; private val REQ_PICK = 2; private val REQ_TREE = 3

    private var imageUri: Uri? = null
    private var imageMime: String = "image/jpeg"
    private var camFile: File? = null
    private var forced: String? = null   // null = auto, "reg", "gas"
    private var fields: ReceiptFields? = null

    private lateinit var root: LinearLayout
    private lateinit var folderLine: TextView
    private lateinit var thumb: ImageView
    private lateinit var status: TextView
    private lateinit var fieldBox: LinearLayout
    private lateinit var nameLine: TextView
    private lateinit var saveBtn: Button
    private val edits = HashMap<String, EditText>()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        try { buildUi() }
        catch (t: Throwable) {
            try { Store.putNow(this, "lastCrash", "Receipts onCreate – ${t.javaClass.simpleName}: ${(t.message ?: "").take(160)}") } catch (_: Exception) {}
            val at = t.stackTrace.firstOrNull { it.className.contains("aaronzandman") }
            val tv = TextView(this).apply {
                setPadding(dp(16), dp(40), dp(16), dp(16)); textSize = 13f; setTextColor(Color.parseColor("#B00020"))
                text = "The Receipts screen hit an error:\n\n${t.javaClass.simpleName}: ${t.message}\n\n${at ?: t.stackTrace.firstOrNull()}\n\nScreenshot this and send it."
            }
            setContentView(ScrollView(this).apply { setBackgroundColor(Color.WHITE); addView(tv) })
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.WHITE) }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(24)) }
        scroll.addView(root); setContentView(scroll)

        title("Receipts → OneDrive")
        folderLine = hint("")
        barBtn("📁 Choose OneDrive folder") { pickFolder() }

        root.addView(space(10))
        root.addView(label("Type"))
        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        typeRow.addView(chip("Auto", true) { setType(null, it) })
        typeRow.addView(chip("Register", false) { setType("reg", it) })
        typeRow.addView(chip("Gas", false) { setType("gas", it) })
        root.addView(typeRow)

        root.addView(space(12))
        bigBtn("📷 Take photo") { takePhoto() }
        bigBtn("🖼 Import screenshot / image") { pickImage() }

        status = hint(""); thumb = ImageView(this).apply { adjustViewBounds = true; maxHeight = dp(220); visibility = View.GONE }
        root.addView(thumb)
        fieldBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(fieldBox)
        nameLine = TextView(this).apply { setTextColor(green); textSize = 15f; setPadding(0, dp(8), 0, dp(4)); typeface = android.graphics.Typeface.DEFAULT_BOLD; visibility = View.GONE }
        root.addView(nameLine)
        saveBtn = bigBtn("💾 Save to OneDrive") { save() }.also { it.visibility = View.GONE }

        refreshFolder()
    }

    private fun setType(t: String?, clicked: View) {
        forced = t
        (clicked.parent as LinearLayout).let { row -> for (i in 0 until row.childCount) (row.getChildAt(i) as Button).also { b -> paintChip(b, b === clicked) } }
        // Re-parse the current image under the new type, if we have one.
        imageUri?.let { runOcr(it) }
    }

    // ---------- image in ----------
    private fun takePhoto() {
        try {
            val dir = File(cacheDir, "receipts").apply { mkdirs() }
            val f = File(dir, "cap_${System.currentTimeMillis()}.jpg"); camFile = f
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            startActivityForResult(i, REQ_CAM)
        } catch (e: Exception) { toast("Couldn't open the camera: ${e.message}") }
    }
    private fun pickImage() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        startActivityForResult(Intent.createChooser(i, "Pick a receipt image"), REQ_PICK)
    }
    private fun pickFolder() {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), REQ_TREE) }
        catch (e: Exception) { toast("No folder picker available: ${e.message}") }
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res != Activity.RESULT_OK) return
        try { handleResult(req, data) } catch (t: Throwable) {
            try { Store.putNow(this, "lastCrash", "Receipts result – ${t.javaClass.simpleName}: ${(t.message ?: "").take(160)}") } catch (_: Exception) {}
            toast("Couldn't handle that: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
    private fun handleResult(req: Int, data: Intent?) {
        when (req) {
            REQ_TREE -> data?.data?.let { uri ->
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
                Store.put(this, "receiptTree", uri.toString())
                Store.put(this, "receiptTreeName", DocumentFile.fromTreeUri(this, uri)?.name ?: "OneDrive folder")
                refreshFolder()
            }
            REQ_CAM -> camFile?.let { f -> if (f.exists()) { imageMime = "image/jpeg"; onImage(FileProvider.getUriForFile(this, "$packageName.files", f)) } }
            REQ_PICK -> data?.data?.let { uri -> imageMime = contentResolver.getType(uri) ?: "image/jpeg"; onImage(uri) }
        }
    }

    private fun onImage(uri: Uri) {
        imageUri = uri
        thumb.visibility = View.VISIBLE
        try {
            contentResolver.openInputStream(uri)?.use { ins ->
                val opt = BitmapFactory.Options().apply { inSampleSize = 2 }
                thumb.setImageBitmap(BitmapFactory.decodeStream(ins, null, opt))
            }
        } catch (_: Exception) {}
        runOcr(uri)
    }

    private fun runOcr(uri: Uri) {
        status.text = "Reading the receipt…"; status.visibility = View.VISIBLE
        try {
            val img = InputImage.fromFilePath(this, uri)
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(img)
                .addOnSuccessListener { vt ->
                    try { val f = Receipts.fromText(this, vt.text, forced); fields = f
                        status.text = "Read it. Check the fields, then save."; showFields(f)
                    } catch (t: Throwable) { status.text = "Read the text but couldn't fill the fields: ${t.message}" }
                }
                .addOnFailureListener { e ->
                    try { status.text = "Couldn't read the text (${e.message}). Type the fields yourself."
                        fields = Receipts.fromText(this, "", forced); showFields(fields!!)
                    } catch (t: Throwable) { status.text = "OCR unavailable: ${t.message}" }
                }
        } catch (e: Throwable) { status.text = "Couldn't open the image: ${e.javaClass.simpleName}: ${e.message}" }
    }

    // ---------- fields ----------
    private fun showFields(f: ReceiptFields) {
        fieldBox.removeAllViews(); edits.clear()
        fieldBox.addView(fieldRow("Date (MMDD)", "mmdd", f.mmdd))
        if (f.type == "gas") {
            fieldBox.addView(fieldRow("Vehicle number", "vehicleNo", f.vehicleNo))
            fieldBox.addView(fieldRow("Odometer (mi)", "odo", f.odo))
            fieldBox.addView(fieldRow("Station (optional)", "business", f.business))
            fieldBox.addView(fieldRow("Total", "total", f.total))
        } else {
            fieldBox.addView(fieldRow("Business", "business", f.business))
            fieldBox.addView(fieldRow("Total", "total", f.total))
        }
        nameLine.visibility = View.VISIBLE; saveBtn.visibility = View.VISIBLE
        updateName()
    }
    private fun collect(): ReceiptFields {
        val f = fields ?: ReceiptFields(forced ?: "reg", "", "", "")
        f.type = forced ?: f.type
        edits["mmdd"]?.let { f.mmdd = it.text.toString() }
        edits["business"]?.let { f.business = it.text.toString() }
        edits["total"]?.let { f.total = it.text.toString() }
        edits["vehicleNo"]?.let { f.vehicleNo = it.text.toString() }
        edits["odo"]?.let { f.odo = it.text.toString() }
        return f
    }
    private fun updateName() { nameLine.text = "Will save as:  " + Receipts.fileName(collect()) + extFor() }
    private fun extFor() = if (imageMime.contains("png")) ".png" else ".jpg"

    // ---------- save ----------
    private fun save() {
        val uri = imageUri ?: run { toast("Pick or take a photo first."); return }
        val treeStr = Store.get(this, "receiptTree", "")
        if (treeStr.isBlank()) { toast("Choose your OneDrive folder first."); return }
        val tree = DocumentFile.fromTreeUri(this, Uri.parse(treeStr))
        if (tree == null || !tree.canWrite()) { toast("Can't write to that folder — choose it again."); return }
        val name = Receipts.fileName(collect()) + extFor()
        try {
            val doc = tree.createFile(imageMime, name) ?: run { toast("Couldn't create the file in OneDrive."); return }
            contentResolver.openOutputStream(doc.uri)?.use { out ->
                contentResolver.openInputStream(uri)?.use { ins -> ins.copyTo(out) }
            }
            toast("Saved ${doc.name} to OneDrive.")
            DiagLog.w(this, "RCPT", "saved ${doc.name}")
            // reset for the next one
            imageUri = null; fields = null; thumb.visibility = View.GONE; fieldBox.removeAllViews()
            nameLine.visibility = View.GONE; saveBtn.visibility = View.GONE; status.text = "Saved. Snap the next one."
        } catch (e: Exception) { toast("Save failed: ${e.message}") }
    }

    private fun refreshFolder() {
        val n = Store.get(this, "receiptTreeName", "")
        folderLine.text = if (n.isBlank()) "No OneDrive folder chosen yet — tap below and pick a folder in OneDrive."
            else "Saving to: $n"
    }

    // ---------- tiny view helpers ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun title(t: String) = TextView(this).apply { text = t; textSize = 20f; setTextColor(green); typeface = android.graphics.Typeface.DEFAULT_BOLD }.also { root.addView(it) }
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.parseColor("#666677")) }.also { }
    private fun hint(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.parseColor("#666677")); setPadding(0, dp(4), 0, dp(4)) }.also { root.addView(it) }
    private fun space(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    private fun bigBtn(t: String, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE); setBackgroundColor(green)
        setPadding(dp(12), dp(12), dp(12), dp(12)); setOnClickListener { on() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }.also { root.addView(it) }
    private fun barBtn(t: String, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f; setTextColor(green); setBackgroundColor(Color.parseColor("#EAF2EE"))
        setPadding(dp(12), dp(8), dp(12), dp(8)); setOnClickListener { on() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
    }.also { root.addView(it) }
    private fun chip(t: String, on: Boolean, click: (View) -> Unit): Button = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f; setOnClickListener { click(this) }; paintChip(this, on)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
    }
    private fun paintChip(b: Button, on: Boolean) { b.setTextColor(if (on) Color.WHITE else green); b.setBackgroundColor(if (on) green else Color.parseColor("#EAF2EE")) }
    private fun fieldRow(lab: String, key: String, value: String): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        box.addView(TextView(this).apply { text = lab; textSize = 12f; setTextColor(Color.parseColor("#666677")) })
        val e = EditText(this).apply { setText(value); textSize = 16f; setSingleLine(true)
            addTextChangedListener(object : TextWatcher { override fun afterTextChanged(s: Editable?) { updateName() }
                override fun beforeTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
                override fun onTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {} }) }
        edits[key] = e; box.addView(e); return box
    }
}
