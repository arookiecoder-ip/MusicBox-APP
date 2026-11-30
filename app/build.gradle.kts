import java.io.File
import java.net.URI
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "in.synthora.musicbox"
    compileSdk = 36

    defaultConfig {
        applicationId = "in.synthora.musicbox"
        minSdk = 26
        targetSdk = 36
        versionCode = 142
        versionName = "2.5.24"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Load backend and analytics configuration from local.properties
        val properties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            properties.load(FileInputStream(localPropertiesFile))
        }

        buildConfigField(
            "String",
            "POSTHOG_API_KEY",
            "\"${properties.getProperty("POSTHOG_API_KEY", "")}\""
        )
        buildConfigField(
            "String",
            "POSTHOG_HOST",
            "\"${properties.getProperty("POSTHOG_HOST", "")}\""
        )
        // Account sessions and playback use the primary multi-user Music Box server.
        manifestPlaceholders["jamLinkHost"] = URI(
            properties.getProperty("MULTIUSER_SESSION_BASE_URL", "https://alexa.synthora.in")
        ).host ?: "alexa.synthora.in"
        buildConfigField(
            "String",
            "ALEXA_SESSION_BASE_URL",
            "\"${properties.getProperty("MULTIUSER_SESSION_BASE_URL", "https://alexa.synthora.in")}\""
        )
        buildConfigField(
            "String",
            "ALEXA_BASE_URL",
            "\"${properties.getProperty("MULTIUSER_BASE_URL", "https://alexa.synthora.in")}\""
        )
        buildConfigField(
            "String",
            "ALEXA_API_KEY",
            "\"\""
        )
    }

    androidResources {
        // Strips all languages except English
        localeFilters += "en"
    }

    signingConfigs {
        // The multi-user line has its own identity. Older branches keep the old
        // alias/password fallback so their existing installs still upgrade.
        val signingAlias = System.getenv("MUSIC_BOX_SIGNING_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
        val signingStorePassword = System.getenv("MUSIC_BOX_SIGNING_STORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
        val signingKeyPassword = System.getenv("MUSIC_BOX_SIGNING_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: signingStorePassword
        // Keep the installed app's identity when moving from beta/debug to release.
        create("release") {
            System.getenv("MUSIC_BOX_SIGNING_STORE")?.takeIf { it.isNotBlank() }?.let { path ->
                storeFile = file(path)
                storePassword = signingStorePassword
                keyAlias = signingAlias
                keyPassword = signingKeyPassword
            }
        }
        getByName("debug") {
            System.getenv("MUSIC_BOX_SIGNING_STORE")?.takeIf { it.isNotBlank() }?.let { path ->
                storeFile = file(path)
                storePassword = signingStorePassword
                keyAlias = signingAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        create("optimizedDebug") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    packaging {
        resources {
            // Build metadata the app never reads at runtime.
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json"
            )
        }
    }
    dependenciesInfo {
        // Play-only dependency report; this APK is side-loaded from GitHub.
        includeInApk = false
        includeInBundle = false
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    constraints {
        implementation("com.google.guava:guava:33.7.2-android") {
            because("CVE-2026-102554")
        }
    }
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    implementation("com.google.zxing:core:3.5.3")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.palette)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    // Kotlin
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Ktor
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.logging)
    implementation(libs.ktor.serialization.kotlinx.json)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.compose.foundation.layout)
    ksp(libs.androidx.room.compiler)

    // Media3
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource)
    implementation("androidx.media3:media3-datasource-okhttp:1.5.0")

    // Coil
    implementation(libs.coil.compose)
    implementation(libs.haze)

    // Gson
    implementation(libs.gson)

    // PostHog
    implementation("com.posthog:posthog-android:3.40.2")

    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(libs.junit)
    testImplementation(libs.ktor.client.mock)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}


// Release builds must never silently fall back to a new runner/debug key.
val verifyReleaseSigning by tasks.registering {
    doLast {
        val signingStore = System.getenv("MUSIC_BOX_SIGNING_STORE")
        check(!signingStore.isNullOrBlank() && File(signingStore).isFile) {
            "Release signing requires the preserved Music Box key via MUSIC_BOX_SIGNING_STORE. Use the stable-release Actions workflow."
        }
    }
}
tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}

// Use Maven Central's canonical host for Robolectric SDK downloads on clean CI runners.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}
