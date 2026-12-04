package com.health.server.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaFallbacksParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.anthropic.models.beta.messages.StructuredOutputConfig
import com.anthropic.services.blocking.beta.MessageService
import com.health.api.AiAuditEntry
import com.health.api.AiBreakdownReply
import com.health.api.AiBreakdownRequest
import com.health.api.AiChatReply
import com.health.api.AiChatRequest
import com.health.api.AiConsent
import com.health.api.AiLook
import com.health.api.AiOwnModel
import com.health.api.AiOwnModelInput
import com.health.api.AiProviderKind
import com.health.api.AiSettings
import com.health.api.AiStatus
import com.health.api.FoodPhotoEstimate
import com.health.api.FoodPhotoItem
import com.health.api.Meal
import com.health.api.Metric
import com.health.api.Module
import com.health.api.PortionEstimate
import com.health.api.PortionFood
import com.health.api.RoutineStep
import com.health.api.User
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.care.SharedView
import com.health.server.mcp.McpServer
import com.health.server.photos.Images
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.format.TextStyle
import java.util.Base64
import java.util.Locale

/**
 * The optional AI assistant: off until the admin turns it on with an Anthropic key, and then only
 * for people who opt in. It answers from the person's own data by calling the AI connector's tools
 * (through [AiTools]' allowlist), limited to the features they allowed; it never sees progress
 * photos or other accounts. A photo of food goes only when the person takes one for an estimate
 * ([foodPhoto]), and isn't kept. Conversations aren't kept; each request is logged (kind,
 * features, tools, model, tokens) without its text.
 */
