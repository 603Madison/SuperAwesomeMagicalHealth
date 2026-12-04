package com.health.server.ai

import com.health.api.AiProviderKind
import com.health.api.DataPath
import com.health.server.ApiError
import com.health.server.util.OutboundDns
import com.health.server.util.boundedString
import com.health.server.util.call
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/**
 * The model a person's requests go to, wherever it runs: Anthropic's or OpenAI's cloud, a model the
 * admin runs on their own machines, or one of the person's own. [identity] is what consent is given
 * for: it changes whenever what's sent would go somewhere else (another company, another host).
 */
class ModelEndpoint(
    val kind: AiProviderKind,
    /** The person's own model, not the server's. */
    val own: Boolean,
    /** An OpenAI-style base address, ending before /chat/completions ("http://nas:11434/v1"); empty for Anthropic. */
    val baseUrl: String,
    val model: String,
    val key: String,
    val vision: Boolean,
    /** Whether it may be on a home network (the admin's own model; a person's where webhooks may). */
    val privateNetworks: Boolean,
    /** Whether it may be on this machine itself (the admin's own model; tests). */
    val loopback: Boolean,
) {
    val host: String? get() = baseUrl.toHttpUrlOrNull()?.host

    val cloud: Boolean get() = kind.cloud && !own

    /** Who runs it, in words. */
    val who: String get() = when {
        own -> "Your own model"
        kind == AiProviderKind.SELF_HOSTED -> "This server's own model"
        else -> kind.company ?: kind.label
    }

    /** The model and where it is, for the audit and the insights card: "qwen3.5:9b on 192.168.1.20". */
    val label: String get() = if (kind == AiProviderKind.SELF_HOSTED) "$model on ${host ?: "your network"}" else model

    /** What consent is given for. Anthropic's is as it was before there was a choice, so earlier consents stay. */
    val identity: String get() = when {
        own -> "own:${host.orEmpty()}"
        kind == AiProviderKind.ANTHROPIC -> AiService.PROVIDER
        kind == AiProviderKind.OPENAI -> "OpenAI"
        else -> "self-hosted:${host.orEmpty()}"
    }

    /** The way out it goes by, for Settings › Where your data goes. */
    val path: DataPath get() = if (own) DataPath.AI_OWN_MODEL else DataPath.AI_ASSISTANT

    /** Anthropic's own SDK, or OpenAI's chat format. */
    val openAiStyle: Boolean get() = kind != AiProviderKind.ANTHROPIC
}

/**
 * OpenAI's chat completions API, spoken to OpenAI itself or anything that copies it: Ollama (/v1),
 * Open WebUI (/api), LM Studio, llama.cpp's server, vLLM. Only the addresses [OutboundDns] lets
 * through, no redirects, plain http only to a home network, and timeouts for a slow model on a
 * small machine. Neither what's sent nor what comes back is ever logged.
 */
class OpenAiClient(base: OkHttpClient, private val endpoint: ModelEndpoint) {
    private val log = LoggerFactory.getLogger("samh.ai")

    private val http: OkHttpClient = base.newBuilder()
        .dns(OutboundDns({ endpoint.privateNetworks }, { endpoint.loopback }))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // A small model on a home machine can take minutes over a long summary.
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(10, TimeUnit.MINUTES)
        .addNetworkInterceptor(PlainHttpAtHomeOnly)
        .build()

    /** One tool call the model asked for. */
    data class ToolCall(val id: String, val name: String, val arguments: JsonObject)

    /** The model's turn: its words, any tool calls, why it stopped, and what it cost. */
    data class Reply(
        val text: String,
        val toolCalls: List<ToolCall>,
        val finish: String?,
        val model: String,
        val inputTokens: Int,
        val outputTokens: Int,
        /** The message as it came, to send back in the next round. */
        val message: JsonObject,
    ) {
        val truncated: Boolean get() = finish == "length"
        val refused: Boolean get() = finish == "content_filter" || message["refusal"].let { it is JsonPrimitive && it.isString && it.content.isNotBlank() }
    }

    /** The model can't use tools here (an Ollama model without them, say): the caller sends a digest instead. */
    class NoTools : IOException("This model doesn't take tools")

