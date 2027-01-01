package com.aaronzandman.companion

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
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
import androidx.core.content.IntentCompat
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
    private val REQ_CAM = 1; private val REQ_PICK = 2

    private var imageUri: Uri? = null
    private var imageMime: String = "image/jpeg"
    private var camFile: File? = null
    private var forced: String? = null   // null = auto, "reg", "gas"
    private var fields: ReceiptFields? = null

    private lateinit var root: LinearLayout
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
        hint("Take or import a receipt, check the name, then tap Save — pick OneDrive from the share list to upload it with the right file name.")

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
        saveBtn = bigBtn("📤 Save to OneDrive") { save() }.also { it.visibility = View.GONE }

        // If we were opened by sharing an image to Companion (e.g. a screenshot), load it straight away.
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uri ->
                imageMime = intent.type ?: "image/jpeg"; onImage(uri)
            }
        }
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
    private fun updateName() { val f = collect(); nameLine.text = "Will save as:  " + Receipts.fileName(this, f) + (if (f.type == "gas") ".jpg" else extFor()) }
    private fun extFor() = if (imageMime.contains("png")) ".png" else ".jpg"

    // ---------- save = write the renamed file, then share it (pick OneDrive) ----------
    private fun save() {
        val uri = imageUri ?: run { toast("Pick or take a photo first."); return }
        val f = collect()
        val gas = f.type == "gas"
        val name = Receipts.fileName(this, f) + if (gas) ".jpg" else extFor()
        try {
            val dir = File(cacheDir, "receipts").apply { mkdirs() }
            dir.listFiles()?.filter { it.name != name && it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
            val out = File(dir, name)
            if (gas) {
                // Gas receipts get the vehicle number + odometer stamped onto the image itself.
                val bmp = decodeUpright(uri) ?: run { toast("Couldn't read the image."); return }
                stamp(bmp, f)
                out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            } else {
                contentResolver.openInputStream(uri)?.use { ins -> out.outputStream().use { ins.copyTo(it) } }
            }
            val mime = if (gas) "image/jpeg" else imageMime
            val backup = ReceiptBackup.save(this, name, mime, out)   // local copy first, then share
            val shareUri = FileProvider.getUriForFile(this, "$packageName.files", out)
            val send = Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, shareUri)
                .putExtra(Intent.EXTRA_SUBJECT, name).putExtra(Intent.EXTRA_TITLE, name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Save receipt to… (pick OneDrive)"))
            DiagLog.w(this, "RCPT", "shared $name${backup?.let { " + backup" } ?: ""}")
            status.text = "Sharing $name — pick OneDrive." + (backup?.let { "  Local backup saved to $it." } ?: "")
        } catch (e: Exception) { toast("Couldn't prepare the file: ${e.message}") }
    }

    /** Draw "Vehicle / Odometer" as a banner across the top of the (mutable) bitmap. */
    private fun stamp(bmp: Bitmap, f: ReceiptFields) {
        val cv = Canvas(bmp)
        val w = bmp.width.toFloat()
        val ts = (w * 0.05f).coerceIn(30f, 120f)
        val pad = ts * 0.5f
        val lines = listOfNotNull(
            f.vehicleNo.ifBlank { null }?.let { "Vehicle: $it" },
            f.odo.ifBlank { null }?.let { "Odometer: $it mi" }
        ).ifEmpty { listOf("Fuel") }
        val bannerH = pad * 2 + ts * lines.size + (ts * 0.25f) * (lines.size - 1)
        cv.drawRect(0f, 0f, w, bannerH, Paint().apply { color = Color.argb(190, 0, 0, 0) })
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = ts; typeface = android.graphics.Typeface.DEFAULT_BOLD }
        var y = pad + ts * 0.85f
        for (ln in lines) { cv.drawText(ln, pad, y, tp); y += ts + ts * 0.25f }
    }

    /** Decode the image to a mutable bitmap, rotated upright per EXIF, downscaled if very large. */
    private fun decodeUpright(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val big = maxOf(bounds.outWidth, bounds.outHeight)
        val opt = BitmapFactory.Options().apply { inSampleSize = if (big > 2400) big / 2400 + 1 else 1 }
        var bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opt) } ?: return null
        val orient = try { contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } ?: 1 } catch (_: Exception) { 1 }
        val deg = when (orient) { ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f; ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
        if (deg != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        return if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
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
