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

package com.voxmachinaaudio.player.widget

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.widget.RemoteViews
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.heretical.diagnostics.hereticalRouteLabel
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.diagnostics.witnessesNativeDsd
import com.voxmachinaaudio.player.service.MediaSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lesser Witness widget controller.
 *
 * Hosted inside [com.voxmachinaaudio.player.service.PlaybackService].
 * Constructed AFTER [MediaSessionManager.initialize()] completes.
 * Observes engine flows and MediaController.Callback; pushes widget updates via
 * [android.appwidget.AppWidgetManager.updateAppWidget] using RemoteViews built by
 * [LesserWitnessRemoteViewsBuilder].
 *
 * Threading model:
 * - serviceScope collect coroutines handle all engine flows + bookmark mirror.
 * - MediaController.Callback pinned to main looper via Handler — keeps flickerJob /
 *   previousTrackId / shadow field mutations effectively single-threaded with service main.
 * - @Volatile on lastShuffleMode / lastRepeatMode provides cross-thread visibility
 *   from PlaybackService.onStartCommand (main thread reads).
 *
 * BP Phase-5 flicker: active iff session && fidelity == BIT_PERFECT.
 * Cancelled on three explicit conditions:
 *   1. Track change (previousTrackId != newId).
 *   2. Fidelity leaves BIT_PERFECT.
 *   3. Session inactive.
 *
 * LocalVoxDimensions is unreachable from the RemoteViews surface (registry.S1/S2): the widget
 * is not a Compose composition; CompositionLocal-based theme tokens cannot be consumed across
 * the RemoteViews boundary.
 */
/** Tuple key for diagnostics deduplication — fidelity + track + shuffle + repeat. */
private data class DiagnosticsKey(
    val fidelity: RenderFidelity?,
    val trackId: Long?,
    val shuffleMode: ShuffleMode?,
    val repeatMode: RepeatMode?,
)

