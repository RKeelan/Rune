import com.android.build.api.variant.HostTestBuilder
import com.github.triplet.gradle.androidpublisher.ReleaseStatus
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.play.publisher)
}

// Robolectric reaches into JDK internals for file descriptors, which JDK 17 and later close to it by default. The JDK's
// HttpURLConnection, which the tests of the picker run Graph's client on, refuses PATCH, so Http sets it in a field of the
// connection, which they close too (see Http.setMethod in :core).
val robolectricJvmArgs = listOf("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.net=ALL-UNNAMED")

// The release key, from a git-ignored keystore.properties at the repository's root, or else from ~/.android/rune-keystore.properties,
// which every checkout and worktree on the PC shares (see README). Without either, release builds are signed with the debug key, so
// that CI and `./gradlew check` build without the secret.
val keystoreProperties = listOf(
    rootProject.file("keystore.properties"),
    File(System.getProperty("user.home"), ".android/rune-keystore.properties"),
).firstOrNull { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use(::load) }
}

// Rune's version, Major.Minor.Revision, from rune.version in version.properties (see README). The version code is
// major * 1,000,000 + minor * 1,000 + revision, so a newer version always has the greater code, as Play requires of each upload.
val runeVersion = Properties()
    .apply { rootProject.file("version.properties").inputStream().use(::load) }
    .getProperty("rune.version")
    ?: error("version.properties has no rune.version")
val runeVersionCode = runeVersion.split(".").map(String::toIntOrNull).let { parts ->
    val (major, minor, revision) = parts.filterNotNull().takeIf { it.size == 3 && parts.size == 3 }
        ?: error("rune.version must be Major.Minor.Revision, not $runeVersion")
    require(major in 0..2099 && minor in 0..999 && revision in 0..999) {
        "rune.version $runeVersion is out of range for a version code: the major must be at most 2099, the others at most 999"
    }
    major * 1_000_000 + minor * 1_000 + revision
}

android {
    namespace = "com.rkeelan.rune"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.rkeelan.rune"
        minSdk = 34
        targetSdk = 37
        versionCode = runeVersionCode
        versionName = runeVersion
    }

    // prod is the app in daily use. dev is for development, installs alongside it, and answers debug commands over adb.
    flavorDimensions += "environment"
    productFlavors {
        create("prod") {
            dimension = "environment"
        }
        create("dev") {
            dimension = "environment"
            applicationIdSuffix = ".dev"
        }
    }

    signingConfigs {
        if (keystoreProperties != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // Measurements use release builds: a debuggable build runs far slower on ART. Release builds are signed with the one stable
        // release key, so that each installs over the last, since Android refuses an update signed with a different key.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    androidResources {
        // The fonts are mapped into memory from the APK as they load, which they can be only if stored uncompressed.
        noCompress += "ttf"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // BuildConfig carries the flavour, from which the app decides whether to read the dev flavour's launch extras.
        buildConfig = true
    }

    testOptions {
        // Compose's popups and some Material 3 components read the app's string resources.
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.jvmArgs(robolectricJvmArgs)
        }
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        // These fire whenever a newer version is published, which would fail unrelated changes. Dependabot owns upgrades.
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "OldTargetApi", "NewerVersionAvailable")
    }

    // Only prod is published. dev has its own application id, which Play does not know, and it is the flavour measured.
    playConfigs {
        register("dev") {
            enabled = false
        }
    }
}

// Publishing prod to Google Play's internal testing track, which scripts/publish.ps1 runs (see README). Each release rolls out to
// the track's testers at once. The service account's JSON key is the file named by `-Prune.playCredentials=<path>`, relative to the
// repository's root, or else the contents of the ANDROID_PUBLISHER_CREDENTIALS environment variable. Only the publish tasks read it,
// so building and checking need neither.
play {
    track = "internal"
    releaseStatus = ReleaseStatus.COMPLETED
    defaultToAppBundles = true
    providers.gradleProperty("rune.playCredentials").orNull?.let { serviceAccountCredentials.set(rootProject.file(it)) }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

ktlint {
    version = libs.versions.ktlint
}

androidComponents {
    beforeVariants { variant ->
        // Unit tests run in devDebug only, so check runs each suite once.
        if (variant.name != "devDebug") {
            variant.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = false
        }
    }
}

tasks.withType<Test>().configureEach {
    testLogging.exceptionFormat = TestExceptionFormat.FULL
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.play.app.update)
    implementation(libs.androidx.fragment)

    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.espresso.core)
}
