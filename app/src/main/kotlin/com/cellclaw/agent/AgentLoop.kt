
package com.cellclaw.agent

import android.util.Log
import com.cellclaw.approval.ApprovalQueue
import com.cellclaw.approval.ApprovalRequest
import com.cellclaw.approval.ApprovalResult
import com.cellclaw.config.AppConfig
import com.cellclaw.config.Identity
import com.cellclaw.memory.ConversationStore
import com.cellclaw.provider.*
import com.cellclaw.provider.ProviderManager
import com.cellclaw.tools.ToolRegistry
import com.cellclaw.tools.ToolResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class AgentLoop @Inject constructor(
    private val providerManager: ProviderManager,
    private val toolRegistry: ToolRegistry,
    private val approvalQueue: ApprovalQueue,
    private val conversationStore: ConversationStore,
    private val identity: Identity,
    private val autonomyPolicy: AutonomyPolicy,
    private val appConfig: AppConfig,
    private val heartbeatManagerProvider: Provider<HeartbeatManager>,
    private val sessionManager: SessionManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(AgentState.IDLE)
    val state: StateFlow<AgentState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<AgentEvent>(replay = 1, extraBufferCapacity = 64)
    val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val conversationHistory = mutableListOf<Message>()
    private var currentJob: Job? = null
    private var isHeartbeatRun = false

    init {
        scope.launch {
            sessionManager.isActive.collect { active ->
                if (!active) {
                    stop()
                }
            }
        }
    }

    fun submitMessage(text: String) {
        if (!sessionManager.isSessionActive()) return

        currentJob?.cancel()
        currentJob = scope.launch {
            try {
                if (!sessionManager.isSessionActive()) return@launch

                isHeartbeatRun = false
                _state.value = AgentState.THINKING
                conversationHistory.add(Message.user(text))
                conversationStore.addMessage("user", text)
                _events.emit(AgentEvent.UserMessage(text))
                runAgentLoop()
            } catch (e: CancellationException) {
                _state.value = AgentState.IDLE
            } catch (e: Exception) {
                Log.e(TAG, "Agent loop error: ${e::class.simpleName}: ${e.message}")
                Log.e(TAG, "Stack trace: ${e.stackTraceToString()}")
                _state.value = AgentState.ERROR
                _events.emit(AgentEvent.Error(e.message ?: "Unknown error"))
            }
        }
    }

    /**
     * Submit a heartbeat prompt only while the user session is active.
     */
    fun submitHeartbeat(prompt: String) {
        if (!sessionManager.isSessionActive()) return

        if (_state.value != AgentState.IDLE) {
            heartbeatManagerProvider.get().onHeartbeatResult(HeartbeatResult.SKIPPED_BUSY)
            return
        }

        currentJob = scope.launch {
            try {
                if (!sessionManager.isSessionActive()) return@launch

                isHeartbeatRun = true
                _state.value = AgentState.THINKING
                conversationHistory.add(Message.user(prompt))
                _events.emit(AgentEvent.HeartbeatStart)
                runAgentLoop()
            } catch (e: CancellationException) {
                _state.value = AgentState.IDLE
                heartbeatManagerProvider.get().onHeartbeatResult(HeartbeatResult.SKIPPED_BUSY)
            } catch (e: Exception) {
                Log.e(TAG, "Heartbeat error: ${e::class.simpleName}: ${e.message}")
                _state.value = AgentState.ERROR
                heartbeatManagerProvider.get().onHeartbeatResult(HeartbeatResult.ERROR)
            } finally {
                isHeartbeatRun = false
            }
        }
    }

    fun stop() {
        currentJob?.cancel()
        currentJob = null
        isHeartbeatRun = false
        _state.value = AgentState.IDLE
    }

    fun pause() {
        if (sessionManager.isSessionActive()) {
            _state.value = AgentState.PAUSED
        }
    }

    fun resume() {
        if (!sessionManager.isSessionActive()) return

        if (_state.value == AgentState.PAUSED) {
            _state.value = AgentState.THINKING
            currentJob = scope.launch {
                if (sessionManager.isSessionActive()) {
                    runAgentLoop()
                }
            }
        }
    }

    private suspend fun runAgentLoop() {
        var iterations = 0
        val maxIterations = appConfig.maxIterations
        var hadToolCallsThisRun = false

        while (
            iterations < maxIterations &&
            _state.value == AgentState.THINKING &&
            sessionManager.isSessionActive()
        ) {
            currentCoroutineContext().ensureActive()
            if (!sessionManager.isSessionActive()) break

            iterations++

            val request = CompletionRequest(
                systemPrompt = identity.buildSystemPrompt(toolRegistry),
                messages = conversationHistory.toList(),
                tools = toolRegistry.toApiSchema(),
                maxTokens = 4096
            )

            if (!sessionManager.isSessionActive()) break

            val response = providerManager.activeProvider().complete(request)

            currentCoroutineContext().ensureActive()
            if (!sessionManager.isSessionActive()) break

            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<ContentBlock.ToolUse>()

            for (block in response.content) {
                when (block) {
                    is ContentBlock.Text -> {
                        if (block.thought) {
                            if (!isHeartbeatRun) {
                                _events.emit(AgentEvent.ThinkingText(block.text))
                            }
                        } else {
                            textParts.add(block.text)
                            if (!isHeartbeatRun) {
                                _events.emit(AgentEvent.AssistantText(block.text))
                            }
                        }
                    }
                    is ContentBlock.ToolUse -> toolCalls.add(block)
                    else -> {}
                }
            }

            conversationHistory.add(Message(Role.ASSISTANT, response.content))

            if (textParts.isNotEmpty() && (!isHeartbeatRun || hadToolCallsThisRun)) {
                conversationStore.addMessage("assistant", textParts.joinToString(""))
            }

            Log.d(
                TAG,
                "Response: stopReason=${response.stopReason}, " +
                    "toolCalls=${toolCalls.size}, blocks=${response.content.size}, " +
                    "types=${response.content.map { it::class.simpleName }}"
            )

            if (response.stopReason != StopReason.TOOL_USE || toolCalls.isEmpty()) {
                if (isHeartbeatRun) {
                    val detection = HeartbeatDetector.analyze(textParts, hadToolCallsThisRun)
                    _events.emit(AgentEvent.HeartbeatComplete(detection))

                    if (detection.isTaskComplete) {
                        heartbeatManagerProvider.get().clearActiveTaskContext()
                    }

                    if (detection.heartbeatResult == HeartbeatResult.OK_NOTHING_TO_DO) {
                        pruneLastHeartbeatExchange()
                    }

                    heartbeatManagerProvider.get().onHeartbeatResult(detection.heartbeatResult)
                }

                _state.value = AgentState.IDLE
                return
            }

            hadToolCallsThisRun = true
            _state.value = AgentState.EXECUTING_TOOLS
            val toolResults = mutableListOf<ContentBlock>()

            for (call in toolCalls) {
                currentCoroutineContext().ensureActive()
                if (!sessionManager.isSessionActive()) break

                if (!isHeartbeatRun) {
                    _events.emit(AgentEvent.ToolCallStart(call.name, call.input))
                }

                val tool = toolRegistry.get(call.name)
                if (tool == null) {
                    toolResults.add(
                        ContentBlock.ToolResult(
                            call.id,
                            "Error: Unknown tool '${call.name}'",
                            isError = true
                        )
                    )
                    continue
                }

                if (!sessionManager.isSessionActive()) break

                val approved = checkApproval(call.name, call.input)

                currentCoroutineContext().ensureActive()
                if (!sessionManager.isSessionActive()) break

                if (!approved) {
                    toolResults.add(
                        ContentBlock.ToolResult(
                            call.id,
                            "Tool execution denied by user",
                            isError = true
                        )
                    )
                    if (!isHeartbeatRun) {
                        _events.emit(AgentEvent.ToolCallDenied(call.name))
                    }
                    continue
                }

                if (!sessionManager.isSessionActive()) break

                val result = try {
                    tool.execute(call.input)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ToolResult.error("Execution failed: ${e.message}")
                }

                val resultStr = if (result.success) {
                    result.data?.toString() ?: "Success"
                } else {
                    result.error ?: "Unknown error"
                }

                toolResults.add(
                    ContentBlock.ToolResult(
                        call.id,
                        resultStr,
                        isError = !result.success
                    )
                )

                if (!isHeartbeatRun) {
                    _events.emit(AgentEvent.ToolCallResult(call.name, result))
                }
            }

            if (!sessionManager.isSessionActive()) break

            conversationHistory.add(Message(Role.USER, toolResults))
            _state.value = AgentState.THINKING
        }

        if (!sessionManager.isSessionActive()) {
            _state.value = AgentState.IDLE
            return
        }

        if (iterations >= maxIterations) {
            _events.emit(AgentEvent.Error("Max iterations ($maxIterations) reached"))
            if (isHeartbeatRun) {
                heartbeatManagerProvider.get().onHeartbeatResult(HeartbeatResult.ERROR)
            }
            _state.value = AgentState.IDLE
        }
    }

    private fun pruneLastHeartbeatExchange() {
        if (conversationHistory.size >= 2) {
            val last = conversationHistory.last()
            val secondLast = conversationHistory[conversationHistory.size - 2]
            if (last.role == Role.ASSISTANT && secondLast.role == Role.USER) {
                conversationHistory.removeAt(conversationHistory.size - 1)
                conversationHistory.removeAt(conversationHistory.size - 1)
            }
        }
    }

    private suspend fun checkApproval(toolName: String, params: JsonObject): Boolean {
        if (!sessionManager.isSessionActive()) return false

        val policy = autonomyPolicy.getPolicy(toolName)
        return when (policy) {
            ToolApprovalPolicy.AUTO -> true
            ToolApprovalPolicy.DENY -> false
            ToolApprovalPolicy.ASK -> {
                _state.value = AgentState.WAITING_APPROVAL
                val request = ApprovalRequest(
                    toolName = toolName,
                    parameters = params,
                    description = "Allow $toolName?"
                )
                val result = approvalQueue.request(request)
                if (!sessionManager.isSessionActive()) return false
                _state.value = AgentState.EXECUTING_TOOLS
                result == ApprovalResult.APPROVED
            }
        }
    }

    fun loadHistory() {
        scope.launch {
            conversationHistory.clear()
            val stored = conversationStore.getRecentMessages(50)
            for (msg in stored) {
                val role = if (msg.role == "user") Role.USER else Role.ASSISTANT
                conversationHistory.add(Message(role, listOf(ContentBlock.Text(msg.content))))
            }
        }
    }

    companion object {
        private const val TAG = "AgentLoop"
    }
}

enum class AgentState {
    IDLE, THINKING, EXECUTING_TOOLS, WAITING_APPROVAL, PAUSED, ERROR
}

sealed class AgentEvent {
    data class UserMessage(val text: String) : AgentEvent()
    data class AssistantText(val text: String) : AgentEvent()
    data class ThinkingText(val text: String) : AgentEvent()
    data class ToolCallStart(val name: String, val params: JsonObject) : AgentEvent()
    data class ToolCallResult(val name: String, val result: ToolResult) : AgentEvent()
    data class ToolCallDenied(val name: String) : AgentEvent()
    data class Error(val message: String) : AgentEvent()
    data object HeartbeatStart : AgentEvent()
    data class HeartbeatComplete(val detection: HeartbeatDetector.DetectionResult) : AgentEvent()
}