internal class LesserWitnessController(
    private val context: Context,
    private val engine: PlaybackEngine,
    private val mediaSessionManager: MediaSessionManager,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
) {

    companion object {
        private const val TAG = "LesserWitness"

        /** onInitialize retry: bounded attempts at INIT_RETRY_DELAY_MS each. */
        private const val MAX_INIT_RETRIES = 5
        private const val INIT_RETRY_DELAY_MS = 100L

        /**
         * Debounce window for coalescing burst updates. On track change, diagnostics +
         * MediaController callback + persistAlbumArt fire 3 separate triggerFullUpdate
         * calls within ~50ms — each pushes a fresh RemoteViews to the launcher which
         * re-renders, producing visible flicker (album art swap mid-transition). 100ms
         * window collapses the burst to one update with the final state.
         */
        private const val UPDATE_DEBOUNCE_MS = 100L

        /**
         * Debounce window for sessionActive=false transitions. The PCM→DSD render-pipeline
         * swap (and similar render-path transitions) cause engine.sessionActive to bounce
         * false→true within a few hundred ms. Without this hold, the widget renders empty
         * state during the bounce. 600ms covers typical DSD spin-up; real session ends
         * pay this much delay before the widget shows empty state — acceptable trade.
         */
        private const val SESSION_INACTIVE_DEBOUNCE_MS = 600L

        /**
         * Fidelity-null debounce window.
         *
         * After EngineDiagnosticsPublisher.clearSourceRenderForTransition() fires at
         * track-transition entry, fidelity goes BIT_PERFECT → null → new-value within
         * tens-to-low-hundreds of ms. For BP→BP transitions (the common
         * skip-between-lossless-tracks case) the bare-cancel at the
         * onDiagnosticsChanged code path would interrupt + restart the BP flicker
         * animation on every skip. The debounce defers the cancel by this window;
         * if BP returns first, the deferred cancel is killed and the flicker
         * never visibly interrupts. Genuine fidelity drops (BP→IMPURE) still
         * cancel immediately via the non-null fall-through branch. 200ms covers
         * the typical drain-swap and cold-start fidelity republish window;
         * genuine session-end null held past 200ms still cancels.
         *
         * Mirrors the SESSION_INACTIVE_DEBOUNCE_MS / pendingInactiveJob precedent
         * in the same file.
         */
        private const val FIDELITY_NULL_DEBOUNCE_MS = 200L

        /** Album art cache file name — overwritten on each track change. Lives in context.cacheDir. */
        private const val ART_CACHE_FILE = "widget_art.png"

        /**
         * Blurred background bitmap cache file names — one per bucket.
         *
         * Each bucket has a distinct aspect ratio (STRIP 270×56, SLAB 270×130,
         * TALL 270×220). The bg bitmap is baked per-bucket with the correct aspect so it
         * can be displayed fitXY (1:1 mapping to widget rect) with baked rounded corners that
         * land exactly on the widget edges. A single square bg bitmap displayed centerCrop
         * would NOT reproduce the rounded corners at the widget boundary on pre-31 devices.
         *
         * Written by [persistAlbumArt] BEFORE [downscaleForWidget] recycles the source.
         * Read by [LesserWitnessRemoteViewsBuilder.readState] via per-bucket PREF_KEY_BG_ART_PATH_* keys.
         */
        private const val BG_ART_CACHE_FILE_STRIP = "widget_art_bg_strip.png"
        private const val BG_ART_CACHE_FILE_SLAB  = "widget_art_bg_slab.png"
        private const val BG_ART_CACHE_FILE_TALL  = "widget_art_bg_tall.png"

        /**
         * Rounded-corner substrate background cache file names — one per bucket.
         *
         * Baked ONCE from the etched-cogitator substrate drawable, corner-masked with the same
         * ring-fraction elliptical geometry as the art bg (WidgetBlurHelper.RING_* constants),
         * and cached here. Written by [ensureSubstrateBgs] on first init; only re-baked if the
         * file is missing (e.g. cache eviction). This ensures the bg ImageView always shows
         * rounded transparent corners even when no album art is present — the empty/idle state
         * is governed by these files rather than the sharp XML android:src.
         */
        private const val SUBSTRATE_BG_CACHE_FILE_STRIP = "widget_substrate_bg_strip.png"
        private const val SUBSTRATE_BG_CACHE_FILE_SLAB  = "widget_substrate_bg_slab.png"
        private const val SUBSTRATE_BG_CACHE_FILE_TALL  = "widget_substrate_bg_tall.png"

        /**
         * Companion instance for PlaybackService.onStartCommand toggle handlers.
         * Written in onInitialize(); cleared in onDestroy().
         */
        @Volatile
        internal var instance: LesserWitnessController? = null

        /**
         * Pure predicate: returns true when the bg bitmap cache should be invalidated.
         *
         * Extracted from [LesserWitnessController.invalidateBgCacheIfVersionMismatch] so the
         * decision logic is testable on a plain JVM (no Context, no SharedPreferences, no coroutines).
         *
         * @param storedVersion  The version last written to prefs (0 when key is absent).
         * @param currentVersion The compiled-in [WidgetBlurHelper.BAKE_VERSION].
         * @return true iff the stored version does not match the current version.
         */
        internal fun shouldInvalidateBgCache(storedVersion: Int, currentVersion: Int): Boolean =
            storedVersion != currentVersion
    }


    /** Shadow of current shuffle mode. Updated from diagnostics collect. @Volatile for cross-thread read. */
    @Volatile
    internal var lastShuffleMode: ShuffleMode = ShuffleMode.OFF

    /** Shadow of current repeat mode. Updated from diagnostics collect. @Volatile for cross-thread read. */
    @Volatile
    internal var lastRepeatMode: RepeatMode = RepeatMode.OFF


    /** Previous track ID for change detection. */
    @Volatile
    private var previousTrackId: Long? = null

    /** Current BP Phase-5 flicker Job. Cancelled via cancelAndJoin() on three conditions.
     *  @Volatile for defensive cross-coroutine visibility — future-safety hardening;
     *  works in practice on the current single-dispatcher Main scope. */
    @Volatile
    private var flickerJob: Job? = null

    /** Initialization completion flag — guards against double-init from the retry path. */
    @Volatile
    private var initialized: Boolean = false

    /**
     * Pending coalesced update job. Triggered updates within UPDATE_DEBOUNCE_MS are
     * collapsed into a single AppWidgetManager push to prevent the multi-update flash
     * (album art swap visible on track change) caused by burst writes from diagnostics
     * + MediaController callback + persistAlbumArt arriving in quick succession.
     */
    @Volatile
    private var pendingUpdateJob: Job? = null

    /**
     * Liveness debounce — sole owner of [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE]
     * writes and the debounce job that guards against PCM→DSD / heretical-track-advance blips.
     * Extracted into [LesserWitnessLivenessDebounce] for testability (controller constructor
     * requires Android Context + PlaybackEngine which block JVM unit tests).
     */
    private val livenessDebounce = LesserWitnessLivenessDebounce(
        prefs = prefs,
        scope = scope,
        debounceMs = SESSION_INACTIVE_DEBOUNCE_MS,
        onCancelFlicker = { reason -> cancelFlicker(reason) },
        onTriggerUpdate = { triggerFullUpdate() },
    )

    /**
     * Heretical queue-mode reconciler — extracted for testability.
     * Delegates from [reconcileQueueModes] to keep the field-write logic on a pure JVM seam.
     */
    private val queueModeReconciler = LesserWitnessQueueModeReconciler(
        prefs = prefs,
        onShadowUpdate = { shuffle, repeat ->
            lastShuffleMode = shuffle
            lastRepeatMode = repeat
        },
        onTriggerUpdate = { triggerFullUpdate() },
    )

    /**
     * Pending fidelity-null cancel job. Source + render are nulled at track-transition entry, causing
     * fidelity to briefly go BIT_PERFECT → null → new-value within tens-to-low-
     * hundreds of ms. Without this debounce, BP→BP skips visibly interrupt the
     * BP flicker animation. Holding the cancel for FIDELITY_NULL_DEBOUNCE_MS
     * absorbs the transition gap; a real fidelity drop (BP→IMPURE) still
     * cancels immediately via the non-null fall-through branch. Mirrors
     * pendingInactiveJob above.
     */
    @Volatile
    private var pendingFidelityCancelJob: Job? = null

    /**
     * Mutex serializing concurrent writes to the [ART_CACHE_FILE] cache file. Rapid track changes can fire [persistAlbumArt] twice
     * before the first IO write completes; without serialization the second [FileOutputStream]
     * truncates the in-progress write and produces a corrupt PNG that decodes to null,
     * triggering the splash_logo_black fallback for one render cycle until the next write.
     * Mutex holds across the full bitmap encode + pref write so each track-change is
     * an atomic visible-art transition.
     */
    private val artWriteMutex = Mutex()

    /** Framework MediaController. Registered in onInitialize, unregistered in onDestroy. */
    private var mediaController: MediaController? = null

    /** Cached fidelity — used for flicker continuation guard. */
    @Volatile
    private var currentFidelity: RenderFidelity? = null

    /** Cached session-active state — used for flicker continuation guard. */
    @Volatile
    private var currentSessionActive: Boolean = false


    private val metadataCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            Log.d(TAG, "MediaController: onMetadataChanged")
            // Write metadata to prefs so LesserWitnessRemoteViewsBuilder.build reads it on next update.
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            prefs.edit()
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_TITLE, title)
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ARTIST, artist)
                .apply()

            // Extract album art bitmap and persist to cache file off the main thread.
            //
            // NB: no triggerFullUpdate() here. persistAlbumArt() fires its own triggerFullUpdate()
            // AFTER the IO write completes, ensuring title/artist and album art update atomically
            // from the widget's read-side perspective. This eliminates the two-frame stale-art flash
            // on track change.
            val artBitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            persistAlbumArt(artBitmap)
        }

        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
            Log.d(TAG, "MediaController: onPlaybackStateChanged")
            val paused = state == null ||
                state.state == android.media.session.PlaybackState.STATE_PAUSED ||
                state.state == android.media.session.PlaybackState.STATE_STOPPED ||
                state.state == android.media.session.PlaybackState.STATE_NONE
            prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_PAUSED, paused).apply()
            triggerFullUpdate()
        }
    }


    /**
     * Initialize: construct MediaController, subscribe to engine flows, push initial state.
     * Must be called AFTER MediaSessionManager.initialize() completes.
     *
     * The token.token cast: MediaSessionCompat.Token.fromToken() wraps the framework token;
     * .token returns the original framework MediaSession.Token. This is a checked downcast
     * — kotlinc does not emit UNCHECKED_CAST for this pattern.
     */
    internal fun onInitialize() {
        Log.i(TAG, "onInitialize: entry")
        instance = this
        attemptInitialize(retriesLeft = MAX_INIT_RETRIES)
    }

    /**
     * Attempt full initialization. If `getSessionToken()` returns null (rare ordering race where
     * `MediaSessionManager.initialize()` returned but the framework token isn't observable yet),
     * schedule bounded retries with backoff on serviceScope.
     *
     * Retries are bounded; if all retries exhaust, the failure mode is logged but
     * the widget continues to render from last-known prefs (stale-state degradation).
     */
    private fun attemptInitialize(retriesLeft: Int) {
        if (initialized) {
            Log.d(TAG, "attemptInitialize: already initialized; skipping")
            return
        }
        val token = mediaSessionManager.getSessionToken()
        if (token == null) {
            if (retriesLeft <= 0) {
                Log.w(TAG, "attemptInitialize: getSessionToken() null after all retries — widget will run on stale prefs until service restart")
                return
            }
            Log.d(TAG, "attemptInitialize: token not yet available; retrying in ${INIT_RETRY_DELAY_MS}ms (left=$retriesLeft)")
            scope.launch {
                delay(INIT_RETRY_DELAY_MS)
                attemptInitialize(retriesLeft - 1)
            }
            return
        }

        val frameworkToken = token.token as android.media.session.MediaSession.Token

        // Pin MediaController.Callback delivery to main looper — same thread as serviceScope
        // (serviceScope uses Dispatchers.Main per PlaybackService.kt:303). Eliminates the
        // threading race.
        // Shared mutable fields (@Volatile) provide cross-thread visibility for any reads from
        // PlaybackService.onStartCommand (main thread).
        val handler = Handler(Looper.getMainLooper())

        val mc = MediaController(context, frameworkToken).apply {
            registerCallback(metadataCallback, handler)
        }
        mediaController = mc

        // Seed initial metadata from existing controller state.
        mc.metadata?.let { meta ->
            prefs.edit()
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_TITLE, meta.getString(MediaMetadata.METADATA_KEY_TITLE))
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ARTIST, meta.getString(MediaMetadata.METADATA_KEY_ARTIST))
                .apply()
            // Seed initial album art too.
            val seedArt = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            persistAlbumArt(seedArt)
        }

        // Bake rounded substrate bgs for empty/idle state (once; cached to disk). Must run before
        // triggerFullUpdate so the first render already has rounded substrate bitmaps available.
        // Dispatched on IO; pushInitialState fires triggerFullUpdate with a 100ms debounce, giving
        // the bake time to complete on typical hardware before the first render lands.
        //
        // Version-gate: if the stored bake version is stale (< BAKE_VERSION — e.g. after an
        // app update that changed corner geometry), all cached bg bitmaps are deleted before
        // ensureSubstrateBgs() runs. ensureSubstrateBgs is skip-if-exists, so the deletion is
        // what forces a fresh bake; without it the old-radius substrate files would persist
        // indefinitely on upgrade.
        scope.launch(Dispatchers.IO) {
            invalidateBgCacheIfVersionMismatch()
            ensureSubstrateBgs()
        }

        pushInitialState()

        // Subscribe after initial push — structural ordering guarantee, not dispatcher-dependent.
        scope.launch { engine.sessionActive.collect { onSessionActiveChanged(it) } }
        scope.launch { engine.sessionPaused.collect { onSessionPausedChanged(it) } }
        scope.launch {
            engine.playbackDiagnostics
                // The filter key carries shuffleMode/repeatMode so every toggle propagates: a key of
                // fidelity and trackId alone would drop shuffle/repeat changes, and the widget state would
                // diverge from the engine after a widget-originated toggle (the optimistic echo would never
                // be overwritten).
                .distinctUntilChangedBy {
                    DiagnosticsKey(
                        it.render?.fidelity,
                        it.queue?.currentTrack?.id,
                        it.queue?.shuffleMode,
                        it.queue?.repeatMode,
                    )
                }
                .conflate()
                .collect { onDiagnosticsChanged(it) }
        }
        startBookmarkMirror()
        initialized = true

        Log.i(TAG, "onInitialize: complete")
    }

    /**
     * Destroy: unregister callback, clear instance.
     * serviceScope cancellation cancels all subscriber coroutines + flickerJob.
     */
    internal fun onDestroy() {
        Log.i(TAG, "onDestroy: entry")
        mediaController?.unregisterCallback(metadataCallback)
        mediaController = null
        instance = null
        Log.i(TAG, "onDestroy: complete")
    }


    /**
     * Called when [com.voxmachinaaudio.player.engine.PlaybackEngine.sessionActive] changes.
     *
     * Flicker-only: updates [currentSessionActive] for the BP-flicker guard and
     * starts/continues the flicker animation. Liveness pref ownership lies with
     * [onLivenessChanged], the sole writer of [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE].
     * Called from `engine.sessionActive.collect { onSessionActiveChanged(it) }` at ~393;
     * suspend modifier retained to avoid signature churn on the collect site.
     */
    private suspend fun onSessionActiveChanged(active: Boolean) {
        currentSessionActive = active
        Log.d(TAG, "sessionActive -> $active (flicker-only; liveness owned by onLivenessChanged)")
    }

    /**
     * Sole owner of [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE] and the
     * [pendingInactiveJob] debounce.
     *
     * Called from [com.voxmachinaaudio.player.service.PlaybackService.syncMediaSessionAndNotification]
     * at the both-roads merge seam. The predicate (`engine.sessionActive.value || hereticalActive`)
     * crosses the hermetic boundary as a bare Boolean — mechanism stays segregated, truth crosses.
     *
     * Live=true: cancels any pending inactive job (the PCM→DSD / track-advance recovery path —
     * this cancel is why ownership lives here, not at individual road writers) and immediately
     * writes true + triggers a full update.
     *
     * Live=false: debounces the write by [SESSION_INACTIVE_DEBOUNCE_MS] so brief pipeline
     * transitions (PCM→DSD swap, heretical track advance) don't produce a visible empty-state
     * flicker. A live=true arriving before the delay elapses cancels the job, and the false
     * write never lands.
     */
    internal fun onLivenessChanged(live: Boolean) {
        Log.d(TAG, "onLivenessChanged -> $live")
        livenessDebounce.onLivenessChanged(live)
    }

    private fun onSessionPausedChanged(paused: Boolean) {
        Log.d(TAG, "sessionPaused -> $paused")
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_PAUSED, paused).apply()
        triggerFullUpdate()
    }

    private suspend fun onDiagnosticsChanged(diag: PlaybackDiagnostics) {
        val newFidelity = diag.render?.fidelity
        val newTrackId = diag.queue?.currentTrack?.id
        val queue = diag.queue

        // Update shadow fields for toggle handlers.
        if (queue != null) {
            lastShuffleMode = queue.shuffleMode
            lastRepeatMode = queue.repeatMode
            prefs.edit()
                .putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, queue.shuffleMode.ordinal)
                .putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, queue.repeatMode.ordinal)
                .apply()
        }

        // Write title/artist DIRECTLY from engine diagnostics as a track-change fallback path.
        // The MediaController.Callback.onMetadataChanged path is the canonical source for display
        // metadata, but the callback may be slow or missed depending on session refresh timing.
        // Engine diagnostics are the upstream source of truth and always arrive on track change.
        // Writing them here refreshes the widget immediately on track flip even if the
        // MediaController callback is delayed or never fires.
        // OneFilePlaybackRequest.displayName is the title, .artist is the artist.
        val currentTrack = queue?.currentTrack
        if (currentTrack != null) {
            prefs.edit()
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_TITLE, currentTrack.displayName)
                .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ARTIST, currentTrack.artist)
                .apply()
        }

        // Update fidelity ordinal in prefs for widget composition.
        if (newFidelity != null) {
            prefs.edit().putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_FIDELITY_ORDINAL, newFidelity.ordinal).apply()
        } else {
            prefs.edit().putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_FIDELITY_ORDINAL, -1).apply()
        }

        // Engine (non-heretical) path — clear the heretical badge so the widget shows the
        // standard fidelity badge instead. Written unconditionally on every diagnostics update
        // to ensure a policy-flip from HERETICAL → USB clears stale heretical prefs.
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, false).apply()

        val prevId = previousTrackId

        // Condition 1: track change — cancel flicker.
        if (prevId != null && newTrackId != null && prevId != newTrackId) {
            cancelFlicker("track change: $prevId -> $newTrackId")
        }
        // Condition 2: fidelity leaves BIT_PERFECT — cancel flicker.
        // Split into transient-null (deferred via FIDELITY_NULL_DEBOUNCE_MS) vs real-fidelity-drop
        // (immediate). The clear-on-transition makes BP→null→BP a common skip-cadence path; the
        // deferred branch lets BP return within the debounce window without ever cancelling the
        // flicker. Mirrors the pendingInactiveJob precedent above.
        if (currentFidelity == RenderFidelity.BIT_PERFECT && newFidelity == null) {
            pendingFidelityCancelJob?.cancel()
            pendingFidelityCancelJob = scope.launch {
                delay(FIDELITY_NULL_DEBOUNCE_MS)
                cancelFlicker("fidelity null held past debounce")
            }
        } else if (currentFidelity == RenderFidelity.BIT_PERFECT && newFidelity != RenderFidelity.BIT_PERFECT) {
            cancelFlicker("fidelity left BIT_PERFECT: now $newFidelity")
        }

        // If fidelity returns to BIT_PERFECT (typically when the new track's RenderTruth publishes
        // after the transition clear), kill any pending deferred cancel — the flicker animation
        // continues uninterrupted.
        if (newFidelity == RenderFidelity.BIT_PERFECT) {
            pendingFidelityCancelJob?.cancel()
            pendingFidelityCancelJob = null
        }

        if (newTrackId != null) previousTrackId = newTrackId
        currentFidelity = newFidelity

        Log.i(TAG, "diagnostics update — trackId=$newTrackId fidelity=$newFidelity")
        triggerFullUpdate()

        // Start flicker if conditions met.
        if (currentSessionActive && newFidelity == RenderFidelity.BIT_PERFECT) {
            startOrContinueFlicker()
        }
    }

    /**
     * Heretical pipeline diagnostics update — called by [PlaybackService] when
     * [com.voxmachinaaudio.player.service.PlaybackService.pipelineDiagnosticsFlow] emits
     * a [HereticalDiagnostics] value (i.e. when either wayward-family policy is active —
     * [com.voxmachinaaudio.player.common.FidelityPolicy.HERETICAL] or
     * [com.voxmachinaaudio.player.common.FidelityPolicy.PENITENT]).
     *
     * Writes:
     * - [LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL] = true — tells the builder to
     *   render the heretical badge variant instead of the standard fidelity badge.
     * - [LesserWitnessRemoteViewsBuilder.PREF_KEY_HERETICAL_ROUTE] — human-readable route label
     *   shown alongside "HERETICAL ·" in the widget badge. Follows the same display logic as the
     *   NowPlaying heretical badge: codec name when witnessed, profile display name otherwise;
     *   "USB (SHARED)" for non-BT routes.
     *
     * Cancels any active BP flicker job (the heretical path is never bit-perfect; letting the
     * flicker continue after a mid-session policy flip would be a stale-state lie).
     */
    internal suspend fun onHereticalDiagnosticsChanged(diag: HereticalDiagnostics) {
        val snap = diag.snapshot

        // Derive posture state token and route/modifier suffix from live posture.
        // RESIGNED / absent → legacy HERETICAL badge with route label.
        // GRANTED → PENITENT · GRANTED badge with transformation modifier.
        // DENIED / RECONNECTING → PENITENT · DENIED badge (no suffix needed).
        val posture = snap.posture
        val penitentPostureState: String
        val routeOrModifier: String
        when (posture) {
            is HereticalPosture.PenitentGranted -> {
                penitentPostureState = "GRANTED"
                // hereticalRoute carries the modifier word for the GRANTED badge.
                routeOrModifier = when (posture.transformation) {
                    is Transformation.DspProcessing          -> "DSP"
                    is Transformation.Resample               -> "RESAMPLE"
                    is Transformation.Repack.WidenAtDecode   -> "REPACK"
                    is Transformation.Repack.NarrowAtSink    -> "REPACK"
                    is Transformation.ResampleAndRepack      -> "RESAMPLE"
                    is Transformation.DsdDecimateAndResample -> "RESAMPLE"
                    null                                     -> ""
                }
            }
            is HereticalPosture.PenitentNative -> {
                // SHARED-native tier — NATIVE badge with the same modifier word.
                // Defensive guard: NATIVE is lawful only for rate-native transforms (null,
                // DspProcessing, WidenAtDecode). Rate-changing transforms are structurally unreachable
                // but the guard must be in place. nativeIsClean=false drops "NATIVE" from
                // the widget badge (builder checks PREF_KEY_NATIVE_IS_CLEAN).
                // posture-state is always NATIVE here; nativeIsClean governs whether the badge
                // shows "NATIVE" — do not collapse the two: removing the builder guard while
                // leaving this unconditional set would restore the lie for rate-changing transforms.
                penitentPostureState = "NATIVE"
                routeOrModifier = when (posture.transformation) {
                    is Transformation.DspProcessing          -> "DSP"
                    is Transformation.Repack.WidenAtDecode   -> "REPACK"
                    // Defensive: rate-changing transforms. Structurally unreachable.
                    is Transformation.Resample               -> "RESAMPLE"
                    is Transformation.Repack.NarrowAtSink    -> "REPACK"
                    is Transformation.ResampleAndRepack      -> "RESAMPLE"
                    is Transformation.DsdDecimateAndResample -> "RESAMPLE"
                    null                                     -> ""
                }
            }
            is HereticalPosture.PenitentDenied -> {
                penitentPostureState = "DENIED"
                routeOrModifier = ""
            }
            is HereticalPosture.Reconnecting -> {
                penitentPostureState = "RECONNECTING"
                routeOrModifier = ""
            }
            is HereticalPosture.Resigned,
            is HereticalPosture.Selecting,
            is HereticalPosture.Closed -> {
                penitentPostureState = "RESIGNED"
                // Driven by outputRoute (witnessed) rather than legacy BtProfile-derived isBt.
                // Canonical hereticalRouteLabel — the media notification renders
                // the SAME label, so the badge and the notification can never disagree about the route.
                // When isNativeDsd, prefix route with
                // "NATIVE DSD · " so the RESIGNED widget badge reads "HERETICAL · NATIVE DSD · <route>"
                // mirroring the in-app badge. No new pref key needed — the builder composes
                // "HERETICAL · ${hereticalRoute}" for the RESIGNED state, so embedding the qualifier
                // in the route value is the minimal and structurally correct approach.
                val baseRoute = hereticalRouteLabel(snap.outputRoute)
                routeOrModifier = if (snap.witnessesNativeDsd) "NATIVE DSD · $baseRoute" else baseRoute
            }
        }

        // Defensive guard: nativeIsClean=true when the NATIVE badge lawfully claims
        // "Native" (rate-native transformation). False for rate-changing/depth-narrowing transforms
        // on a native posture — those are structurally unreachable but the guard
        // prevents the NATIVE lie if the invariant is ever violated.
        //
        // nativeIsClean: NATIVE is lawful only for rate-native transforms; rate-changing transforms
        // drop it. (A float passthrough has
        // transformation==null and falls to the `else -> true` rate-native arm.)
        val nativeIsClean: Boolean = when (posture) {
            is HereticalPosture.PenitentNative -> when (posture.transformation) {
                is Transformation.Resample,
                is Transformation.Repack.NarrowAtSink,
                is Transformation.ResampleAndRepack,
                is Transformation.DsdDecimateAndResample -> false // rate-changing — not native
                else -> true // null, DspProcessing, WidenAtDecode — rate native
            }
            else -> true // not a NATIVE posture — flag irrelevant; default true
        }

        prefs.edit()
            .putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, true)
            .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_HERETICAL_ROUTE, routeOrModifier)
            .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_PENITENT_POSTURE_STATE, penitentPostureState)
            .putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_NATIVE_IS_CLEAN, nativeIsClean)
            .apply()

        // The wayward-family path (HERETICAL / PENITENT) is never bit-perfect — cancel any
        // stale flicker animation that may be active from a prior BP session that was live
        // when the user flipped policy.
        cancelFlicker("heretical diagnostics update — wayward-family policy active, not BIT_PERFECT")

        Log.i(TAG, "heretical diagnostics update — posture=$penitentPostureState routeOrModifier=$routeOrModifier device=${snap.deviceProductName}")
        triggerFullUpdate()
    }


    private fun startOrContinueFlicker() {
        if (flickerJob?.isActive == true) return
        flickerJob = scope.launch {
            while (true) {
                delay(3000L)
                if (!currentSessionActive || currentFidelity != RenderFidelity.BIT_PERFECT) break
                // Flash off.
                prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_FLICKER_VISIBLE, false).apply()
                triggerFullUpdate()
                delay(70L)
                if (!currentSessionActive || currentFidelity != RenderFidelity.BIT_PERFECT) {
                    // Restore before breaking.
                    prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_FLICKER_VISIBLE, true).apply()
                    triggerFullUpdate()
                    break
                }
                // Flash on.
                prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_FLICKER_VISIBLE, true).apply()
                triggerFullUpdate()
            }
        }
    }

    private suspend fun cancelFlicker(reason: String) {
        val job = flickerJob ?: return
        if (!job.isActive) return
        try {
            job.cancelAndJoin()
            Log.d(TAG, "flickerJob cancelled: $reason")
        } catch (e: Exception) {
            Log.w(TAG, "flickerJob cancelAndJoin error: $reason", e)
        }
        flickerJob = null
        // Restore flicker-visible to true after cancel.
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_FLICKER_VISIBLE, true).apply()
    }


    /**
     * Single service-edge collector observing existing engine flows.
     * Zero engine modification — reads hasRecoveryBookmark synchronously at observation point.
     * Charter §I.6 service-edge discipline preserved.
     */
    private fun startBookmarkMirror() {
        scope.launch {
            merge(
                engine.sessionActive.map { Unit },
                engine.playbackDiagnostics.map { Unit },
            ).collect {
                val present = engine.hasRecoveryBookmark
                val prev = prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_HAS_BOOKMARK, false)
                if (present != prev) {
                    try {
                        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_HAS_BOOKMARK, present).apply()
                        Log.d(TAG, "Bookmark mirror: $prev -> $present")
                        // Bookmark transition → rebuild play-button PendingIntent via full update.
                        triggerFullUpdate()
                    } catch (e: Exception) {
                        Log.e(TAG, "Bookmark mirror: pref write failed", e)
                    }
                }
            }
        }
    }


    private fun pushInitialState() {
        // Liveness cold-start (PREF_KEY_SESSION_ACTIVE) is owned by the merge collector's first
        // emission in PlaybackService.syncMediaSessionAndNotification → onLivenessChanged, NOT here.
        // On a cold start the null→false isPlaying transition makes playStateChanged=true, so
        // syncMediaSessionAndNotification → onLivenessChanged fires before the first widget render
        // and seeds the pref authoritatively for both roads. Do not write PREF_KEY_SESSION_ACTIVE
        // here to avoid a redundant idle-pref write that races the merge collector's first emission.
        if (engine.sessionActive.value) {
            Log.d(TAG, "pushInitialState: covenant session active — full update")
        } else {
            val aphorism = LesserWitnessAphorismPool.pick(prefs)
            prefs.edit().putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_CURRENT_APHORISM, aphorism).apply()
            Log.d(TAG, "pushInitialState: session inactive — empty state, aphorism picked")
        }
        triggerFullUpdate()
    }

    /**
     * Narrow heretical queue-mode reconciliation.
     *
     * Called by [com.voxmachinaaudio.player.service.PlaybackService] from the heretical
     * branch of [PlaybackService.requestSetShuffleMode] and [PlaybackService.requestSetRepeatMode]
     * after the [com.voxmachinaaudio.player.engine.queue.QueueManager] mutation, with
     * values read from the live post-mutation snapshot.
     *
     * Writes ONLY [LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL] and
     * [LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL], and updates the
     * [lastShuffleMode]/[lastRepeatMode] shadow fields. Nothing else — critically, it does NOT
     * touch [LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL], title, or artist, which
     * are exclusively owned by [onHereticalDiagnosticsChanged].
     *
     * On the covenant/USB road, reconciliation reaches the widget via the normal coordinator →
     * [PlaybackDiagnostics] → [onDiagnosticsChanged] path (the shuffle/repeat write block in
     * [onDiagnosticsChanged]), which already writes both ordinals. This method covers the
     * heretical gap where that path is bypassed. That path cannot be reused for the heretical
     * road because [onDiagnosticsChanged] unconditionally writes [LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL] = false
     * and overwrites title/artist — routing heretical reconciliation through it would flip the
     * heretical badge to a fidelity badge and race the canonical [onHereticalDiagnosticsChanged]
     * writer. This narrow reconciler exists precisely to avoid that clobber.
     *
     * Reconcile without disturbing [PREF_KEY_IS_HERETICAL] / title / artist.
     * Post-tap reconciliation overwrites the [WidgetActionReceiver] optimistic echo
     * within one [triggerFullUpdate] cycle.
     */
    internal fun reconcileQueueModes(shuffle: ShuffleMode, repeat: RepeatMode) {
        queueModeReconciler.reconcile(shuffle, repeat)
    }

    /**
     * Push a RemoteViews update to every active widget instance.
     *
     * Responsive path:
     * - API 31+: builds a [RemoteViews] from the [LesserWitnessRemoteViewsBuilder.buildSizeMap]
     *   result and pushes it to each widget id. The launcher selects the bucket (STRIP/SLAB/TALL)
     *   at render time based on the allocated size.
     * - Pre-31: reads each widget's options bundle to select the bucket, then pushes a single-bucket
     *   [RemoteViews]. Falls back to SLAB if options are unavailable.
     *   Also persists the selected bucket ordinal for the pre-31 optimistic echo.
     *
     * Dispatched on [Dispatchers.IO] to keep BitmapFactory.decodeFile off the main thread.
     */
    private fun triggerFullUpdate() {
        // Debounce: cancel any pending coalesced update and start a new one.
        pendingUpdateJob?.cancel()
        pendingUpdateJob = scope.launch(Dispatchers.IO) {
            try {
                delay(UPDATE_DEBOUNCE_MS)
                Log.i(TAG, "pushFullUpdate: trackId=$previousTrackId fidelity=$currentFidelity")
                val mgr = AppWidgetManager.getInstance(context)
                val component = ComponentName(context, LesserWitnessWidgetReceiver::class.java)
                val ids = mgr.getAppWidgetIds(component)
                if (ids.isEmpty()) return@launch
                @Suppress("NewApi")
                if (Build.VERSION.SDK_INT >= 31) {
                    // API 31+: size-map — launcher picks the correct bucket per allocation.
                    val sizeMap = LesserWitnessRemoteViewsBuilder.buildSizeMap(context, prefs)
                    val views = RemoteViews(sizeMap)
                    // Per-id isolation — a throw on one widget id (e.g. stale id no
                    // longer registered with the launcher) must not starve the remaining ids.
                    for (id in ids) {
                        try {
                            mgr.updateAppWidget(id, views)
                        } catch (e: Exception) {
                            Log.e(TAG, "pushFullUpdate[API31]: updateAppWidget id=$id failed", e)
                        }
                    }
                } else {
                    // Pre-31: select bucket per widget from its options; push individual views.
                    for (id in ids) {
                        // Per-id isolation — a throw on one widget id must not prevent
                        // the remaining ids from receiving their update.
                        try {
                            val options = mgr.getAppWidgetOptions(id)
                            val bucket = WidgetSizeBucket.selectFromOptions(options)
                            // Persist the last-known bucket PER WIDGET ID for the optimistic echo
                            // (two differently-sized widgets must not clobber
                            // each other's bucket with a shared key).
                            prefs.edit().putInt(WidgetSizeBucket.bucketPrefKey(id), bucket.ordinal).apply()
                            val views = LesserWitnessRemoteViewsBuilder.build(context, prefs, bucket)
                            mgr.updateAppWidget(id, views)
                        } catch (e: Exception) {
                            Log.e(TAG, "pushFullUpdate[pre-31]: updateAppWidget id=$id failed", e)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Coalesced into a later update — not an error.
            } catch (e: Exception) {
                Log.e(TAG, "pushFullUpdate failed", e)
            }
        }
    }

    /**
     * Persist album art bitmap to cache files + write their paths to prefs.
     *
     * Bakes the blurred background bitmap BEFORE [downscaleForWidget] recycles
     * the source. Order is:
     *   1. Prepare three per-bucket blurred bitmaps (STRIP/SLAB/TALL) from [bitmap].
     *      Each is cropped to its bucket's aspect ratio so fitXY display lands baked corners
     *      exactly on widget edges (rounded-corner baking per bucket).
     *   2. Downscale fg art via [downscaleForWidget] (this may recycle [bitmap]).
     *   3. Write fg art to [ART_CACHE_FILE] → write pref.
     *   4. Trigger full update (all paths now have fresh files).
     *
     * On null bitmap: clears all fg and bg cache files and prefs so the builder falls back to
     * the etched-cogitator substrate.
     *
     * Dispatched on [Dispatchers.IO]; serialized by [artWriteMutex].
     */
    private fun persistAlbumArt(bitmap: Bitmap?) {
        scope.launch(Dispatchers.IO) {
            artWriteMutex.withLock {
                try {
                    val cacheFile = java.io.File(context.cacheDir, ART_CACHE_FILE)
                    val bgStripFile = java.io.File(context.cacheDir, BG_ART_CACHE_FILE_STRIP)
                    val bgSlabFile  = java.io.File(context.cacheDir, BG_ART_CACHE_FILE_SLAB)
                    val bgTallFile  = java.io.File(context.cacheDir, BG_ART_CACHE_FILE_TALL)

                    if (bitmap == null) {
                        if (cacheFile.exists()) cacheFile.delete()
                        for (f in listOf(bgStripFile, bgSlabFile, bgTallFile)) {
                            if (f.exists()) f.delete()
                        }
                        // Ensure substrate bgs are present before pointing prefs at them.
                        // ensureSubstrateBgs is idempotent and fast if already cached.
                        ensureSubstrateBgs()
                        // Point the bg prefs at the rounded substrate bitmaps instead of removing
                        // them. The builder will load a corner-masked substrate bg rather than
                        // falling back to the unmasked android:src (sharp corners).
                        val subStrip = java.io.File(context.cacheDir, SUBSTRATE_BG_CACHE_FILE_STRIP)
                        val subSlab  = java.io.File(context.cacheDir, SUBSTRATE_BG_CACHE_FILE_SLAB)
                        val subTall  = java.io.File(context.cacheDir, SUBSTRATE_BG_CACHE_FILE_TALL)
                        val edit = prefs.edit()
                            .remove(LesserWitnessRemoteViewsBuilder.PREF_KEY_ALBUM_ART_PATH)
                        if (subStrip.exists()) edit.putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_STRIP, subStrip.absolutePath)
                        else edit.remove(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_STRIP)
                        if (subSlab.exists())  edit.putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_SLAB,  subSlab.absolutePath)
                        else edit.remove(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_SLAB)
                        if (subTall.exists())  edit.putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_TALL,  subTall.absolutePath)
                        else edit.remove(LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_TALL)
                        edit.apply()
                        Log.d(TAG, "persistAlbumArt: null bitmap — cleared fg, pointed bg prefs at substrate bitmaps")
                        triggerFullUpdate()
                        return@withLock
                    }

                    // Step 1: bake per-bucket blurred bitmaps from original bitmap BEFORE
                    // downscaleForWidget may recycle it.
                    // Each bucket is baked with its own aspect ratio so the fitXY display maps
                    // the baked rounded corners precisely to the widget boundary.
                    // Corner radius is derived internally from ring viewport fractions — no
                    // external cornerRadiusPx parameter required (see WidgetBlurHelper.RING_* constants).

                    // Bucket dimensions in dp (aspect ratios from WidgetSizeBucket size constants).
                    val buckets = listOf(
                        Triple(bgStripFile, LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_STRIP,
                               270 to 56),   // STRIP 270×56
                        Triple(bgSlabFile,  LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_SLAB,
                               270 to 130),  // SLAB  270×130
                        Triple(bgTallFile,  LesserWitnessRemoteViewsBuilder.PREF_KEY_BG_ART_PATH_TALL,
                               270 to 220),  // TALL  270×220
                    )

                    for ((file, prefKey, dims) in buckets) {
                        try {
                            val bgBitmap = WidgetBlurHelper.prepare(
                                source  = bitmap,
                                targetW = dims.first,
                                targetH = dims.second,
                            )
                            java.io.FileOutputStream(file).use { out ->
                                bgBitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                            }
                            bgBitmap.recycle()
                            prefs.edit().putString(prefKey, file.absolutePath).apply()
                            Log.d(TAG, "persistAlbumArt: bg baked ${dims.first}×${dims.second} -> ${file.absolutePath}")
                        } catch (e: Exception) {
                            Log.w(TAG, "persistAlbumArt: bg bake failed for ${file.name} — substrate fallback", e)
                            if (file.exists()) file.delete()
                            prefs.edit().remove(prefKey).apply()
                        }
                    }

                    // Step 2+3: downscale fg art (may recycle bitmap) and write to cache.
                    val scaled = downscaleForWidget(bitmap)
                    java.io.FileOutputStream(cacheFile).use { out ->
                        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    prefs.edit().putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ALBUM_ART_PATH, cacheFile.absolutePath).apply()
                    Log.d(TAG, "persistAlbumArt: fg wrote ${scaled.width}x${scaled.height} -> ${cacheFile.absolutePath}")

                    triggerFullUpdate()
                } catch (e: Exception) {
                    Log.e(TAG, "persistAlbumArt: write failed", e)
                    triggerFullUpdate()
                }
            }
        }
    }

    /**
     * Downscale a bitmap to ≤512×512 before serializing to the widget art cache file.
     * Protects against Binder transaction size limits when the launcher consumes the
     * bitmap via [android.widget.RemoteViews.setImageViewBitmap].
     * Recycles the source bitmap after scaling to free native memory.
     */
    internal fun downscaleForWidget(source: Bitmap): Bitmap {
        val maxDim = 512
        return if (source.width <= maxDim && source.height <= maxDim) {
            source
        } else {
            val scale = maxDim.toFloat() / maxOf(source.width, source.height)
            val w = (source.width * scale).toInt().coerceAtLeast(1)
            val h = (source.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(source, w, h, true)
            if (scaled !== source) source.recycle()
            scaled
        }
    }

    /**
     * Invalidate all cached widget background bitmaps when [WidgetBlurHelper.BAKE_VERSION] has
     * changed since the last bake.
     *
     * Reads [WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION] from prefs (default 0 when absent).
     * If it does not match [WidgetBlurHelper.BAKE_VERSION]:
     *   1. Deletes all six cached bg files — both art and substrate variants for all three buckets
     *      — plus the legacy single-file widget_art_bg.png if present.
     *   2. Writes the new version to prefs so subsequent runs fast-path.
     *
     * Must be called on [Dispatchers.IO]. After this returns the caller must call
     * [ensureSubstrateBgs] (which is skip-if-exists; the deletions above mean it will re-bake)
     * and then [triggerFullUpdate] to push fresh substrate bitmaps to idle/empty state.
     *
     * The version gate is also the initial-install path: prefs default = 0, which is always
     * < [WidgetBlurHelper.BAKE_VERSION], so on first run after this feature is introduced the
     * sweep runs once and clears any pre-versioning cache files.
     *
     * Pure decision extracted as [shouldInvalidateBgCache] for unit testability.
     */
    internal suspend fun invalidateBgCacheIfVersionMismatch() {
        val stored = prefs.getInt(WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION, 0)
        if (!shouldInvalidateBgCache(stored, WidgetBlurHelper.BAKE_VERSION)) return

        Log.i(TAG, "invalidateBgCacheIfVersionMismatch: version mismatch stored=$stored current=${WidgetBlurHelper.BAKE_VERSION} — purging cached bg bitmaps")

        val filesToDelete = listOf(
            // Per-bucket art bgs.
            BG_ART_CACHE_FILE_STRIP,
            BG_ART_CACHE_FILE_SLAB,
            BG_ART_CACHE_FILE_TALL,
            // Per-bucket substrate bgs.
            SUBSTRATE_BG_CACHE_FILE_STRIP,
            SUBSTRATE_BG_CACHE_FILE_SLAB,
            SUBSTRATE_BG_CACHE_FILE_TALL,
            // Legacy single-file art bg (pre-per-bucket era).
            "widget_art_bg.png",
        )

        for (name in filesToDelete) {
            val file = java.io.File(context.cacheDir, name)
            if (file.exists()) {
                val deleted = file.delete()
                Log.d(TAG, "invalidateBgCacheIfVersionMismatch: delete $name -> deleted=$deleted")
            }
        }

        prefs.edit().putInt(WidgetBlurHelper.PREF_KEY_BG_BAKE_VERSION, WidgetBlurHelper.BAKE_VERSION).apply()
        Log.i(TAG, "invalidateBgCacheIfVersionMismatch: version written = ${WidgetBlurHelper.BAKE_VERSION}")
    }

    /**
     * Bake rounded-corner substrate background bitmaps for all three buckets, cached to disk.
     *
     * This is the empty/idle state bg: when no album art is present, the widget bg ImageView
     * shows the etched-cogitator substrate with the same corner mask geometry as the art bg,
     * so corners are always transparent regardless of playback state.
     *
     * Idempotent: each file is only baked if missing. Safe to call multiple times — fast-exits
     * on cache hit without any Bitmap allocation. Must be called on [Dispatchers.IO].
     *
     * The bake uses [WidgetBlurHelper.prepareSubstrate] (crop + corner mask, no blur/darken)
     * and writes to [SUBSTRATE_BG_CACHE_FILE_STRIP/SLAB/TALL] in [context.cacheDir].
     *
     * On bake failure for any bucket the file is left absent; the builder falls back to the
     * android:src drawable (sharp corners) only for that bucket — acceptable degradation.
     */
    internal suspend fun ensureSubstrateBgs() {
        // Corner radius is derived internally from ring viewport fractions — no
        // external cornerRadiusPx parameter required (see WidgetBlurHelper.RING_* constants).

        val buckets = listOf(
            Triple(SUBSTRATE_BG_CACHE_FILE_STRIP, 270 to 56,  "STRIP"),
            Triple(SUBSTRATE_BG_CACHE_FILE_SLAB,  270 to 130, "SLAB"),
            Triple(SUBSTRATE_BG_CACHE_FILE_TALL,  270 to 220, "TALL"),
        )

        for ((fileName, dims, label) in buckets) {
            val file = java.io.File(context.cacheDir, fileName)
            if (file.exists()) {
                Log.d(TAG, "ensureSubstrateBgs: $label already cached — skip")
                continue
            }
            try {
                val bmp = WidgetBlurHelper.prepareSubstrate(
                    context = context,
                    targetW = dims.first,
                    targetH = dims.second,
                )
                if (bmp == null) {
                    Log.w(TAG, "ensureSubstrateBgs: $label — prepareSubstrate returned null")
                    continue
                }
                java.io.FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                }
                bmp.recycle()
                Log.d(TAG, "ensureSubstrateBgs: $label baked -> ${file.absolutePath}")
            } catch (e: Exception) {
                Log.w(TAG, "ensureSubstrateBgs: $label bake failed", e)
                if (file.exists()) file.delete()
            }
        }
    }
}