    /**
     * One request. [schema] asks for JSON in that shape: a server that won't take a schema is asked
     * for plain JSON, and one that won't take that either for text (the reply is read leniently).
     */
    suspend fun chat(messages: List<JsonObject>, tools: List<JsonObject> = emptyList(), schema: JsonObject? = null, maxTokens: Int = 4_000): Reply {
        var format = if (schema == null) Format.NONE else Format.SCHEMA
        while (true) {
            val body = buildJsonObject {
                put("model", endpoint.model)
                put("messages", JsonArray(messages))
                put("stream", false)
                // OpenAI's newer models take only max_completion_tokens; servers that copy the API know max_tokens.
                put(if (endpoint.kind == AiProviderKind.OPENAI) "max_completion_tokens" else "max_tokens", maxTokens)
                if (endpoint.kind != AiProviderKind.OPENAI) put("temperature", 0.3)
                if (tools.isNotEmpty()) put("tools", JsonArray(tools))
                when (format) {
                    Format.SCHEMA -> put("response_format", buildJsonObject {
                        put("type", "json_schema")
                        put("json_schema", buildJsonObject { put("name", "answer"); put("schema", schema!!) })
                    })
                    Format.OBJECT -> put("response_format", buildJsonObject { put("type", "json_object") })
                    Format.NONE -> {}
                }
            }
            try {
                return send(body)
            } catch (e: Refused) {
                val text = e.body.lowercase()
                when {
                    tools.isNotEmpty() && "tool" in text -> throw NoTools()
                    format == Format.SCHEMA && FORMAT_WORDS.any { it in text } -> format = Format.OBJECT
                    format == Format.OBJECT && FORMAT_WORDS.any { it in text } -> format = Format.NONE
                    else -> throw ApiError.upstream("${endpoint.who} didn't accept the request (HTTP ${e.code})${e.reason()}")
                }
            }
        }
    }

    private enum class Format { SCHEMA, OBJECT, NONE }

    private class Refused(val code: Int, val body: String) : IOException("HTTP $code") {
        /** The server's own short reason, where it's plainly one (never what was sent). */
        fun reason(): String = runCatching {
            val o = Json.parseToJsonElement(body).jsonObject
            val error = o["error"]
            val message = when (error) {
                is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull
                is JsonPrimitive -> error.contentOrNull
                else -> null
            }
            message?.take(160)?.let { ": $it" }
        }.getOrNull().orEmpty()
    }

    private suspend fun send(body: JsonObject): Reply {
        val url = (endpoint.baseUrl.trimEnd('/') + "/chat/completions").toHttpUrlOrNull()
            ?: throw ApiError.badRequest("That model's address isn't a web address")
        val request = Request.Builder().url(url)
            .post(body.toString().toRequestBody(JSON))
            .apply { if (endpoint.key.isNotEmpty()) header("Authorization", "Bearer ${endpoint.key}") }
            .header("Accept", "application/json")
            .build()
        val text = try {
            http.call(request) { response -> read(response) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiError) {
            throw e
        } catch (e: Refused) {
            throw e
        } catch (e: OutboundDns.Refused) {
            throw ApiError.upstream("${endpoint.who} is at an address this server won't reach: ${e.message}")
        } catch (e: PlainHttp) {
            throw ApiError.upstream(e.message ?: "Plain http only reaches a model on a home network")
        } catch (e: java.net.SocketTimeoutException) {
            throw ApiError.upstream("${endpoint.who} took too long to answer. A smaller model, or a machine with more memory, would be quicker")
        } catch (e: IOException) {
            log.warn("Couldn't reach a model: {}", e.javaClass.simpleName)
            throw ApiError.upstream("Couldn't reach ${endpoint.who.replaceFirstChar { it.lowercase() }}${endpoint.host?.let { " at $it" } ?: ""}: is it running?")
        }
        return parse(text, endpoint.model)
    }

    private fun read(response: Response): String {
        val body = response.boundedString(MAX_REPLY)
        when {
            response.isSuccessful -> return body
            response.isRedirect -> throw ApiError.upstream("${endpoint.who} answered with a redirect, which this server doesn't follow: check its address")
            response.code == 401 || response.code == 403 -> throw ApiError.upstream("${endpoint.who} didn't accept the key: check it in the assistant's settings")
            response.code == 404 -> throw ApiError.upstream("${endpoint.who} doesn't know that model or address (HTTP 404): check both; for Ollama, pull the model first")
            response.code == 429 -> throw ApiError.tooMany("${endpoint.who} is limiting requests right now; try again in a minute")
            response.code in 400..499 -> throw Refused(response.code, body)
            else -> {
                log.warn("A model answered HTTP {}", response.code)
                throw ApiError.upstream("${endpoint.who} couldn't answer (HTTP ${response.code}); try again shortly")
            }
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val MAX_REPLY = 2 * 1024 * 1024
        private val FORMAT_WORDS = listOf("response_format", "json_schema", "json schema", "format", "grammar", "structured")

        /** OpenAI's chat reply, tolerant of the ways servers differ (content as parts, no usage, thinking left in). */
        fun parse(text: String, fallbackModel: String): Reply {
            val root = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw ApiError.upstream("The model's server answered with something that isn't OpenAI's format: check the address (it ends before /chat/completions)")
            }
            val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: throw ApiError.upstream("The model came back with nothing to say")
            val message = choice["message"] as? JsonObject ?: JsonObject(emptyMap())
            val content = when (val c = message["content"]) {
                is JsonPrimitive -> c.contentOrNull.orEmpty()
                is JsonArray -> c.mapNotNull { part -> ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }.joinToString("")
                else -> ""
            }
            val calls = (message["tool_calls"] as? JsonArray).orEmpty().mapNotNull { call ->
                val o = call as? JsonObject ?: return@mapNotNull null
                val f = o["function"] as? JsonObject ?: return@mapNotNull null
                val name = (f["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val args = when (val a = f["arguments"]) {
                    is JsonObject -> a
                    is JsonPrimitive -> ModelJson.objectIn(a.contentOrNull.orEmpty()) ?: JsonObject(emptyMap())
                    else -> JsonObject(emptyMap())
                }
                ToolCall((o["id"] as? JsonPrimitive)?.contentOrNull ?: "call_${name}_${args.hashCode()}", name, args)
            }
            val usage = root["usage"] as? JsonObject
            return Reply(
                text = ModelJson.withoutThinking(content).trim(),
                toolCalls = calls,
                finish = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull,
                model = (root["model"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null } ?: fallbackModel,
                inputTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.intOrNull ?: 0,
                outputTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.intOrNull ?: 0,
                message = JsonObject(message.filterKeys { it == "role" || it == "content" || it == "tool_calls" }.let { m ->
                    if (m["content"] == null || m["content"] is JsonNull) m + ("content" to JsonPrimitive(content)) else m
                }),
            )
        }

        fun system(text: String) = msg("system", text)
        fun user(text: String) = msg("user", text)
        fun assistant(text: String) = msg("assistant", text)

        private fun msg(role: String, text: String) = buildJsonObject { put("role", role); put("content", text) }

        /** A user turn with pictures (JPEG), for a model that can see. */
        fun userWithImages(text: String, jpegs: List<ByteArray>): JsonObject = buildJsonObject {
            put("role", "user")
            put("content", JsonArray(jpegs.map { jpeg ->
                buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(jpeg)) })
                }
            } + buildJsonObject { put("type", "text"); put("text", text) }))
        }

