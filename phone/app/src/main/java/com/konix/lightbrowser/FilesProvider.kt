package com.konix.lightbrowser

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * v1.3 minimal file provider (no androidx): lets the Downloads screen hand a
 * finished file to a viewer/player app through a content:// URI with a
 * read grant, instead of a file:// path (blocked since Android 7).
 * Not exported — other apps can only read URIs we explicitly grant.
 * URI form: content://com.konix.lightbrowser.files/<absolute path>
 */
class FilesProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File {
        val path = uri.path ?: throw FileNotFoundException("no path")
        return File(path)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = fileFor(uri)
        // v1.7.0: honour write modes too — the bridge's camera capture hands
        // this URI to the camera app with a write grant. The provider is not
        // exported, so writes only ever happen through an explicit grant.
        val modeInt = when {
            mode.contains("rw") -> ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_READ_WRITE
            mode.contains("wa") -> ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND
            mode.contains("w") -> ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
            else -> ParcelFileDescriptor.MODE_READ_ONLY
        }
        if (modeInt == ParcelFileDescriptor.MODE_READ_ONLY && !f.exists())
            throw FileNotFoundException(f.absolutePath)
        return ParcelFileDescriptor.open(f, modeInt)
    }

    override fun getType(uri: Uri): String {
        val ext = fileFor(uri).extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = fileFor(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        val row = cols.map { col ->
            when (col) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> if (f.exists()) f.length() else 0L
                else -> null
            }
        }
        c.addRow(row.toTypedArray())
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.konix.lightbrowser.files"
        fun uriFor(file: File): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(file.absolutePath).build()
    }
}
