
package com.cellclaw.service.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Soli starts OFF after every device reboot.
 * The user must explicitly turn the session ON from MainActivity.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        // Deliberately do not start AI, wake-word, or background services.
        // A fresh Soli session must always be started manually by the user.
        val prefs = context.getSharedPreferences(
            "cellclaw_config",
            Context.MODE_PRIVATE
        )

        prefs.edit()
            .putBoolean("auto_start_boot", false)
            .putBoolean("wake_word_enabled", false)
            .apply()

        Log.i(TAG, "Device rebooted. Soli remains OFF until manually enabled.")
    }

    companion object {
        private const val TAG = "SoliBootReceiver"
    }
}
