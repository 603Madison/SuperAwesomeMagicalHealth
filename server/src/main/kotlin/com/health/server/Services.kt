package com.health.server

import com.health.api.Role
import com.health.server.auth.LoginThrottle
import com.health.server.auth.OidcClient
import com.health.server.auth.PendingLogins
import com.health.server.auth.SessionStore
import com.health.server.auth.UserStore
import com.health.server.db.Database
import com.health.server.db.Schema
import com.health.server.food.FoodStore
import com.health.server.food.OpenFoodFacts
import com.health.server.health.CheckInStore
import com.health.server.health.DeviceStore
import com.health.server.health.FitImporter
import com.health.server.health.Ingest
import com.health.server.health.ProfileStore
import com.health.server.health.Records
import com.health.server.insights.DayService
import com.health.server.modules.ContinenceService
import com.health.server.modules.CycleService
import com.health.server.modules.EntryStore
import com.health.server.modules.MedsService
import com.health.server.modules.MindService
import com.health.server.modules.ModuleService
import com.health.server.platform.CoreHooks
import com.health.server.platform.FeatureHooks
import com.health.server.platform.trendRows
import com.health.server.tracking.DrinksHooks
import com.health.server.tracking.DrinksService
import com.health.server.tracking.HabitsHooks
import com.health.server.tracking.HabitsService
import com.health.server.tracking.StressHooks
import com.health.server.tracking.SymptomsHooks
import com.health.server.tracking.SymptomsService
import com.health.server.tracking.TrackingService
import com.health.server.tracking.VitalsHooks
import com.health.server.tracking.VitalsService
import com.health.server.tracking.Weather
import com.health.server.platform.Platform
import com.health.server.util.Http
import com.health.server.util.fetchString
import com.health.server.util.Passwords
import com.health.server.util.Random
import com.health.server.util.SecretBox
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.util.Properties

