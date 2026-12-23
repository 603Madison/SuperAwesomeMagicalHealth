package com.health.server.db

/**
 * The database's tables, as a list of migrations. Each runs once, in order, and the database
 * remembers how many have run (SQLite's user_version); never edit one that has been released,
 * add another.
 */
object Schema {
    private val migrations: List<String> = listOf(
        // 1: accounts, sign-ins, settings; devices and what they recorded; food; check-ins.
        """
        CREATE TABLE users (
            id TEXT PRIMARY KEY,
            username TEXT NOT NULL UNIQUE COLLATE NOCASE,
            display_name TEXT NOT NULL,
            password_hash TEXT,
            role TEXT NOT NULL,
            break_glass INTEGER NOT NULL DEFAULT 0,
            disabled INTEGER NOT NULL DEFAULT 0,
            oidc_issuer TEXT,
            oidc_subject TEXT,
            created_at INTEGER NOT NULL,
            last_login_at INTEGER,
            UNIQUE (oidc_issuer, oidc_subject)
        );
        CREATE TABLE sessions (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL
        );
        CREATE INDEX sessions_user ON sessions(user_id);
        CREATE TABLE settings (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE profiles (
            user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            data TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE devices (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            identifier TEXT NOT NULL,
            name TEXT NOT NULL,
            model TEXT,
            firmware TEXT,
            battery INTEGER,
            last_sync_at INTEGER,
            created_at INTEGER NOT NULL,
            UNIQUE (user_id, kind, identifier)
        );
        CREATE TABLE samples (
            id INTEGER PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            metric TEXT NOT NULL,
            start INTEGER NOT NULL,
            end INTEGER,
            value REAL NOT NULL,
            UNIQUE (user_id, device_id, metric, start)
        );
        CREATE INDEX samples_metric ON samples(user_id, metric, start);
        CREATE INDEX samples_device ON samples(device_id);
        CREATE TABLE sleep_sessions (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            start INTEGER NOT NULL,
            end INTEGER NOT NULL,
            stages TEXT NOT NULL DEFAULT '[]',
            manual INTEGER NOT NULL DEFAULT 0,
            note TEXT,
            UNIQUE (user_id, device_id, start)
        );
        CREATE INDEX sleep_user_end ON sleep_sessions(user_id, end);
        CREATE TABLE workouts (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            type TEXT NOT NULL,
            start INTEGER NOT NULL,
            end INTEGER NOT NULL,
            name TEXT,
            distance_m REAL,
            active_calories REAL,
            avg_hr REAL,
            max_hr REAL,
            steps INTEGER,
            effort INTEGER,
            note TEXT,
            manual INTEGER NOT NULL DEFAULT 0,
            UNIQUE (user_id, device_id, start)
        );
        CREATE INDEX workouts_user_start ON workouts(user_id, start);
        CREATE TABLE foods (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            brand TEXT,
            barcode TEXT,
            serving TEXT NOT NULL,
            serving_grams REAL,
            nutrients TEXT NOT NULL,
            source TEXT NOT NULL,
            uses INTEGER NOT NULL DEFAULT 0,
            last_used_at INTEGER,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX foods_user ON foods(user_id, last_used_at);
        CREATE INDEX foods_barcode ON foods(user_id, barcode);
        CREATE TABLE food_entries (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            meal TEXT NOT NULL,
            name TEXT NOT NULL,
            brand TEXT,
            servings REAL NOT NULL,
            serving TEXT NOT NULL,
            food_id TEXT,
            nutrients TEXT NOT NULL,
            logged_at INTEGER NOT NULL
        );
        CREATE INDEX food_entries_day ON food_entries(user_id, date);
        CREATE TABLE water (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            ml INTEGER NOT NULL,
            at INTEGER NOT NULL
        );
        CREATE INDEX water_day ON water(user_id, date);
        CREATE TABLE checkins (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            data TEXT NOT NULL,
            PRIMARY KEY (user_id, date)
        );
        CREATE TABLE day_cache (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            data TEXT NOT NULL,
            PRIMARY KEY (user_id, date)
        );
        CREATE TABLE food_lookups (
            key TEXT PRIMARY KEY,
            data TEXT NOT NULL,
            fetched_at INTEGER NOT NULL
        );
        """,
        // 2: the health modules. Their entries are sealed (encrypted) JSON; connector links get a scope.
        """
        ALTER TABLE sessions ADD COLUMN scope TEXT;
        CREATE TABLE entries (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            date TEXT NOT NULL,
            at INTEGER NOT NULL,
            data TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX entries_kind_date ON entries(user_id, kind, date);
        CREATE TABLE medications (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            data TEXT NOT NULL,
            active INTEGER NOT NULL DEFAULT 1,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX medications_user ON medications(user_id);
        """,
        // 3: blood pressure and glucose, drinks, habits, weather, sharing, webhooks, browser
        // notifications, reminders sent, weekly digests. (Symptoms, hormone therapy, life stages
        // and appointments are sealed entries, in `entries`.)
        """
        CREATE TABLE vitals (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            at INTEGER NOT NULL,
            date TEXT NOT NULL,
            v1 REAL NOT NULL,
            v2 REAL,
            v3 REAL,
            context TEXT,
            note TEXT,
            device_id TEXT REFERENCES devices(id) ON DELETE CASCADE,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX vitals_user ON vitals(user_id, kind, at);
        CREATE UNIQUE INDEX vitals_device ON vitals(device_id, kind, at) WHERE device_id IS NOT NULL;
        CREATE TABLE drinks (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            at INTEGER NOT NULL,
            kind TEXT NOT NULL,
            volume_ml INTEGER NOT NULL,
            caffeine_mg REAL NOT NULL DEFAULT 0,
            alcohol_g REAL NOT NULL DEFAULT 0,
            name TEXT,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX drinks_user ON drinks(user_id, date);
        CREATE TABLE habits (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            data TEXT NOT NULL,
            active INTEGER NOT NULL DEFAULT 1,
            sort INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX habits_user ON habits(user_id);
        CREATE TABLE habit_checks (
            habit_id TEXT NOT NULL REFERENCES habits(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            count INTEGER NOT NULL,
            PRIMARY KEY (habit_id, date)
        );
        CREATE TABLE weather (
            place TEXT NOT NULL,
            date TEXT NOT NULL,
            data TEXT NOT NULL,
            fetched_at INTEGER NOT NULL,
            PRIMARY KEY (place, date)
        );
        CREATE TABLE shares (
            id TEXT PRIMARY KEY,
            owner_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            viewer_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            modules TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_viewed_at INTEGER,
            UNIQUE (owner_id, viewer_id)
        );
        CREATE INDEX shares_viewer ON shares(viewer_id);
        CREATE TABLE webhooks (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            url TEXT NOT NULL,
            secret TEXT NOT NULL,
            events TEXT NOT NULL,
            enabled INTEGER NOT NULL DEFAULT 1,
            include_details INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX webhooks_user ON webhooks(user_id);
        CREATE TABLE webhook_deliveries (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            webhook_id TEXT NOT NULL REFERENCES webhooks(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            at INTEGER NOT NULL,
            event TEXT NOT NULL,
            ok INTEGER NOT NULL,
            status INTEGER,
            error TEXT
        );
        CREATE INDEX webhook_deliveries_hook ON webhook_deliveries(webhook_id, at);
        CREATE TABLE push_subscriptions (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            endpoint TEXT NOT NULL UNIQUE,
            p256dh TEXT NOT NULL,
            auth TEXT NOT NULL,
            name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_ok_at INTEGER,
            failures INTEGER NOT NULL DEFAULT 0
        );
        CREATE INDEX push_user ON push_subscriptions(user_id);
        CREATE TABLE reminders_sent (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            at INTEGER NOT NULL,
            PRIMARY KEY (user_id, key)
        );
        CREATE TABLE digests (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            week TEXT NOT NULL,
            data TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            emailed_at INTEGER,
            PRIMARY KEY (user_id, week)
        );
        """,
        // 4: per-person settings (conditions, feature settings, AI consent: sealed), supplies (sealed),
        // progress photos (files sealed in the data folder), the AI assistant's audit log.
        """
        CREATE TABLE user_settings (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            data TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, key)
        );
        CREATE TABLE supplies (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            data TEXT NOT NULL,
            active INTEGER NOT NULL DEFAULT 1,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX supplies_user ON supplies(user_id);
        CREATE TABLE photos (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            date TEXT NOT NULL,
            at INTEGER NOT NULL,
            file TEXT NOT NULL,
            thumb TEXT NOT NULL,
            bytes INTEGER NOT NULL,
            data TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX photos_user ON photos(user_id, at);
        CREATE TABLE ai_audit (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            at INTEGER NOT NULL,
            data TEXT NOT NULL
        );
        CREATE INDEX ai_audit_user ON ai_audit(user_id, at);
        """,
        // Where a food came from, to know it again: "mealie:<recipe id>".
        """
        ALTER TABLE foods ADD COLUMN ref TEXT;
        CREATE INDEX foods_ref ON foods(user_id, ref);
        """,
        // Health alerts: one row a spell or night (its key), what it says sealed in data.
        """
        CREATE TABLE health_alerts (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            kind TEXT NOT NULL,
            level TEXT NOT NULL,
            start_at INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            seen_at INTEGER,
            dismissed_at INTEGER,
            data TEXT NOT NULL,
            UNIQUE (user_id, key)
        );
        CREATE INDEX health_alerts_user ON health_alerts(user_id, created_at);
        """,
        // Medical records from patient portals (records/): each connection's access, what it brought
        // in, and sign-ins on their way to a portal and back. All sealed but what finding them needs.
        """
        CREATE TABLE record_connections (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            provider TEXT NOT NULL,
            lasting INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            last_sync_at INTEGER,
            last_attempt_at INTEGER,
            data TEXT NOT NULL
        );
        CREATE INDEX record_connections_user ON record_connections(user_id);
        CREATE TABLE record_items (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            connection_id TEXT NOT NULL REFERENCES record_connections(id) ON DELETE CASCADE,
            source_key TEXT NOT NULL,
            kind TEXT NOT NULL,
            date TEXT,
            at INTEGER,
            data TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            UNIQUE (user_id, connection_id, source_key)
        );
        CREATE INDEX record_items_kind ON record_items(user_id, kind, date);
        CREATE TABLE record_pending (
            state_hash TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            data TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL
        );
        CREATE INDEX record_pending_user ON record_pending(user_id, created_at);
        CREATE TABLE record_directory (
            provider TEXT PRIMARY KEY,
            data TEXT NOT NULL,
            fetched_at INTEGER NOT NULL
        );
        """,
        // A password an admin set (a new account's, or a reset) is temporary: the person chooses
        // their own before anything else. When an admin last set it stays, so it can be noticed.
        """
        ALTER TABLE users ADD COLUMN must_change_password INTEGER NOT NULL DEFAULT 0;
        ALTER TABLE users ADD COLUMN password_set_by_admin_at INTEGER;
        """,
        // Air pressure from the National Weather Service, which keeps only about a week: each day's
        // mean for a rough place, kept as it's fetched (complete once the day was over). Open-Meteo's
        // days go.
        """
        DROP TABLE IF EXISTS weather;
        CREATE TABLE air_pressure (
            place TEXT NOT NULL,
            date TEXT NOT NULL,
            hpa REAL NOT NULL,
            complete INTEGER NOT NULL,
            fetched_at INTEGER NOT NULL,
            PRIMARY KEY (place, date)
        );
        """,
        // Claims and coverage from a connected insurer (records/Claims.kt), sealed like a record's
        // items. In the clear only what finding them needs: the day of care, and when a denial was
        // first seen here, opened or put away (for Today's Right now and the phone's notification).
        """
        CREATE TABLE record_claims (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            connection_id TEXT NOT NULL REFERENCES record_connections(id) ON DELETE CASCADE,
            source_key TEXT NOT NULL,
            kind TEXT NOT NULL,
            date TEXT,
            notice_at INTEGER,
            seen_at INTEGER,
            dismissed_at INTEGER,
            data TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            UNIQUE (user_id, connection_id, source_key)
        );
        CREATE INDEX record_claims_user ON record_claims(user_id, kind, date);
        """,
        // Security (security/): two-factor sign-in (the secret and recovery codes are sealed in
        // user_settings; here only when it was turned on, and when an admin last turned it off),
        // automatic sign-out and the sign-in's sealed details on each session, and each person's
        // own access history, sealed, kept 400 days. Browsers already signed in get the default
        // automatic sign-out (a week unused).
        """
        ALTER TABLE users ADD COLUMN two_factor_at INTEGER;
        ALTER TABLE users ADD COLUMN two_factor_cleared_by_admin_at INTEGER;
        ALTER TABLE sessions ADD COLUMN idle_ms INTEGER;
        ALTER TABLE sessions ADD COLUMN needs_two_factor INTEGER NOT NULL DEFAULT 0;
        ALTER TABLE sessions ADD COLUMN meta TEXT;
        UPDATE sessions SET idle_ms = 604800000, expires_at = MIN(expires_at, last_seen_at + 604800000) WHERE kind = 'WEB';
        CREATE TABLE access_events (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            at INTEGER NOT NULL,
            day_key TEXT,
            data TEXT NOT NULL
        );
        CREATE INDEX access_events_user ON access_events(user_id, at);
        CREATE UNIQUE INDEX access_events_day ON access_events(user_id, day_key) WHERE day_key IS NOT NULL;
        """,
        // Set-up and reset links an admin starts and the person finishes (security/PasswordResets.kt):
        // the latest one per person, its link only as a hash, and what it's for (a new account's first
        // password, or a reset). When the person last reset it, and whether their next sign-in sets up
        // two-factor again (they'd lost it). Accounts an admin gave a temporary password keep
        // must_change_password, so they're still asked to choose their own.
        """
        CREATE TABLE password_resets (
            user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            token_hash TEXT NOT NULL UNIQUE,
            purpose TEXT NOT NULL DEFAULT 'RESET',
            lost_two_factor INTEGER NOT NULL DEFAULT 0,
            emailed INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            completed_at INTEGER
        );
        ALTER TABLE users ADD COLUMN password_reset_at INTEGER;
        ALTER TABLE users ADD COLUMN two_factor_due INTEGER NOT NULL DEFAULT 0;
        """,
        // Performance (docs/performance.md): a day's readings of every kind, found by when they were
        // taken. Without it, working out a day read every reading the person ever had.
        """
        CREATE INDEX samples_user_start ON samples(user_id, start);
        """,
        // Each person's own key (keys/), for single sign-on accounts that turn it on: where it
        // stands, their X25519 public key (plain) and private key (sealed with their data key),
        // and the wraps of their data key: one per sign-in or key (gone with it), the recovery
        // key's, and one per share whose viewer has a key (gone with the share). Sign-ins waiting
        // for it: a new one's own key-encryption key sealed to the person's public key, until a
        // signed-in device approves it; or one signed in before it was on (carried over).
        """
        CREATE TABLE user_keys (
            user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            state TEXT NOT NULL,
            public_key TEXT NOT NULL,
            private_key TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            recovery_at INTEGER NOT NULL,
            migrated_at INTEGER
        );
        CREATE TABLE key_wraps (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            session_id TEXT REFERENCES sessions(id) ON DELETE CASCADE,
            share_id TEXT REFERENCES shares(id) ON DELETE CASCADE,
            params TEXT NOT NULL,
            wrapped TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );
        CREATE UNIQUE INDEX key_wraps_session ON key_wraps(session_id) WHERE session_id IS NOT NULL;
        CREATE UNIQUE INDEX key_wraps_share ON key_wraps(share_id) WHERE share_id IS NOT NULL;
        CREATE INDEX key_wraps_user ON key_wraps(user_id, kind);
        CREATE TABLE key_requests (
            session_id TEXT PRIMARY KEY REFERENCES sessions(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            sealed TEXT,
            created_at INTEGER NOT NULL
        );
        CREATE INDEX key_requests_user ON key_requests(user_id, kind);
        """,
        // High availability (ha/): each server's own, never copied. The main's change log (filled by
        // triggers made at start for every replicated table, only while this server is a main), what
        // this server is in the pairing, and the photo files a standby has fetched from its main.
        """
        CREATE TABLE repl_log (
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            tbl TEXT NOT NULL,
            pk TEXT NOT NULL,
            op TEXT NOT NULL,
            row TEXT,
            at INTEGER NOT NULL
        );
        CREATE TABLE repl_state (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE repl_files (
            path TEXT PRIMARY KEY,
            size INTEGER NOT NULL,
            mtime INTEGER NOT NULL
        );
        """,
        // Passkeys (security/Passkeys.kt) for local accounts: each one's credential id, the user
        // handle it was made with, the host it's tied to, its public key (WebAuthn's attested
        // credential data: the AAGUID, the id and the COSE key, base64), the signature counter,
        // how it can be reached, whether it syncs, and the person's name for it. Public keys, so
        // kept plainly (the database itself is encrypted); copied to a standby like the rest.
        """
        CREATE TABLE passkeys (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            credential_id TEXT NOT NULL UNIQUE,
            user_handle TEXT NOT NULL,
            rp_id TEXT NOT NULL,
            public_key TEXT NOT NULL,
            sign_count INTEGER NOT NULL DEFAULT 0,
            transports TEXT,
            aaguid TEXT,
            backup_eligible INTEGER NOT NULL DEFAULT 0,
            backed_up INTEGER NOT NULL DEFAULT 0,
            name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_used_at INTEGER
        );
        CREATE INDEX passkeys_user ON passkeys(user_id);
        """,
        // A blood pressure monitor's "irregular pulse" (Bluetooth's Blood Pressure profile): 1 when
        // it noticed one, 0 when it checked and didn't, empty where it can't tell (entered by hand).
        """
        ALTER TABLE vitals ADD COLUMN irregular INTEGER;
        """,
        // A change sent again with the same Idempotency-Key (the phone's offline outbox retrying
        // after a timeout, or after the main changed) is done once (platform/Idempotency.kt): the
        // key the app made, whose it is, and how it went (0 while it's being done, else the HTTP
        // status it was answered with). Nothing of what was sent is kept. Copied to a standby, so a
        // retry that reaches a new main isn't done twice; trimmed after a week.
        """
        CREATE TABLE idempotency_keys (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            state INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, key)
        );
        CREATE INDEX idempotency_keys_created ON idempotency_keys(created_at);
        """,
        // What the assistant noticed, and what the data checks found (ai/Insights.kt): one row for
        // each thing (its key, so a run that notices it again brings it up to date), what it says
        // sealed in data (under the person's own key where they have one), and what the person did
        // with it. The audit's kind of request, plainly ("chat", "insights"), so runs in the
        // background don't count against a person's questions.
        """
        CREATE TABLE ai_insights (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            kind TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            seen_at INTEGER,
            dismissed_at INTEGER,
            feedback TEXT,
            data TEXT NOT NULL,
            UNIQUE (user_id, key)
        );
        CREATE INDEX ai_insights_user ON ai_insights(user_id, updated_at);
        ALTER TABLE ai_audit ADD COLUMN kind TEXT;
        """,
        // How processed a food is (NOVA's group, by name: food/Nova.kt) and how that was told
        // (the person, Open Food Facts, its ingredients, or its name), on each food and kept with
        // each diary entry as it was logged.
        """
        ALTER TABLE foods ADD COLUMN processing TEXT;
        ALTER TABLE foods ADD COLUMN processing_from TEXT;
        ALTER TABLE food_entries ADD COLUMN processing TEXT;
        ALTER TABLE food_entries ADD COLUMN processing_from TEXT;
        """,
    )

    /** The schema version this server's migrations make. */
    val version: Int get() = migrations.size

    fun migrate(db: Database) = db.blockingTx {
        val current = long("PRAGMA user_version").toInt()
        require(current <= migrations.size) {
            "This database was made by a newer SuperAwesomeMagicalHealth server (schema $current); update the server"
        }
        migrations.drop(current).forEach { migration ->
            migration.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach(::execute)
        }
        execute("PRAGMA user_version = ${migrations.size}")
    }
}
