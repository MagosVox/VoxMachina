/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.compose.screenshot)
    alias(libs.plugins.kotlin.serialization)
}

val localProps = Properties()
rootProject.file("local.properties").let { if (it.exists()) it.inputStream().use { s -> localProps.load(s) } }
val releaseStoreFile = localProps.getProperty("RELEASE_STORE_FILE") ?: ""
val releaseStorePassword = localProps.getProperty("RELEASE_STORE_PASSWORD") ?: ""
val releaseKeyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD") ?: ""
val lastfmApiKey = localProps.getProperty("LASTFM_API_KEY") ?: ""
val lastfmApiSecret = localProps.getProperty("LASTFM_API_SECRET") ?: ""
val sanctumShareKeyV1 = localProps.getProperty("SANCTUM_SHARE_KEY_V1") ?: ""
// AcoustID `client` API key for `/v2/lookup` ONLY; this key is never used to
// construct a `/v2/submit` request anywhere in the codebase. Read from gitignored
// `local.properties`, mirroring the LASTFM_API_KEY / SANCTUM_SHARE_KEY_V1 pattern above.
// Contributor builds without the secret fall back to an empty string, which AcoustID's
// API rejects with a clean 4xx "invalid API key" response: no crash, no silent egress
// (the entire fetch pipeline is additionally gated off behind
// EnrichmentPreferenceStore.egressConsentEnabled).
val acoustidApiKey = localProps.getProperty("ACOUSTID_API_KEY") ?: ""
// Discogs OAuth 1.0a Consumer credentials, read from gitignored `local.properties`,
// mirroring the LASTFM_API_KEY / LASTFM_API_SECRET pattern above. The Consumer Key
// identifies the app; the Consumer Secret is the HMAC-SHA1 signing key for every
// OAuth 1.0a request. Contributor builds without the secret fall back to empty strings;
// the OAuth handshake then fails cleanly at Discogs (invalid signature) and the whole
// Discogs path is additionally gated deny-by-default behind its own egress consent,
// so no crash and no silent egress.
val discogsConsumerKey = localProps.getProperty("DISCOGS_CONSUMER_KEY") ?: ""
val discogsConsumerSecret = localProps.getProperty("DISCOGS_CONSUMER_SECRET") ?: ""

