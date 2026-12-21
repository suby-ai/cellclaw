
package com.cellclaw.agent

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import java.io.File

class SessionStateProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null

        if (uri.authority != "${ctx.packageName}.sessionstate" ||
            uri.path != "/active"
        ) {
            return null
        }

        val preferences = ctx.getSharedPreferences(
            SessionManager.PREFS_NAME,
            android.content.Context.MODE_PRIVATE
        )

        var active = preferences.getBoolean(
            SessionManager.KEY_ACTIVE,
            false
        )

        val pid = preferences.getInt(
            SessionManager.KEY_MAIN_PID,
            -1
        )

        if (active) {
            active = try {
                if (pid <= 0) {
                    false
                } else {
                    val processFile = File("/proc/$pid/cmdline")
                    processFile.exists() &&
                        processFile.readText()
                            .substringBefore('\u0000')
                            .trim() == ctx.packageName
                }
            } catch (_: Exception) {
                false
            }
        }

        return MatrixCursor(arrayOf("active")).apply {
            addRow(arrayOf(if (active) 1 else 0))
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}

