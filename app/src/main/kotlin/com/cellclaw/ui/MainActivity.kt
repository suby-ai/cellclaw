
package com.cellclaw.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.cellclaw.agent.SessionManager
import com.cellclaw.config.AppConfig
import com.cellclaw.provider.ProviderManager
import com.cellclaw.service.CellClawService
import com.cellclaw.service.overlay.OverlayService
import com.cellclaw.ui.screens.*
import com.cellclaw.ui.theme.CellClawTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var appConfig: AppConfig
    @Inject lateinit var providerManager: ProviderManager
    @Inject lateinit var sessionManager: SessionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Handle debug setup via adb.
        intent?.let { handleSetupIntent(it) }

        val pendingMessage = intent?.getStringExtra("message")

        setContent {
            CellClawTheme {
                val sessionActive by sessionManager.isActive.collectAsState()
                val navController = rememberNavController()

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {

                        // Persistent Soli session control.
                        Surface(
                            color = if (sessionActive) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = if (sessionActive) {
                                            "Soli session is ON"
                                        } else {
                                            "Soli session is OFF"
                                        },
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    Text(
                                        text = if (sessionActive) {
                                            "Soli can respond to your instructions."
                                        } else {
                                            "AI actions and background service are stopped."
                                        },
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }

                                Button(
                                    onClick = {
                                        if (sessionActive) {
                                            // Switch OFF first and clear background listening.
                                            sessionManager.endSession()
                                            appConfig.wakeWordEnabled = false

                                            stopService(
                                                Intent(
                                                    this@MainActivity,
                                                    CellClawService::class.java
                                                )
                                            )

                                            stopService(
                                                Intent(
                                                    this@MainActivity,
                                                    OverlayService::class.java
                                                )
                                            )

                                            stopService(
                                                Intent(
                                                    this@MainActivity,
                                                    com.cellclaw.wakeword.WakeWordService::class.java
                                                )
                                            )
                                        } else {
                                            // Switch ON before starting the service.
                                            sessionManager.startSession()

                                            val serviceIntent = Intent(
                                                this@MainActivity,
                                                CellClawService::class.java
                                            ).apply {
                                                action = CellClawService.ACTION_START
                                            }

                                            startForegroundService(serviceIntent)

                                            if (
                                                appConfig.overlayEnabled &&
                                                Settings.canDrawOverlays(this@MainActivity)
                                            ) {
                                                startForegroundService(
                                                    Intent(
                                                        this@MainActivity,
                                                        OverlayService::class.java
                                                    )
                                                )
                                            }
                                        }
                                    }
                                ) {
                                    Text(if (sessionActive) "Turn OFF" else "Turn ON")
                                }
                            }
                        }

                        val startDest = if (appConfig.isSetupComplete) {
                            "chat"
                        } else {
                            "setup"
                        }

                        NavHost(
                            navController = navController,
                            startDestination = startDest,
                            modifier = Modifier.weight(1f)
                        ) {
                            composable("setup") {
                                SetupScreen(
                                    onComplete = {
                                        appConfig.isSetupComplete = true
                                        navController.navigate("chat") {
                                            popUpTo("setup") {
                                                inclusive = true
                                            }
                                        }
                                    }
                                )
                            }

                            composable("chat") {
                                ChatScreen(
                                    onNavigateToSettings = {
                                        navController.navigate("settings")
                                    },
                                    onNavigateToSkills = {
                                        navController.navigate("skills")
                                    },
                                    onNavigateToApprovals = {
                                        navController.navigate("approvals")
                                    },
                                    initialMessage = pendingMessage
                                )
                            }

                            composable("settings") {
                                SettingsScreen(
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable("skills") {
                                SkillsScreen(
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable("approvals") {
                                ApprovalScreen(
                                    onBack = { navController.popBackStack() }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleSetupIntent(intent: Intent) {
        val provider = intent.getStringExtra("provider") ?: return
        val apiKey = intent.getStringExtra("api_key") ?: return
        val model = intent.getStringExtra("model")

        providerManager.switchProvider(provider)
        providerManager.setApiKey(provider, apiKey)

        if (model != null) {
            appConfig.model = model
        }

        appConfig.isSetupComplete = true
    }
}
