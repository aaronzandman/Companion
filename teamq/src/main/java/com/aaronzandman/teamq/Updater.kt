package com.aaronzandman.teamq

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Silent auto-update from the shared Companion release, verifying the same signer. */
object Updater {
    private const val API = "https://api.github.com/repos/AaronZandman/Companion/releases/latest"
    private const val APK = "https://github.com/AaronZandman/Companion/releases/latest/download/TeamQueue.apk"

    private fun prefs(c: Context) = c.getSharedPreferences("teamq", Context.MODE_PRIVATE)
    private fun file(c: Context) = File(File(c.cacheDir, "update").apply { mkdirs() }, "TeamQueue.apk")
    private fun lastNum(s: String) = s.removePrefix("v").split(".").lastOrNull()?.filter { it.isDigit() }?.toIntOrNull() ?: 0
    fun newer(tag: String) = lastNum(tag) > lastNum(BuildConfig.VERSION_NAME)

    fun ready(c: Context): String? {
        val tag = prefs(c).getString("updReady", "") ?: ""; val f = file(c)
        return if (tag.isNotBlank() && f.exists() && newer(tag)) tag else null
    }

    @Synchronized
    fun check(c: Context, minGapMs: Long = 0L): JSONObject {
        val res = JSONObject().put("current", BuildConfig.VERSION_NAME)
        val have = ready(c)
        val last = prefs(c).getString("updChecked", "0")?.toLongOrNull() ?: 0L
        if (minGapMs > 0 && System.currentTimeMillis() - last < minGapMs) return if (have != null) res.put("tag", have).put("ready", true) else res.put("skipped", true)
        prefs(c).edit().putString("updChecked", System.currentTimeMillis().toString()).apply()
        return try {
            val con = URL(API).openConnection() as HttpURLConnection
            con.setRequestProperty("Accept", "application/vnd.github+json"); con.connectTimeout = 15_000; con.readTimeout = 15_000
            if (con.responseCode == 403 || con.responseCode == 429) return res.put("error", "busy")
            val tag = JSONObject(con.inputStream.bufferedReader().readText()).optString("tag_name")
            res.put("tag", tag)
            if (!newer(tag)) return res.put("ready", false).put("upToDate", true)
            if (have == tag) return res.put("ready", true)
            if (download(c)) res.put("ready", true).also { prefs(c).edit().putString("updReady", tag).apply() } else res.put("ready", false)
        } catch (e: Exception) { res.put("error", e.javaClass.simpleName) }
    }

    private fun download(c: Context): Boolean {
        val tmp = File(file(c).parentFile, "download.tmp")
        return try {
            val con = URL(APK).openConnection() as HttpURLConnection
            con.instanceFollowRedirects = true; con.connectTimeout = 20_000; con.readTimeout = 60_000
            if (con.responseCode !in 200..299) return false
            con.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            if (!sameSigner(c, tmp)) { tmp.delete(); return false }
            tmp.renameTo(file(c).also { it.delete() }); true
        } catch (e: Exception) { tmp.delete(); false }
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(c: Context, f: File): Boolean = try {
        val pm = c.packageManager
        if (Build.VERSION.SDK_INT >= 28) {
            val a = pm.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: throw Exception()
            val mine = pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            a.packageName == c.packageName &&
                (a.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: emptySet<String>()) ==
                (mine.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: emptySet<String>())
        } else {
            val a = pm.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNATURES) ?: throw Exception()
            val mine = pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNATURES)
            a.packageName == c.packageName && a.signatures?.map { it.toCharsString() }?.toSet() == mine.signatures?.map { it.toCharsString() }?.toSet()
        }
    } catch (_: Exception) { false }

    fun canInstall(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()
    fun installIntent(c: Context): Intent {
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", file(c))
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