        fun toolResult(id: String, text: String) = buildJsonObject { put("role", "tool"); put("tool_call_id", id); put("content", text) }

        /** A connector tool as an OpenAI function. */
        fun function(name: String, description: String, parameters: JsonObject) = buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject { put("name", name); put("description", description); put("parameters", parameters) })
        }
    }
}

/** Plain http goes only to an address on a home network (or this machine): health data never crosses the internet unencrypted. */
private class PlainHttp(message: String) : IOException(message)

private object PlainHttpAtHomeOnly : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.isHttps) {
            val address = (chain.connection()?.route()?.socketAddress as? InetSocketAddress)?.address
            if (address == null || !OutboundDns.isPrivate(address)) {
                throw PlainHttp("Plain http only reaches a model on a home network; use https for one anywhere else")
            }
        }
        return chain.proceed(request)
    }
}

/**
 * Reading what a model said as JSON, leniently: small models wrap it in ```json fences, think out
 * loud first (<think>…</think>), add a sentence before or after, or leave a trailing comma.
 */
object ModelJson {
    private val THINK = Regex("(?is)<think>.*?</think>|<thinking>.*?</thinking>")

    fun withoutThinking(text: String): String = THINK.replace(text, "").let { t ->
        // An answer that starts thinking and never closes it has nothing to read before the close.
        val open = t.indexOf("<think>")
        if (open >= 0) t.substring(0, open) else t
    }

    /** The first JSON object in [text] (or a top-level array, as {"insights": […]}), or null. */
    fun objectIn(text: String): JsonObject? {
        val t = withoutThinking(text).replace("```json", "```").let { s ->
            val fenced = Regex("(?s)```\\s*(.*?)```").find(s)?.groupValues?.get(1)
            fenced ?: s
        }.trim()
        parse(t)?.let { return it }
        // From the first brace (or bracket) to its last.
        for ((open, close) in listOf('{' to '}', '[' to ']')) {
            val a = t.indexOf(open)
            val b = t.lastIndexOf(close)
            if (a >= 0 && b > a) parse(t.substring(a, b + 1))?.let { return it }
        }
        return null
    }

    private fun parse(s: String): JsonObject? {
        for (candidate in listOf(s, s.replace(Regex(",\\s*([}\\]])"), "$1"))) {
            val e: JsonElement = try {
                Json.parseToJsonElement(candidate)
            } catch (e: Exception) {
                continue
            }
            return when (e) {
                is JsonObject -> e
                is JsonArray -> JsonObject(mapOf("insights" to e))
                else -> null
            }
        }
        return null
    }
}