class AiService(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.ai")
    val store = AiStore(services.db, services.box, services.clock, services.personal)
    private val mcp = McpServer(services)

    /** Where Anthropic is (a test server in tests), and how often the SDK retries. */
    @Volatile var baseUrl: String? = null
    @Volatile var maxRetries: Int = 2

    @Volatile private var client: Pair<String, AnthropicClient>? = null

    private fun client(key: String): AnthropicClient {
        val id = "$key|${baseUrl.orEmpty()}|$maxRetries"
        client?.let { (current, made) -> if (current == id) return made }
        val made = AnthropicOkHttpClient.builder()
            .apiKey(key)
            .apply { baseUrl?.let { baseUrl(it) } }
            .maxRetries(maxRetries)
            .timeout(Duration.ofMinutes(3))
            .build()
        client?.second?.let { runCatching { it.close() } }
        client = id to made
        return made
    }

    // ---------------------------------------------------------------- Settings (admin)

    /** Where OpenAI is (a test server in tests). */
    @Volatile var openAiUrl: String = OPENAI_URL

    /** Whether each self-hosted model (by address and name) took tools last time: one that didn't gets a summary instead. */
    private val takesTools = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** What happens to people's insights and runs (ai/Insights.kt). */
    val insights: InsightService by lazy { InsightService(services) }

    suspend fun settings(): AiSettings = store.settings().let { s ->
        s.copy(
            hasKey = store.key().isNotEmpty(),
            openAi = s.openAi.copy(hasKey = store.key(AiProviderKind.OPENAI).isNotEmpty()),
            selfHosted = s.selfHosted.copy(hasKey = store.key(AiProviderKind.SELF_HOSTED).isNotEmpty()),
        )
    }

    suspend fun saveSettings(change: AiSettings): AiSettings {
        val current = store.settings()
        when (change.provider) {
            AiProviderKind.ANTHROPIC -> if (change.model.isBlank() || !MODEL_ID.matches(change.model)) throw ApiError.badRequest("That doesn't look like an Anthropic model id")
            AiProviderKind.OPENAI -> if (!OPEN_MODEL.matches(change.openAi.model.trim())) throw ApiError.badRequest("Say which OpenAI model to use")
            AiProviderKind.SELF_HOSTED -> {
                checkAddress(change.selfHosted.baseUrl)
                if (!OPEN_MODEL.matches(change.selfHosted.model.trim())) throw ApiError.badRequest("Say which model to use, as your server names it (for Ollama, like qwen3.5:9b)")
            }
        }
        if (change.effort !in EFFORTS) throw ApiError.badRequest("Effort is one of ${EFFORTS.joinToString()}")
        if (change.dailyLimit !in 1..1000) throw ApiError.badRequest("The daily limit is 1 to 1000 questions")
        // A company's cloud takes the admin's acknowledgement of where data goes, in the same request, once for each company.
        val acknowledged = change.acknowledgedAt?.takeIf { it > 0 && it != current.acknowledgedAt }
        val acknowledgedFor = current.acknowledgedFor ?: AiProviderKind.ANTHROPIC.takeIf { current.acknowledgedAt != null }
        if (change.enabled && change.provider.cloud && acknowledgedFor != change.provider && acknowledged == null) {
            throw ApiError.badRequest("Turning on the assistant with ${change.provider.company} needs your acknowledgement that what it looks at is sent to ${change.provider.company}")
        }
        val stored = change.copy(
            openAi = change.openAi.copy(baseUrl = "", model = change.openAi.model.trim(), hasKey = false),
            selfHosted = change.selfHosted.copy(baseUrl = change.selfHosted.baseUrl.trim().trimEnd('/'), model = change.selfHosted.model.trim(), hasKey = false),
            acknowledgedAt = acknowledged ?: current.acknowledgedAt,
            acknowledgedFor = if (acknowledged != null && change.provider.cloud) change.provider else acknowledgedFor,
        )
        store.saveSettings(stored)
        return settings()
    }

    /** An OpenAI-style address: http or https, a host, nothing after the path. */
    private fun checkAddress(url: String) {
        val parsed = url.trim().toHttpUrlOrNull()
        if (parsed == null || parsed.host.isBlank() || parsed.username.isNotEmpty() || parsed.query != null || parsed.fragment != null) {
            throw ApiError.badRequest("Give the model's address, like http://192.168.1.20:11434/v1 for Ollama or http://nas.local:3000/api for Open WebUI")
        }
    }

    suspend fun setKey(key: String, provider: AiProviderKind = AiProviderKind.ANTHROPIC) {
        val trimmed = key.trim()
        // A self-hosted model's key is whatever its server takes (Open WebUI's, LM Studio's), if it takes one.
        val shortest = if (provider == AiProviderKind.SELF_HOSTED) 1 else 20
        if (trimmed.isNotEmpty() && (trimmed.length < shortest || trimmed.length > 4_000 || trimmed.any { it.isWhitespace() })) throw ApiError.badRequest("That doesn't look like an API key")
        store.setKey(trimmed, provider)
        client = null
    }

    /** A tiny request, to check the key, address and model work. */
    suspend fun test(): AiTestResult {
        val settings = store.settings()
        val endpoint = configured(settings) ?: return AiTestResult(false, when (settings.provider) {
            AiProviderKind.SELF_HOSTED -> "Give the model's address and name first."
            AiProviderKind.OPENAI -> "Give OpenAI's key and a model first."
            AiProviderKind.ANTHROPIC -> "No API key is set yet."
        })
        return try {
            val answer = complete(endpoint, "Reply with the single word: ready", "Are you there?", null, 1_024)
            AiTestResult(true, "${endpoint.who} answered (${answer.model}).")
        } catch (e: ApiError) {
            AiTestResult(false, e.message ?: "It didn't work")
        }
    }

    // ---------------------------------------------------------------- Which model

    /** The server's model as set up, whether or not it's turned on. */
    private suspend fun configured(s: AiSettings): ModelEndpoint? = when (s.provider) {
        AiProviderKind.ANTHROPIC -> store.key().takeIf { it.isNotEmpty() }?.let { ModelEndpoint(AiProviderKind.ANTHROPIC, false, "", s.model, it, vision = true, privateNetworks = false, loopback = false) }
        AiProviderKind.OPENAI -> store.key(AiProviderKind.OPENAI).takeIf { it.isNotEmpty() && s.openAi.model.isNotBlank() }?.let {
            // OpenAI is on the internet: never a home network (tests stand in for it with this machine).
            val test = services.config.outboundLoopback
            ModelEndpoint(AiProviderKind.OPENAI, false, openAiUrl, s.openAi.model, it, s.openAi.vision, privateNetworks = test, loopback = test)
        }
        // The admin's own machine: a home network, or this machine itself, is where it usually is.
        AiProviderKind.SELF_HOSTED -> s.selfHosted.takeIf { it.baseUrl.isNotBlank() && it.model.isNotBlank() }?.let {
            ModelEndpoint(AiProviderKind.SELF_HOSTED, false, it.baseUrl, it.model, store.key(AiProviderKind.SELF_HOSTED), it.vision, privateNetworks = true, loopback = true)
        }
    }

    /** The server's model, where it's turned on and set up. */
    suspend fun serverEndpoint(): ModelEndpoint? = store.settings().takeIf { it.enabled }?.let { configured(it) }

    /** A person's own model as kept (its key with it), sealed in their settings. */
    @Serializable
    private data class OwnStored(val baseUrl: String, val model: String, val key: String = "", val vision: Boolean = false, val use: Boolean = true)

    private suspend fun ownStored(userId: String): OwnStored? {
        val stored = services.userSettings.get(userId, OWN_KEY, OwnStored.serializer())
        // There, but locked with their own key on this sign-in: never another model in its place.
        if (stored == null && services.keys.personal(userId) && com.health.server.keys.Keys.dek(userId) == null && services.db.tx { one("SELECT 1 FROM user_settings WHERE user_id = ? AND key = ?", userId, OWN_KEY) { true } } == true) {
            throw com.health.server.keys.KeyLocked(userId)
        }
        return stored
    }

    private suspend fun ownEndpoint(userId: String, stored: OwnStored) = ModelEndpoint(
        AiProviderKind.SELF_HOSTED, own = true, baseUrl = stored.baseUrl, model = stored.model, key = stored.key, vision = stored.vision,
        // As webhooks and Mealie: a home network only where the admin lets people's own addresses reach one.
        privateNetworks = services.settings.get().webhooksPrivateNetworks,
        loopback = services.config.outboundLoopback,
    )

    /** Where [userId]'s requests go: their own model where the admin allows it and they chose it, else the server's. */
    suspend fun endpointFor(userId: String): ModelEndpoint? {
        val settings = store.settings()
        if (settings.allowOwnModels) {
            ownStored(userId)?.takeIf { it.use && it.baseUrl.isNotBlank() && it.model.isNotBlank() }?.let { return ownEndpoint(userId, it) }
        }
        return serverEndpoint()
    }

    suspend fun ownModel(user: User): AiOwnModel? = ownStored(user.id)?.let { AiOwnModel(it.baseUrl, it.model, it.key.isNotEmpty(), it.vision, it.use) }

    suspend fun saveOwnModel(user: User, input: AiOwnModelInput): AiOwnModel {
        if (!store.settings().allowOwnModels) throw ApiError.forbidden("Your server's admin hasn't turned on using your own model")
        checkAddress(input.baseUrl)
        if (!OPEN_MODEL.matches(input.model.trim())) throw ApiError.badRequest("Say which model to use, as your server names it (for Ollama, like qwen3.5:9b)")
        val before = runCatching { ownStored(user.id) }.getOrNull()
        val key = when (val k = input.apiKey?.trim()) {
            null -> before?.key.orEmpty()
            else -> k.also { if (it.length > 4_000 || it.any(Char::isWhitespace)) throw ApiError.badRequest("That doesn't look like a key") }
        }
        val stored = OwnStored(input.baseUrl.trim().trimEnd('/'), input.model.trim(), key, input.vision, input.use)
        services.userSettings.put(user.id, OWN_KEY, stored, OwnStored.serializer())
        val host = ownEndpoint(user.id, stored).host
        if (before?.baseUrl != stored.baseUrl || before.use != stored.use) {
            services.access.record(user.id, com.health.api.AccessKind.ASSISTANT, if (stored.use) "Set the assistant to use your own model at $host" else "Saved your own model at $host, not in use")
        }
        return AiOwnModel(stored.baseUrl, stored.model, stored.key.isNotEmpty(), stored.vision, stored.use)
    }

    /** The model test on the server's model as set up (a made-up month: no one's data). */
    suspend fun modelTest(): com.health.api.AiModelTestResult {
        val endpoint = configured(store.settings()) ?: throw ApiError.badRequest("Set up the model first: its address, name and any key")
        return ModelGuide.test(this, endpoint, services.clock)
    }

    /** The model test on a person's own model (a made-up month: none of their data). */
    suspend fun ownModelTest(user: User): com.health.api.AiModelTestResult {
        if (!store.settings().allowOwnModels) throw ApiError.forbidden("Your server's admin hasn't turned on using your own model")
        val stored = ownStored(user.id) ?: throw ApiError.badRequest("Save your model first")
        if (!services.privacy.allows(user.id, com.health.api.DataPath.AI_OWN_MODEL)) throw ApiError.forbidden(com.health.server.platform.PrivacyStore.pausedText("Your own model"))
        return ModelGuide.test(this, ownEndpoint(user.id, stored), services.clock)
    }

    suspend fun deleteOwnModel(user: User) {
        services.userSettings.delete(user.id, OWN_KEY)
        services.access.record(user.id, com.health.api.AccessKind.ASSISTANT, "Removed your own model from the assistant")
    }

    // ---------------------------------------------------------------- A person's status and consent

    suspend fun status(user: User): AiStatus {
        val settings = store.settings()
        // Their own model locked with their own key on this sign-in: shown as the server's, and asking says "Locked".
        val endpoint = com.health.server.keys.lockedOr(serverEndpoint()) { endpointFor(user.id) }
        val kind = endpoint?.kind ?: settings.provider
        val cloud = endpoint?.cloud ?: kind.cloud
        return AiStatus(
            available = endpoint != null,
            provider = endpoint?.who ?: kind.company ?: "This server's own model",
            model = endpoint?.label,
            providerKind = kind,
            cloud = cloud,
            host = endpoint?.takeIf { !cloud }?.host,
            ownModel = endpoint?.own == true,
            ownModelsAllowed = settings.allowOwnModels,
            insightsAllowed = settings.allowInsights,
            vision = endpoint?.vision ?: false,
            consent = endpoint?.let { e -> com.health.server.keys.lockedOr(null) { consentOf(user.id, e) } },
            usedToday = usedToday(user.id),
            dailyLimit = limitFor(settings, endpoint),
            loggingAllowed = endpoint != null && settings.allowLogging,
            // Not set up yet: the chosen company's notice all the same (as before there was a choice), none for a model not there.
            dataNotice = endpoint?.let(::notice) ?: if (kind == AiProviderKind.ANTHROPIC) DATA_NOTICE else "",
            termsUrl = TERMS[kind]?.first?.takeIf { cloud },
            privacyUrl = TERMS[kind]?.second?.takeIf { cloud },
            paused = !services.privacy.allows(user.id, endpoint?.path ?: com.health.api.DataPath.AI_ASSISTANT),
        )
    }

    /** A person's own model costs this server nothing: only the ceiling applies. */
    private fun limitFor(settings: AiSettings, endpoint: ModelEndpoint?) = if (endpoint?.own == true) OWN_LIMIT else settings.dailyLimit

    /** Where what it looks at goes, said plainly for this model. */
    fun notice(endpoint: ModelEndpoint): String = when {
        endpoint.own -> OWN_NOTICE.replace("HOST", endpoint.host ?: "your own machine")
        endpoint.kind == AiProviderKind.SELF_HOSTED -> SELF_HOSTED_NOTICE.replace("HOST", endpoint.host ?: "the admin's own machine")
        endpoint.kind == AiProviderKind.OPENAI -> DATA_NOTICE.replace("Anthropic, a company", "OpenAI, a company").replace("its Claude model", "its ${endpoint.model} model")
            .replace("Anthropic handles", "OpenAI handles").replace("the Anthropic account", "the OpenAI account")
        else -> DATA_NOTICE
    }

    private suspend fun consentOf(userId: String, endpoint: ModelEndpoint): AiConsent? =
        store.consent(userId)?.takeIf { it.provider == endpoint.identity && it.consent.acknowledged }?.consent

    /** The person's consent for where their requests go now, if they gave it (for insights). */
    suspend fun consentFor(userId: String, endpoint: ModelEndpoint): AiConsent? = consentOf(userId, endpoint)

    suspend fun saveConsent(user: User, consent: AiConsent): AiConsent {
        val endpoint = endpointFor(user.id) ?: throw ApiError.conflict("The assistant isn't turned on on this server")
        if (!consent.acknowledged) throw ApiError.badRequest(if (endpoint.cloud) "Read what the assistant sends to ${endpoint.who}, and tick that you understand, first" else "Read how the assistant works, and tick that you understand, first")
        val modules = consent.modules - AiTools.NEVER
        if (modules.any { it.sensitive } && !consent.sensitiveAcknowledged) {
            throw ApiError.badRequest("Letting it see ${modules.filter { it.sensitive }.joinToString { it.label }} needs its own tick: these are private")
        }
        val settings = store.settings()
        if (consent.allowLogging && !settings.allowLogging) throw ApiError.badRequest("Your server's admin hasn't allowed the assistant to log entries")
        val before = com.health.server.keys.lockedOr(null) { consentOf(user.id, endpoint) }
        val saved = consent.copy(modules = modules, since = services.clock())
        store.saveConsent(user.id, AiStore.StoredConsent(saved, endpoint.identity))
        if (before == null || before.modules != saved.modules || before.allowLogging != saved.allowLogging) {
            services.access.record(
                user.id, com.health.api.AccessKind.ASSISTANT,
                (if (before == null) "Turned on the assistant (${endpoint.who}" else "Changed what the assistant may see (${endpoint.who}") +
                    "): ${modules.size} feature${if (modules.size == 1) "" else "s"}" + (if (saved.allowLogging) ", may log entries" else ""),
            )
        }
        return saved
    }

    suspend fun deleteConsent(user: User) {
        store.deleteConsent(user.id)
        services.access.record(user.id, com.health.api.AccessKind.ASSISTANT, "Turned off the assistant")
    }

    suspend fun audit(user: User, days: Int): List<com.health.api.AiAuditEntry> {
        val zone = services.profiles.days(user.id)
        val from = zone.start(zone.today(services.clock()).minusDays((days - 1).toLong()))
        return store.auditSince(user.id, from)
    }

    private suspend fun usedToday(userId: String): Int {
        val zone = services.profiles.days(userId)
        return store.countSince(userId, zone.start(zone.today(services.clock())))
    }

    /** Everything a request needs: on, set up, consented, and under the day's limit. */
    private suspend fun ready(user: User): Ready {
        val settings = store.settings()
        val endpoint = endpointFor(user.id) ?: throw ApiError.conflict("The assistant isn't turned on on this server")
        val consent = consentOf(user.id, endpoint) ?: throw ApiError.forbidden("Turn on the assistant for yourself first, in Settings › AI assistant")
        if (!services.privacy.allows(user.id, endpoint.path)) throw ApiError.forbidden(com.health.server.platform.PrivacyStore.pausedText("The assistant"))
        val used = usedToday(user.id)
        val limit = limitFor(settings, endpoint)
        if (used >= limit) throw ApiError.tooMany("That's today's $limit questions; the assistant is back tomorrow")
        return Ready(settings, endpoint, consent, used, limit)
    }

    private class Ready(val settings: AiSettings, val endpoint: ModelEndpoint, val consent: AiConsent, val used: Int, val limit: Int)

    /** Requests being answered now, by person: they count against the day's limit before they're done. */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Runs one request in a slot of its own: counted against the day's limit from the start (so a
     * burst of them can't slip past it), and at most [AT_ONCE] at a time for a person.
     */
    private suspend inline fun <T> withSlot(user: User, block: (Ready) -> T): T {
        val ready = ready(user)
        val taken = inFlight.compute(user.id) { _, n -> (n ?: 0) + 1 }!!
        try {
            if (taken > AT_ONCE) throw ApiError.tooMany("One question at a time: the last one is still being answered")
            if (ready.used + taken > ready.limit) throw ApiError.tooMany("That's today's ${ready.limit} questions; the assistant is back tomorrow")
            return block(ready)
        } finally {
            inFlight.compute(user.id) { _, n -> if (n == null || n <= 1) null else n - 1 }
        }
    }

    // ---------------------------------------------------------------- Chat

    /** One reply's tool use: what it looked at, and whether it has read words from outside the person's data. */
    private inner class Turn(val user: User, val caller: McpServer.Caller, val modules: Set<Module>, val available: List<McpServer.AssistantTool>) {
        val looked = mutableListOf<AiLook>()

        // Once a turn has read words from outside the person's own data (food names from Open Food
        // Facts or their Mealie), it logs nothing but food: words hidden in a recipe's name can't
        // get a dose marked taken or a check-in written.
        private var readOutside = false

        /** Runs one tool the model asked for: its text, and whether it failed. */
        suspend fun use(name: String, args: JsonObject): Pair<String, Boolean> {
            val tool = available.firstOrNull { it.name == name }
            val (result, failed) = when {
                tool == null -> "That tool isn't available." to true
                tool.writes && readOutside && name != "log_food" ->
                    "Not logged: this turn read food names from outside databases, so it only logs food. Ask the person to log this themselves, or to ask again in a new message." to true
                else -> runTool(user, caller, modules, name, args)
            }
            if (name in OUTSIDE_WORDS) readOutside = true
            if (tool != null && !failed) {
                looked += AiLook(name, AiTools.moduleOf(name) ?: moduleForSpecial(name, args), AiTools.summary(name, args, tool.writes))
            }
            return result.ifBlank { "(nothing)" } to failed
        }
    }

    private class Answer(val text: String?, val model: String, val input: Long, val output: Long)

    suspend fun chat(user: User, request: AiChatRequest): AiChatReply = withSlot(user) { ready ->
        val history = conversation(request)
        val modules = ready.consent.modules - AiTools.NEVER
        val caller = McpServer.Caller(
            user = user,
            canLog = ready.settings.allowLogging && ready.consent.allowLogging,
            scope = modules.filter { it.sensitive }.toSet(),
            // Water turned off: log_water isn't offered, and the day and trends leave water out.
            water = services.days.showsWater(user.id),
        )
        val turn = Turn(user, caller, modules, AiTools.allowed(mcp.assistantTools(caller), modules))
        val answer = if (ready.endpoint.openAiStyle) chatOpenAi(ready, history, turn) else chatAnthropic(ready, history, turn)
        val final = answer.text?.ifBlank { null } ?: "I looked at quite a lot and couldn't finish. Could you ask something a little narrower?"
        val usedModules = turn.looked.mapNotNull { it.module }.toSet()
        store.audit(user.id, AiAuditEntry(services.clock(), "chat", usedModules, turn.looked.map { it.tool }.distinct(), auditModel(ready.endpoint, answer.model), answer.input.toInt(), answer.output.toInt()))
        return AiChatReply(final, turn.looked, usedModules, ready.used + 1)
    }

    /** The model as the audit names it: where it ran too, for a self-hosted one. */
    private fun auditModel(endpoint: ModelEndpoint, model: String) = if (endpoint.kind == AiProviderKind.SELF_HOSTED) "$model on ${endpoint.host ?: "a home network"}" else model

    private suspend fun chatAnthropic(ready: Ready, steps: List<Pair<String, String>>, turn: Turn): Answer {
        val history = steps.map { (role, text) -> if (role == "user") Step.User(text) else Step.Assistant(text) }.toMutableList<Step>()
        val tools = turn.available.map(AiTools::definition)
        val system = systemBlocks(turn.user, turn.modules, turn.caller.canLog)
        var input = 0L
        var output = 0L
        var model = ready.endpoint.model
        for (round in 1..MAX_ROUNDS) {
            val response = call(ready.endpoint.key) {
                base(ready.endpoint.model, 16_000L)
                    .systemOfBetaTextBlockParams(system)
                    .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(ready.settings.effort)).build())
                    // Caches the growing conversation through the tool rounds, after the system prompt's own breakpoint.
                    .cacheControl(BetaCacheControlEphemeral.builder().build())
                    .apply { tools.forEach { addTool(it) } }
                    .apply { history.forEach { it.addTo(this) } }
                    .build()
            }
            input += response.usage().inputTokens()
            output += response.usage().outputTokens()
            model = response.model().asString()
            val text = response.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("\n").trim()
            when (response.stopReason().orElse(null)) {
                BetaStopReason.REFUSAL -> return Answer(REFUSED, model, input, output)
                BetaStopReason.TOOL_USE -> {
                    val uses = response.content().mapNotNull { it.toolUse().orElse(null) }
                    if (uses.isEmpty()) return Answer(text, model, input, output)
                    // Every result goes back in one message.
                    val results = uses.map { use ->
                        val args = runCatching { AiTools.json(use._input().convert(Map::class.java)) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
                        val (result, failed) = turn.use(use.name(), args)
                        BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder().toolUseId(use.id()).content(result).isError(failed).build())
                    }
                    history += Step.Reply(response)
                    history += Step.Results(results)
                }
                BetaStopReason.PAUSE_TURN -> history += Step.Reply(response)
                BetaStopReason.MAX_TOKENS -> return Answer(text.ifBlank { "That was a lot to answer at once." } + CUT_SHORT, model, input, output)
                else -> return Answer(text, model, input, output)
            }
        }
        return Answer(null, model, input, output)
    }

    /**
     * OpenAI's format: OpenAI itself, or a self-hosted model. One that can't use tools (many small
     * models can't) gets a summary of the person's last four weeks in the allowed features instead,
     * and answers from that; which models can is remembered until the server restarts.
     */
    private suspend fun chatOpenAi(ready: Ready, steps: List<Pair<String, String>>, turn: Turn): Answer {
        val client = OpenAiClient(services.http, ready.endpoint)
        val remembered = ready.endpoint.identity + "|" + ready.endpoint.model
        val tools = turn.available.map { OpenAiClient.function(it.name, it.description, AiTools.parameters(it)) }
        var useTools = tools.isNotEmpty() && takesTools[remembered] != false
        val system = systemText(turn.user, turn.modules, turn.caller.canLog)
        suspend fun withDigest(): String = system + "\n\n" + NO_TOOLS + "\n\n" + insights.digest(turn.user.id, turn.modules).text
        val messages = mutableListOf(OpenAiClient.system(if (useTools) system else withDigest()))
        steps.forEach { (role, text) -> messages += if (role == "user") OpenAiClient.user(text) else OpenAiClient.assistant(text) }
        var input = 0L
        var output = 0L
        var model = ready.endpoint.model
        var round = 0
        while (round < MAX_ROUNDS) {
            round++
            val reply = try {
                client.chat(messages, if (useTools) tools else emptyList(), maxTokens = 8_000)
            } catch (e: OpenAiClient.NoTools) {
                takesTools[remembered] = false
                useTools = false
                messages[0] = OpenAiClient.system(withDigest())
                continue
            }
            if (useTools) takesTools[remembered] = true
            input += reply.inputTokens
            output += reply.outputTokens
            model = reply.model
            when {
                reply.refused -> return Answer(REFUSED, model, input, output)
                reply.toolCalls.isNotEmpty() && useTools -> {
                    messages += reply.message
                    reply.toolCalls.forEach { call -> messages += OpenAiClient.toolResult(call.id, turn.use(call.name, call.arguments).first) }
                }
                reply.truncated -> return Answer(reply.text.ifBlank { "That was a lot to answer at once." } + CUT_SHORT, model, input, output)
                else -> return Answer(reply.text, model, input, output)
            }
        }
        return Answer(null, model, input, output)
    }

    /** The conversation from the app: user and assistant turns, starting and ending with the person. */
    private fun conversation(request: AiChatRequest): List<Pair<String, String>> {
        val merged = mutableListOf<Pair<String, String>>()
        request.messages.takeLast(MAX_MESSAGES).forEach { m ->
            val role = m.role.lowercase()
            if (role != "user" && role != "assistant") throw ApiError.badRequest("Messages are from the user or the assistant")
            val text = m.text.trim().take(MAX_MESSAGE_CHARS)
            if (text.isEmpty()) return@forEach
            if (merged.lastOrNull()?.first == role) merged[merged.lastIndex] = role to merged.last().second + "\n\n" + text
            else merged += role to text
        }
        while (merged.firstOrNull()?.first == "assistant") merged.removeAt(0)
        if (merged.isEmpty() || merged.last().first != "user") throw ApiError.badRequest("Ask something first")
        return merged
    }

    private sealed class Step {
        abstract fun addTo(builder: MessageCreateParams.Builder)
        class User(val text: String) : Step() {
            override fun addTo(builder: MessageCreateParams.Builder) { builder.addUserMessage(text) }
        }
        class Assistant(val text: String) : Step() {
            override fun addTo(builder: MessageCreateParams.Builder) { builder.addAssistantMessage(text) }
        }
        /** The model's own turn, as it came (thinking and tool calls included). */
        class Reply(val message: BetaMessage) : Step() {
            override fun addTo(builder: MessageCreateParams.Builder) { builder.addMessage(message) }
        }
        class Results(val blocks: List<BetaContentBlockParam>) : Step() {
            override fun addTo(builder: MessageCreateParams.Builder) { builder.addUserMessageOfContentBlockParams(blocks) }
        }
    }

    /** Runs one tool for the person: its text, and whether it failed. */
    private suspend fun runTool(user: User, caller: McpServer.Caller, modules: Set<Module>, name: String, args: JsonObject): Pair<String, Boolean> = try {
        val own = JsonObject(args.filterKeys { it != "account" })
        when (name) {
            AiTools.DAY -> {
                val summary = services.days.summary(user.id, (own["date"] as? JsonPrimitive)?.contentOrNull ?: "today")
                mcp.formatDay(SharedView.limit(summary, modules), services.profiles.get(user.id).units, caller.scope, caller.water)
            }
            AiTools.TRENDS -> {
                val zone = services.profiles.days(user.id)
                val to = (own["to"] as? JsonPrimitive)?.contentOrNull?.let { zone.parse(it, services.clock()) }
                val days = (own["days"] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }?.coerceIn(1, 365) ?: 30
                mcp.trendsTable(services.days.trends(user.id, null, to, days).days.map { SharedView.limit(it, modules) }, caller.scope, caller.water)
            }
            AiTools.READINGS -> {
                val metric = (own["metric"] as? JsonPrimitive)?.contentOrNull?.uppercase()?.let { runCatching { Metric.valueOf(it) }.getOrNull() }
                    ?: throw IllegalArgumentException("Which reading? One of ${Metric.entries.joinToString { it.name.lowercase() }}")
                val module = SharedView.moduleOf(metric)
                if (module !in modules) throw IllegalArgumentException("${metric.label} is part of ${module.label}, which the person hasn't let you see")
                mcp.runAssistantTool(caller, name, own)
            }
            AiTools.CONDITIONS -> {
                // Stricter than the connector's: every feature a condition turns on must be allowed, not just its private ones.
                val visible = services.conditions.get(user.id).conditions.filter { c ->
                    com.health.server.conditions.ConditionsService.modulesOf(c).let { m -> m.isNotEmpty() && m.all { it in modules } }
                }
                if (visible.isEmpty()) "None that the person has let you see." else visible.joinToString("\n") { c ->
                    "${c.name}${c.status?.let { " (${it.label.lowercase()})" } ?: ""}${c.since?.let { ", since $it" } ?: ""}${c.notes?.let { ": $it" } ?: ""}"
                }
            }
            else -> mcp.runAssistantTool(caller, name, own)
        } to false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        (e.message ?: "That didn't work") to true
    }

    private fun moduleForSpecial(name: String, args: JsonObject): Module? = when (name) {
        AiTools.READINGS -> (args["metric"] as? JsonPrimitive)?.contentOrNull?.uppercase()
            ?.let { runCatching { Metric.valueOf(it) }.getOrNull() }?.let(SharedView::moduleOf)
        else -> null
    }

    /** Today's details for this person, after the stable prompt. */
    private suspend fun details(user: User, modules: Set<Module>, canLog: Boolean): String {
        val profile = services.profiles.get(user.id)
        val zone = services.profiles.days(user.id)
        val today = zone.today(services.clock())
        val hidden = profile.modules.filter { it !in modules }
        val support = services.settings.get().crisisResources.joinToString("; ") { r -> "${r.name}: ${r.contact}${r.region?.let { " ($it)" } ?: ""}" }
        return buildString {
            append("Today is ${today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $today in the person's time zone (${zone.zone.id}). ")
            append("The person goes by ${user.displayName}. ")
            append("You may look at: ${modules.filter { it !in AiTools.NEVER }.joinToString { it.label }.ifEmpty { "nothing yet beyond their account" }}. ")
            // Private features they haven't allowed aren't named: that they use them is theirs to tell.
            val named = hidden.filter { !it.sensitive }
            if (named.isNotEmpty()) append("They use, but haven't let you see: ${named.joinToString { it.label }}. ")
            if (hidden.any { it.sensitive }) append("Some of what they track isn't shared with you; they can allow more in Settings. ")
            append(if (canLog) "You may log entries for them when they ask. " else "You can't log entries; tell them where in the app to do it. ")
            append("Their units are ${profile.units.name.lowercase()}. ")
            if (support.isNotBlank()) append("Support lines on this server: $support.")
        }
    }

    /** The system prompt: the stable part first (cached), then today's details for this person. */
    private suspend fun systemBlocks(user: User, modules: Set<Module>, canLog: Boolean): List<BetaTextBlockParam> = listOf(
        BetaTextBlockParam.builder().text(SYSTEM_PROMPT).cacheControl(BetaCacheControlEphemeral.builder().build()).build(),
        BetaTextBlockParam.builder().text(details(user, modules, canLog)).build(),
    )

    private suspend fun systemText(user: User, modules: Set<Module>, canLog: Boolean) = SYSTEM_PROMPT + "\n\n" + details(user, modules, canLog)

    // ---------------------------------------------------------------- Task breakdown

    suspend fun breakdown(user: User, request: AiBreakdownRequest): AiBreakdownReply = withSlot(user) { ready ->
        val task = request.task.trim().take(500).ifEmpty { throw ApiError.badRequest("What's the task?") }
        val detail = request.detail?.trim()?.take(2000)?.ifEmpty { null }
        val answer = complete(ready.endpoint, BREAKDOWN_PROMPT, "Task: $task" + (detail?.let { "\nMore about it: $it" } ?: ""), STEPS_SCHEMA, 4_000)
        if (answer.refused) throw ApiError.badRequest("The assistant couldn't help with that one")
        val steps = parseSteps(answer.text)
        store.audit(user.id, AiAuditEntry(services.clock(), "breakdown", emptySet(), emptyList(), auditModel(ready.endpoint, answer.model), answer.inputTokens, answer.outputTokens))
        if (steps.isEmpty()) throw ApiError.upstream("The assistant didn't come back with steps; try again")
        return AiBreakdownReply(steps)
    }

    private fun parseSteps(text: String): List<RoutineStep> = runCatching {
        (ModelJson.objectIn(text) ?: Json.parseToJsonElement(text).jsonObject)["steps"]!!.jsonArray.map { step ->
            val o = step.jsonObject
            RoutineStep(o["text"]!!.jsonPrimitive.content.trim().take(200), o["minutes"]?.jsonPrimitive?.let { it.intOrNull ?: it.content.toDoubleOrNull()?.toInt() }?.coerceIn(1, 240))
        }.filter { it.text.isNotEmpty() }.take(20)
    }.getOrElse {
        ModelJson.withoutThinking(text).lines().map { it.trim().trimStart('-', '*', '•', ' ').trim() }.filter { it.isNotEmpty() && !it.startsWith("```") }.take(20).map { RoutineStep(it.take(200)) }
    }

    // ---------------------------------------------------------------- Asking for one answer

    /** One answer, from whichever model: its text, and what it cost. */
    class Completion(val text: String, val model: String, val inputTokens: Int, val outputTokens: Int, val refused: Boolean, val truncated: Boolean)

    /**
     * A single question with no tools: [schema] asks for JSON of that shape (Anthropic's structured
     * output; for OpenAI-style servers their JSON mode where they have one, read leniently either way).
     */
    suspend fun complete(endpoint: ModelEndpoint, system: String, user: String, schema: JsonObject?, maxTokens: Int, effort: String = "low"): Completion {
        if (endpoint.openAiStyle) {
            val reply = OpenAiClient(services.http, endpoint).chat(listOf(OpenAiClient.system(system), OpenAiClient.user(user)), schema = schema, maxTokens = maxTokens)
            return Completion(reply.text, reply.model, reply.inputTokens, reply.outputTokens, reply.refused, reply.truncated)
        }
        val response = call(endpoint.key) {
            base(endpoint.model, maxTokens.toLong())
                .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(system).build()))
                .outputConfig(
                    BetaOutputConfig.builder()
                        .effort(BetaOutputConfig.Effort.of(effort))
                        .apply {
                            if (schema != null) {
                                format(BetaJsonOutputFormat.builder().schema(BetaJsonOutputFormat.Schema.builder().putAllAdditionalProperties(schema.mapValues { (_, v) -> JsonValue.from(AiTools.plain(v)) }).build()).build())
                            }
                        }
                        .build(),
                )
                .addUserMessage(user)
                .build()
        }
        val stop = response.stopReason().orElse(null)
        return Completion(
            response.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("").trim(),
            response.model().asString(),
            response.usage().inputTokens().toInt(),
            response.usage().outputTokens().toInt(),
            refused = stop == BetaStopReason.REFUSAL,
            truncated = stop == BetaStopReason.MAX_TOKENS,
        )
    }

    // ---------------------------------------------------------------- Food photos

    /** A photo estimate from an OpenAI-style model that can see: the reply read into [type] (null if it couldn't be). */
    private suspend fun <T> lookOpenAi(endpoint: ModelEndpoint, system: String, text: String, jpegs: List<ByteArray>, type: Class<T>, maxTokens: Long): Pair<T?, OpenAiClient.Reply> {
        if (!endpoint.vision) throw ApiError.conflict("The assistant's model here can't look at photos: add it by hand, or ask the admin about a model that can see")
        val shape = PHOTO_SHAPES[type] ?: "{}"
        val reply = OpenAiClient(services.http, endpoint).chat(
            listOf(OpenAiClient.system("$system\n\nAnswer with one JSON object only, in this shape: $shape"), OpenAiClient.userWithImages(text, jpegs)),
            schema = Json.parseToJsonElement("""{"type":"object"}""").jsonObject, maxTokens = maxTokens.toInt(),
        )
        val reading: T? = if (reply.refused || reply.truncated) null else runCatching {
            READER.readValue(ModelJson.objectIn(reply.text).toString(), type)
        }.onFailure { log.warn("A photo estimate couldn't be read ({})", it.javaClass.simpleName) }.getOrNull()
        return reading to reply
    }

    /**
     * What's in a photo of a meal, estimated, for the person to check and change before logging
     * it. Needs the assistant on, the person's consent, and Food among the features they allowed.
     * The photo is turned upright, shrunk and stripped of its details here, sent to the model in
     * this one request, and never written anywhere: not to disk, the database or the log. The
     * audit row says only that a food photo was looked at (Food), with the model and tokens.
     */
    suspend fun foodPhoto(user: User, photo: ByteArray, meal: Meal?, note: String?): FoodPhotoEstimate = withSlot(user) { ready ->
        if (Module.NUTRITION !in ready.consent.modules - AiTools.NEVER) {
            throw ApiError.forbidden("Let the assistant see Food first, in Settings › AI assistant")
        }
        val jpeg = withContext(Dispatchers.Default) { Images.shrunk(photo, FoodPhoto.SIDE) }
        val request = FoodPhoto.request(meal, note?.take(MAX_NOTE_CHARS))
        val (reading, model, tokens) = if (ready.endpoint.openAiStyle) {
            val (r, reply) = lookOpenAi(ready.endpoint, FoodPhoto.SYSTEM_PROMPT, request, listOf(jpeg), FoodPhoto.Reading::class.java, FoodPhoto.MAX_TOKENS)
            Triple(r, reply.model, reply.inputTokens to reply.outputTokens)
        } else {
            val image = BetaImageBlockParam.builder()
                .source(BetaBase64ImageSource.builder().mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG).data(Base64.getEncoder().encodeToString(jpeg)).build())
                .build()
            val response = send(ready.endpoint.key) { messages ->
                messages.create(
                    base(ready.endpoint.model, FoodPhoto.MAX_TOKENS)
                        .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(FoodPhoto.SYSTEM_PROMPT).build()))
                        // Structured output: the reply is exactly a FoodPhoto.Reading (its schema made from the class).
                        .outputConfig(
                            StructuredOutputConfig.builder<FoodPhoto.Reading>()
                                .format(FoodPhoto.Reading::class.java)
                                .effort(BetaOutputConfig.Effort.of(ready.settings.effort))
                                .build(),
                        )
                        .addUserMessageOfContentBlockParams(listOf(BetaContentBlockParam.ofImage(image), BetaContentBlockParam.ofText(request)))
                        .build(),
                )
            }
            val r = when (response.stopReason().orElse(null)) {
                BetaStopReason.REFUSAL, BetaStopReason.MAX_TOKENS -> null
                // Only the kind of problem is logged: the reply names foods, and the log keeps no words.
                else -> runCatching { response.content().firstNotNullOfOrNull { it.text().orElse(null) }?.text() }
                    .onFailure { log.warn("A food photo's estimate couldn't be read ({})", it.javaClass.simpleName) }
                    .getOrNull()
            }
            Triple(r, response.model().asString(), response.usage().inputTokens().toInt() to response.usage().outputTokens().toInt())
        }
        store.audit(user.id, AiAuditEntry(services.clock(), "food_photo", setOf(Module.NUTRITION), emptyList(), auditModel(ready.endpoint, model), tokens.first, tokens.second))
        val used = ready.used + 1
        val hide = FoodPhoto.hidesNumbers(services.conditions.get(user.id))
        reading ?: return FoodPhotoEstimate(notes = FoodPhoto.COULD_NOT, refused = true, usedToday = used, hideNumbers = hide)
        val items = FoodPhoto.items(reading)
        val notes = reading.notes.trim().take(300).ifEmpty { if (items.isEmpty()) FoodPhoto.NOTHING_SEEN else "" }
        return FoodPhotoEstimate(withMatches(user.id, items), notes, refused = false, usedToday = used, hideNumbers = hide)
    }

    /**
     * "How much did I have?": a photo of what's being eaten (and its package, if sent) with the food
     * being added, judged as a number of servings. The photos go upright, shrunk and without their
     * details, as with [foodPhoto], and are never kept.
     */
    suspend fun portion(user: User, photo: ByteArray, pack: ByteArray?, food: PortionFood, note: String?): PortionEstimate = withSlot(user) { ready ->
        if (Module.NUTRITION !in ready.consent.modules - AiTools.NEVER) {
            throw ApiError.forbidden("Let the assistant see Food first, in Settings › AI assistant")
        }
        if (food.name.isBlank()) throw ApiError.badRequest("Say which food it is")
        val jpegs = withContext(Dispatchers.Default) { listOfNotNull(photo, pack).map { Images.shrunk(it, FoodPhoto.SIDE) } }
        val request = Portion.request(food, pack != null, note?.take(MAX_NOTE_CHARS))
        val (reading, model, tokens) = if (ready.endpoint.openAiStyle) {
            val (r, reply) = lookOpenAi(ready.endpoint, Portion.SYSTEM_PROMPT, request, jpegs, Portion.Reading::class.java, Portion.MAX_TOKENS)
            Triple(r, reply.model, reply.inputTokens to reply.outputTokens)
        } else {
            val images = jpegs.map { jpeg ->
                BetaContentBlockParam.ofImage(
                    BetaImageBlockParam.builder()
                        .source(BetaBase64ImageSource.builder().mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG).data(Base64.getEncoder().encodeToString(jpeg)).build())
                        .build(),
                )
            }
            val response = send(ready.endpoint.key) { messages ->
                messages.create(
                    base(ready.endpoint.model, Portion.MAX_TOKENS)
                        .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(Portion.SYSTEM_PROMPT).build()))
                        .outputConfig(
                            StructuredOutputConfig.builder<Portion.Reading>()
                                .format(Portion.Reading::class.java)
                                .effort(BetaOutputConfig.Effort.of(ready.settings.effort))
                                .build(),
                        )
                        .addUserMessageOfContentBlockParams(images + BetaContentBlockParam.ofText(request))
                        .build(),
                )
            }
            val r = when (response.stopReason().orElse(null)) {
                BetaStopReason.REFUSAL, BetaStopReason.MAX_TOKENS -> null
                // Only the kind of problem is logged: the log keeps no words.
                else -> runCatching { response.content().firstNotNullOfOrNull { it.text().orElse(null) }?.text() }
                    .onFailure { log.warn("A portion estimate couldn't be read ({})", it.javaClass.simpleName) }
                    .getOrNull()
            }
            Triple(r, response.model().asString(), response.usage().inputTokens().toInt() to response.usage().outputTokens().toInt())
        }
        store.audit(user.id, AiAuditEntry(services.clock(), "portion", setOf(Module.NUTRITION), emptyList(), auditModel(ready.endpoint, model), tokens.first, tokens.second))
        val used = ready.used + 1
        val servings = reading?.let(Portion::servings)
            ?: return PortionEstimate(note = reading?.let(Portion::note)?.ifEmpty { null } ?: Portion.COULD_NOT, refused = true, usedToday = used)
        return PortionEstimate(servings, Portion.note(reading), refused = false, usedToday = used)
    }

    /** Each item with the person's own food of a similar name, if they've logged one. */
    private suspend fun withMatches(userId: String, items: List<FoodPhotoItem>): List<FoodPhotoItem> {
        if (items.isEmpty()) return items
        val searched = items.flatMap { FoodPhoto.words(it.name) }.distinct().take(30).flatMap { services.foods.search(userId, it, 10) }
        val foods = (services.foods.recent(userId, 300) + searched).distinctBy { it.id }
        return items.map { item -> FoodPhoto.match(item.name, foods).let { match -> FoodPhoto.withMicros(item.copy(match = match), match) } }
    }

    // ---------------------------------------------------------------- Calling Anthropic

    /** The request's common start: the model, its output budget, and the refusal fallback where the model has it. */
    private fun base(model: String, maxTokens: Long): MessageCreateParams.Builder = MessageCreateParams.builder()
        .model(model)
        .maxTokens(maxTokens)
        .apply {
            if (model in FALLBACK_MODELS) {
                addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                fallbacks(BetaFallbacksParam.ofDefault())
            }
        }

    private suspend fun call(key: String, params: () -> MessageCreateParams): BetaMessage = send(key) { it.create(params()) }

    /** One request with this server's client, with what went wrong said plainly. */
    private suspend fun <R> send(key: String, request: (MessageService) -> R): R = try {
        withContext(Dispatchers.IO) { request(client(key).beta().messages()) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiError) {
        throw e
    } catch (e: UnauthorizedException) {
        throw ApiError.upstream("Anthropic didn't accept this server's API key: the admin can check it in Admin › AI assistant")
    } catch (e: PermissionDeniedException) {
        throw ApiError.upstream("This server's Anthropic key isn't allowed to use that model: the admin can check it in Admin › AI assistant")
    } catch (e: RateLimitException) {
        throw ApiError.tooMany("Anthropic is limiting this server's requests right now; try again in a minute")
    } catch (e: BadRequestException) {
        log.warn("Anthropic refused a request: {}", e.message)
        throw ApiError.upstream("Anthropic didn't accept the request (${e.message?.take(200) ?: "bad request"})")
    } catch (e: AnthropicServiceException) {
        log.warn("Anthropic answered {}: {}", e.statusCode(), e.message)
        throw ApiError.upstream(if (e.statusCode() == 529 || e.statusCode() >= 500) "Anthropic is busy or unavailable right now; try again shortly" else "Anthropic couldn't answer (${e.statusCode()})")
    } catch (e: AnthropicIoException) {
        log.warn("Couldn't reach Anthropic: {}", e.message)
        throw ApiError.upstream("Couldn't reach Anthropic from this server; try again shortly")
    }

    companion object {
        /** Tools whose answers carry words from outside the person's own data (food names from other databases). */
        private val OUTSIDE_WORDS = setOf("search_foods", "food_log")

        /** How many of a person's requests may be answered at once. */
        const val AT_ONCE = 2
        const val PROVIDER = "Anthropic"
        private const val MAX_ROUNDS = 8
        private const val MAX_MESSAGES = 40
        private const val MAX_MESSAGE_CHARS = 8_000
        private const val MAX_NOTE_CHARS = 200
        private val EFFORTS = setOf("low", "medium", "high", "xhigh", "max")
        private val MODEL_ID = Regex("claude-[a-z0-9.-]{2,60}")

        /** Models that take the server-side refusal fallback ("default" picks the fallback by the refusal's category). */
        private val FALLBACK_MODELS = setOf("claude-opus-5-5", "claude-opus-5", "claude-fable-5-2", "claude-fable-5-1", "claude-sonnet-5-5")

        const val DATA_NOTICE =
            "When you ask the assistant something, your question, and whatever health data it looks at to answer, is sent to " +
                "Anthropic, a company outside this server, where its Claude model reads it. It only looks at the features you allow " +
                "here, and never at your progress photos; a photo of your food goes only when you take one to estimate a meal. Anthropic handles what it's sent under its commercial terms and privacy policy, and " +
                "the settings of the Anthropic account your server's admin set up apply to it. Your conversations aren't kept on this " +
                "server; a log of when you asked and which features it looked at is, so you can check. If you'd rather your data didn't " +
                "leave your server, leave this off: everything else works without it."

        private val SYSTEM_PROMPT = """
            You are the health companion inside SuperAwesomeMagicalHealth, an app the person runs on their own server. You help one
            person understand their own health data: whatever they've chosen to let you see.

            How to help:
            - Look before you answer. Use the tools to read the person's data rather than guessing, and say what you looked at when
              it matters. If what they ask about is in a feature you can't see, say so plainly and tell them they can allow it in
              Settings › AI assistant.
            - Speak plainly and kindly, in short paragraphs, in the person's own units. No lectures, no judgement.
            - You are not a doctor. Don't diagnose or prescribe. When something looks worth checking, suggest talking to their
              doctor, nurse, pharmacist or other clinician, and say why.
            - If anything sounds urgent (chest pain, trouble breathing, signs of a stroke, a very high blood pressure reading or a low
              glucose that isn't coming up, or thoughts of harming themselves), say clearly to get help now: their local emergency
              number, and for thoughts of self-harm, a support line from the list you're given.
            - Only log entries when the person asks, and say exactly what you logged.
            - Never assume anyone's gender or what their body is like; describe bodies and experiences neutrally, and use the words
              the person uses for themselves.
            - This is the person's own private data. Don't speculate about anyone else.
        """.trimIndent()

        private val BREAKDOWN_PROMPT = """
            You help someone get started on a task by breaking it into small, concrete steps: each one obvious to begin, a few
            minutes long, in the order they'd do them. Use plain, encouraging words; no more than 12 steps; give each step a rough
            number of minutes. The first step should be tiny, to make starting easy.
        """.trimIndent()

        private val STEPS_SCHEMA: JsonObject = Json.parseToJsonElement(
            """{"type":"object","properties":{"steps":{"type":"array","items":{"type":"object","properties":{"text":{"type":"string"},"minutes":{"type":"integer"}},"required":["text","minutes"],"additionalProperties":false}}},"required":["steps"],"additionalProperties":false}""",
        ).jsonObject

        /** Reads a photo estimate from an OpenAI-style model: lenient about case and extra fields. */
        private val READER = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            .build()

        /** The answer's shape for an OpenAI-style model (Anthropic's comes from the class itself). */
        private val PHOTO_SHAPES: Map<Class<*>, String> = mapOf(
            FoodPhoto.Reading::class.java to """{"items":[{"name":"…","amount":0,"unit":"GRAMS or MILLILITRES","calories":0,"protein":0,"carbs":0,"fat":0,"fiber":0,"sugar":0,"saturatedFat":0,"sodiumMg":0,"confidence":"LOW, MEDIUM or HIGH","assumption":"…"}],"notes":"…"}""",
            Portion.Reading::class.java to """{"servings":1.0,"note":"…"}""",
        )

        /** OpenAI's API. */
        const val OPENAI_URL = "https://api.openai.com/v1"

        /** Where a person's own model is kept (sealed with their key where they have one). */
        const val OWN_KEY = "ai.own"

        /** A day's requests to a person's own model: only a ceiling against runaway loops. */
        const val OWN_LIMIT = 1000

        /** A model name as OpenAI or a self-hosted server gives it ("gpt-5-mini", "qwen3.5:9b", "hf.co/org/model:Q4_K_M"). */
        private val OPEN_MODEL = Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}")

        /** Each company's terms and privacy policy (none for a self-hosted model). */
        val TERMS: Map<AiProviderKind, Pair<String, String>> = mapOf(
            AiProviderKind.ANTHROPIC to ("https://www.anthropic.com/legal/commercial-terms" to "https://www.anthropic.com/legal/privacy"),
            AiProviderKind.OPENAI to ("https://openai.com/policies/business-terms/" to "https://openai.com/policies/privacy-policy/"),
        )

        private const val REFUSED = "I can't help with that one. If something feels urgent, please contact your doctor or local emergency services."
        private const val CUT_SHORT = "\n\n(I had to stop there: try asking for less at once.)"

        private val NO_TOOLS = """
            This model can't look things up itself, so below is a summary of the person's last few weeks in the features they
            allow. Answer from it; if what they ask isn't in it, say so and suggest where in the app to look.
        """.trimIndent()

        const val SELF_HOSTED_NOTICE =
            "The assistant here runs on a model your server's admin runs on their own machines (at HOST), not a company's cloud. " +
                "When you ask it something, your question and whatever health data it looks at go from this server to that machine, " +
                "and nowhere else. It only looks at the features you allow here, and never at your progress photos, medical records " +
                "or claims. Your conversations aren't kept on this server; a log of when you asked and which features it looked at is, " +
                "so you can check. Answers from smaller models can be wrong: check anything that matters with your clinician."

        const val OWN_NOTICE =
            "The assistant uses your own model, at HOST. When you ask it something, your question and whatever health data it looks " +
                "at go from this server to that address, and nowhere else: whoever runs that machine can see it, so make sure it's yours. " +
                "It only looks at the features you allow here, and never at your progress photos, medical records or claims. " +
                "Answers from smaller models can be wrong: check anything that matters with your clinician."
    }
}

@Serializable
data class AiTestResult(val ok: Boolean, val message: String)
