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

package com.voxmachinaaudio.player

import android.app.Application
import android.util.Log
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import androidx.datastore.preferences.core.edit
import com.voxmachinaaudio.player.data.playlistDataStore
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application subclass that captures uncaught exceptions to a file and
 * sets the global Coil default to `allowHardware(false)` via [SingletonImageLoader.Factory].
 * The crash log survives process death and can be read on next launch.
 *
 * Crash log locations:
 * - Internal: /data/data/com.voxmachinaaudio.player/cache/crash_log.txt
 * - External: Android/data/com.voxmachinaaudio.player/files/crash_log.txt
 *   (browsable via file manager, no permissions required)
 *
 * Accessible via: Settings → Advanced Diagnostics → Export (appended to diagnostics),
 * file manager (external path), or adb.
 */
class VoxMachinaApplication : Application(), SingletonImageLoader.Factory {

    // Coil cache-key freshness: the one global Keyer registration point.
    // It narrows itself to `cacheDir/art/` internally (see its own class KDoc).
    //
    // The same builder also registers a shared [OkHttpNetworkFetcherFactory] backed by
    // also registers a shared [OkHttpNetworkFetcherFactory] backed by
    // [VoxNetworkModule.descriptionClient] (5 s timeout, redirect-following) so
    // network album art (DLNA `albumArtURI` over HTTP/HTTPS) resolves through
    // Coil. `artClient` is built off [VoxNetworkModule.descriptionClient] via
    // `newBuilder()`, so it INHERITS the canonical
    // [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
    // **network** interceptor (WL-10 discipline) —
    // network interceptors fire per redirect hop AFTER `RetryAndFollowUpInterceptor`
    // resolves redirects, so redirect-resolved targets are gated too. A refused
    // hop receives a synthetic 403. Local `content://` / `file://` URIs use
    // Coil's native fetchers and are unaffected; the ArtCacheFreshnessKeyer and
    // allowHardware(false) discipline from main are preserved unchanged.
    //
    // Plex CDN art limitation (declared doctrinal behaviour): Plex DLNA album art
    // often redirects from a tokenized LAN URL to a non-LAN CDN host. The
    // network-interceptor placement correctly refuses the CDN hop, so Plex art
    // thumbnails show the placeholder rather than exfiltrating a request off-LAN.
    //
    // No inline `ssrfGuard` network interceptor is registered here: it would be a
    // DUPLICATE of
    // [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
    // — [VoxNetworkModule.descriptionClient] (this client's ancestor) already
    // carries that canonical guard via [VoxNetworkModule.httpClient]'s own
    // `addNetworkInterceptor` registration, inherited through
    // A second guard would run the same
    // EgressPolicy admission query a second time, via the weaker
    // single-argument (URL-resolve, not connected-peer) overload. The canonical
    // guard is the ONLY egress check on this client; see
    // [VoxMachinaApplicationArtClientNoDuplicateEgressCheckSourceGrepTest] for the
    // source-structural pin against its return.
    //
    // The art-auth client wiring
    // — guarded `descriptionClient` ancestry + registry-backed
    // [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]
    // (`ServerEnrollmentFacade.resolveArtProvider`, fresh DAO read every call)
    // — is the SHARED
    // [VoxNetworkModule.buildArtAuthenticatedClient] factory, called identically
    // by the notification/MediaSession art fetch in `PlaybackService`. See that
    // factory's own KDoc, and NetworkArtAuthInterceptor's KDoc for the cache-key
    // analysis. With zero enrolled Subsonic servers the client is
    // byte-identical to an unauthenticated one.
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val artClient = VoxNetworkModule.buildArtAuthenticatedClient(context)
        return ImageLoader.Builder(context)
            .allowHardware(false)
            .components {
                add(com.voxmachinaaudio.player.data.ArtCacheFreshnessKeyer(File(context.cacheDir, "art")))
                add(OkHttpNetworkFetcherFactory(callFactory = { artClient }))
            }
            .build()
    }

    /**
     * Application-scoped Sovereign Network runtime module.
     *
     * Owns discovery + coordinator + stream-handle registry lifetimes. Constructed
     * eagerly in [onCreate] — **main process only**: construction sits below the
     * `currentProcessName != packageName` guard, so the `:tagworker` compute
     * process (a pure stateless worker) never starts discovery sockets. Because
     * this is a `lateinit` field that is never initialized outside the main
     * process, it MUST NOT be read from the `:tagworker` process at all: a read
     * there throws [UninitializedPropertyAccessException]. A safe-cast on the
     * Application (`as? VoxMachinaApplication`) does NOT protect against this — the cast
     * succeeds in every process, and the lateinit access still throws.
     *
     * Read by [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]
     * via `(application as? VoxMachinaApplication)?.networkModule`.
     */
    lateinit var networkModule: NetworkApplicationModule
        private set

    override fun onCreate() {
        super.onCreate()

        // Declaring
        // `android:process=":tagworker"` on TagWorkerService means Android
        // runs THIS Application.onCreate() a SECOND time, from scratch,
        // inside the worker process — Application is process-scoped, not
        // app-scoped, and every process spawned under this applicationId
        // gets its own Application instance and its own onCreate() call.
        // Everything below this guard (uncaught-exception handler install,
        // the Granted Tree reconciler) mutates shared, cross-process state:
        // the playlist DataStore, the MediaStore version-map DataStore, the
        // Coil singleton cache, and `cacheDir/art` on disk. Running it a
        // SECOND time concurrently from `:tagworker` races the main
        // process's own copy of the identical work — DataStore multi-
        // process corruption, and a TOCTOU on the recursive art-cache
        // delete. `:tagworker` is a pure stateless compute worker:
        // it needs none of this and lazily loads voxmachina_taglib.so on
        // its own first JNI call — nothing here is on its critical path.
        //
        // minSdk is 29 (>= API 28), so Application.getProcessName() is
        // unconditionally available on every device this app installs on —
        // no ActivityManager.getRunningAppProcesses()/proc-cmdline fallback
        // is needed. `packageName` is the main process's name by Android
        // convention (a worker process is always "$packageName:$suffix",
        // never equal to packageName itself).
        val currentProcessName = getProcessName()
        if (currentProcessName != packageName) {
            Log.i(
                "VoxMachinaApplication",
                "onCreate: skipping main-process-only startup (crash-log handler, " +
                    "Granted Tree reconciler) in non-main process $currentProcessName",
            )
            return
        }

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sb = StringBuilder()
                sb.append("=== CRASH at ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} ===\n")
                sb.append("Thread: ${thread.name}\n")
                sb.append("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
                sb.append("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n")
                sb.append("Device: ${android.os.Build.BRAND} ${android.os.Build.MODEL}\n\n")

                // Engine state snapshot — capped to avoid embedding large buffers
                try {
                    val stateFile = File(cacheDir, "engine_state.txt")
                    if (stateFile.exists()) {
                        sb.append("--- Engine State ---\n")
                        sb.append(stateFile.readText().take(2_000))
                        sb.append("\n--- End Engine State ---\n\n")
                    }
                } catch (_: Exception) {}

                sb.append(boundedTrace(throwable, maxFrames = 40, maxCauses = 5, maxSuppressed = 3))

                val crashText = sb.toString().take(20_000)

                // Overwrite — never read the old log into memory to prepend
                val crashFile = File(cacheDir, "crash_log.txt")
                crashFile.writeText(crashText)

                try {
                    val extDir = getExternalFilesDir(null)
                    if (extDir != null) {
                        File(extDir, "crash_log.txt").writeText(crashText)
                    }
                } catch (_: Exception) {}

                // Log only the first line — never the full body
                Log.e("VoxMachinaApplication", "Crash captured to ${crashFile.absolutePath}: " +
                        "${throwable.javaClass.name}: ${throwable.message?.take(200)}")
            } catch (_: Throwable) {}

            defaultHandler?.uncaughtException(thread, throwable)
        }

        // Construct the Application-scoped network
        // module AFTER the uncaught handler is installed, so any throw during
        // construction routes through the engine state dump. Main process only
        // (guard above).
        //
        // The module is CONSTRUCTED here
        // but not STARTED — discovery is session-scoped. The SSDP receive
        // loop and WiFi multicast lock are owned by NetworkBrowseSession and run
        // only while a UI consumer (Library Streaming sub-tab, or the
        // ContentDirectoryBrowse route) holds a browse session.
        // Construction opens no sockets in any environment, so MulticastSocket receive
        // loops stay out of JVM unit tests structurally.
        // Constructing
        // NetworkApplicationModule also installs EgressPolicy's a2 oracle
        // (single wiring home, see the module's own
        // `init` block KDoc). Main-process-only, same guard as above: the a2
        // check degrades to pure a1 (private-space-only) until this runs, so
        // ordering relative to any early network
        // call is not load-bearing — and this module IS the network entry
        // point, so it necessarily precedes any of the seven wall sites.
        networkModule = NetworkApplicationModule(applicationContext = this)

        // Kick off the first-critical-phase reconciler after
        // the uncaught-exception handler is installed.
        launchFirstCriticalPhase()

        // Charge a file whose decode ended the previous run. Main process
        // only (this call sits below the `currentProcessName != packageName` guard above; the recovery repeats it).
        com.voxmachinaaudio.player.data.loudness.scan.LoudnessAttemptRecovery.launch(this)

        // App-foreground resume-signal — it nudges the enrichment loops and, with
        // measurement enabled and no Backfill pass running, re-kicks the loudness
        // Backfill —
        // com.voxmachinaaudio.player.data.enrichment.EnrichmentForegroundResumeKick's
        // own class KDoc has the full account. Registered exactly
        // ONCE here, main-process-only (this call sits below the
        // `currentProcessName != packageName` guard above), against
        // ProcessLifecycleOwner's app-wide lifecycle — fires on every
        // foreground transition of the whole application, not per-`Activity`.
        com.voxmachinaaudio.player.data.enrichment.EnrichmentForegroundResumeKick.install(this)
    }

    /**
     * First-critical-phase reconciler — runs on the [FirstCriticalPhase] scope.
     *
     * Reads the `needsGrantedTreeReconcile` sentinel. When set:
     *  - **Sub-phase 2a (must-precede-sync):** clears the MediaStore version map and
     *    wipes the playlist DataStore, then signals
     *    [FirstCriticalPhase.complete] so [LibrarySyncManager.sync] may proceed.
     *  - **Sub-phase 2b (can-overlap with sync):** evicts the Coil memory + disk
     *    cache and recursively deletes the `cacheDir/art` artdir, all inside
     *    `withTimeout(30s) + runInterruptible(Dispatchers.IO)`.
     *
     * Retry counter is incremented at the TOP of the branch (before any work) and
     * reset to 0 on success just before the sentinel is flipped off. At attempt ≥ 3
     * the reconciler hard gives up: flips the sentinel off, resets the counter, and
     * schedules a deferred artdir wipe via the `giveupArtdirPending` flag.
     *
     * When the sentinel is clear, the deferred completes immediately with `Unit`.
     */
    private fun launchFirstCriticalPhase() {
        val appCtx = applicationContext
        val upgradeStateStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(appCtx)
        val runtimeStore = com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore(appCtx)

        com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.scope.launch {
            suspend fun handleReconcilerFailure(e: Throwable) {
                if (!com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.complete.isCompleted) {
                    com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.complete.completeExceptionally(e)
                }
                try {
                    val attempt = upgradeStateStore.reconcileRetryCount()
                    if (attempt >= 3) {
                        android.util.Log.e("VoxMachinaApplication", "reconcile_giveup", e)
                        upgradeStateStore.setNeedsGrantedTreeReconcile(false)
                        upgradeStateStore.setReconcileRetryCount(0)
                        upgradeStateStore.setGiveupArtdirPending(true)
                    }
                } catch (e2: Throwable) {
                    android.util.Log.w("VoxMachinaApplication", "reconcile_giveup_bookkeeping_failed", e2)
                }
            }

            try {
                val needsReconcile = upgradeStateStore.needsGrantedTreeReconcile()
                if (needsReconcile) {
                    val attempt = (upgradeStateStore.reconcileRetryCount() + 1).coerceAtMost(Int.MAX_VALUE - 1)
                    upgradeStateStore.setReconcileRetryCount(attempt)

                    runtimeStore.clearLastSeenMediaStoreVersionMap()
                    appCtx.playlistDataStore.edit { it.clear() }
                    com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.complete.complete(Unit)

                    kotlinx.coroutines.withTimeout(30_000L) {
                        kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                            val imageLoader = coil3.SingletonImageLoader.get(appCtx)
                            imageLoader.memoryCache?.clear()
                            imageLoader.diskCache?.clear()
                            java.io.File(appCtx.cacheDir, "art").deleteRecursively()
                        }
                    }

                    upgradeStateStore.setReconcileRetryCount(0)
                    upgradeStateStore.setNeedsGrantedTreeReconcile(false)

                    if (upgradeStateStore.giveupArtdirPending()) {
                        launch(kotlinx.coroutines.Dispatchers.IO) {
                            kotlinx.coroutines.delay(10_000L)
                            try {
                                java.io.File(appCtx.cacheDir, "art").deleteRecursively()
                                upgradeStateStore.setGiveupArtdirPending(false)
                            } catch (_: Throwable) {}
                        }
                    }
                } else {
                    com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.complete.complete(Unit)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                handleReconcilerFailure(e)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                handleReconcilerFailure(e)
            }
        }
    }

}
