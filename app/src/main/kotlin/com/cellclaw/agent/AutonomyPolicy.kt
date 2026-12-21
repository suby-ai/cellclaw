
package com.cellclaw.agent

import javax.inject.Inject
import javax.inject.Singleton

enum class PermissionProfile(val displayName: String, val description: String) {
    FULL_AUTO(
        "Full Auto",
        "All actions auto-approved. Zero interruptions."
    ),
    BALANCED(
        "Balanced",
        "Reads and app navigation are automatic. Writes and sends ask first."
    ),
    CAUTIOUS(
        "Cautious",
        "Basic screen reading and app navigation are automatic. Other actions ask first."
    )
}

@Singleton
class AutonomyPolicy @Inject constructor() {

    private val policies = mutableMapOf<String, ToolApprovalPolicy>()

    private val allTools = listOf(
        "sms.read", "contacts.search", "calendar.query", "location.get",
        "clipboard.read", "file.read", "file.list", "settings.get",
        "sensor.read", "phone.log", "notification.send", "notification.listen",
        "browser.search", "browser.open", "screen.read", "screen.capture",
        "vision.analyze", "messaging.read",
        "app.launch", "app.automate", "messaging.open",
        "sms.send", "phone.call", "contacts.add", "calendar.create",
        "camera.snap", "camera.record", "clipboard.write", "file.write",
        "email.send", "messaging.reply", "schedule.manage",
        "heartbeat.context"
    )

    private val readOps = setOf(
        "sms.read", "contacts.search", "calendar.query", "location.get",
        "clipboard.read", "file.read", "file.list", "settings.get",
        "sensor.read", "phone.log", "notification.listen",
        "browser.search", "browser.open", "screen.read", "screen.capture",
        "vision.analyze", "messaging.read",
        "heartbeat.context"
    )

    private val appControl = setOf(
        "app.launch", "app.automate", "messaging.open"
    )

    private val basicReads = setOf(
        "contacts.search", "calendar.query", "clipboard.read",
        "file.read", "file.list", "settings.get", "sensor.read",
        "browser.search", "browser.open",
        "screen.read", "screen.capture",
        "app.launch", "messaging.open"
    )

    init {
        applyProfile(PermissionProfile.CAUTIOUS)
    }

    fun applyProfile(profile: PermissionProfile) {
        policies.clear()
        when (profile) {
            PermissionProfile.FULL_AUTO -> {
                for (tool in allTools) {
                    policies[tool] = ToolApprovalPolicy.AUTO
                }
            }
            PermissionProfile.BALANCED -> {
                for (tool in allTools) {
                    policies[tool] = when {
                        tool in readOps -> ToolApprovalPolicy.AUTO
                        tool in appControl -> ToolApprovalPolicy.AUTO
                        else -> ToolApprovalPolicy.ASK
                    }
                }
            }
            PermissionProfile.CAUTIOUS -> {
                for (tool in allTools) {
                    policies[tool] = when {
                        tool in basicReads -> ToolApprovalPolicy.AUTO
                        else -> ToolApprovalPolicy.ASK
                    }
                }
            }
        }
    }

    fun getPolicy(toolName: String): ToolApprovalPolicy {
        if (toolName == "script.exec") {
            return ToolApprovalPolicy.DENY
        }
        return policies[toolName] ?: ToolApprovalPolicy.DENY
    }

    fun setPolicy(toolName: String, policy: ToolApprovalPolicy) {
        policies[toolName] = policy
    }

    fun allPolicies(): Map<String, ToolApprovalPolicy> = policies.toMap()
}

enum class ToolApprovalPolicy {
    AUTO,
    ASK,
    DENY
}
