import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin: the document storage, the IME window arithmetic, and Microsoft Graph's client, tested on the JVM. It must never
// depend on Android.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    // The fake Graph server, which :core's tests and :app's run against.
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        // Compile against JDK 17's class library, whichever JDK runs Gradle, so that :core cannot call a newer JDK method that
        // Android lacks.
        freeCompilerArgs.add("-Xjdk-release=17")
        allWarningsAsErrors = true
    }
}

ktlint {
    version = libs.versions.ktlint
}

tasks.test {
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    // The JDK's HttpURLConnection, which the tests run Graph's client on, hands a half-read answer to a cleaner thread that
    // drains it for up to 5 seconds while holding the stream's lock, which holds a call that closes the stream after a stall.
    // Android's HttpURLConnection, which is OkHttp's, has no such cleaner, so the tests turn off the JDK's keep-alive instead.
    systemProperty("http.keepAlive", "false")
    // The JDK's HttpURLConnection refuses PATCH, which Graph renames an item with, so Http sets it in a field of the connection,
    // which JDK 17 and later close to it by default (see Http.setMethod).
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
}

// Runs the fake Graph server from the test fixtures on the PC, for the dev flavour on the emulator (see README.md and
// FakeGraphServer.kt).
tasks.register<JavaExec>("fakeGraph") {
    description = "Runs the fake Graph server on the loopback address, port 18787 or -Pport, for the dev flavour on the emulator. " +
        "-Prate sets how many bytes a second its downloads send."
    classpath = sourceSets["testFixtures"].runtimeClasspath
    mainClass = "com.rkeelan.rune.core.graph.FakeGraphServerKt"
    args(providers.gradleProperty("port").orElse("18787").get(), providers.gradleProperty("rate").orElse("0").get())
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.re2j)

    testFixturesImplementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
