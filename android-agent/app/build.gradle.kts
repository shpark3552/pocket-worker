plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.pocketworker.agent"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.pocketworker.agent"
        minSdk = 29
        targetSdk = 36
        versionCode = 41
        versionName = "0.1.0-beta.41"
        val initialLanguage = providers.gradleProperty("pocketWorkerInitialLanguage").orElse("system").get()
        require(initialLanguage in setOf("system", "en")) { "pocketWorkerInitialLanguage must be system or en" }
        buildConfigField("String", "INITIAL_APP_LANGUAGE", "\"${initialLanguage}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val relayOrigin = providers.gradleProperty("pocketWorkerRelayUrl").orElse("").get()
        require(relayOrigin.isEmpty() || relayOrigin.matches(Regex("https://[A-Za-z0-9.-]+(:[0-9]+)?")))
        buildConfigField("String", "DEFAULT_RELAY_ORIGIN", "\"" + relayOrigin + "\"")
        buildConfigField("String", "FIXTURE_TARGET", "\"\"")
    }

    val forkKeystore = System.getenv("FORK_KEYSTORE_PATH").orEmpty()
    if (forkKeystore.isNotBlank()) {
        signingConfigs {
            create("fork") {
                storeFile = file(forkKeystore)
                storePassword = System.getenv("FORK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FORK_KEY_ALIAS")
                keyPassword = System.getenv("FORK_KEY_PASSWORD")
            }
        }
    }

    buildTypes.getByName("debug") {
        if (forkKeystore.isNotBlank()) signingConfig = signingConfigs.getByName("fork")
        if (providers.gradleProperty("pocketWorkerInstrumentFixture").orNull == "true") {
            buildConfigField("String", "FIXTURE_TARGET", "\"dev.pocketworker.agent.test\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        resValues = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.webrtc-sdk:android:150.7871.09")
    implementation("androidx.browser:browser:1.8.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}
