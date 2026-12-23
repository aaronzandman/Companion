package com.aaronzandman.mpgbridge

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Parses a mileage log CSV into the same trips payload the Bridge fills. Each row is one trip and may carry its
 * own date (a CSV can span several days). Header row required; column order doesn't matter; extra columns ignored.
 *
 * Columns (case-insensitive):
 *   date      MM/DD/YYYY (or M/D/YY, or YYYY-MM-DD)     - the trip's date
 *   purpose   free text                                - goes in MPG's Purpose/Description (put "store #SO" here)
 *   end       integer                                  - ending odometer (required)
 *   start     integer (optional)                       - for your reference; the Bridge reads MPG's live Start
 *   personal  yes/no (or business, true/false, 1/0)    - defaults to business
 *   miles     integer (optional)                       - only used for display when start isn't given
 */
object CsvImport {

    class CsvError(msg: String) : Exception(msg)

    fun parse(text: String): JSONObject {
        val lines = text.split(Regex("\r\n|\r|\n")).filter { it.isNotBlank() }
        if (lines.isEmpty()) throw CsvError("The file is empty.")
        val header = splitCsv(lines[0]).map { it.trim().lowercase() }
        fun col(vararg names: String) = names.firstNotNullOfOrNull { n -> header.indexOf(n).takeIf { it >= 0 } } ?: -1
        val ciDate = col("date", "day", "trip date")
        val ciPurpose = col("purpose", "description", "desc", "detail", "details")
        val ciEnd = col("end", "end odometer", "ending", "ending odometer", "odometer", "odo")
        val ciStart = col("start", "start odometer", "starting", "starting odometer")
        val ciPersonal = col("personal", "business", "type")
        val ciMiles = col("miles", "mi", "total")
        if (ciPurpose < 0 || ciEnd < 0)
            throw CsvError("The header needs at least 'purpose' and 'end' columns.\nFound: ${header.joinToString(", ")}")

        val trips = JSONArray()
        var firstDate: JSONObject? = null
        for (i in 1 until lines.size) {
            val f = splitCsv(lines[i])
            fun cell(ci: Int) = if (ci in f.indices) f[ci].trim() else ""
            val purpose = cell(ciPurpose)
            val end = cell(ciEnd).filter { it.isDigit() }.toIntOrNull()
            if (purpose.isEmpty() && end == null) continue   // blank row
            val start = cell(ciStart).filter { it.isDigit() }.toIntOrNull()
            val milesCell = cell(ciMiles).filter { it.isDigit() }.toIntOrNull()
            val personal = parseBool(cell(ciPersonal))
            val dateObj = parseDate(cell(ciDate))
            val miles = milesCell ?: if (start != null && end != null) end - start else 0

            val t = JSONObject()
                .put("key", "csv:${dateObj?.optInt("y")}-${dateObj?.optInt("m")}-${dateObj?.optInt("d")}:$i:${end ?: ""}")
                .put("purpose", purpose)
                .put("personal", personal)
                .put("miles", miles)
            if (end != null) t.put("endOdo", end) else t.put("endOdo", JSONObject.NULL)
            if (start != null) t.put("estStart", start)
            if (dateObj != null) { t.put("date", dateObj); if (firstDate == null) firstDate = dateObj }
            trips.put(t)
        }
        if (trips.length() == 0) throw CsvError("No trips found below the header row.")
        return JSONObject().put("trips", trips).put("date", firstDate ?: todayObj())
    }

    // RFC-ish CSV: handles quoted fields and escaped "" quotes.
    private fun splitCsv(line: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                q -> if (ch == '"') { if (i + 1 < line.length && line[i + 1] == '"') { sb.append('"'); i++ } else q = false } else sb.append(ch)
                ch == '"' -> q = true
                ch == ',' -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(ch)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    private fun parseBool(s: String): Boolean = s.trim().lowercase() in setOf("yes", "y", "true", "1", "personal", "per", "p")

    private fun parseDate(s: String): JSONObject? {
        val t = s.trim(); if (t.isEmpty()) return null
        var y = 0; var m = 0; var d = 0
        val iso = Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""").find(t)
        val us = Regex("""(\d{1,2})/(\d{1,2})/(\d{2,4})""").find(t)
        when {
            iso != null -> { y = iso.groupValues[1].toInt(); m = iso.groupValues[2].toInt(); d = iso.groupValues[3].toInt() }
            us != null -> { m = us.groupValues[1].toInt(); d = us.groupValues[2].toInt(); var yy = us.groupValues[3].toInt(); if (yy < 100) yy += 2000; y = yy }
            else -> return null
        }
        return JSONObject().put("y", y).put("m", m).put("d", d).put("today", isToday(y, m, d))
    }

    private fun isToday(y: Int, m: Int, d: Int): Boolean {
        val c = Calendar.getInstance()
        return y == c.get(Calendar.YEAR) && m == c.get(Calendar.MONTH) + 1 && d == c.get(Calendar.DAY_OF_MONTH)
    }
    private fun todayObj(): JSONObject {
        val c = Calendar.getInstance()
        return JSONObject().put("y", c.get(Calendar.YEAR)).put("m", c.get(Calendar.MONTH) + 1).put("d", c.get(Calendar.DAY_OF_MONTH)).put("today", true)
    }
}
