
package com.cellclaw.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.cellclaw.CellClawApp
import com.cellclaw.R
import com.cellclaw.agent.AgentLoop
import com.cellclaw.agent.AgentState
import com.cellclaw.agent.HeartbeatManager
import com.cellclaw.agent.HeartbeatState
import com.cellclaw.agent.SessionManager
import com.cellclaw.approval.ApprovalQueue
import com.cellclaw.service.receivers.NotificationActionReceiver
import com.cellclaw.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import javax.inject.Inject

@AndroidEntryPoint
class CellClawService : Service() {

    @Inject lateinit var agentLoop: AgentLoop
    @Inject lateinit var approvalQueue: ApprovalQueue
    @Inject lateinit var heartbeatManager: HeartbeatManager
    @Inject lateinit var sessionManager: SessionManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var serviceScope: CoroutineScope? = null
    private var serviceStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // No wake lock here. It is acquired only after an ON-session check.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!sessionManager.isSessionActive()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                if (!serviceStarted) {
                    serviceStarted = true
                    acquireWakeLock()

                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification(
                            "Soli is running",
                            AgentState.IDLE,
                            false,
                            HeartbeatState.STOPPED,
                            null
                        )
                    )

                    agentLoop.loadHistory()
                    observeState()
                    heartbeatManager.start(wakeLock)
                }
            }

            ACTION_STOP -> stopServiceSafely(startId)

            ACTION_PAUSE -> {
                if (sessionManager.isSessionActive()) {
                    agentLoop.pause()
                }
            }

            ACTION_RESUME -> {
                if (sessionManager.isSessionActive()) {
                    agentLoop.resume()
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun stopServiceSafely(startId: Int? = null) {
        heartbeatManager.stop()
        agentLoop.stop()

        serviceScope?.cancel()
        serviceScope = null

        releaseWakeLock()
        serviceStarted = false

        stopForeground(STOP_FOREGROUND_REMOVE)

        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
    }

    override fun onDestroy() {
        heartbeatManager.stop()
        agentLoop.stop()

        serviceScope?.cancel()
        serviceScope = null

        releaseWakeLock()
        serviceStarted = false

        super.onDestroy()
    }

    private fun observeState() {
        serviceScope?.cancel()
        serviceScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate
        )

        serviceScope?.launch {
            combine(
                agentLoop.state,
                approvalQueue.requests,
                heartbeatManager.state,
                heartbeatManager.activeTaskContext
            ) { agentState, requests, heartbeatState, taskContext ->
                StateSnapshot(
                    agentState,
                    requests,
                    heartbeatState,
                    taskContext
                )
            }.collect { snapshot ->

                // Do not publish service updates after the session is OFF.
                if (!sessionManager.isSessionActive()) {
                    stopServiceSafely()
                    return@collect
                }

                val hasPending = snapshot.requests.isNotEmpty()

                val text = when (snapshot.agentState) {
                    AgentState.IDLE -> {
                        when (snapshot.heartbeatState) {
                            HeartbeatState.ACTIVE -> {
                                val ctx = snapshot.taskContext
                                if (ctx != null) "Monitoring: $ctx" else "Idle"
                            }
                            HeartbeatState.POLLING -> "Checking..."
                            HeartbeatState.STOPPED -> "Idle"
                        }
                    }
                    AgentState.THINKING -> "Thinking..."
                    AgentState.EXECUTING_TOOLS -> "Executing tools..."
                    AgentState.WAITING_APPROVAL ->
                        "Waiting for approval (${snapshot.requests.size} pending)"
                    AgentState.PAUSED -> "Paused"
                    AgentState.ERROR -> "Error occurred"
                }

                val notification = buildNotification(
                    text,
                    snapshot.agentState,
                    hasPending,
                    snapshot.heartbeatState,
                    snapshot.taskContext
                )

                val manager = getSystemService(NOTIFICATION_SERVICE)
                    as android.app.NotificationManager

                manager.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private data class StateSnapshot(
        val agentState: AgentState,
        val requests: List<Any>,
        val heartbeatState: HeartbeatState,
        val taskContext: String?
    )

    private fun buildNotification(
        text: String,
        state: AgentState,
        hasPendingApprovals: Boolean,
        heartbeatState: HeartbeatState,
        taskContext: String?
    ): Notification {

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CellClawService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val isPaused = state == AgentState.PAUSED

        val toggleAction = if (isPaused) {
            PendingIntent.getService(
                this,
                2,
                Intent(this, CellClawService::class.java).apply {
                    action = ACTION_RESUME
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } else {
            PendingIntent.getService(
                this,
                2,
                Intent(this, CellClawService::class.java).apply {
                    action = ACTION_PAUSE
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val replyIntent = PendingIntent.getBroadcast(
            this,
            3,
            Intent(this, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_REPLY
            },
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val remoteInput = RemoteInput.Builder(
            NotificationActionReceiver.KEY_REPLY
        ).setLabel("Ask Soli...").build()

        val replyAction = NotificationCompat.Action.Builder(
            0,
            "Reply",
            replyIntent
        ).addRemoteInput(remoteInput).build()

        val explainIntent = PendingIntent.getBroadcast(
            this,
            4,
            Intent(this, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_SCREENSHOT_EXPLAIN
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(
            this,
            CellClawApp.CHANNEL_SERVICE
        )
            .setContentTitle("Soli")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)

        if (hasPendingApprovals) {
            val approveIntent = PendingIntent.getBroadcast(
                this,
                5,
                Intent(this, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_APPROVE_ALL
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val denyIntent = PendingIntent.getBroadcast(
                this,
                6,
                Intent(this, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_DENY_ALL
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            builder.addAction(0, "Approve All", approveIntent)
            builder.addAction(0, "Deny All", denyIntent)
            builder.addAction(
                0,
                if (isPaused) "Resume" else "Pause",
                toggleAction
            )
        } else {
            builder.addAction(0, "Stop", stopIntent)
            builder.addAction(
                0,
                if (isPaused) "Resume" else "Pause",
                toggleAction
            )
            builder.addAction(0, "Explain Screen", explainIntent)
        }

        builder.addAction(replyAction)

        return builder.build()
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "CellClaw::AgentWakeLock"
        ).apply {
            acquire(HeartbeatManager.WAKE_LOCK_DURATION_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.cellclaw.START"
        const val ACTION_STOP = "com.cellclaw.STOP"
        const val ACTION_PAUSE = "com.cellclaw.PAUSE"
        const val ACTION_RESUME = "com.cellclaw.RESUME"
        const val NOTIFICATION_ID = 1
    }
}
