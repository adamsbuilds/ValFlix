import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// API keys come from environment variables (GitHub secrets in CI) or gradle properties.
// Every one of them can also be entered in the app under Settings > API Keys.
fun secret(name: String): String =
    (System.getenv(name)?.takeIf { it.isNotBlank() } ?: (project.findProperty(name) as String?) ?: "")
        .replace("\"", "")

// The keys ValFlix is built with come from GitHub secrets (nothing is kept in the code). A build
// without one fails here, naming what's missing, instead of shipping an app that can't sign in.
val requiredSecrets = listOf(
    "TMDB_API_KEY", "TRAKT_CLIENT_ID", "SIMKL_CLIENT_ID", "PM_CLIENT_ID",
    "OPENSUBTITLES_API_KEY", "PUNCHPLAY_CLIENT_ID", "MDBLIST_CLIENT_ID", "WETRAKR_CLIENT_ID", "LOG_UPLOAD_KEY", "KEYSTORE_PASSWORD",
)
requiredSecrets.filter { secret(it).isBlank() }.takeIf { it.isNotEmpty() }?.let { missing ->
    throw GradleException("Missing build secrets: ${missing.joinToString()} (add them under Settings › Secrets and variables › Actions)")
}

android {
    namespace = "com.adamsbuilds.valflix"
    compileSdk = 36

    defaultConfig {
        // A side build (VF_SIDE, set by its own workflow) is an app of its own that installs next to ValFlix,
        // so a tester's ValFlix stays as it is. Everything else is built without it.
        val side = System.getenv("VF_SIDE").orEmpty()
        applicationId = "com.adamsbuilds.valflix" + if (side.isBlank()) "" else ".$side"
        manifestPlaceholders["appLabel"] = if (side.isBlank()) "ValFlix" else "ValFlix Servers Test"
        buildConfigField("String", "SIDE", "\"$side\"")
        minSdk = 23
        targetSdk = 35
        // versionCode is the CI run number plus 240, so it always goes up (Android never installs a lower one).
        // The 240 carries on from the builds made before this repository went public (they reached 235).
        // The name comes from version.properties: published builds get its name as-is, test builds a -test label.
        val run = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1) + 240
        val ver = Properties().apply { rootProject.file("version.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
        val channel = ver.getProperty("channel", "test")
        val baseName = ver.getProperty("name", "0.1.$run")
        versionCode = run
        versionName = if (side.isNotBlank()) "$baseName-$side$run" else if (channel == "test") "$baseName-test$run" else baseName
        buildConfigField("String", "CHANNEL", "\"$channel\"")
        buildConfigField("String", "TMDB_API_KEY", "\"${secret("TMDB_API_KEY")}\"")
        buildConfigField("String", "TRAKT_CLIENT_ID", "\"${secret("TRAKT_CLIENT_ID")}\"")
        buildConfigField("String", "TRAKT_CLIENT_SECRET", "\"${secret("TRAKT_CLIENT_SECRET")}\"")
        buildConfigField("String", "SIMKL_CLIENT_ID", "\"${secret("SIMKL_CLIENT_ID")}\"")
        buildConfigField("String", "PM_CLIENT_ID", "\"${secret("PM_CLIENT_ID")}\"")
        buildConfigField("String", "OPENSUBTITLES_API_KEY", "\"${secret("OPENSUBTITLES_API_KEY")}\"")
        buildConfigField("String", "PUNCHPLAY_CLIENT_ID", "\"${secret("PUNCHPLAY_CLIENT_ID")}\"")
        buildConfigField("String", "MDBLIST_CLIENT_ID", "\"${secret("MDBLIST_CLIENT_ID")}\"")
        buildConfigField("String", "WETRAKR_CLIENT_ID", "\"${secret("WETRAKR_CLIENT_ID")}\"")
        buildConfigField("String", "LOG_UPLOAD_KEY", "\"${secret("LOG_UPLOAD_KEY")}\"")
        // The on-device playback test builds for one architecture only (-Pabi=arm64-v8a).
        (project.findProperty("abi") as String?)?.let { ndk { abiFilters += it } }
    }

    signingConfigs {
        // ValFlix's signing key isn't in this repository: the build decodes it from the
        // KEYSTORE_BASE64 secret into app/valflix.keystore, and KEYSTORE_PASSWORD opens it.
        create("valflix") {
            storeFile = file("valflix.keystore")
            storePassword = secret("KEYSTORE_PASSWORD")
            keyAlias = "valflix"
            keyPassword = secret("KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("valflix")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("valflix")
        }
    }

    packaging {
        // The mpv engine and the decoders each bring the C++ runtime; one copy is enough.
        jniLibs {
            pickFirsts += "**/libc++_shared.so"
            // Native libraries compressed in the APK (the backup player's are large): a much smaller
            // download; Android unpacks them once at install.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        // NewPipe's extractor uses newer Java APIs; desugaring makes them work on older Android TVs.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.testLogging {
                events("failed", "passed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStackTraces = true
            }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // Background check for cloud downloads finishing (CloudWatchWorker).
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.tvprovider:tvprovider:1.0.0")

    // Casting from phones to Chromecasts / Google TVs (DLNA TVs and Rokus need no library).
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")

    val media3 = "1.11.2"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    // FFmpeg audio decoder (Jellyfin's build): plays DTS / TrueHD / etc. the TV can't decode itself.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    // From app/libs: ValFlix's AV1 decoder (Media3's dav1d extension, ARM, valflix-av1 workflow) and
    // the backup player, mpv + FFmpeg built without GPL parts (LGPL, ARM, valflix-mpv workflow).
    implementation("androidx.media3:media3-decoder:$media3")
    implementation(fileTree("libs") { include("*.aar") })

    // Plays YouTube trailers inside the app.
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    // The "nio" flavour (what NewPipe itself ships) also covers URLDecoder.decode(String, Charset),
    // which Android only has from 13 on; without it trailers crashed on Android 11 TVs like the SHIELD.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    // Screenshot tests: Robolectric renders the screens at TV size in CI.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
