package com.aaronzandman.companion

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Keeps a local copy of every receipt on the phone, separate from the OneDrive share, so nothing is lost if a
 * share is cancelled or there's no signal. Goes to Documents/Companion Receipts (browsable in any file manager)
 * on Android 10+, or the app's external files folder on older versions — neither needs a storage permission.
 */
object ReceiptBackup {
    const val FOLDER = "Companion Receipts"

    fun enabled(c: Context) = Store.get(c, "rcptBackup", "1") == "1"

    /** Copies [src] into the local backup folder under [name]. Returns a human-readable location, or null. */
    fun save(c: Context, name: String, mime: String, src: File): String? {
        if (!enabled(c)) return null
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/" + FOLDER)
                }
                val uri = c.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return null
                c.contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                "Documents/$FOLDER"
            } else {
                val dir = File(c.getExternalFilesDir(null), "Receipts").apply { mkdirs() }
                src.copyTo(File(dir, name), overwrite = true)
                "app storage / Receipts"
            }
        } catch (e: Exception) { DiagLog.w(c, "RCPT", "backup failed: ${e.message}"); null }
    }
}
