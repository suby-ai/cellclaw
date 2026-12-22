
package com.cellclaw.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cellclaw.agent.AgentEvent
import com.cellclaw.agent.AgentLoop
import com.cellclaw.agent.AgentState
import com.cellclaw.agent.HeartbeatResult
import com.cellclaw.agent.SessionManager
import com.cellclaw.approval.ApprovalQueue
import com.cellclaw.approval.ApprovalRequest
import com.cellclaw.approval.ApprovalResult
import com.cellclaw.config.AppConfig
import com.cellclaw.provider.ProviderManager
import com.cellclaw.ui.screens.ChatMessage
import com.cellclaw.voice.VoiceManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val agentLoop: AgentLoop,
    private val approvalQueue: ApprovalQueue,
    private val appConfig: AppConfig,
    private val providerManager: ProviderManager,
    private val voiceManager: VoiceManager,
    private val sessionManager: SessionManager
) : ViewModel() {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _agentState = MutableStateFlow("idle")
    val agentState: StateFlow<String> = _agentState.asStateFlow()

    private val _thinkingText = MutableStateFlow<String?>(null)
    val thinkingText: StateFlow<String?> = _thinkingText.asStateFlow()

    val pendingApprovals: StateFlow<List<ApprovalRequest>> = approvalQueue.requests

    private var messageCounter = 0L

    val isListening: StateFlow<Boolean> = voiceManager.isListening
    val voiceEnabled: Boolean get() = appConfig.voiceEnabled

    init {
        configureProvider()
        observeAgentEvents()
        observeAgentState()
        observeVoiceInput()
        observeSessionState()
    }

    private fun configureProvider() {
        // Configure whichever provider the user selected, including Gemini.
        providerManager.activeProvider()
    }

    private fun observeSessionState() {
        viewModelScope.launch {
            sessionManager.isActive.collect { active ->
                if (active) {
                    if (appConfig.voiceEnabled) {
                        voiceManager.initialize()
                    }
                } else {
                    voiceManager.stopListening()
                    voiceManager.stopSpeaking()
                    _thinkingText.value = null
                }
            }
        }
    }

    private fun observeAgentEvents() {
        viewModelScope.launch {
            agentLoop.events.collect { event ->
                when (event) {
                    is AgentEvent.UserMessage ->
                        addMessage("user", event.text)

                    is AgentEvent.AssistantText ->
                        addMessage("assistant", event.text)

                    is AgentEvent.ToolCallStart ->
                        addMessage(
                            "tool",
                            "Calling ${event.name}...",
                            toolName = event.name
                        )

                    is AgentEvent.ToolCallResult ->
                        addMessage(
                            "tool",
                            if (event.result.success) "Done"
                            else "Error: ${event.result.error}",
                            toolName = event.name
                        )

                    is AgentEvent.ToolCallDenied ->
                        addMessage(
                            "tool",
                            "Denied by user",
                            toolName = event.name
                        )

                    is AgentEvent.ThinkingText ->
                        _thinkingText.value = event.text

                    is AgentEvent.Error ->
                        addMessage("error", event.message)

                    is AgentEvent.HeartbeatStart -> {}

                    is AgentEvent.HeartbeatComplete -> {
                        val note = event.detection.statusNote
                        if (
                            sessionManager.isSessionActive() &&
                            note != null &&
                            event.detection.heartbeatResult !=
                                HeartbeatResult.OK_NOTHING_TO_DO
                        ) {
                            addMessage("assistant", note)
                        }
                    }
                }
            }
        }
    }

    private fun observeAgentState() {
        viewModelScope.launch {
            agentLoop.state.collect { state ->
                _agentState.value = when (state) {
                    AgentState.IDLE -> "idle"
                    AgentState.THINKING -> "thinking"
                    AgentState.EXECUTING_TOOLS -> "executing_tools"
                    AgentState.WAITING_APPROVAL -> "waiting_approval"
                    AgentState.PAUSED -> "paused"
                    AgentState.ERROR -> "error"
                }

                if (state == AgentState.IDLE || state == AgentState.ERROR) {
                    _thinkingText.value = null
                }
            }
        }
    }

    fun sendMessage(text: String) {
        if (!sessionManager.isSessionActive()) return
        if (text.isBlank()) return
        agentLoop.submitMessage(text)
    }

    fun stopAgent() {
        agentLoop.stop()
        _thinkingText.value = null
    }

    fun respondToApproval(requestId: String, result: ApprovalResult) {
        if (!sessionManager.isSessionActive()) return
        approvalQueue.respond(requestId, result)
    }

    private fun observeVoiceInput() {
        viewModelScope.launch {
            voiceManager.recognizedText.collect { text ->
                if (
                    text.isNotBlank() &&
                    sessionManager.isSessionActive()
                ) {
                    sendMessage(text)
                }
            }
        }
    }

    fun startVoiceInput() {
        if (!appConfig.voiceEnabled) return
        if (!sessionManager.isSessionActive()) return
        voiceManager.startListening()
    }

    fun stopVoiceInput() {
        voiceManager.stopListening()
    }

    private fun addMessage(
        role: String,
        content: String,
        toolName: String? = null
    ) {
        if (!sessionManager.isSessionActive()) return

        messageCounter++
        _messages.value = _messages.value + ChatMessage(
            id = messageCounter,
            role = role,
            content = content,
            toolName = toolName
        )

        if (
            role == "assistant" &&
            appConfig.autoSpeakResponses &&
            sessionManager.isSessionActive()
        ) {
            voiceManager.speak(content)
        }
    }

    override fun onCleared() {
        super.onCleared()
        voiceManager.stopListening()
        voiceManager.destroy()
    }
}