/** Everything the server is made of, built once at start-up. */
class Services(
    val config: ServerConfig,
    val db: Database,
    val box: SecretBox,
    val http: OkHttpClient = Http.createClient(),
    passwords: Passwords = Passwords(),
    val clock: () -> Long = System::currentTimeMillis,
    /** Where Open Food Facts is (a test server in tests). */
    foodDatabaseUrls: OpenFoodFacts.Urls = OpenFoodFacts.Urls(),
    /** Where Epic's list of organizations and athenahealth are (a test server in tests). */
    recordsUrls: com.health.server.records.RecordsService.Urls = com.health.server.records.RecordsService.Urls(),
    /** Where USDA FoodData Central's search is (a test server in tests). */
    usdaFoodsUrl: String = com.health.server.food.UsdaFoods.SEARCH_URL,
    /** USDA's download page, for the copy kept on this server, and the data folder's free space (both stand-ins in tests). */
    usdaDownloadsUrl: String = com.health.server.food.UsdaLocal.PAGE_URL,
    usdaFreeSpace: (() -> Long)? = null,
    /** How SuperAwesomeMagicalOrchestrator's published keys are fetched (a stand-in in tests); null: with [http]. */
    orchestratorFetch: (suspend (url: String) -> String)? = null,
    /** How the database is kept on disk (encrypted), from [open]; a test database in memory otherwise. */
    val atRest: com.health.server.db.AtRest = com.health.server.db.AtRest.memory(),
) : AutoCloseable {
    val users = UserStore(db, passwords, clock)

    /**
     * Each person's own key (keys/): who has one, its wraps, and the keys kept in memory for
     * background work. [personal] seals what's each person's own under the right key: theirs where
     * they turned it on (never the server's instead), the server's [box] for everyone else.
     */
    val vault = com.health.server.keys.KeyVault(db, clock, config.keyCacheMs)
    val personal = com.health.server.keys.PersonalBox(box, vault)
    val keys: com.health.server.keys.KeyService by lazy { com.health.server.keys.KeyService(this) }

    val sessions = SessionStore(db, clock, personal).also { s ->
        s.onIdle = { user, session -> security.idled(user, session) }
        s.onCreated = { userId, kind, id, name, token -> keys.sessionCreated(userId, kind, id, name, token) }
        s.onRevoked = { userId -> vault.forget(userId) }
    }
    val settings = SettingsStore(db, box)

    /**
     * High availability (ha/): this server's part in a main and standby pair, if it's in one. Made
     * early: on a main it makes the change log's triggers, before anything writes.
     */
    val ha = com.health.server.ha.HaService(this)
    val oidc = OidcClient(http, clock)
    val pending = PendingLogins(clock)
    /**
     * Checks SuperAwesomeMagicalOrchestrator's sign-in tickets. Its keys are fetched with the same
     * client, and so the same reach, as the identity provider's: the orchestrator is the admin's own
     * server, set on the Admin page, and like Authentik it often lives on the home network.
     */
    val orchestrator = com.health.server.auth.OrchestratorTickets(
        fetch = orchestratorFetch ?: { url -> http.fetchString(okhttp3.Request.Builder().url(url).build(), max = 256 * 1024) },
        clock = clock,
    )
    /** Signing in with a code shown on another device (a flip phone), approved in a browser. */
    val deviceLogins = com.health.server.auth.DeviceLogins(clock)
    val throttle = LoginThrottle(clock = clock)
    /** Wrong two-factor codes: fewer than passwords, since a code has only a million values. */
    val codeThrottle = LoginThrottle(
        maxFailures = 5, maxFailuresPerAddress = 50, maxFailuresPerAccount = 10, clock = clock,
        refusal = "Too many wrong codes. Try again in a few minutes.",
    )
    val profiles = ProfileStore(db, clock)
    val devices = DeviceStore(db, clock)
    val records = Records(db, clock, samplesChanged = devices::samplesChanged)
    val recent = com.health.server.health.RecentService(records, devices, clock)
    val compare = com.health.server.health.CompareService(records, devices, profiles, clock)
    val checkIns = CheckInStore(db)

    /** Each person's own settings, sealed one row per key (conditions, a feature's diary settings, Autism & ADHD, transition). */
    val userSettings = com.health.server.modules.UserSettingsStore(db, personal, clock)
    /** What each person has paused of the ways their data can leave the server. */
    val privacy = com.health.server.platform.PrivacyStore(userSettings)

    // Security (security/): two-factor sign-in, each person's own access history, sign-ins as their settings make them.
    val twoFactor = com.health.server.security.TwoFactorService(users, userSettings, clock)
    val access = com.health.server.security.AccessLog(db, personal, profiles, clock)
    val security: com.health.server.security.SecurityService by lazy { com.health.server.security.SecurityService(this) }
    /** Password resets an admin starts and the person finishes (admins never choose anyone's password). */
    val resets: com.health.server.security.PasswordResetService by lazy { com.health.server.security.PasswordResetService(this) }
    /** Passkeys (WebAuthn) for local accounts: a sign-in in place of the password and the code. */
    val passkeys: com.health.server.security.PasskeyService by lazy { com.health.server.security.PasskeyService(this) }
    /** When plain HTTP last reached the server, for Admin › Server (security/Transport.kt). */
    val transport = com.health.server.security.PlainHttpLog(db, clock)
    val days = DayService(db, profiles, records, clock)
    /** Likely body temperature: the ring's skin, adjusted by the person's own thermometer readings (an estimate, kept nowhere). */
    val likelyTemperature = com.health.server.insights.LikelyTemperatureService(records, profiles, userSettings, clock)
    val ingest = Ingest(db, devices, records, days, profiles, clock)
    val fit = FitImporter(ingest)
    val foodDatabase = OpenFoodFacts(http, db, clock, foodDatabaseUrls)
    /** Whether Open Food Facts may be asked on [userId]'s behalf: on for the server, and not paused by them. */
    suspend fun foodDatabaseFor(userId: String): Boolean = settings.get().foodDatabase && privacy.allows(userId, com.health.api.DataPath.FOOD_DATABASE)
    /** USDA FoodData Central, the food database (with the admin's key). */
    val usdaFoods = com.health.server.food.UsdaFoods(http, db, clock, usdaFoodsUrl)
    /** USDA's food list kept on this server, where the admin chooses it (searches and scans then never leave it). */
    val usdaLocal = com.health.server.food.UsdaLocal(
        config.dataDir, db, settings, http, clock, usdaDownloadsUrl,
        loopback = { config.outboundLoopback },
        freeSpace = usdaFreeSpace ?: { config.dataDir.usableSpace },
    ).also { it.active = { ha.runsJobs } }
    /** Searches and barcodes: USDA, and Open Food Facts as the fallback where it's switched on. */
    val foodFinder = com.health.server.food.FoodFinder(this)
    val foods = FoodStore(db, clock)
    val entries = EntryStore(db, personal, clock)
    val modules = ModuleService(
        mind = MindService(entries, profiles, settings, days, clock),
        cycle = CycleService(entries, profiles, days, clock),
        continence = ContinenceService(entries, profiles, records, days, clock),
        meds = MedsService(db, personal, entries, profiles, clock),
        clock = clock,
    ).also { days.extras = it }

    // Hormone therapy, life stages, appointments and sharing (care/).
    val hormones = com.health.server.care.HormonesService(modules.meds, entries, profiles, clock).also { modules.meds.onChanged = it::medicationChanged }
    val lifeStages = com.health.server.care.LifeStageService(entries, profiles, modules.cycle, modules.mind, db, clock).also { modules.cycle.stageOf = it::stageOf }
    val appointments = com.health.server.care.AppointmentsService(entries, profiles, { hooks }, clock)
    val sharing = com.health.server.care.SharingService(db, users, profiles, clock, paused = { !privacy.allows(it, com.health.api.DataPath.SHARES) })
    init {
        modules.care = com.health.server.care.CareDay(hormones, lifeStages, appointments)
    }
    init {
        sharing.keys = { keys }
    }

    // Blood pressure and glucose, drinks, symptoms and migraines, habits; the weather for symptom patterns.
    val weather = Weather(db, http, settings, clock, loopback = { config.outboundLoopback })
    val tracking: TrackingService = run {
        val vitals = VitalsService(db, records, profiles, clock)
        val drinks = DrinksService(db, profiles, records, days, clock)
        val symptoms = SymptomsService(entries, profiles, days, drinks, modules.cycle, weather, clock, weatherAllowed = { privacy.allows(it, com.health.api.DataPath.WEATHER) })
        val habits = HabitsService(db, profiles, days, modules, drinks, clock)
        TrackingService(vitals, drinks, symptoms, habits, weather, days, clock).also { days.parts += it }
    }

    val mealie = com.health.server.food.MealieService(http, userSettings, foods, { settings.get().webhooksPrivateNetworks }, clock, loopback = { config.outboundLoopback }, paused = { !privacy.allows(it, com.health.api.DataPath.MEALIE) })

    /** How each person arranges the apps' screens. */
    val layouts = com.health.server.platform.LayoutService(userSettings)

    /** Which device to use for a reading, where the person would rather not combine them. */
    val deviceChoices = com.health.server.health.DeviceChoicesService(userSettings, records, days).also { c -> days.choices = { userId -> c.get(userId) } }

    // Autism & ADHD, transition and progress photos (neuro/, transition/, photos/).
    val neuro = com.health.server.neuro.NeuroService(entries, userSettings, profiles, days, modules.cycle, clock, energyShown = { conditions.shows(it, com.health.api.Fields.NEURO_ENERGY) }, meds = modules.meds, foods = foods, records = records)
    val transition = com.health.server.transition.TransitionService(entries, userSettings, profiles, hormones, records, clock)
    val photos = com.health.server.photos.PhotoService(db, personal, config.dataDir, profiles, records, clock).also {
        it.transition = transition
        // A main names each photo file that changed in its change log, for the standby to fetch.
        it.journal = ha::journal
    }
    init {
        days.parts += com.health.server.neuro.NeuroTransitionDay(neuro, transition)
    }

    // Conditions and goals, supplies (bladder and bowel, periods).
    val conditions = com.health.server.conditions.ConditionsService(userSettings, profiles)

    /** Guided meditation: everyone's, whatever's on (with Mind for sharing; never offered to AI). */
    val meditation = com.health.server.modules.MeditationService(entries, userSettings, profiles, days, clock)
    val supplies = com.health.server.modules.SuppliesService(db, personal, entries, profiles, clock)
    init {
        modules.continence.supplies = supplies
        modules.continence.settings = userSettings
        modules.continence.caffeine = { userId, from, to ->
            tracking.drinks.list(userId, from, to).groupBy { profiles.days(userId).dateOf(it.at) }.mapValues { (_, l) -> l.sumOf { it.caffeineMg } }
        }
        modules.cycle.supplies = supplies
        modules.cycle.settings = userSettings
        modules.supplies = supplies
        modules.plainCycle = { userId ->
            modules.cycle.settings(userId).neutralWording || !conditions.shows(userId, com.health.api.Fields.CYCLE_FERTILITY)
        }
        // Water can be turned off: insights, habits, drinks, the digest, the report, the watch and the connector leave it out.
        days.showsWater = { userId -> conditions.shows(userId, com.health.api.Fields.NUTRITION_WATER) }
    }

    /** Feeling ill with a cold, flu or COVID (part of Symptoms). */
    val illness: com.health.server.tracking.IllnessService = com.health.server.tracking.IllnessService(entries, profiles, days, records, ingest, clock).also { s ->
        s.risk = { userId, today ->
            val profile = profiles.get(userId)
            val age = profile.birthYear?.let { today.year - it }
            val stage = if (com.health.api.Module.CYCLE in profile.modules) lifeStages.info(userId) else null
            val (pregnant, birth) = com.health.server.tracking.IllnessHooks.pregnancyRisk(stage, today)
            val mine = conditions.get(userId).conditions.filter { com.health.server.tracking.IllnessHooks.current(it.status) }.map { it.name }
            com.health.server.insights.IllnessRules.risk(age, pregnant, birth, mine)
        }
        s.medicines = { userId, from, to ->
            val zone = profiles.days(userId)
            val doses = modules.meds.doses(userId, zone.dateOf(from), zone.dateOf(to)).filter { it.at in from..to }
            com.health.server.tracking.IllnessHooks.medicines(doses, modules.meds.list(userId, all = true))
        }
    }

    /** Each person's own nutrient targets; with pregnancy, what the day's vitamin and mineral targets need. */
    val nutrientTargets = com.health.server.food.NutrientTargetsService(userSettings, profiles, lifeStages).also { t ->
        days.nutrientContext = { userId, date -> com.health.server.insights.NutrientContext(t.own(userId), t.pregnant(userId, date)) }
    }

    /** Food ideas from what each person has eaten before, for the Food page and Today's protein insight. */
    val suggestions = com.health.server.food.SuggestionService(foods, days, profiles, conditions, clock).also { s ->
        days.foodForInsights = { userId, date, isToday, today, target -> s.forInsights(userId, date, isToday, today, target) }
    }

    /** Each person's grades on foods (A to F, for their own goals), and their shopping list. */
    val grader = com.health.server.food.FoodGrader(conditions, profiles, days, clock)
    val shopping = com.health.server.food.ShoppingService(userSettings, clock)

    /** Each feature's part in digests, reports, exports, reminders, appointment questions and Today's feed. */
    val hooks: List<FeatureHooks> by lazy {
        listOf<FeatureHooks>(
            *CoreHooks.all(this).toTypedArray(),
            // Add each feature's service here.
            hormones, lifeStages, appointments,
            *com.health.server.care.CoreQuestions.all(modules.mind, modules.cycle, modules.continence, modules.meds, days, clock).toTypedArray(),
            VitalsHooks(tracking.vitals, clock, records, likelyTemperature) { userId, from, to -> trendRows(userId, from, to) }, DrinksHooks(tracking.drinks), SymptomsHooks(tracking.symptoms),
            com.health.server.tracking.IllnessHooks(illness, clock, shown = { conditions.shows(it, com.health.api.Fields.SYMPTOMS_ILLNESS) }),
            HabitsHooks(tracking.habits, clock), StressHooks(days),
            neuro, transition, com.health.server.transition.MeasurementHooks(records),
            com.health.server.modules.ContinenceHooks(modules.continence, clock, supplies),
            com.health.server.modules.SuppliesHooks(supplies, profiles, clock),
            com.health.server.modules.CycleHooks(modules.cycle, clock),
            com.health.server.photos.PhotoHooks(photos),
            com.health.server.modules.MeditationHooks(meditation, clock),
            alerts,
            // An insurer's claims: only new denials in Right now and on the timeline (never shared).
            medicalRecords.claims,
            // A password reset an admin started, or one just done: the person's own Right now only.
            resets,
            // Sign-ins waiting for the person's own key (never shared).
            keys,
            // What the assistant noticed and the app's data checks: the person's own Today only (never shared).
            ai.insights,
        )
    }

    /** Today's feed: what's live now, and the day's timeline, from every feature's hooks. */
    val feed: com.health.server.platform.FeedService by lazy { com.health.server.platform.FeedService(this) }

    /** Reminders, push, webhooks, digests, reports, exports and the watch. */
    val platform: Platform by lazy { Platform(this) }

    /** The optional AI assistant (off until the admin turns it on; each person opts in). */
    val ai: com.health.server.ai.AiService by lazy { com.health.server.ai.AiService(this) }
    /** Health alerts: concerning readings and the signs of getting ill. */
    val alerts: com.health.server.insights.AlertService by lazy { com.health.server.insights.AlertService(this) }
    /** Settings › Where your data goes. */
    val privacyMap: com.health.server.platform.PrivacyService by lazy { com.health.server.platform.PrivacyService(this) }
    /** Medical records from patient portals (records/). */
    val medicalRecords: com.health.server.records.RecordsService by lazy { com.health.server.records.RecordsService(this, recordsUrls) }

    /** Admin › Security's encrypted backups. */
    val backups: com.health.server.db.Backups by lazy { com.health.server.db.Backups(config.dataDir, db, box, clock) }

    /** Admin › Security › Back up automatically (off until the admin turns it on); the scheduler asks each minute. */
    val autoBackups: com.health.server.db.AutoBackups by lazy { com.health.server.db.AutoBackups(config.dataDir, db, backups, version, clock) }

    override fun close() {
        ha.stop()
        // Every data key in memory is wiped.
        keys.close()
        usdaLocal.local.close()
        db.close()
        atRest.close()
    }

    companion object {
        private val log = LoggerFactory.getLogger("samh")

        val version: String by lazy {
            runCatching {
                Properties().apply { Services::class.java.getResourceAsStream("/samh-version.properties")?.use(::load) }.getProperty("version")
            }.getOrNull()?.takeIf { it.isNotBlank() && !it.startsWith("\$") } ?: "dev"
        }

        private fun ownerOnly(path: java.nio.file.Path, permissions: String) {
            runCatching { java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(permissions)) }
        }

        /**
         * Opens the data folder, its key and the database, encrypted on disk (db/AtRest.kt).
         * [serving]: the server itself is starting (not a command-line tool), so a database from
         * before encryption is encrypted now, once a copy is checked.
         */
        fun open(config: ServerConfig, serving: Boolean = false, hooks: com.health.server.db.AtRest.Hooks = com.health.server.db.AtRest.Hooks()): Services {
            config.dataDir.mkdirs()
            if (!config.dataDir.isDirectory) {
                throw com.health.server.db.StartupError(
                    "The data folder ${config.dataDir.path} isn't there and couldn't be made: check SAMH_DATA_DIR, and that the folder (or volume) is mounted.",
                )
            }
            if (!java.nio.file.Files.isWritable(config.dataDir.toPath())) {
                throw com.health.server.db.StartupError(
                    "The server's user can't write to the data folder ${config.dataDir.path}: give it the folder " +
                        "(in the image the user is uid 1000: `podman unshare chown -R 1000:1000 <folder>`, or `sudo chown -R 1000:1000 <folder>` with Docker).",
                )
            }
            // Only this server's own user may read the data folder (on systems that have such permissions).
            ownerOnly(config.dataDir.toPath(), "rwx------")
            val opened = com.health.server.db.AtRest.open(config, encryptExisting = serving, hooks = hooks)
            ownerOnly(config.databaseFile.toPath(), "rw-------")
            try {
                Schema.migrate(opened.db)
            } catch (e: Throwable) {
                opened.db.close()
                opened.atRest.close()
                throw e
            }
            return Services(config, opened.db, opened.keys.box, atRest = opened.atRest)
        }
    }

    /** First start: makes the break-glass admin. Every start: applies settings given as environment variables. */
    suspend fun bootstrap() {
        if (users.count() == 0L) {
            val password = config.adminPassword ?: Random.password()
            users.create(config.adminUsername, "Administrator", Role.ADMIN, password, breakGlass = true)
            if (config.adminPassword == null) {
                // Straight to the console, never through the log: the log is kept in memory, and admins can read it.
                System.err.println(
                    "\n\n  Created the break-glass admin account.\n  Username: ${config.adminUsername}\n  Password: $password\n" +
                        "  This is shown once. Sign in and keep it somewhere safe; reset it with `samh-server reset-admin-password`.\n",
                )
                log.warn("Created the break-glass admin account {}; its password was printed once on the console", config.adminUsername)
            } else {
                log.info("Created the break-glass admin account {} with the password from SAMH_ADMIN_PASSWORD", config.adminUsername)
            }
        }
        val env = config.overrides
        if (env.isNotEmpty()) {
            fun flag(name: String): Boolean? = env[name]?.let { it.lowercase() in setOf("1", "true", "yes") }
            settings.update { current ->
                current.copy(
                    publicUrl = env["SAMH_PUBLIC_URL"]?.trimEnd('/') ?: current.publicUrl,
                    orchestratorUrl = env["SAMH_ORCHESTRATOR_URL"]?.trim()?.trimEnd('/') ?: current.orchestratorUrl,
                    localLogin = flag("SAMH_LOCAL_LOGIN") ?: current.localLogin,
                    requireTwoFactor = flag("SAMH_REQUIRE_TWO_FACTOR") ?: current.requireTwoFactor,
                    plainHttpOnHomeNetwork = flag("SAMH_HTTP_ON_HOME_NETWORK") ?: current.plainHttpOnHomeNetwork,
                    httpsOnly = com.health.server.security.Transport.modeOf(env["SAMH_HTTPS_ONLY"]) ?: current.httpsOnly,
                    foodDatabase = flag("SAMH_FOOD_DATABASE") ?: current.foodDatabase,
                    usdaFoods = flag("SAMH_USDA_FOODS") ?: current.usdaFoods,
                    records = current.records.copy(
                        epic = env["SAMH_EPIC_CLIENT_ID"]?.trim()?.let { PortalAppOf(it) } ?: current.records.epic,
                        athena = env["SAMH_ATHENA_CLIENT_ID"]?.trim()?.let { PortalAppOf(it) } ?: current.records.athena,
                        anthem = (env["SAMH_ANTHEM_CLIENT_ID"]?.trim()?.let { PortalAppOf(it) } ?: current.records.anthem).let { a ->
                            env["SAMH_ANTHEM_FHIR_URL"]?.trim()?.trimEnd('/')?.let { a.copy(fhirBaseUrl = it) } ?: a
                        },
                    ),
                    oidc = current.oidc.copy(
                        enabled = if (env["SAMH_OIDC_ISSUER"] != null && env["SAMH_OIDC_CLIENT_ID"] != null) true else current.oidc.enabled,
                        issuer = env["SAMH_OIDC_ISSUER"] ?: current.oidc.issuer,
                        clientId = env["SAMH_OIDC_CLIENT_ID"]?.trim() ?: current.oidc.clientId,
                        buttonLabel = env["SAMH_OIDC_BUTTON_LABEL"] ?: current.oidc.buttonLabel,
                        userGroup = env["SAMH_OIDC_USER_GROUP"] ?: current.oidc.userGroup,
                        adminGroup = env["SAMH_OIDC_ADMIN_GROUP"] ?: current.oidc.adminGroup,
                        scopes = env["SAMH_OIDC_SCOPES"] ?: current.oidc.scopes,
                    ),
                )
            }
            env["SAMH_OIDC_CLIENT_SECRET"]?.let { settings.setOidcClientSecret(it.trim()) }
            env["SAMH_USDA_API_KEY"]?.let { settings.setUsdaApiKey(it.trim()) }
            env["SAMH_EPIC_CLIENT_SECRET"]?.let { settings.setRecordSecret(com.health.api.RecordProvider.EPIC, it.trim()) }
            env["SAMH_ATHENA_CLIENT_SECRET"]?.let { settings.setRecordSecret(com.health.api.RecordProvider.ATHENA, it.trim()) }
            env["SAMH_ANTHEM_CLIENT_SECRET"]?.let { settings.setRecordSecret(com.health.api.RecordProvider.ANTHEM, it.trim()) }
        }
        sessions.purgeExpired()
        // Plain HTTP is watched from the first start (Admin › Server's "Ready to turn on" waits a day).
        transport.state()
    }

    /** A records app from its environment variable: on with a client ID, off without one. */
    private fun PortalAppOf(clientId: String) = PortalApp(enabled = clientId.isNotEmpty(), clientId = clientId)

    /**
     * Sets a new password for the break-glass admin (from the command line) and returns it. Whoever
     * can run this on the server can do anything there: owning the box is the trust boundary, so
     * unlike an admin's reset in the app (which the person finishes themselves, PasswordResets.kt),
     * this sets the password at once and also turns the admin's two-factor off (a lost phone mustn't
     * lock the server's way in); that's in their access history.
     */
    suspend fun resetBreakGlass(password: String?): Triple<String, String, Boolean> {
        val admin = users.breakGlass() ?: users.create(config.adminUsername, "Administrator", Role.ADMIN, Random.password(), breakGlass = true)
        val newPassword = password ?: Random.password()
        users.setPassword(admin.id, newPassword)
        users.update(admin.id, role = Role.ADMIN, disabled = false)
        sessions.revokeAll(admin.id)
        val hadTwoFactor = admin.twoFactor
        if (hadTwoFactor) twoFactor.clear(admin.id, byAdmin = true)
        access.record(
            admin.id, com.health.api.AccessKind.PASSWORD_CHANGED,
            "The password was reset on the server's command line" + if (hadTwoFactor) ", and two-factor sign-in turned off" else "",
            attention = true,
        )
        return Triple(admin.username, newPassword, hadTwoFactor)
    }
}
