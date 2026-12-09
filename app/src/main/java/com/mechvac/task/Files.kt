package com.mechvac.task

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** Saving files that a page hands over (e.g. a CRM quotation PDF) and opening downloaded files. */
object Files {
    /** Saves to Downloads/MechVac (Android 10+) or the app's own folder (older phones). Returns a uri other apps can open. */
    fun save(ctx: Context, name: String, mime: String, bytes: ByteArray): Uri? {
        val safe = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "file" }
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MechVac")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                uri
            } else {
                val dir = File(ctx.cacheDir, "files").apply { mkdirs() }
                val file = File(dir, safe)
                file.writeBytes(bytes)
                FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Opens a file in the phone's viewer (PDF reader, Excel, gallery…). */
    fun open(activity: Activity, uri: Uri, mime: String?) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, if (mime.isNullOrBlank()) "*/*" else mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(Intent.createChooser(view, "Open with"))
        } catch (e: Exception) {
            Toast.makeText(activity, "Saved in Downloads", Toast.LENGTH_LONG).show()
        }
    }
}
