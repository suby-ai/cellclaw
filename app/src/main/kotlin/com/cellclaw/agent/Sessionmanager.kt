
package com.cellclaw.agent

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central ON/OFF controller for an explicitly activated Soli session.
 *
 * Sessions always begin OFF after app-process restart.
 * Accessibility runs in a separate process, so state changes are
 * communicated through a package-scoped broadcast.
 */
@Singleton
class SessionManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val _isActive = MutableStateFlow(false)

    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    fun isSessionActive(): Boolean = _isActive.value

    @Synchronized
    fun startSession() {
        if (_isActive.value) return

        _isActive.value = true
        notifyAccessibility(true)
    }

    @Synchronized
    fun endSession() {
        if (!_isActive.value) return

        _isActive.value = false
        notifyAccessibility(false)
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
    }
}
