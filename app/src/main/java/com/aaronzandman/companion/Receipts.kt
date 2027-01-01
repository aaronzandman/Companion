package com.aaronzandman.companion

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Fields pulled from a receipt image, used to build its file name. All editable before saving. */
data class ReceiptFields(
    var type: String,          // "reg" or "gas"
    var mmdd: String,          // e.g. "0101"
    var business: String,      // merchant
    var total: String,         // e.g. "47.99"
    var vehicleNo: String = "", // gas only
    var odo: String = ""        // gas only, whole miles
)

/**
 * Reads the text OCR'd from a receipt and turns it into a file name.
 *  - Register:  MMDD_BusinessName_Total      (e.g. 0101_Walmart_47.99)
 *  - Gas:       MMDD_Gas_Vehicle_Odomi_Total (e.g. 0101_Gas_C-7796_48523mi_52.40)
 */
object Receipts {
    private val DATE_RX = Regex("""\b(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{2,4})\b""")
    private val MONEY_RX = Regex("""\$?\s*(\d{1,3}(?:,\d{3})+|\d+)\.(\d{2})\b""")

    fun mmddFrom(text: String): String {
        DATE_RX.find(text)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull(); val da = m.groupValues[2].toIntOrNull()
            if (mo != null && da != null && mo in 1..12 && da in 1..31) return "%02d%02d".format(mo, da)
        }
        return SimpleDateFormat("MMdd", Locale.US).format(Calendar.getInstance().time)
    }

    /** Amount on a line that says TOTAL (not SUBTOTAL/TAX/CHANGE), else the largest amount on the receipt. */
    fun totalFrom(text: String): String {
        for (ln in text.lines()) {
            val low = ln.lowercase()
            if (low.contains("total") && !low.contains("subtotal") && !low.contains("sub total") && !low.contains("tax")) {
                MONEY_RX.find(ln)?.let { return it.groupValues[1].replace(",", "") + "." + it.groupValues[2] }
            }
        }
        var best = -1.0; var bestS = ""
        MONEY_RX.findAll(text).forEach {
            val s = it.groupValues[1].replace(",", "") + "." + it.groupValues[2]
            val v = s.toDoubleOrNull() ?: 0.0
            if (v >= best) { best = v; bestS = s }
        }
        return bestS
    }

    /** Merchant name: the first mostly-letters line near the top (skips dates, emails, phone/amount lines). */
    fun businessFrom(text: String): String {
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }
        for (ln in lines.take(8)) {
            val letters = ln.count { it.isLetter() }
            if (letters >= 3 && letters >= ln.length / 2 && !ln.contains("@") &&
                !DATE_RX.containsMatchIn(ln) && !MONEY_RX.containsMatchIn(ln)) return ln
        }
        return lines.firstOrNull() ?: "Receipt"
    }

    private val GAS_HINTS = listOf("gallon", "gal ", "gals", "unleaded", "diesel", " pump", "fuel", "mid grade",
        "midgrade", "premium", "reg ", "regular", "price/gal", "shell", "exxon", "chevron", "sunoco", "marathon",
        "wawa", "sheetz", "circle k", "quiktrip", "racetrac", "speedway", "citgo", "valero", "bp ", "murphy", "costco gas")
    fun looksLikeGas(text: String): Boolean {
        val low = " " + text.lowercase() + " "
        val fuelish = low.contains("gal") || low.contains("pump") || low.contains("fuel") || low.contains("unleaded") || low.contains("diesel")
        return fuelish && GAS_HINTS.any { low.contains(it) }
    }

    fun sanitize(s: String): String =
        s.trim().replace(Regex("""\s+"""), "").replace(Regex("""[^A-Za-z0-9._\-]"""), "").take(40)

    // ----- customizable file name -----
    // Tokens the user can arrange: {date} {business} {total} {vehicle} {odo}
    const val DEF_REG = "{date}_{business}_{total}"
    const val DEF_GAS = "{date}_Gas_{vehicle}_{odo}_{total}"
    fun regTmpl(c: Context) = Store.get(c, "rcptRegTmpl", "").ifBlank { DEF_REG }
    fun gasTmpl(c: Context) = Store.get(c, "rcptGasTmpl", "").ifBlank { DEF_GAS }

    /** Dollars and cents with NO decimal: 47.99 -> 4799. */
    private fun totalDigits(s: String) = s.replace(Regex("[^0-9]"), "")

    fun render(tmpl: String, f: ReceiptFields): String {
        val odo = if (f.odo.isBlank()) "" else sanitize(f.odo) + "mi"
        var s = tmpl
            .replace("{date}", f.mmdd)
            .replace("{business}", sanitize(f.business)).replace("{store}", sanitize(f.business)).replace("{station}", sanitize(f.business))
            .replace("{vehicle}", sanitize(f.vehicleNo))
            .replace("{odo}", odo).replace("{odometer}", odo)
            .replace("{total}", totalDigits(f.total))
        s = s.replace(Regex("_+"), "_").trim('_', ' ', '-')
        return s.ifBlank { f.mmdd.ifBlank { "receipt" } }
    }

    fun fileName(c: Context, f: ReceiptFields): String = render(if (f.type == "gas") gasTmpl(c) else regTmpl(c), f)

    /** Build suggested fields from OCR text + the app's own vehicle number and latest odometer. */
    fun fromText(c: Context, text: String, forced: String?): ReceiptFields {
        val type = forced ?: if (looksLikeGas(text)) "gas" else "reg"
        return ReceiptFields(
            type = type,
            mmdd = mmddFrom(text),
            business = businessFrom(text),
            total = totalFrom(text),
            vehicleNo = vehicleNo(c),
            odo = if (type == "gas") odoMiles(c) else ""
        )
    }

    fun odoMiles(c: Context): String = try {
        val mi = JSONObject(Store.get(c, "odoLast", "{}")).optDouble("mi", Double.NaN)
        if (mi.isNaN()) "" else Math.round(mi).toString()
    } catch (_: Exception) { "" }

    fun vehicleNo(c: Context): String = Store.get(c, "vehicleNo", "")
}
