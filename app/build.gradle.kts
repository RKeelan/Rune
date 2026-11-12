import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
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

android {
    namespace = "com.rkeelan.rune"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.rkeelan.rune"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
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

    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.espresso.core)
}
