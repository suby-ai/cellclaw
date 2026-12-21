
package com.cellclaw.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val preferences = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    init {
        // Every fresh main process starts with the session switched OFF.
        preferences.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_MAIN_PID)
            .commit()

        _isActive.value = false
    }

    @Synchronized
    fun startSession() {
        val saved = preferences.edit()
            .putInt(KEY_MAIN_PID, Process.myPid())
            .putBoolean(KEY_ACTIVE, true)
            .commit()

        if (!saved) return

        _isActive.value = true
        notifyAccessibility(true)
    }

    @Synchronized
    fun endSession() {
        preferences.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_MAIN_PID)
            .commit()

        _isActive.value = false
        notifyAccessibility(false)
    }

    fun isSessionActive(): Boolean {
        return isSessionActive(context)
    }

    private fun notifyAccessibility(active: Boolean) {
        val intent = Intent(ACTION_SESSION_STATE).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_SESSION_ACTIVE, active)
        }
        context.sendBroadcast(intent)
    }

    companion object {
        const val ACTION_SESSION_STATE =
            "com.cellclaw.SESSION_STATE"

        const val EXTRA_SESSION_ACTIVE =
            "session_active"

        const val PREFS_NAME =
            "cellclaw_session"

        const val KEY_ACTIVE =
            "session_active"

        const val KEY_MAIN_PID =
            "main_process_pid"

        private const val PROVIDER_PATH = "active"

        /**
         * Read the session state through the main app process.
         * This also works when called by the separate Accessibility process.
         */
        fun isSessionActive(context: Context): Boolean {
            val uri = Uri.parse(
                "content://${context.packageName}.sessionstate/$PROVIDER_PATH"
            )

            return try {
                context.contentResolver.query(
                    uri,
                    arrayOf("active"),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        false
                    } else {
                        val column = cursor.getColumnIndex("active")
                        column >= 0 && cursor.getInt(column) == 1
                    }
                } ?: false
            } catch (_: Exception) {
                false
            }
        }
    }
}
