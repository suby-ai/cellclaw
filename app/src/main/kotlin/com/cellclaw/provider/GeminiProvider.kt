
package com.cellclaw.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class GeminiProvider @Inject constructor() : Provider {

    override val name = "gemini"

    @Volatile
    private var apiKey: String = ""

    @Volatile
    private var model: String = DEFAULT_MODEL

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun configure(apiKey: String, model: String = DEFAULT_MODEL) {
        this.apiKey = apiKey
        this.model = model
    }

    override suspend fun complete(
        request: CompletionRequest
    ): CompletionResponse = withContext(Dispatchers.IO) {

        val requestApiKey = apiKey
        val requestModel = model

        if (requestApiKey.isBlank()) {
            throw ProviderException("Gemini API key is not configured")
        }

        val body = buildRequestBody(request)

        // Each request owns its own tool-name mapping.
        // This prevents concurrent requests from overwriting each other.
        val toolNameMap = request.tools.associate {
            it.name.replace(".", "_") to it.name
        }

        val url = "$API_URL/$requestModel:generateContent"

        for (attempt in 1..3) {
            try {
                val httpRequest = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", requestApiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(
                        body.toRequestBody(
                            "application/json".toMediaType()
                        )
                    )
                    .build()

                val response = client.newCall(httpRequest).execute()

                response.use { resp ->
                    val responseBody = resp.body?.string()
                        ?: throw ProviderException("Empty Gemini response")

                    if (!resp.isSuccessful) {
                        throw ProviderException(
                            "Gemini API returned HTTP ${resp.code}"
                        )
                    }

                    return@withContext parseResponse(
                        json.parseToJsonElement(responseBody).jsonObject,
                        toolNameMap
                    )
                }
            } catch (e: IOException) {
                if (attempt == 3) {
                    throw ProviderException(
                        "Gemini network request failed after 3 attempts"
                    )
                }

                delay(1000L * attempt)
            }
        }

        throw ProviderException("Gemini request could not be completed")
    }

    override fun stream(
        request: CompletionRequest
    ): Flow<StreamEvent> = flow {
        try {
            val response = complete(request)

            for (block in response.content) {
                when (block) {
                    is ContentBlock.Text ->
                        if (!block.thought) {
                            emit(StreamEvent.TextDelta(block.text))
                        }

                    is ContentBlock.ToolUse ->
                        emit(
                            StreamEvent.ToolUseStart(
                                block.id,
                                block.name
                            )
                        )

                    else -> {}
                }
            }

            emit(StreamEvent.Complete(response))
        } catch (e: Exception) {
            emit(
                StreamEvent.Error(
                    e.message ?: "Gemini request failed"
                )
            )
        }
    }.flowOn(Dispatchers.IO)

    private fun buildRequestBody(
        request: CompletionRequest
    ): String {

        return json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {

                putJsonObject("system_instruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject {
                            put("text", request.systemPrompt)
                        })
                    }
                }

                putJsonArray("contents") {
                    for (msg in request.messages) {
                        add(buildJsonObject {
                            put(
                                "role",
                                if (msg.role == Role.USER) "user" else "model"
                            )

                            putJsonArray("parts") {
                                for (block in msg.content) {
                                    when (block) {
                                        is ContentBlock.Text ->
                                            add(buildJsonObject {
                                                if (block.thought) {
                                                    put("text", "")
                                                    put("thought", true)

                                                    block.thoughtSignature?.let {
                                                        put("thoughtSignature", it)
                                                    }
                                                } else {
                                                    put("text", block.text)

                                                    block.thoughtSignature?.let {
                                                        put("thoughtSignature", it)
                                                    }
                                                }
                                            })

                                        is ContentBlock.ToolUse ->
                                            add(buildJsonObject {
                                                putJsonObject("functionCall") {
                                                    put(
                                                        "name",
                                                        block.name.replace(".", "_")
                                                    )
                                                    put("args", block.input)
                                                }

                                                block.thoughtSignature?.let {
                                                    put("thoughtSignature", it)
                                                }
                                            })

                                        is ContentBlock.ToolResult ->
                                            add(buildJsonObject {
                                                putJsonObject("functionResponse") {
                                                    put(
                                                        "name",
                                                        block.toolUseId.replace(".", "_")
                                                    )

                                                    putJsonObject("response") {
                                                        put("content", block.content)
                                                    }
                                                }
                                            })

                                        is ContentBlock.Image ->
                                            add(buildJsonObject {
                                                putJsonObject("inlineData") {
                                                    put("mimeType", block.mediaType)
                                                    put("data", block.base64Data)
                                                }
                                            })
                                    }
                                }
                            }
                        })
                    }
                }

                if (request.tools.isNotEmpty()) {
                    putJsonArray("tools") {
                        add(buildJsonObject {
                            putJsonArray("function_declarations") {
                                for (tool in request.tools) {
                                    val sanitized = tool.name.replace(".", "_")

                                    add(buildJsonObject {
                                        put("name", sanitized)
                                        put("description", tool.description)

                                        putJsonObject("parameters") {
                                            put("type", "OBJECT")

                                            putJsonObject("properties") {
                                                for ((key, prop) in
                                                    tool.inputSchema.properties
                                                ) {
                                                    putJsonObject(key) {
                                                        put(
                                                            "type",
                                                            prop.type.uppercase()
                                                        )

                                                        put(
                                                            "description",
                                                            prop.description
                                                        )

                                                        prop.enum?.let { values ->
                                                            putJsonArray("enum") {
                                                                values.forEach {
                                                                    add(it)
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }

                                            if (tool.inputSchema.required.isNotEmpty()) {
                                                putJsonArray("required") {
                                                    tool.inputSchema.required.forEach {
                                                        add(it)
                                                    }
                                                }
                                            }
                                        }
                                    })
                                }
                            }
                        })
                    }
                }

                putJsonObject("generationConfig") {
                    put("maxOutputTokens", request.maxTokens)
                }
            }
        )
    }

    private fun parseResponse(
        obj: JsonObject,
        toolNameMap: Map<String, String>
    ): CompletionResponse {

        val candidates = obj["candidates"]?.jsonArray
            ?: return CompletionResponse(emptyList(), StopReason.ERROR)

        val candidate = candidates.firstOrNull()?.jsonObject
            ?: return CompletionResponse(emptyList(), StopReason.ERROR)

        val content = candidate["content"]?.jsonObject
        val parts = content?.get("parts")?.jsonArray
            ?: JsonArray(emptyList())

        val blocks = mutableListOf<ContentBlock>()
        var hasToolCalls = false

        for (partElement in parts) {
            val part = partElement.jsonObject

            val signature =
                part["thoughtSignature"]?.jsonPrimitive?.contentOrNull

            val isThought =
                part["thought"]?.jsonPrimitive?.booleanOrNull ?: false

            part["text"]?.jsonPrimitive?.contentOrNull?.let {
                if (it.isNotBlank() || (isThought && signature != null)) {
                    blocks.add(
                        ContentBlock.Text(
                            it,
                            thoughtSignature = signature,
                            thought = isThought
                        )
                    )
                }
            }

            part["functionCall"]?.jsonObject?.let { fc ->
                hasToolCalls = true

                val fcName =
                    fc["name"]?.jsonPrimitive?.content ?: ""

                val toolName = toolNameMap[fcName]
                    ?: toolNameMap.values.firstOrNull {
                        it.endsWith(".$fcName") ||
                            it.endsWith(".${fcName.replace("_", ".")}")
                    }
                    ?: fcName.replace("_", ".")

                val args = fc["args"]?.jsonObject
                    ?: JsonObject(emptyMap())

                blocks.add(
                    ContentBlock.ToolUse(
                        id = fcName,
                        name = toolName,
                        input = args,
                        thoughtSignature = signature
                    )
                )
            }
        }

        val finishReason =
            candidate["finishReason"]?.jsonPrimitive?.contentOrNull

        val stopReason = when {
            hasToolCalls -> StopReason.TOOL_USE
            finishReason == "MAX_TOKENS" -> StopReason.MAX_TOKENS
            else -> StopReason.END_TURN
        }

        return CompletionResponse(blocks, stopReason)
    }

    companion object {
        const val API_URL =
            "https://generativelanguage.googleapis.com/v1beta/models"

        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    }
}
