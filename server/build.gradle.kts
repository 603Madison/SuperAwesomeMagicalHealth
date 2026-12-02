plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

// One version for the whole project: the Android app's versionName.
val samhVersion: String = Regex("versionName = \"([^\"]+)\"")
    .find(rootProject.file("android/build.gradle.kts").readText())?.groupValues?.get(1) ?: "dev"

version = samhVersion

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("com.health.server.MainKt")
    applicationName = "samh-server"
}

// The web app, built by `npm run build` in web/ into web/dist, is served from the jar.
val webDist = rootProject.layout.projectDirectory.dir("web/dist")

tasks.processResources {
    inputs.property("version", samhVersion)
    filesMatching("samh-version.properties") { expand("version" to samhVersion) }
    from(webDist) { into("web") }
}

// The meditation scripts as JSON, for tools/meditation-audio/render.py to record:
// `./gradlew :server:meditationScripts` writes server/build/meditation-scripts.json.
tasks.register<JavaExec>("meditationScripts") {
    group = "tools"
    description = "Writes the meditation scripts as JSON for tools/meditation-audio/render.py."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.health.server.MeditationScriptExportKt")
    args(layout.buildDirectory.file("meditation-scripts.json").get().asFile.absolutePath)
}

// The server's benchmark (docs/performance.md): `./gradlew :server:benchmark [-Pdir=/tmp/samh-bench] [-Pdays=730]`
// writes server/build/benchmark.md. Not part of `test`: it seeds two years of data and takes minutes.
tasks.register<JavaExec>("benchmark") {
    group = "verification"
    description = "Times the hot endpoints on two years of one person's data (docs/performance.md)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.health.server.BenchmarkKt")
    maxHeapSize = "1g"
    args(listOfNotNull(
        (findProperty("dir") as String?)?.let { "--dir=$it" },
        (findProperty("days") as String?)?.let { "--days=$it" },
        // One endpoint, warm, recorded for Java Flight Recorder in server/build/benchmark.jfr.
        (findProperty("profile") as String?)?.let { "--profile=$it" },
        // With -Pprofile: nothing kept in day_cache before each time.
        if (findProperty("cold") != null) "--cold" else null,
    ))
    systemProperty("samh.bench.out", layout.buildDirectory.file("benchmark.md").get().asFile.absolutePath)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    // Netty with its security fixes, over the older one Ktor asks for.
    implementation(platform(libs.netty.bom))
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.body.limit)
    // Byte ranges for the meditation recordings: browsers and media players ask for them.
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okhttp)
    implementation(libs.sqlite.jdbc)
    // Per-person keys (keys/): Argon2id and HKDF from BouncyCastle's lightweight API.
    implementation(libs.bcprov)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.logback.classic)
    implementation(libs.garmin.fit)
    implementation(libs.pdfbox)
    implementation(libs.angus.mail)
    // The optional AI assistant (ai/): the official Anthropic Java SDK.
    implementation(libs.anthropic.java)
    // Jackson and OpenTelemetry with their security fixes, over the older ones the SDK asks for.
    implementation(platform(libs.jackson.bom))
    implementation(platform(libs.opentelemetry.bom))
    implementation(libs.imageio.webp)
    // Passkeys (security/Passkeys.kt): WebAuthn registration and sign-in checked by webauthn4j (Apache-2.0).
    implementation(libs.webauthn4j.core)

    testImplementation(libs.junit)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.okhttp.mockwebserver)
}