android {
    namespace = "com.voxmachinaaudio.player"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    // OAuth callback hosts; the schemes are set in defaultConfig.
    val lastfmCallbackHost = "lastfm-callback"
    val discogsCallbackHost = "discogs-callback"

    defaultConfig {
        applicationId = "com.voxmachinaaudio.player"
        minSdk = 29
        targetSdk = 36
        versionCode = 92
        versionName = "2.6.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "LASTFM_API_KEY", "\"$lastfmApiKey\"")
        buildConfigField("String", "LASTFM_API_SECRET", "\"$lastfmApiSecret\"")

        // AcoustID key (`/v2/lookup` only); see `acoustidApiKey` definition above.
        buildConfigField("String", "ACOUSTID_API_KEY", "\"$acoustidApiKey\"")

        // Sanctum archive sealing key (32-byte secret, 64-char lowercase hex). Read from
        // gitignored `local.properties`; hex-decoded
        // by `SanctumArchiveSealer` (AES-256-GCM). It serves the archives only; the
        // Listener's Card is unsigned. A blank field is tolerated: the sealer then
        // has no key for the kid and refuses to seal or open an archive.
        buildConfigField("String", "SANCTUM_SHARE_KEY_V1", "\"$sanctumShareKeyV1\"")

        // Google Cloud project number bound to the app's Play Console, consumed by Play
        // Integrity's `prepareIntegrityToken`. Lives in `local.properties` (the canonical
        // secret-injection file); contributor builds without the secret fall back to `0L`,
        // which yields `CLOUD_PROJECT_NUMBER_IS_INVALID` at runtime and is swallowed silently.
        buildConfigField(
            "Long",
            "CLOUD_PROJECT_NUMBER",
            (localProps.getProperty("CLOUD_PROJECT_NUMBER") ?: "0") + "L"
        )

        // The Last.fm OAuth callback URI. The AndroidManifest.xml `<data>` element reads the `${lastfmCallbackScheme}`
        // / `${lastfmCallbackHost}` placeholders, and `LastFmAuthHelper.LASTFM_CALLBACK_URI`
        // is generated as a `BuildConfig` field; both are set here from the same strings.
        // The two producer sites (placeholder and field) are set from one string, and the
        // receivers (LastFmAuthHelper, MainActivity's callback guards) read the BuildConfig
        // field, so code and manifest agree by construction. The host
        // (`lastfmCallbackHost`, top of `android`) is shared.
        val lastfmCallbackScheme = "voxmachina-scrobbler"
        manifestPlaceholders["lastfmCallbackScheme"] = lastfmCallbackScheme
        manifestPlaceholders["lastfmCallbackHost"] = lastfmCallbackHost
        buildConfigField("String", "LASTFM_CALLBACK_URI", "\"$lastfmCallbackScheme://$lastfmCallbackHost\"")

        // Discogs OAuth 1.0a Consumer credentials + deep-link callback URI, set the same way as the Last.fm block above: the
        // `${discogsCallbackScheme}` / `${discogsCallbackHost}` manifest placeholders and
        // the `DISCOGS_CALLBACK_URI` BuildConfig field, both from the strings here. At
        // present no manifest element and no source reads either; they are held for
        // the Discogs OAuth handshake. The host (`discogsCallbackHost`, top of `android`) is shared.
        buildConfigField("String", "DISCOGS_CONSUMER_KEY", "\"$discogsConsumerKey\"")
        buildConfigField("String", "DISCOGS_CONSUMER_SECRET", "\"$discogsConsumerSecret\"")
        val discogsCallbackScheme = "voxmachina-enrichment"
        manifestPlaceholders["discogsCallbackScheme"] = discogsCallbackScheme
        manifestPlaceholders["discogsCallbackHost"] = discogsCallbackHost
        buildConfigField("String", "DISCOGS_CALLBACK_URI", "\"$discogsCallbackScheme://$discogsCallbackHost\"")

        // arm64 only (the TC44Grip target). Not a permanent platform limit.
        ndk {
            abiFilters += "arm64-v8a"
        }

        // Room schema export location.
        // Schemas land in app/schemas/<db.fully.qualified.Name>/<version>.json and are
        // committed to version control as the migration-test fixture surface.
        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    // Expose the exported schema JSONs as androidTest
    // assets so MigrationTestHelper.createDatabase(version) can load them at
    // runtime on-device.
    sourceSets {
        getByName("androidTest").assets.srcDirs("$projectDir/schemas")
    }

    ndkVersion = "28.2.13676358"

    signingConfigs {
        create("release") {
            if (releaseStoreFile.isNotEmpty()) storeFile = file(releaseStoreFile)
            storePassword = releaseStorePassword
            keyAlias = "voxmachina"
            keyPassword = releaseKeyPassword
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildTypes {
        debug {
            // Fast-debug native build: keep Kotlin debuggable but compile the
            // DSP native code (decimator, Iron Furnace, EQ, FLAC NEON) with
            // optimizations so real-time audio actually meets deadlines on the
            // audio thread. The Android NDK plugin's default CMAKE_BUILD_TYPE
            // for debug variants is `Debug`, which emits `-O0 -g` — that's
            // 5–15× slower than release on DSP workloads and easily breaks
            // the 10ms pacer chunk budget at high sample rates (e.g. 384 kHz
            // SR sessions starve chronically under -O0 because the pacer's
            // assemble-and-pack loop exceeds wall-clock budget).
            //
            // Overriding CMAKE_C_FLAGS_DEBUG / CMAKE_CXX_FLAGS_DEBUG to `-O2 -g`
            // preserves debug symbols for crash dumps but enables inlining,
            // vectorization, and proper register allocation in the NEON kernels.
            // Kotlin bytecode is unaffected (not governed by CMake).
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DCMAKE_C_FLAGS_DEBUG=-O2 -g",
                        "-DCMAKE_CXX_FLAGS_DEBUG=-O2 -g",
                    )
                }
            }
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    packaging {
        resources {
            // BouncyCastle is used only for Ed25519; its post-quantum resource tables are never read.
            excludes += "org/bouncycastle/pqc/**"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
    // Screenshot render workers OOM at Gradle's default test heap (~512m) on the
    // 1280×800 landscape two-pane previews. Grant the screenshot validate/update Test
    // tasks a real heap, scoped by task name so plain unit-test workers keep the default.
    tasks.withType<Test>().configureEach {
        if (name.contains("ScreenshotTest")) {
            maxHeapSize = "3g"
        }
        // Whole-suite worker heap. The single unit-test worker runs the entire (~12.6k-test)
        // suite in Gradle's default ~512m heap. Under that pressure the JVM Finalizer
        // frees Robolectric nativeruntime objects at GC moments that intermittently crash the
        // DLL (EXCEPTION_ACCESS_VIOLATION in robolectric-nativeruntime, Finalizer thread) or
        // leave its SQLite/ICU state poisoned ("Failed to change locale for db ':memory:'"
        // cascading through every later DB-opening class). Same cause as the screenshot-worker
        // OOM above; same cure: a real heap, scoped by task name.
        if (name == "testDebugUnitTest" || name == "testReleaseUnitTest") {
            maxHeapSize = "2g"
            // One JVM per fork keeps each worker's Robolectric native state isolated (the disease above is
            // per-process), so the suite spreads across the forge's cores instead of running in one worker.
            // 12 x 2g fits the forge's 32 GB beside the 4 GB daemon.
            maxParallelForks = 12
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // The `:tagworker` cross-process IPC contract (ITagWorkerService) is AIDL-defined.
        aidl = true
    }

    // Compose Preview Screenshot Testing (Google first-party, experimental).
    // Renders @Preview composables to PNG via layoutlib without an emulator.
    // Used for iterating on visual components (VinylGroovePlaceholder, etc.)
    // without a full build/install/screenshot loop on hardware.
    experimentalProperties["android.experimental.enableScreenshotTest"] = true
}

// Workaround: compose-screenshot 0.0.1-alpha14 fails under AGP 9.1 / Gradle
// 9.3 because the `generate*ScreenshotTestConfig` task (a re-used internal
// `GenerateTestConfig` instance) leaves `testConfigInputs.mergedManifest`
// unset, and Gradle 9.3's stricter input validation rejects the configuration.
// The screenshot variant doesn't actually need a separate test merged manifest
// — layoutlib renders Composables directly — so wire the host variant's
// packaged-manifests directory (which contains AndroidManifest.xml +
// output-metadata.json) as the input. AGP's GenerateTestConfig calls
// BuiltArtifactsLoaderImpl().load(mergedManifest), which reads
// output-metadata.json from the directory — so the property must point at
// the DIRECTORY produced by processDebugManifestForPackage, not the bare
// AndroidManifest.xml file.
androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        afterEvaluate {
            val configTask = tasks.findByName("generate${capName}ScreenshotTestConfig")
                ?: return@afterEvaluate
            // processManifestForPackage emits a directory containing both
            // AndroidManifest.xml and output-metadata.json — the format
            // BuiltArtifactsLoaderImpl expects.
            val packageManifestTask = tasks.findByName("process${capName}ManifestForPackage")
                ?: return@afterEvaluate
            val manifestDirProvider = provider {
                packageManifestTask.outputs.files.files
                    .firstOrNull { it.isDirectory && File(it, "output-metadata.json").exists() }
                    ?: error("Cannot locate packaged-manifests directory for screenshot test workaround")
            }
            try {
                val getInputs = configTask.javaClass.methods
                    .firstOrNull { it.name == "getTestConfigInputs" }
                val inputs = getInputs?.invoke(configTask) ?: return@afterEvaluate
                val getMergedManifest = inputs.javaClass.methods
                    .firstOrNull { it.name == "getMergedManifest" }
                val prop = getMergedManifest?.invoke(inputs) ?: return@afterEvaluate
                // The field is declared `Provider<Directory>` but the backing
                // implementation is a DirectoryProperty. Use `fileProvider`
                // (DirectoryProperty.fileProvider(Provider<File>)) to wire it
                // without resolving the directory at configuration time.
                val fileProviderMethod = prop.javaClass.methods
                    .firstOrNull { it.name == "fileProvider" }
                if (fileProviderMethod != null) {
                    fileProviderMethod.invoke(prop, manifestDirProvider)
                    configTask.dependsOn(packageManifestTask)
                }
            } catch (_: Throwable) {
                // Surface the original error if reflection path shifts.
            }
        }
    }
}

// Room schema export: room-testing 2.8.4 requires kotlinx-serialization 1.8+
// at runtime (calls GeneratedSerializer.typeParametersSerializers(), added in 1.8).
// Kotlin 2.2.10's stdlib pins kotlinx-serialization at strict 1.7.3 via consistent
// resolution, causing AbstractMethodError when MigrationTestHelper deserializes
// the schema bundle. Force the newer version across all configurations to override
// the strict pin.
configurations.all {
    resolutionStrategy {
        force(
            "org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1",
            "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.8.1",
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")
    // Drag-to-reorder in LazyColumn for the manual-playlist detail surface. Apache-2.0;
    // pure Compose dependency with no transitive Android-runtime deps. The sole reorder
    // write path is moveResolvedAtomic; the original reorderEntries remains as a residual
    // batch full-list-replace with no current callers.
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.media:media:1.7.1")
    implementation("io.coil-kt.coil3:coil-compose:3.4.0")
    // Coil network loader backed by the app's OkHttp client (server-delivered album art
    // over the LAN).
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.4.0")
    implementation("androidx.palette:palette-ktx:1.0.0")
    implementation("androidx.core:core-splashscreen:1.2.0")
    // SAF DocumentFile for tree-URI grants.
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation(libs.androidx.navigation.compose)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    // Archive plaintext JSON. Plugin applied at the top of this file; runtime artifact declared here.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.0")
    // HTTP wire logging (debug diagnostics only;
    // same okhttp3 5.3.0 version as the production client above).
    implementation("com.squareup.okhttp3:logging-interceptor:5.3.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha07")
    // Ed25519 keypair generation + signing for the Plex JWT device-assertion rotation
    // (PlexEd25519.kt/PlexDeviceAssertionJwt.kt), unavailable via java.security/Conscrypt
    // below API 33 (this app's minSdk is 29).
    implementation(libs.bcprov.jdk18on)
    // Google Play Integrity API.
    // Consulted at app launch (read-and-discard); see ThresholdVerdict.kt.
    implementation("com.google.android.play:integrity:1.4.0")
    // Google Play in-app review (the platform-rendered
    // card, once ever). Second live Play library beside Integrity; see SilentPetition.kt.
    implementation("com.google.android.play:review:2.0.2")
    // QR code encoding for the
    // Listener's Card. Pure-JVM (no Android transitive deps); minSdk 29 safe.
    implementation(libs.zxing.core)
    // Glance is not used: widgets use direct RemoteViews. AppWidgetProvider + RemoteViews
    // are standard SDK; no additional dependencies required.
    lintChecks(project(":lint-checks"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // kotlin-reflect for HeretikaScreenTitlesTest's
    // sealedSubclasses/objectInstance pin (test-only; not in the production APK).
    testImplementation(kotlin("reflect"))
    // Robolectric canary for PlaybackService construction.
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("org.json:json:20251224")
    // DataStore JVM-compatible artifact for
    // LibraryUpgradeStateStoreTest — PreferenceDataStoreFactory.createWithPath()
    // runs on the JVM without an Android Context.
    testImplementation("androidx.datastore:datastore-preferences-core:1.2.1")
    // WitnessWorker result-tree tests.
    // MockWebServer3 is OkHttp 5.x's JVM-compatible mock HTTP server; shares the
    // same version as the production okhttp-android artifact.
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.3.0")
    // The network test suites (under network/, audio/source/network/, audio/dsd/,
    // service/) were written against the legacy okhttp3.mockwebserver package; mockwebserver3
    // above is a different package/API and does not cover them. Same 5.3.0 version; test-only.
    testImplementation("com.squareup.okhttp3:mockwebserver:5.3.0")
    // DiscogsImageFetcherTest needs a REAL TLS handshake to test-lock
    // DiscogsImageFetcher's own https-only scheme check end-to-end (a plain-http
    // MockWebServer can't exercise that gate at all). Test-only, same okhttp3 5.3.0
    // version already pinned for mockwebserver3 above — never ships in the app.
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.3.0")
    // JVM Compose interaction harness (Robolectric 4.13, device-free).
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    screenshotTestImplementation(libs.androidx.compose.ui.tooling)
    screenshotTestImplementation(libs.screenshot.validation.api)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.room.testing)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
