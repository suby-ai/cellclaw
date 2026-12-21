
package com.cellclaw.agent

import android.content.Context
import android.content.Intent
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val preferences = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
    )

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    init {
        // A newly created main app process must never inherit an old session.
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

        /**
         * Read the shared session state from either Android process.
         * A session is valid only while the main app process that
         * activated it is still alive.
         */
        fun isSessionActive(context: Context): Boolean {
            val prefs = context.getSharedPreferences(
                PREFS_NAME,
                Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS
            )

            if (!prefs.getBoolean(KEY_ACTIVE, false)) return false

            val pid = prefs.getInt(KEY_MAIN_PID, -1)
            if (pid <= 0) return false

            return try {
                val processFile = File("/proc/$pid/cmdline")
                if (!processFile.exists()) return false

                val processName = processFile.readText()
                    .substringBefore('\u0000')
                    .trim()

                processName == context.packageName
            } catch (_: Exception) {
                false
            }
        }
    }
}
