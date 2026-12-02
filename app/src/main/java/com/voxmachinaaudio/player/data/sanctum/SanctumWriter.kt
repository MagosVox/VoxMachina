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

@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package com.voxmachinaaudio.player.data.sanctum

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LogicalSongDao
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessEntity
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.SessionCompletionEvent
import com.voxmachinaaudio.player.engine.queue.TrackTransitionEvent
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-singleton event-log writer.
 *
 * Passively observes already-published engine truth ([PlaybackDiagnostics],
 * [TrackTransitionEvent], [SessionCompletionEvent], `sessionPaused`) and
 * direct UI/library call sites (UI gestures, library scan completion) and
 * emits one [SanctumEventEntity] row per meaningful observation. Uses a question-driven
 * collector pattern, not a polling/tick loop; never derives parallel state from what the diagnostics
 * publisher already declares.
 *
 * **Singleton lifetime:** survives `ViewModel` teardown — required so the
 * Sanctum keeps recording during background playback when the user has
 * navigated away from NowPlaying. `bindEngine` is idempotent via
 * [AtomicBoolean.compareAndSet]; subsequent ViewModel reconstructions
 * reuse the same writer.
 *
 * **Thread-confinement contract (load-bearing).** All mutation of
 * [WriterState] runs through [sanctumWriterScope]
 * (`newSingleThreadContext("sanctum-writer")`). Confinement IS the default
 * contract — a true single-thread pin, not a parallelism-limited pool.
 * Where suspend-yields require explicit serialization of a critical
 * section, named exceptions are introduced and bounded in scope. Current
 * named exceptions:
 *   - remove-before-suspend on openIntervals
 *   - closeMutex on the currentTrack claim-and-close path
 * Any future addition of a Mutex around a suspending DAO call (the
 * suspend-edge mutual-exclusion class) requires a new doctrinal entry
 * naming the suspend-edge it guards. JMM-visibility annotations
 * (`@Volatile`, `AtomicReference`) are NOT additionally needed under
 * thread-pin and are not doctrinal exceptions.
 * Read-side reducer queries run on [sanctumReaderScope]
 * (standard multi-thread `Dispatchers.IO`).
 *
 * **Process-singleton lifecycle — no shutdown path.** The single-thread
 * context is bound at process start and dies with the JVM on process
 * teardown; `@DelicateCoroutinesApi` opt-in is intentional and matches
 * the singleton's lifetime.
 *
 * **Helper call-site asymmetry.** [recordUiGesture] and [recordLibraryScan]
 * are emitted from UI / library seams that do NOT mutate [WriterState];
 * they route through [sanctumReaderScope] (a plain `Dispatchers.IO`
 * launch is sufficient — the DAO itself serialises writes through Room's
 * internal write-thread). The single-thread writer dispatcher is reserved
 * for per-session-state mutation paths.
 */
class SanctumWriter private constructor(
    context: Context,
    dbOverride: AppDatabase?,
    relicArtDaoOverride: SanctumRelicArtDao?,
    songWitnessDaoOverride: SanctumSongWitnessDao?,
    logicalSongDaoOverride: LogicalSongDao?,
) {

    /**
     * Production-path primary constructor: derives the [AppDatabase] from
     * the application context via [AppDatabase.getInstance]. Singleton
     * accessor [Companion.getInstance] is the only legal call site.
     */
    private constructor(context: Context) : this(
        context,
        dbOverride = null,
        relicArtDaoOverride = null,
        songWitnessDaoOverride = null,
        logicalSongDaoOverride = null,
    )

    private val appContext = context.applicationContext
    private val db: AppDatabase = dbOverride ?: AppDatabase.getInstance(appContext)
    private val dao: SanctumEventDao = db.sanctumEventDao()
    private val songDao: SongDao = db.songDao()
    private val relicArtDao: SanctumRelicArtDao =
        relicArtDaoOverride ?: db.sanctumRelicArtDao()
    private val songWitnessDao: SanctumSongWitnessDao =
        songWitnessDaoOverride ?: db.sanctumSongWitnessDao()
    private val logicalSongDao: LogicalSongDao =
        logicalSongDaoOverride ?: db.logicalSongDao()

    // Per-session state — confined to sanctumWriterScope, which runs on
    // newSingleThreadContext("sanctum-writer") (true thread-pin).
    // The `currentTrack` field within `WriterState` carries an ADDITIONAL
    // serialization guarantee via [closeMutex] across the suspending close
    // path — confinement alone does not suffice for
    // cross-suspend mutual exclusion. See [closeMutex] KDoc.
    private val state = WriterState()

    private val bound = AtomicBoolean(false)

    /**
     * Declared exception to the "No Mutex" posture at
     * [SanctumWriter] KDoc top. Serialises the `state.currentTrack` claim-and-
     * close section across the suspending `dao.insert` in [onTrackEnded] so
     * racing `trackTransitions` + `sessionCompleted` collectors cannot both
     * observe the same `currentTrack` mid-close and emit duplicate `whole_track`
     * rows. The `openIntervals` map is protected via remove-
     * before-suspend; this protects the single-field `currentTrack` via mutex.
     *
     * Acquired ONLY at the top of [onTrackTransition] and [onSessionCompleted].
     * Never recursive — no code path called inside `withLock` may acquire it
     * again. Audit any future call into a method that might re-enter.
     *
     * **Cancellation edge (accepted limitation).** If the coroutine
     * holding `closeMutex` is cancelled while suspended inside `dao.insert`
     * (within [onTrackEnded]), `withLock`'s `try/finally` correctly releases
     * the mutex — but the `state.currentTrack = null` reset that normally
     * follows the suspending call does NOT execute (cancellation unwinds past
     * it). A subsequent racing collector acquiring the mutex would observe
     * the stale prior track and could emit a duplicate `whole_track` row.
     * This is a characteristic of suspending inside any mutex
     * in Kotlin coroutines. Production
     * exposure is rare: [sanctumWriterScope] is process-lifetime under
     * SupervisorJob, and the next session's `executeStartSession` reset
     * path establishes fresh state. **Accepted limitation** — not pursued unless
     * production telemetry ever demonstrates material impact.
     */
    private val closeMutex = Mutex()

    // Two scopes — explicit so the contract is auditable:
    //   write-side: single-thread for state-confinement discipline.
    //   read-side : standard IO multiplex for stateless reducer queries.
    private val sanctumWriterThread = newSingleThreadContext("sanctum-writer")
    private val sanctumWriterScope = CoroutineScope(SupervisorJob() + sanctumWriterThread)
    private val sanctumReaderScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO
    )

    // [bpStreakCurrentFlow] is the sole writer-published derived flow.
    // PlaybackViewModel.bindService wires a permanent collector at
    // [PlaybackViewModel.kt:4877] feeding NowPlaying's Kindled Cog forwarder,
    // so the flow MUST be hot from process start: [SharingStarted.Eagerly]
    // — cold-start lag would surface as a visible UI delay on the cog row.
    //
    // **conflate().map (not mapLatest):** chatty insert bursts produce many
    // ticker emissions; conflate collapses pending values so the reducer
    // runs at most once per "settled batch," but map runs the reducer
    // sequentially per surviving emission — no cancellation cascade mid-
    // query like mapLatest would impose under churn.
    //
    // Other reducer values (best-streak, longest-vigil) are NOT published
    // here; [SanctumViewModel] computes them directly per change-ticker tick
    // via the same DAO calls + pure reducers ([computeBestBpStreak],
// [computeLongestVigil]). A `WhileSubscribed(5_000)` flow read via `.value`
// would never start upstream (`.value` does not subscribe) and would return
// the initial 0 forever.

    val bpStreakCurrentFlow: StateFlow<Int> = dao.observeChangeTicker()
        .conflate()
        .map { computeCurrentBpStreak(dao.selectRecentSessions(500)) }
        .stateIn(sanctumReaderScope, SharingStarted.Eagerly, 0)

    /**
     * Bind to the engine. Idempotent — subsequent calls are no-ops by
     * [AtomicBoolean.compareAndSet] contract.
     *
     * **Non-suspend by design.** The outer launch on
     * [sanctumWriterScope] (process-lifetime) immunises the seed read +
     * collector wiring from caller-scope cancellation. A
     * `suspend fun` invoked from `viewModelScope.launch { ... }` leaves a
     * cancellation window between the CAS and the four collector launches:
     * if the viewModelScope died mid-bind the writer is permanently
     * marked bound-but-dead. Seed-then-collectors are placed
     * inside one structured-concurrency tree rooted in a scope that only
     * dies on process kill.
     *
     * Bind before the engine begins emitting — though the late-binder
     * window is not catastrophic because `replay = 1` is set on
     * both `trackTransitions` (extraBufferCapacity = 8) and
     * `sessionCompleted` (extraBufferCapacity = 4). A late binder
     * receives the most-recent event of each flow; the structural
     * absorber at `onSessionCompleted` (see below) handles the
     * stale-event-into-fresh-writer case. The bind-before-emission contract
     * still applies as good practice — the current call chain
     * ([com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]
     * wires both [PlaybackEngine] construction and this call before any
     * user-initiated play) holds the bindEngine-precedes-emission
     * invariant in production.
     *
     * **Late-bind degradation.** Engine-side
     * `replay = 1` closes the late-binder window. Stale-event replay into a freshly-
     * bound writer is structurally absorbed at `onSessionCompleted`
     * [SanctumWriter.kt:1582 region] (null-`currentTrack` gate +
     * empty-`openIntervals` iteration). Session-id filtering would be
     * cleaner but `SessionCompletionEvent` carries no id.
     */
    fun bindEngine(engine: PlaybackEngine) {
        bindEngineFlows(
            playbackDiagnostics = engine.playbackDiagnostics,
            trackTransitions = engine.trackTransitions,
            sessionCompleted = engine.sessionCompleted,
            sessionPaused = engine.sessionPaused,
            classificationInputSnapshot = { engine.classificationInputFlow.value },
            currentSampleRateHzProvider = { engine.currentSampleRateHz },
            currentPacingProvider = { engine.playbackDiagnostics.value.pacing },
        )
    }

    /**
     * Test-injectable seam — directly bind to the seven engine surfaces the
     * writer collects from, without requiring a real [PlaybackEngine]
     * instance. Production path goes through [bindEngine]; instrumented
     * tests bypass via [Companion.newTestInstance] to verify the four
     * collectors are wired correctly. Idempotent via the same
     * [AtomicBoolean.compareAndSet] gate as [bindEngine].
     */
    @VisibleForTesting
    internal fun bindEngineFlows(
        playbackDiagnostics: StateFlow<PlaybackDiagnostics>,
        trackTransitions: SharedFlow<TrackTransitionEvent>,
        sessionCompleted: SharedFlow<SessionCompletionEvent>,
        sessionPaused: StateFlow<Boolean>,
        classificationInputSnapshot: () -> ClassificationInputSnapshot?,
        currentSampleRateHzProvider: () -> Int?,
        currentPacingProvider: () -> PacingDiagnostics?,
    ) {
        if (!bound.compareAndSet(false, true)) return
        sanctumWriterScope.launch {
            // Seed fault watermark BEFORE subscribing — sequential ordering
            // inside the outer launch (same single-thread dispatcher; the
            // inner launches below are children of this coroutine but only
            // begin collecting after this line returns).
            //
            // Cold-start DB-unavailable / schema-mismatch races could throw
            // here; defaulting to 0L preserves collector registration. A
            // few historical errors may re-emit as new rows; acceptable vs
            // no recording. The catch is intentionally BROAD (not narrowed
            // to SQLiteException) — any exception from this read at cold
            // start should not poison collector registration and reintroduce
            // the silent-permanent-dead-writer failure mode the non-suspend
            // restructure was meant to defeat.
            state.lastFaultMaxId = runCatching { dao.maxIntValueForAxis("fault") ?: 0L }
                .onFailure { Log.w(TAG, "fault watermark seed failed; starting at 0L", it) }
                .getOrDefault(0L)

            // Engine sample seam — every diag emission runs through onSample().
            // NO distinctUntilChanged: advanceAxis() is per-axis no-op on
            // unchanged values AND always captures per-session-flag updates
            // (BP-purity, convolver-ever) + last-observed pacing memo.
            launch {
                playbackDiagnostics.collect { diag ->
                    // Guard sessionPaused to enforce pause-cleave silence (the
                    // pause handler closes all open axes; sample collector
                    // must not reopen them until paused→false + first sample).
                    if (sessionPaused.value) return@collect
                    onSample(diag, classificationInputSnapshot(), currentSampleRateHzProvider())
                }
            }

            // Track-boundary seam — process-scoped identity source, gapless-aware.
            //
            // Note: the (pacing, sr) snapshot we still pass here is a
            // **cold-start fallback** for the case where the new track
            // transition fires before any onSample has updated the writer-
            // local memo (very short tracks; first track of session).
            // The primary deployed-frames truth comes from
            // [WriterState.lastObservedDeployedFrames] (see [onTrackEnded]) —
            // that is what makes the gapless drain-swap pacing race safe.
            launch {
                trackTransitions.collect { event ->
                    val pacingSnap = currentPacingProvider()
                    val srSnap = currentSampleRateHzProvider()
                    onTrackTransition(event, pacingSnap, srSnap)
                }
            }

            // Session-end seam. Same cold-start fallback semantics for
            // (pacing, sr) — onTrackEnded reads the memo first.
            launch {
                sessionCompleted.collect { event ->
                    onSessionCompleted(event, currentSampleRateHzProvider())
                }
            }

            // Pause seam — edge-truth is desired (engine's pendingStartPaused
            // rebuild flips sessionPaused rapidly across session-rebuild). The
            // StateFlow already deduplicates structurally-equal values per
            // its conflation contract, so an explicit distinctUntilChanged
            // here would be a no-op (and the operator is deprecated on
            // StateFlow — see "Operator Fusion" in the StateFlow KDoc).
            launch {
                sessionPaused.collect { paused -> onPausedChanged(paused) }
            }
        }
    }

    /**
     * One-shot startup data-cleanup pass
     * removing duplicate-axis-row instances written by an earlier race. Idempotent and gated on a versioned SharedPreferences flag
     * (`sanctum_dupe_cleanup_v1`).
     *
     * **Scope choice.** Enqueues onto
     * [sanctumWriterScope] (`newSingleThreadContext("sanctum-writer")`)
     * so the destructive DELETE serialises against live `advanceAxis` inserts.
     * The scope choice is internal to the writer — call sites cannot
     * accidentally select a different scope.
     *
     * **Forensic log before delete.** The dedup
     * destroys rows on the user's Sanctum record; an adb-readable audit trail
     * must exist in case the predicate is ever questioned.
     *
     * **Flag-set-always.** `runCatching` wrap +
     * flag set unconditionally. Dedup is idempotent — retrying on every
     * launch is wasteful, not correctness-restoring. Persistent SQLite
     * failure means the user has bigger problems than 5 leftover phantom
     * rows; transient failure would still hit on next launch.
     */
    fun runStartupMaintenance(prefs: SharedPreferences) {
        if (prefs.getBoolean(PREF_DEDUP_CLEANUP_V1, false)) return
        sanctumWriterScope.launch {
            runCatching {
                val victims = dao.findOverlappingAxisRowVictims()
                if (victims.isNotEmpty()) {
                    Log.i(TAG, "sanctum dedup: deleting ${victims.size} duplicate rows")
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "sanctum dedup victim ids: $victims")
                    }
                }
                dao.deduplicateOverlappingAxisRows()
            }.onFailure {
                Log.w(TAG, "sanctum dedup cleanup failed; flag set, will not retry", it)
            }
            prefs.edit().putBoolean(PREF_DEDUP_CLEANUP_V1, true).apply()
        }
    }

    /**
     * In-memory per-axis cache of previously-stamped keys; confined to
     * [sanctumWriterScope] by construction (all readers/writers live inside
     * the `launch { }` body in [stampNewLaurelConferrals]).
     */
    private var lastStampedKeysByAxis: MutableMap<String, Set<String>> = mutableMapOf()

    /**
     * Append a `axis=:axis, value=:key,
     * startTs=endTs=now` row for every key in [currentlyEarnedKeys] that does
     * not yet appear in the persisted set for that axis. Idempotent across
     * ticks via the in-memory cache + DAO diff.
     *
     * Call sites (one axis per laurel family — wayward conferrals are kept
     * off the covenant axes so neither analytics surface contaminates the
     * other):
     *  - Covenant listener laurels: `axis="laurel_conferred"`, key form `"{axisId}/{rankLabel}"`
     *    (ladder ranks) or `"{axisId}/oneshot"` (lineage one-shots).
     *  - Wayward listener laurels: `axis="heretical_laurel_conferred"` / `"penitent_laurel_conferred"`,
     *    same key forms.
     *  - Covenant DAC accolades (incl. cross-road): `axis="dac_laurel_conferred"`, key form `"{deviceKey}/{title}"`.
     *  - Wayward per-route laurels: `axis="heretical_route_laurel_conferred"` / `"penitent_route_laurel_conferred"`,
     *    same key form; per-route ladders are flat-dated (no cascade).
     *
     * The method is axis-generic — adding a family is a new axis string + new key
     * partition at the caller, never a change here (and never a schema migration:
     * conferral rows are ordinary `sanctum_events` rows, DB version unchanged).
     *
     * Race-freedom: queues onto [sanctumWriterScope] (`newSingleThreadContext("sanctum-writer")`)
     * — overlapping calls from racing reducer ticks serialise; the
     * read-then-diff-then-insert sequence within a single call is
     * uninterruptible by another caller. Same mechanism as `advanceAxis`.
     *
     * Exception handling: `runCatching { } .onFailure { Log.w(...) }` per the
     * [recordUiGesture] precedent — a DB failure logs and is retried next
     * reducer tick; the listener sees their rank without a date until then.
     */
    fun stampNewLaurelConferrals(axis: String, currentlyEarnedKeys: Set<String>) {
        sanctumWriterScope.launch {
            runCatching {
                // Cache early-out: if no key in `currentlyEarnedKeys` is new
                // vs the cached set, skip the DAO read entirely. Zero-cost on
                // the hot path (the 99%+ steady-state case where laurels are
                // mature and no new crossings happen this tick).
                val cached = lastStampedKeysByAxis[axis]
                if (cached != null && currentlyEarnedKeys.all { it in cached }) {
                    return@runCatching
                }

                // Refresh from DAO (cold start OR cache miss — a new key
                // appeared).
                val alreadyStamped = dao.selectAllConferralKeysForAxis(axis).toSet()
                val newKeys = currentlyEarnedKeys - alreadyStamped
                if (newKeys.isEmpty()) {
                    lastStampedKeysByAxis[axis] = alreadyStamped
                    return@runCatching
                }
                val now = nowMs()
                val hour = localHour(now)
                val day = localDayKey(now)
                for (key in newKeys) {
                    dao.insert(
                        SanctumEventEntity(
                            startTs = now,
                            endTs = now,
                            dayKey = day,
                            axis = axis,
                            value = key,
                            localHour = hour,
                        )
                    )
                }
                lastStampedKeysByAxis[axis] = alreadyStamped + newKeys
            }.onFailure {
                Log.w(TAG, "stampNewLaurelConferrals failed for axis=$axis", it)
            }
        }
    }

    /**
     * Insert one `axis='ui_gesture'` row with [value] = `'integrity_open'`,
     * `'codex_view'`, or `'ten_taps'`. Routes through [sanctumReaderScope]
     * because no WriterState is mutated — the helper exists so call sites
     * do not need to assemble the SanctumEventEntity themselves.
     */
    fun recordUiGesture(value: String) {
        sanctumReaderScope.launch {
            val now = nowMs()
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = now,
                        endTs = now,
                        dayKey = localDayKey(now),
                        axis = "ui_gesture",
                        value = value,
                        localHour = localHour(now),
                    )
                )
            }.onFailure { Log.w(TAG, "recordUiGesture insert failed (value=$value)", it) }
        }
    }

    /**
     * Insert the three library-scan rows emitted on every scan completion:
     * `axis='library_scan_total'` (intValue = total song count),
     * `axis='library_scan_lossless_ratio'` (intValue = basis points),
     * `axis='library_scan_dsd_ratio'` (intValue = basis points).
     *
     * Stored as three separate rows (not a composite) so the lossless and
     * DSD one-shot crossings can stamp first-cross timestamps cleanly via
     * `selectAxisRowsAscending`. Acknowledged limitation: two back-to-back
     * scans within the same millisecond may interleave their three rows
     * across the writer; threshold detection itself is unaffected.
     */
    fun recordLibraryScan(totalSongs: Long, losslessRatioBp: Int, dsdRatioBp: Int) {
        sanctumReaderScope.launch {
            val now = nowMs()
            val day = localDayKey(now)
            val hour = localHour(now)
            // Wrap the three rows in a single Room transaction so a partial
            // failure cannot leave one or two scan rows persisted without
            // the third — the lossless / DSD one-shot evaluators read all
            // three together and a torn write would mis-stamp the first-
            // cross timestamp.
            runCatching {
                db.withTransaction {
                    dao.insert(
                        SanctumEventEntity(
                            startTs = now, endTs = now, dayKey = day,
                            axis = "library_scan_total", value = totalSongs.toString(),
                            intValue = totalSongs, localHour = hour,
                        )
                    )
                    dao.insert(
                        SanctumEventEntity(
                            startTs = now, endTs = now, dayKey = day,
                            axis = "library_scan_lossless_ratio", value = losslessRatioBp.toString(),
                            intValue = losslessRatioBp.toLong(), localHour = hour,
                        )
                    )
                    dao.insert(
                        SanctumEventEntity(
                            startTs = now, endTs = now, dayKey = day,
                            axis = "library_scan_dsd_ratio", value = dsdRatioBp.toString(),
                            intValue = dsdRatioBp.toLong(), localHour = hour,
                        )
                    )
                }
            }.onFailure { Log.w(TAG, "recordLibraryScan insert failed", it) }
        }
    }

    // These helpers are non-suspend and route through sanctumReaderScope — they do NOT
    // mutate WriterState (no openIntervals, no currentTrack, no per-session flags). This
    // mirrors the recordLibraryScan / recordUiGesture pattern (see KDoc at SanctumWriter
    // top: "Helper call-site asymmetry"). The single-thread sanctumWriterScope is reserved
    // for paths that DO mutate WriterState; the heretical pipeline emits on the read-side
    // scope, and Room's internal write-thread serializes the actual inserts.

    /**
     * Emit one `axis='heretical_listening'` interval row for a completed heretical
     * playback session. Parallel to the covenant `axis='fidelity'` interval emission at
     * [SanctumWriter.kt:1120].
     *
     * **DST-safe derivation contract (NON-NEGOTIABLE):**
     * `localHour` and `dayKey` are derived INSIDE this helper from [startTs] via
     * `Instant.ofEpochMilli(startTs)` → `ZonedDateTime` → hour/date extraction. They
     * are NEVER read from the live clock at call-time. A session that started at 01:15
     * and ended after DST spring-forward at 03:45 is correctly attributed to `localHour=1`
     * (the start hour), not the hour this helper happens to execute. Call sites MUST pass
     * the true session-start timestamp; the helper owns the column derivation.
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param startTs Session-open epoch-ms. Used as-is for [SanctumEventEntity.startTs],
     *   and as the source for `localHour` + `dayKey` derivation.
     * @param endTs Session-end epoch-ms. Must satisfy `endTs >= startTs`.
     * @param sourceFormatLabel Canonical source-codec label (e.g. `"FLAC"`, `"Vorbis"`),
     *   or null. When non-null and non-blank, a companion `axis='codec'` row is written
     *   alongside the listening row, folding wayward hours into the Format histogram.
     *   Honest-null: null or blank → no codec row. No double-count: `codec` axis
     *   is disjoint from the `*_listening` axes summed by [sumAllAudibleDurationMsUnion].
     */
    fun recordHereticalListening(startTs: Long, endTs: Long, deviceKey: String?, sourceFormatLabel: String?) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(startTs)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(startTs)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = startTs,
                        endTs = endTs,
                        dayKey = day,
                        axis = "heretical_listening",
                        value = "",
                        localHour = hour,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordHereticalListening insert failed", it) }
            // Companion codec row.
            // Written only when sourceFormatLabel is non-null and non-blank (honest-null).
            // axis='codec' is disjoint from 'heretical_listening' — no double-count risk.
            if (!sourceFormatLabel.isNullOrBlank()) {
                runCatching {
                    dao.insert(
                        SanctumEventEntity(
                            startTs = startTs,
                            endTs = endTs,
                            dayKey = day,
                            axis = "codec",
                            value = sourceFormatLabel,
                            localHour = hour,
                            deviceKey = safeKey,
                        )
                    )
                }.onFailure { Log.w(TAG, "recordHereticalListening codec insert failed", it) }
            }
        }
    }

    /**
     * Emit one `axis='heretical_session_start'` point row on heretical session-open.
     * Parallel to the covenant `axis='session_start'` row at [SanctumWriter.kt:1322-1327].
     *
     * **DST-safe derivation contract:** `localHour` and `dayKey` are derived INSIDE this
     * helper from [ts] via `Instant.ofEpochMilli(ts)` → `ZonedDateTime`. NEVER derived from
     * the live clock at call-time. See [recordHereticalListening] for the full contract
     * rationale.
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param ts Session-open epoch-ms. Point event: `startTs == endTs == ts`.
     */
    fun recordHereticalSessionStart(ts: Long, deviceKey: String?) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(ts)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(ts)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = ts,
                        endTs = ts,
                        dayKey = day,
                        axis = "heretical_session_start",
                        value = "",
                        localHour = hour,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordHereticalSessionStart insert failed", it) }
        }
    }

    /**
     * Emit one `axis='heretical_completion' value='whole_track'` row on natural
     * heretical-EOS. Parallel to the covenant `axis='session' value='whole_track'` row
     * at [SanctumWriter.kt:1392-1398].
     *
     * **Caller responsibility:** this helper MUST be called only on natural-EOS
     * ([com.voxmachinaaudio.player.heretical.HereticalPipelineEvent.SessionCompleted])
     * confirmed by the heretical pipeline's `SessionState.COMPLETED` discriminator.
     * Skip / error / pause-stop / app-kill / queue-end / policy-switch MUST NOT call
     * this helper — those outcomes are [SessionCancelled] / [SessionError] and produce
     * no row.
     *
     * **DST-safe derivation contract:** `localHour` and `dayKey` are derived INSIDE this
     * helper from [naturalEosTs] via `Instant.ofEpochMilli(naturalEosTs)` → `ZonedDateTime`.
     * NEVER derived from the live clock at call-time. See [recordHereticalListening] for
     * the full contract rationale.
     *
     * **songId contract:** [songId] is populated from the source track if the track
     * has a library identity; null is acceptable for streams without a library ID. Required
     * by the `cantorsAnchor` reducer extension that groups plays per songId.
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param naturalEosTs The epoch-ms at which natural-EOS was observed. Point event:
     *   `startTs == endTs == naturalEosTs`.
     * @param songId The library song ID of the completed track, or null if unavailable.
     */
    fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(naturalEosTs)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(naturalEosTs)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = naturalEosTs,
                        endTs = naturalEosTs,
                        dayKey = day,
                        axis = "heretical_completion",
                        value = "whole_track",
                        localHour = hour,
                        songId = songId,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordHereticalCompletion insert failed", it) }
        }
    }

    /**
     * Emit one `axis='penitent_session_start'` point row on Penitent session-open.
     *
     * Drives The First Petition. `deviceKey` is the covenant-witnessed canonical
     * identity resolved in [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.create]
     * via `selectCanonicalDeviceKeyByName`; null for un-witnessed USB DACs or non-USB routes
     * (honest-null). Only non-null deviceKeys count toward The Steadfast Supplicant (covenant-witness-gated).
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param ts Session-open epoch-ms. Point event: `startTs == endTs == ts`.
     * @param deviceKey Covenant-witnessed canonical device key (`VVVV:PPPP`), or null.
     */
    fun recordPenitentSessionStart(ts: Long, deviceKey: String?) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(ts)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(ts)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = ts,
                        endTs = ts,
                        dayKey = day,
                        axis = "penitent_session_start",
                        value = "",
                        localHour = hour,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordPenitentSessionStart insert failed", it) }
        }
    }

    /**
     * Emit one `axis='penitent_listening'` interval row for the completed Penitent session.
     *
     * The `value` column carries the grant-state token (`strict|repack|resample|dsp|native|denied`)
     * from [com.voxmachinaaudio.player.heretical.PenitentGrantState.telemetryValue].
     * Derived from `session.terminalPosture` at session-end (NOT `postureFlow.value`
     * which races to `Closed`, and NOT `currentDiagSnapshot().posture` which is frozen at
     * `Selecting` on the granted AAudio path).
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param startTs Session-open epoch-ms.
     * @param endTs Session-end epoch-ms.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     * @param grantState Grant-state at session-end.
     * @param sourceFormatLabel Canonical source-codec label, or null. When non-null and
     *   non-blank, a companion `axis='codec'` row is written, folding Penitent hours into
     *   the Format histogram. Same honest-null and no-double-count contract as
     *   [recordHereticalListening].
     */
    fun recordPenitentListening(
        startTs: Long,
        endTs: Long,
        deviceKey: String?,
        grantState: com.voxmachinaaudio.player.heretical.PenitentGrantState,
        sourceFormatLabel: String?,
    ) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(startTs)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(startTs)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = startTs,
                        endTs = endTs,
                        dayKey = day,
                        axis = "penitent_listening",
                        value = grantState.telemetryValue,
                        localHour = hour,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordPenitentListening insert failed", it) }
            // Companion codec row.
            // axis='codec' is disjoint from 'penitent_listening' — no double-count risk.
            if (!sourceFormatLabel.isNullOrBlank()) {
                runCatching {
                    dao.insert(
                        SanctumEventEntity(
                            startTs = startTs,
                            endTs = endTs,
                            dayKey = day,
                            axis = "codec",
                            value = sourceFormatLabel,
                            localHour = hour,
                            deviceKey = safeKey,
                        )
                    )
                }.onFailure { Log.w(TAG, "recordPenitentListening codec insert failed", it) }
            }
        }
    }

    /**
     * Emit one `axis='penitent_completion'` row on natural-EOS for a Penitent session.
     *
     * The `value` column carries the grant-state token (NOT the literal `'whole_track'` —
     * `penitent_completion` rows carry grant-state so the strict-hours, prostrate-hours and unbroken-petition laurels can
     * filter; the axis name already implies natural-EOS). Drives the penitent whole-tracks ladder
     * and The Unbroken Petition.
     *
     * MUST be called only on natural-EOS. Skip / error / cancel MUST NOT
     * call this method — those outcomes produce no completion row.
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param naturalEosTs The epoch-ms at which natural-EOS was observed.
     * @param songId Library song ID, or null.
     * @param deviceKey Covenant-witnessed canonical device key, or null.
     * @param grantState Grant-state at session-end.
     */
    fun recordPenitentCompletion(
        naturalEosTs: Long,
        songId: Long?,
        deviceKey: String?,
        grantState: com.voxmachinaaudio.player.heretical.PenitentGrantState,
    ) {
        sanctumReaderScope.launch {
            val instant = Instant.ofEpochMilli(naturalEosTs)
            val zdt = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            val hour = zdt.hour
            val day = localDayKey(naturalEosTs)
            val safeKey = validateWaywardDeviceKey(deviceKey)
            runCatching {
                dao.insert(
                    SanctumEventEntity(
                        startTs = naturalEosTs,
                        endTs = naturalEosTs,
                        dayKey = day,
                        axis = "penitent_completion",
                        value = grantState.telemetryValue,
                        localHour = hour,
                        songId = songId,
                        deviceKey = safeKey,
                    )
                )
            }.onFailure { Log.w(TAG, "recordPenitentCompletion insert failed", it) }
        }
    }

    /**
     * Defensive assert for wayward device keys.
     *
     * Accepts the following valid forms:
     * - `null` — un-witnessed USB DAC or no stable identity available; passes through unchanged.
     * - `"speaker"` — static sentinel for the built-in speaker route.
     * - `"wired"` — static sentinel for the wired headset/headphones route.
     * - `"bt:<productName>"` — static sentinel for Bluetooth routes (any `bt:`-prefixed value;
     *   a bare `"bt:"` from an empty productName is accepted and renders as an empty device name).
     * - `"VVVV:PPPP"` matching [USB_DEVICE_KEY_PATTERN] — covenant-witnessed USB identity.
     *
     * Any non-null value that matches none of these forms indicates covenant-side format drift
     * or a caller bug. The key is nulled out (honest-null) and a warning is logged to surface
     * the drift at the wayward writer seam without silently persisting a malformed key.
     */
    private fun validateWaywardDeviceKey(deviceKey: String?): String? {
        if (deviceKey == null) return null
        if (deviceKey == "speaker" || deviceKey == "wired" || deviceKey.startsWith("bt:")) return deviceKey
        if (deviceKey.matches(USB_DEVICE_KEY_PATTERN)) return deviceKey
        Log.w(TAG, "validateWaywardDeviceKey: deviceKey=$deviceKey is not a recognised wayward key form — emitting null (honest-null on malformed key, §III.B.2)")
        return null
    }

    /**
     * Look up the most-recent covenant-witnessed canonical device key (`VVVV:PPPP`) for a
     * USB product name, or null when the DAC has not been witnessed by the covenant.
     *
     * Delegates to [SanctumEventDao.selectCanonicalDeviceKeyByName] — a single-row SELECT
     * from `sanctum_events` where `axis='device_name'` and `value=:productName` and
     * `deviceKey IS NOT NULL`, ordered by `startTs DESC LIMIT 1`.
     *
     * Exposed as a public suspend function so [HereticalSessionFactory] can inject a lambda
     * that delegates here without importing [SanctumEventDao] (which lives in `data.db.sanctum`
     * and is inaccessible across the `heretical/` hermetic boundary, `charter.H1`).
     * The factory stores the result on the session's `resolvedDeviceKey` field.
     *
     * Honest-null contract: returns null (never an empty string or sentinel) when the product
     * name is absent from the covenant witness table. The caller (HereticalSessionFactory /
     * HereticalLifecycleManager) must treat null as "un-witnessed" and MUST NOT substitute a
     * heuristic string.
     */
    public suspend fun selectCanonicalDeviceKeyByName(productName: String): String? =
        dao.selectCanonicalDeviceKeyByName(productName)

    // Constants are declared in the companion object (const val requires companion object
    // or top-level scope in Kotlin; they cannot be class-level instance fields). They live
    // here rather than in SanctumThresholds to avoid a cross-layer import: SanctumThresholds
    // is already imported by SanctumViewModel (UI layer). Keeping axis/value constants in
    // the data layer (companion object of this class) keeps the write path self-contained.
    // The DAO query uses the same literal strings in codexXxviiReadFlow; see the note on
    // structural identity in recordCodexXxviiRead's KDoc.

    /**
     * Write the one-shot `axis`/`value` row if and only if no such row already exists.
     *
     * **Atomicity anchor:** the existence check and the
     * conditional insert run inside a single `db.withTransaction { … }` block. SQLite's
     * serialized write-lock ensures TOCTOU-safety: no concurrent call can insert the row
     * between the [SanctumEventDao.existsForAxisValue] read and the [SanctumEventDao.insert]
     * within the same transaction. This is database-layer enforcement — correct regardless of
     * how many coroutines concurrently reach this helper (e.g. two rapid dwell completions on
     * the same LaunchedEffect restart). The second caller's transaction sees the row inserted
     * by the first and returns without inserting.
     *
     * `localHour` and `dayKey` are derived from `now` INSIDE this helper (mirror of
     * [recordLibraryScan] precedent). The caller never passes column values — the helper
     * owns row-shape derivation to prevent DST and timezone-drift errors at call sites.
     *
     * Routes through [sanctumReaderScope] — does NOT mutate [WriterState].
     *
     * @param axis  The `axis` column value for the one-shot row.
     * @param value The `value` column value for the one-shot row.
     */
    fun recordOneShotIfAbsent(axis: String, value: String) {
        sanctumReaderScope.launch {
            val now = nowMs()
            val day = localDayKey(now)
            val hour = localHour(now)
            runCatching {
                db.withTransaction {
                    if (!dao.existsForAxisValue(axis, value)) {
                        dao.insert(
                            SanctumEventEntity(
                                startTs = now,
                                endTs = now,
                                dayKey = day,
                                axis = axis,
                                value = value,
                                intValue = 0L,
                                localHour = hour,
                            )
                        )
                    }
                }
            }.onFailure { Log.w(TAG, "recordOneShotIfAbsent($axis,$value) failed", it) }
        }
    }

    /**
     * Suspend variant of [recordOneShotIfAbsent] — synchronous, returns whether
     * the row was newly inserted by this call.
     *
     * **Returns `true` ⇔ the transaction inserted a new row.** Returns `false`
     * if the row already existed (idempotent no-op) OR if the DB operation
     * threw (logged; treated as not-inserted to avoid false-positive
     * announce-fire on a partially-persisted row).
     *
     * This
     * variant surfaces the insert outcome to the `HeretikaFrontispieceUnlockAnnouncer`
     * (a Boolean return composes cleaner than a callback
     * shape and preserves the error-propagation path at the call site).
     */
    suspend fun recordOneShotIfAbsentAwait(axis: String, value: String): Boolean {
        val now = nowMs()
        val day = localDayKey(now)
        val hour = localHour(now)
        return runCatching {
            db.withTransaction {
                if (!dao.existsForAxisValue(axis, value)) {
                    dao.insert(
                        SanctumEventEntity(
                            startTs = now,
                            endTs = now,
                            dayKey = day,
                            axis = axis,
                            value = value,
                            intValue = 0L,
                            localHour = hour,
                        )
                    )
                    true
                } else {
                    false
                }
            }
        }.onFailure { Log.w(TAG, "recordOneShotIfAbsentAwait($axis,$value) failed", it) }
            .getOrDefault(false)
    }

    /**
     * Thin named wrapper for the XXVII viewport-dwell read sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV).
     *
     * Calls [recordOneShotIfAbsentAwait] with [AXIS_ONE_SHOT] /
     * [VALUE_CODEX_XXVII_READ]. The UI (CodexScreen) calls this via a
     * coroutine scope; it must NOT hardcode axis/value strings at the
     * call site.
     *
     * **Returns `true` ⇔ the row was newly inserted by this call.** The
     * caller fires `HeretikaFrontispieceUnlockAnnouncer.checkAndAnnounce()`
     * only on a `true` return — false-return paths (row already exists,
     * DB failure) leave the announcer untouched.
     *
     * **Structural identity — by convention, not compiler enforcement:** the
     * [SanctumEventDao.codexXxviiReadFlow] and [SanctumEventDao.existsForAxisValue]
     * queries use `axis = 'one_shot' AND value = 'codex_xxvii_read'` as hardcoded SQL
     * string literals in their `@Query` annotations. Room `@Query` cannot reference
     * Kotlin `const val` declarations, so [AXIS_ONE_SHOT] and [VALUE_CODEX_XXVII_READ]
     * are NOT compile-time-checked against those literals. The coupling is by convention:
     * if either constant is renamed, the DAO `@Query` strings must also be updated
     * manually — there is no compile-time check that enforces parity.
     */
    suspend fun recordCodexXxviiRead(): Boolean =
        recordOneShotIfAbsentAwait(AXIS_ONE_SHOT, VALUE_CODEX_XXVII_READ)

    /**
     * Records the reliquarium trace-completion sentinel — the carried unlock.
     *
     * Mints a `axis='one_shot' value='reliquarium_traced'` row in `sanctum_events`
     * using the TOCTOU-safe `db.withTransaction { existsForAxisValue → insert }`
     * pattern. Calls [recordOneShotIfAbsentAwait] — the awaited suspend variant —
     * making the mechanism genuinely identical to [recordCodexXxviiRead]: the DB
     * write is durable before this function returns, closing the process-kill
     * window where a completed trace could be lost.
     *
     * **Idempotent:** if the sentinel row already exists (i.e. the chamber was
     * previously unlocked), this is a silent no-op — re-tracing after unlock has
     * no effect, and the row count stays exactly 1.
     *
     * **Carry compliance:** `sanctum_events` is an archived/carried table
     * (`.vox-annal` v24 envelope). This sentinel survives a backup restore — the
     * seventh chamber does not re-lock after restore.
     *
     * **Convention-only coupling to DAO:** [VALUE_RELIQUARIUM_TRACED] must match
     * the literal `'reliquarium_traced'` in
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow]'s
     * `@Query` annotation — see that KDoc for the coupling discipline.
     *
     * Called from the tap-join-gate success callback in [com.voxmachinaaudio.player.ui.screens.sanctum.ChapterThresholdPage]
     * via [onSealJoined] (the DB sentinel name `reliquarium_traced` is fixed).
     */
    suspend fun recordReliquariumTraced() {
        recordOneShotIfAbsentAwait(AXIS_ONE_SHOT, VALUE_RELIQUARIUM_TRACED)
    }

    /**
     * **DEBUG-TEST-ONLY** — deletes the reliquarium trace-completion sentinel, re-arming
     * the Reaching Hand join puzzle so the glow and join gate can be retested without a
     * fresh install.
     *
     * This is the ONLY call site of
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.debugDeleteReliquariumSentinel].
     * That delete is incapable of firing in a release build: the composable that invokes
     * this method wraps its long-press gesture in `if (BuildConfig.DEBUG)`, so the
     * `onDebugRearm` lambda is never composed — and never called — in a release artifact.
     *
     * After this call,
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow]
     * emits `false`, which causes
     * [com.voxmachinaaudio.player.ui.screens.sanctum.ChapterThresholdPage]
     * to recompose into the armed join state (dots still found from DataStore, glow
     * immediately testable again).
     *
     * **Does NOT wipe the dots** — `ReliquariumPreferenceStore.reliquariumDotsFoundBitmap`
     * is left intact so the page lands straight in the fully-armed state for fast
     * glow re-testing. If a complete reset is desired, use
     * `ReliquariumPreferenceStore.resetDotsForDebug()` separately.
     *
     * **Coroutine context:** this `suspend fun` calls
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.debugDeleteReliquariumSentinel]
     * directly on the CALLER's coroutine context (the composable's `rememberCoroutineScope`).
     * It does NOT dispatch to [sanctumReaderScope] or [sanctumWriterScope] and does NOT
     * mutate [WriterState]. The function suspends until the DAO delete completes, then
     * returns. (The phrase "Routes through sanctumReaderScope" that appears on the non-suspend
     * fire-and-forget helpers does NOT apply here — this function has no internal scope
     * launch; the caller's scope is the execution context.)
     */
    suspend fun debugRearmReliquarium() {
        runCatching {
            dao.debugDeleteReliquariumSentinel()
        }.onFailure { Log.w(TAG, "debugRearmReliquarium: sentinel delete failed", it) }
    }

    /** Axis transitions, per-session flag updates, and the fault watermark. */
    private suspend fun onSample(
        diag: PlaybackDiagnostics,
        ci: ClassificationInputSnapshot?,
        sr: Int?,
    ) {
        val now = nowMs()
        val hour = localHour(now)

        // Memo update: the engine publishes setTrackOffsetFrames
        // synchronously BEFORE tryEmit(transitionEvent) on the same pacing
        // thread (see QueueEventBridge.kt around L1205-L1232), so by the time
        // our trackTransitions handler runs on the writer dispatcher, the
        // pacing snapshot it captures may already be reset to the new
        // track's near-zero. We instead record the last-observed
        // trackDeployedFrames + sampleRate on every diag sample and read
        // THAT memo in onTrackEnded — the only update window between
        // memo-clear and memo-read is the sub-microsecond gap between the
        // engine's setTrackOffsetFrames and tryEmit calls, which is
        // practically immeasurable. Documented as accepted residual.
        diag.pacing?.trackDeployedFrames?.let { state.lastObservedDeployedFrames = it }
        if (sr != null && sr > 0) state.lastObservedSampleRate = sr

        // Track current device key — feeds deviceKey column on subsequent
        // axis rows. Computed from diag.device every sample (cheap).
        state.currentDeviceKey = diag.device?.toVidPid()

        // Per-axis transitions (close+reopen on value change; no-op on unchanged).
        advanceAxis("fidelity", diag.render?.fidelity?.name, now, hour)
        advanceAxis("render_route", computeRenderRoute(diag.render), now, hour)
        advanceAxis("codec", codecOf(diag), now, hour)
        advanceAxis("device", state.currentDeviceKey, now, hour)
        advanceAxis("eq", eqAxisValue(diag.eqStatus), now, hour)
        advanceAxis(
            "resampled",
            if (ci?.structural?.resampled == true) "true" else null,
            now, hour,
        )
        // Bit-depth axis intentionally floors at ≥16 — sub-16 sources (rare;
        // legacy 8-bit PCM, DSD-as-1-bit) are filtered out so the
        // high_res_truth predicate (`>= 24`) operates cleanly. Format
        // histogram does NOT see them. Accepted limitation.
        advanceAxis(
            "bitdepth",
            diag.source?.bitDepth?.takeIf { it >= 16 }?.toString(),
            now, hour,
        )

        // Device-name companion axis — emit alongside device when the
        // friendly name changes. Single per-name (advanceAxis on change).
        // deviceKey column on the device_name row carries the vidPid so
        // mostRecentDeviceNameFor() can join on it.
        //
        // deviceKeyOverride is INTENTIONAL: an open device_name interval
        // captures the deviceKey current at OPEN time and writes that
        // value at CLOSE time. Without the override, the close row would
        // pick up whatever deviceKey is current at close (e.g., after the
        // user unplugged this DAC and plugged in another), mis-attributing
        // the name to the wrong vidPid. Open-time capture is the truth.
        advanceAxis(
            "device_name",
            diag.device?.deviceName?.takeIf { it.isNotBlank() },
            now, hour,
            deviceKeyOverride = state.currentDeviceKey,
        )

        // Per-session flag updates (bitmask source for axis='session' rows).
        diag.render?.fidelity?.let { fid ->
            if (breaksBpPure(fid)) {
                state.bpPureThisSession = false
            }
        }
        // Convolver-active comes off PcmRender.convolverActive directly.
        // DsdRender lacks a convolver stage — as? cast → null → false.
        if ((diag.render as? RenderTruth.PcmRender)?.convolverActive == true) {
            state.convolverEverThisSession = true
        }

        // Fault id watermark. Errors with id > seed emit one row each.
        diag.coordinator?.errors?.forEach { err ->
            if (err.id > state.lastFaultMaxId) {
                dao.insert(
                    SanctumEventEntity(
                        startTs = now, endTs = now,
                        dayKey = localDayKey(now), localHour = hour,
                        axis = "fault", value = err.code, intValue = err.id,
                        deviceKey = state.currentDeviceKey,
                    )
                )
                state.lastFaultMaxId = err.id
            }
        }

    }

    /** Track-start row. */
    private suspend fun onTrackTransition(
        event: TrackTransitionEvent,
        pacing: PacingDiagnostics?,
        sr: Int?,
    ) {
        val now = nowMs()
        val hour = localHour(now)

        // First critical section: claim-and-close the prior
        // track. The mutex holds across onTrackEnded's suspending dao.insert so
        // a racing onSessionCompleted collector cannot observe a stale
        // state.currentTrack and emit a duplicate whole_track row. The resets
        // happen before the lock releases so racing collectors observe consistent
        // post-close state the moment they acquire.
        //
        // Identity guard (fromId): if the engine has told us which track this
        // transition is leaving, only close if state.currentTrack matches.
        // Defensively correct for the edge where a prior racing collector has
        // already advanced state.currentTrack to a different track; null fromId
        // means "no constraint" (engine couldn't determine — close whatever is live).
        //
        // Track-identity capture discipline:
        // capture capturedSongId + capturedArtUri BEFORE state.currentTrack = null
        // inside the mutex. The outside-mutex launch blocks read these vals, not
        // state.currentTrack (which is null by the time the launch bodies execute).
        var capturedSongId = 0L
        var capturedArtUri: String? = null
        var closeWasQualified = false
        closeMutex.withLock {
            val prev = state.currentTrack
            val fromId = event.fromTrack?.id
            if (prev != null && (fromId == null || prev.songId == fromId)) {
                // Capture identity BEFORE onTrackEnded (which suspends on dao.insert)
                // and definitely BEFORE state.currentTrack = null below.
                capturedSongId = prev.songId
                capturedArtUri = prev.albumArtUri
                closeWasQualified = onTrackEnded(prev, pacing, sr, now, hour)  // suspends; mutex held
            }
            state.lastObservedDeployedFrames = 0L
            state.lastObservedSampleRate = 0
            state.currentTrack = null
        }

        // Fire both snapshotters OUTSIDE the
        // mutex, in independent launch blocks, only on qualifying plays. Both
        // snapshotters run on sanctumWriterScope (same thread context) but as
        // independent coroutines — one failing does not block the other.
        if (closeWasQualified) {
            val snapSongId = capturedSongId
            val snapArtUri = capturedArtUri
            sanctumWriterScope.launch { snapshotRelicArt(snapSongId, snapArtUri) }
            sanctumWriterScope.launch { snapshotSongWitness(snapSongId) }
        }

        // findSongById runs OUTSIDE the mutex — no race surface here;
        // state.currentTrack is null so any racing onSessionCompleted that
        // acquires the mutex during this window reads null and short-circuits.
        val newSong = try {
            songDao.findSongById(event.toTrack.id)
        } catch (e: android.database.sqlite.SQLiteException) {
            Log.w(TAG, "findSongById failed for id=${event.toTrack.id}", e)
            null
        }
        val newTrack = TrackInfo(
            songId = event.toTrack.id,
            albumId = newSong?.albumId ?: 0L,
            artistId = normalizeArtistId(newSong?.artist ?: event.toTrack.artist),
            trackDurationMs = newSong?.durationMs ?: 0L,
            sampleRateAtStart = sr ?: 0,
            albumArtUri = newSong?.albumArtUri,
            // Forward-denormalization: capture the live album identity now, so the
            // Refrain survives a future re-key that orphans the frozen albumId. Both
            // parts stamped — the Refrain album line renders "$album — $artist".
            //
            // The display-artist is the ALBUM-IDENTITY
            // artist (`albumArtist?.takeUnless{isBlank} ?: artist`), NOT the raw per-track
            // `artist`. This is sourced from the SAME identity-artist expression that
            // feeds the artist component of the `albumId` hash
            // (FilesystemScanPolicy.syntheticAlbumId, keyed off
            // `album + U+001F + (albumArtist ?? artist)`; live callers at
            // LibrarySyncManager.kt:4480, MediaAnnalist.kt:1014, LibrarySyncManager.kt:5943).
            //
            // Parity note (steady state, not absolute): at first-write ingest the stamp
            // and the row's `albumId` are computed from the same source, so they agree.
            // ONE bounded, self-healing window exists: the deferred tag-enrichment
            // retro-fill (`enrichTagsParallel`, `albumArtist IS NULL` candidate arm) writes
            // a fresh `albumArtist` into a row; `recomputeAlbumIdentities` does not observe
            // that write until it re-runs. `syncFilesystem`'s in-sync sweep (inside `sync()`)
            // runs BEFORE `fireEnrichmentIfCandidates`, so it cannot see this pass's writes —
            // but `fireEnrichmentIfCandidates` now
            // re-invokes `recomputeAlbumIdentities` (mutex-guarded) immediately AFTER
            // `enrichTagsParallel` lands its writes, in the SAME session/call. A track played
            // in the brief window between the enrichment write and that re-key stamps the
            // fresh `albumArtist` while the row's `albumId` still reflects the pre-enrichment
            // identity; the re-key that follows in the same session reconciles it.
            // This does NOT reintroduce the cross-row splice:
            // every row written in the window stamps consistently, so both fields stay
            // constant-within-group. Same accepted risk class as a Sanctum denormalization
            // outliving a re-key.
            //
            // Sourcing it from the SAME expression makes BOTH display fields constant
            // within any `albumId` group at steady state: `album` is the first hash
            // component (constant within group), and `(albumArtist ?? artist)` is the
            // second (also constant within group). A raw-`artist` stamp breaks this
            // for compilations — a shared `albumArtist` derives one `albumId`, but the
            // per-track `artist` differs, so topAlbums' MAX(displayName)/MAX(displayArtist)
            // resolved against DIFFERENT rows → a "title from row X — artist from row Y"
            // Frankenstein that silently flipped as more tracks were played. Identity-
            // sourcing closes that (both fields constant → MAX returns the constant, no
            // cross-row mixing) AND is semantically correct (a compilation reads
            // "— Various Artists", matching what the library/Cantor shows for the album).
            albumDisplayName = newSong?.album,
            albumDisplayArtist = newSong?.albumArtist?.takeUnless { it.isBlank() } ?: newSong?.artist,
            // Song-identity stamp, computed inline
            // from the live SongEntity via the SAME text-fingerprint primitive that
            // keys `logical_song` (computeFingerprint(SongEntity) = fingerprintOf(title,
            // artist, durationMs), Fingerprinter.kt:55-67). Null when the song row was
            // unavailable at track-start (Open Hand — same posture as albumDisplayName).
            songFingerprint = newSong?.let { computeFingerprint(it) },
        )

        // Second critical section: publish the new track +
        // reset per-session flags atomically. Short section; no suspending
        // calls inside. Racing onSessionCompleted collectors that acquire here
        // will read newTrack, find qualified-gate fails (zero-memo data), and
        // null state.currentTrack — the known Race II (deflation) tail risk
// (accepted).
        closeMutex.withLock {
            state.currentTrack = newTrack
            state.bpPureThisSession = true
            state.convolverEverThisSession = false
        }

        // session_start row (powers tracksStarted denominator). Outside mutex —
        // newTrack is a local val; no shared state read after the publish block.
        dao.insert(
            SanctumEventEntity(
                startTs = now, endTs = now,
                dayKey = localDayKey(now), localHour = hour,
                axis = "session_start", value = "1",
                // Guard the 0L UNSET sentinel only
                // (`albumId = newSong?.albumId ?: 0L` when the song row is unavailable),
                // NOT sign. Every synthetic albumId is strictly NEGATIVE
                // (FilesystemScanPolicy.fnv1aNegative → h.inv() of a non-negative is ≤ -1),
// and both ingest paths use that negative space. A `> 0L` guard would null
// every synthetic id, so the forward Refrain (topAlbums WHERE albumId IS NOT
// NULL) would count nothing. `!= 0L` keeps the
                // negative synthetic id and still excludes the unset sentinel.
                songId = newTrack.songId.takeIf { it != 0L },
                albumId = newTrack.albumId.takeIf { it != 0L },
                artistId = newTrack.artistId.takeIf { it.isNotEmpty() },
                deviceKey = state.currentDeviceKey,
                albumDisplayName = newTrack.albumDisplayName,
                albumDisplayArtist = newTrack.albumDisplayArtist,
                songFingerprint = newTrack.songFingerprint,
            )
        )
    }

    /**
     * Qualified-engagement gate using trackDeployedFrames.
     *
     * Returns `true` if the engagement qualified and a `whole_track` row was
     * inserted; `false` otherwise. Callers use the return value to decide
     * whether to fire the outside-mutex snapshotters (relic-art,
     * song-witness). Called exclusively from inside [closeMutex.withLock]
     * so the return value is visible to the caller before the mutex releases.
     */
    private suspend fun onTrackEnded(
        track: TrackInfo,
        pacing: PacingDiagnostics?,
        sr: Int?,
        now: Long,
        @Suppress("UNUSED_PARAMETER") hour: Int,
    ): Boolean {
        // Primary source: writer-local memo updated on every onSample —
        // immune to the engine's pacing-reset-before-tryEmit ordering on
        // the trackTransitions seam. Fall back to the
        // caller's pacing snapshot only when no sample was ever observed
        // for this track (cold-start edge: very short tracks where the
        // transition fires before any diag emission lands).
        val audibleFrames = if (state.lastObservedDeployedFrames > 0L) {
            state.lastObservedDeployedFrames
        } else {
            pacing?.trackDeployedFrames ?: 0L
        }
        val sampleRate = state.lastObservedSampleRate.takeIf { it > 0 }
            ?: sr?.takeIf { it > 0 }
            ?: track.sampleRateAtStart
        if (sampleRate <= 0) return false  // cannot derive gate without sample rate
        val audibleMs = audibleFrames * 1000L / sampleRate

// 45s-forgiveness gate — single criterion. Short tracks (≤45s) qualify
// on any nonzero play
        // (trackDurationMs - 45_000L ≤ 0 — accepted regression).
        val qualified = track.trackDurationMs > 0L &&
            audibleMs > 0L &&
            audibleMs >= track.trackDurationMs - 45_000L
        if (!qualified) return false  // transparent — no row, no streak effect

        val attrs = (if (state.bpPureThisSession) BP_PURE_BIT else 0L) or
            (if (state.convolverEverThisSession) CONVOLVER_BIT else 0L)

        val startTs = now - audibleMs
        dao.insert(
            SanctumEventEntity(
                startTs = startTs,
                endTs = now,
                dayKey = localDayKey(startTs),
                localHour = localHour(startTs),
                axis = "session", value = "whole_track", intValue = attrs,
                // Guard the 0L UNSET sentinel only,
                // not sign — synthetic albumIds are negative and must count toward the
                // forward Refrain. See the session_start stamp for the full rationale.
                songId = track.songId.takeIf { it != 0L },
                albumId = track.albumId.takeIf { it != 0L },
                artistId = track.artistId.takeIf { it.isNotEmpty() },
                deviceKey = state.currentDeviceKey,
                // Forward-denormalization — see TrackInfo.albumDisplayName KDoc.
                // This is the load-bearing Refrain row (topAlbums filters on
                // axis='session' value='whole_track'); the display string here is what
                // the Refrain resolves against when the frozen albumId later orphans.
                albumDisplayName = track.albumDisplayName,
                albumDisplayArtist = track.albumDisplayArtist,
                // See TrackInfo.songFingerprint KDoc.
                // This is the load-bearing Refrain row for the song axis; the
                // fingerprint here is what the resolver walks (fingerprint ->
                // logical_song -> membership -> current songId) when the frozen songId
                // later orphans.
                songFingerprint = track.songFingerprint,
            )
        )
        return true
    }

    /** Pause cleaves all axes. */
    private suspend fun onPausedChanged(paused: Boolean) {
        if (paused) {
            state.closeAllOpenAxisIntervals(nowMs(), dao)
        }
        // paused == false: don't auto-reopen. Next engine sample emission
        // will open axis intervals as values become non-null. The gap
        // between pause-close and next-sample-open IS the pause duration.
    }

    // Both run OUTSIDE closeMutex on sanctumWriterScope.launch blocks.
    // Track identity is passed as parameters (capturedSongId / capturedArtUri),
    // NOT read from state.currentTrack (null at call time).
    // Neither is a named exception in the closeMutex KDoc at SanctumWriter.kt:98.

    /**
     * Cornerstone reconciler — runs OUTSIDE [closeMutex] on a
     * [sanctumWriterScope].launch block, fired on every qualifying whole-track close.
     *
     * **The cornerstone is the listener's TRUE FIRST whole-track** (the earliest
     * `sanctum_events` row), NOT the first play observed after this infrastructure was
     * deployed. The event log post-dates by one schema version both the relic-art and
     * the song-witness tables, so the listener's true first may predate them. This
     * reconciler pulls the true first FROM THE PAST and lands its durable record in the
     * EXISTING infrastructure — no bespoke schema:
     *  - **song-witness (durable name):** [snapshotSongWitness] keyed to the true-first
     *    songId backfills its title/artist (by fingerprint) while the song still
     *    resolves, so the cornerstone name survives a future deletion. No-op if the
     *    song row is already gone (membership unresolvable — Open Hand).
     *  - **relic art (durable art):** the BLOB is reconciled to the true first's album
     *    art, REPLACING any stale first-since-infrastructure capture (via
     *    [SanctumRelicArtDao.upsert]). Decode failure / deleted song → null blob
     *    (Open Hand; the reducer then renders the cornerstone frameless).
     *
     * Idempotent: once the relic row IS the true-first song, the reconcile short-circuits.
     * The `capturedTs` is the true crossing (`startTs`), not wall-clock-now.
     *
     * **Not inside the mutex.** Bitmap decode + WebP encode must not extend the
     * [closeMutex] hold window. NOT a named exception in the KDoc at SanctumWriter.kt:98.
     *
     * @param capturedSongId The just-closed track's `songs.id` (mutex-captured). Used as
     *   the art-uri shortcut when it happens to be the true first.
     * @param capturedArtUri The just-closed track's `albumArtUri` (mutex-captured).
     */
    @VisibleForTesting
    internal suspend fun snapshotRelicArt(capturedSongId: Long, capturedArtUri: String?) {
        runCatching {
            // The true first = earliest whole-track event (includes the just-written row).
            val trueFirst = dao.firstWholeTrackRow() ?: return
            val trueFirstSongId = trueFirst.songId ?: return

            // Backfill the durable NAME into sanctum_song_witness, keyed to the true
            // first. Cheap idempotent upsert; no-op when the song row is already gone.
            snapshotSongWitness(trueFirstSongId)

            // Reconcile the relic ART to the true first. Short-circuit once it is that song.
            val existing = relicArtDao.getByRelicKey(RELIC_KEY_FIRST_SONG_WHOLE)
            if (existing != null && existing.songId == trueFirstSongId) return
            // Art uri: the just-closed track's uri when IT is the true first; otherwise
            // resolve the true-first song's row (null/deleted → null blob).
            val artUri = if (trueFirstSongId == capturedSongId) {
                capturedArtUri
            } else {
                songDao.findSongById(trueFirstSongId)?.albumArtUri
            }
            val blob = runCatching { decodeAndEncodeRelicArt(artUri) }.getOrNull()
            relicArtDao.upsert(
                SanctumRelicArtEntity(
                    relicKey = RELIC_KEY_FIRST_SONG_WHOLE,
                    songId = trueFirstSongId,
                    thumbnailBlob = blob,
                    capturedTs = trueFirst.startTs,
                )
            )
        }.onFailure {
            Log.w(TAG, "snapshotRelicArt (true-first reconcile) failed", it)
        }
    }

    /**
     * Decode [artUri] to a [Bitmap], scale to 256×256, and compress to WebP
     * bytes. Returns null if [artUri] is null, the file is unreadable, or any
     * step throws. Caller wraps this in `runCatching` and treats null as an
     * Open-Hand absence (inserts a null-blob row rather than skipping).
     */
    @VisibleForTesting
    internal fun decodeAndEncodeRelicArt(artUri: String?): ByteArray? {
        if (artUri == null) return null
        val isFilePath = artUri.startsWith("/")
        val stream = if (isFilePath) {
            val f = java.io.File(artUri)
            if (f.exists()) f.inputStream() else return null
        } else {
            appContext.contentResolver.openInputStream(Uri.parse(artUri)) ?: return null
        }
        val raw = stream.use { BitmapFactory.decodeStream(it) } ?: return null
        val scaled = Bitmap.createScaledBitmap(raw, 256, 256, true)
        if (scaled !== raw) raw.recycle()
        return ByteArrayOutputStream(16 * 1024).use { bos ->
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            if (!scaled.compress(format, 80, bos)) {
                scaled.recycle()
                return null
            }
            scaled.recycle()
            bos.toByteArray()
        }
    }

    /**
     * Song-witness snapshotter — runs OUTSIDE [closeMutex] on a
     * [sanctumWriterScope].launch block. Resolves the fingerprint for
     * [capturedSongId] via the two-query path
     * (`song_logical_membership → logical_song`), reads title/artist from
     * the current [SongEntity], and upserts a [SanctumSongWitnessEntity]
     * row keyed by fingerprint. Silently skips on missing membership row
     * (broken library state) or deleted [SongEntity] (Open Hand).
     *
     * **Not inside the mutex.** The two DAO round-trips must not extend the
     * [closeMutex] hold window. This is NOT a named exception in the KDoc
     * at SanctumWriter.kt:98.
     *
     * @param capturedSongId The `songs.id` captured inside the mutex before
     *   [WriterState.currentTrack] was set to null.
     */
    @VisibleForTesting
    internal suspend fun snapshotSongWitness(capturedSongId: Long) {
        runCatching {
            // Two-query fingerprint resolution: song_logical_membership → logical_song.
            // SongEntity does NOT carry a direct logical_song_id FK column.
            val membership = logicalSongDao.membershipForSong(capturedSongId)
                ?: return  // missing membership row — broken library state; Open Hand
            val fingerprint = logicalSongDao.fingerprintForLogicalSongId(membership.logicalSongId)
                ?: return  // logical_song row missing — Open Hand

            // Read title/artist from current SongEntity — may have changed since
            // mutex release; if deleted, silently skip per Open Hand.
            val song = songDao.findSongById(capturedSongId) ?: return

            songWitnessDao.upsertByFingerprint(
                SanctumSongWitnessEntity(
                    fingerprint = fingerprint,
                    title = song.title,
                    artist = song.artist,
                    lastWitnessTs = nowMs(),
                    lastWitnessedSongId = capturedSongId,
                )
            )
        }.onFailure {
            Log.w(TAG, "snapshotSongWitness failed for songId=$capturedSongId", it)
        }
    }

    /** Engine session end — flush per-track + close all axes. */
    private suspend fun onSessionCompleted(event: SessionCompletionEvent, sr: Int?) {
        val now = nowMs()
        val hour = localHour(now)
        val pacing = event.playbackDiagnostics.pacing

        // Claim-and-close critical section. The mutex holds
        // across onTrackEnded's suspending dao.insert; the resets happen before
        // the lock releases so racing collectors observe consistent post-close
        // state the moment they acquire.
        //
// No identity-guard here — close whatever is in state.currentTrack.
// Race II (deflation, <5% tail risk) is an accepted limitation: the
// user-invisible ~1-5% under-count does not justify a fix.
        //
        // Track-identity capture discipline:
        // same pattern as onTrackTransition — capture identity inside the mutex,
        // fire snapshotters outside.
        var capturedSongId = 0L
        var capturedArtUri: String? = null
        var closeWasQualified = false
        closeMutex.withLock {
            val prev = state.currentTrack
            if (prev != null) {
                capturedSongId = prev.songId
                capturedArtUri = prev.albumArtUri
                closeWasQualified = onTrackEnded(prev, pacing, sr, now, hour)  // suspends; mutex held
            }
            // Reset order normalised with onTrackTransition: memos first, then
            // currentTrack = null last (publish-post-close-state intent).
            state.lastObservedDeployedFrames = 0L
            state.lastObservedSampleRate = 0
            state.currentTrack = null
        }

        // Fire snapshotters OUTSIDE the mutex.
        if (closeWasQualified) {
            val snapSongId = capturedSongId
            val snapArtUri = capturedArtUri
            sanctumWriterScope.launch { snapshotRelicArt(snapSongId, snapArtUri) }
            sanctumWriterScope.launch { snapshotSongWitness(snapSongId) }
        }

        state.closeAllOpenAxisIntervals(now, dao)
    }

    /**
     * Per-axis transition driver. If [newValue] differs from the currently
     * open interval (or no interval is open), emit a close row for the
     * prior open interval (if any) and open a new one for [newValue]. If
     * [newValue] is null and an interval is open, close it without
     * reopening (a subsequent non-null value reopens at that point).
     *
     * No-op when [newValue] matches the current open value — this is the
     * "per-axis no-op on unchanged" property that obviates
     * distinctUntilChanged on the sample seam.
     *
     * **Remove-before-suspend ordering.**
     * `openIntervals.remove(axis)` MUST run BEFORE the suspending
     * `dao.insert(...)` below. Thread confinement on
     * `newSingleThreadContext("sanctum-writer")` does NOT imply mutual
     * exclusion across coroutine suspend points — a suspending function
     * yields the thread, letting other ready coroutines on the same
     * dispatcher observe and mutate the writer's confined state. If the
     * remove ran AFTER `dao.insert`, a racing
     * [WriterState.closeAllOpenAxisIntervals] (fired by
     * [onPausedChanged] or [onSessionCompleted] during the insert's
     * suspend window) would snapshot `openIntervals` while the entry
     * being closed is still present, and emit a SECOND close-row for
     * the same open interval — duplicate-pair rows differing only by
     * `endTs` (the two coroutines each captured `nowMs()` independently).
     * Removing first guarantees that any racing observer snapshots a
     * map without the entry, and the second close-row never fires.
     */
    private suspend fun advanceAxis(
        axis: String,
        newValue: String?,
        now: Long,
        @Suppress("UNUSED_PARAMETER") hour: Int,
        deviceKeyOverride: String? = null,
    ) {
        val openIntervals = state.openIntervals
        val current = openIntervals[axis]

        if (current?.value == newValue) return  // unchanged — no-op

        // Close prior open interval, if any.
        if (current != null) {
            // Remove FIRST — non-suspending
            // mutation, completes atomically within the confined non-
            // suspending region. After this line, any racing observer that
            // snapshots `openIntervals` will not see this entry. The local
            // `current` reference still carries the columns needed for the
            // close-row insert below.
            openIntervals.remove(axis)
            // Defensive: avoid persisting startTs == endTs intervals for
            // axes (would still satisfy `endTs >= startTs` but contributes
            // 0ms to sum-duration aggregates — wasteful row).
            if (now > current.startTs) {
                dao.insert(
                    SanctumEventEntity(
                        startTs = current.startTs,
                        endTs = now,
                        dayKey = localDayKey(current.startTs),
                        localHour = localHour(current.startTs),
                        axis = axis, value = current.value,
                        deviceKey = current.deviceKey,
                    )
                )
            }
        }

        // Open new interval if newValue is non-null.
        if (newValue != null) {
            openIntervals[axis] = OpenInterval(
                value = newValue,
                startTs = now,
                deviceKey = deviceKeyOverride ?: state.currentDeviceKey,
            )
        }
        // hour intentionally unused — localHour recomputed at close from startTs; param kept for call-site symmetry.
    }

    private fun codecOf(diag: PlaybackDiagnostics): String? =
        diag.source?.codec?.takeIf { it.isNotBlank() }

    private fun eqAxisValue(status: EqStatus): String? =
        when (status) {
            EqStatus.ACTIVE -> "ACTIVE"
            EqStatus.GAIN_STAGING_ONLY -> "GAIN_STAGING_ONLY"
            // FLAT / DISABLED / ABSENT — EQ not contributing.
            EqStatus.FLAT, EqStatus.DISABLED, EqStatus.ABSENT -> null
        }

    private fun computeRenderRoute(render: RenderTruth?): String? = renderRouteFor(render)

    private fun DeviceDiagnostics.toVidPid(): String =
        "%04x:%04x".format(this.vendorId, this.productId).uppercase()

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun localDayKey(ts: Long): String = SanctumTime.localDayKey(ts)

    private fun localHour(ts: Long): Int =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault())
            .hour

    /**
     * Per-session writer state. Confined to [sanctumWriterScope]; never
     * touched from any other coroutine.
     */
    private class WriterState {
        /** Currently-open per-axis intervals. Closed lazily on value change / pause / session end. */
        val openIntervals: MutableMap<String, OpenInterval> = mutableMapOf()

        /** True until any non-BP fidelity is observed during the current track. Reset on transition. */
        var bpPureThisSession: Boolean = true

        /** True once any convolver-active sample is observed during the current track. Reset on transition. */
        var convolverEverThisSession: Boolean = false

        /** Watermark seed from MAX(intValue) WHERE axis='fault' at bindEngine; advances per new error. */
        var lastFaultMaxId: Long = 0L

        /** Identity for the currently-playing track (null between tracks / pre-first-transition). */
        var currentTrack: TrackInfo? = null

        /** Most-recently observed deviceKey (VVVV:PPPP) for denormalised attribution. */
        var currentDeviceKey: String? = null

        /**
         * Last `pacing.trackDeployedFrames` observed on the per-sample
         * seam — primary input to [onTrackEnded]'s qualified-engagement
         * gate. Reset to 0L by [onTrackTransition] (after [onTrackEnded]
         * reads it) AND by [onSessionCompleted] (after [onTrackEnded]
         * reads it). Defends against the engine publishing
         * `setTrackOffsetFrames(newOffset)` synchronously BEFORE
         * `tryEmit(transitionEvent)` (QueueEventBridge.kt around
         * L1205-L1232), which would otherwise zero the prior track's
         * deployed-frames count by the time our trackTransitions handler
         * runs on the writer dispatcher.
         */
        var lastObservedDeployedFrames: Long = 0L

        /** Last positive sample rate observed alongside [lastObservedDeployedFrames]. */
        var lastObservedSampleRate: Int = 0

        /**
         * Emit close-rows for every open interval at [now], then clear.
         * Called on pause-enter and session-end. Same `startTs == endTs`
         * skip guard as [advanceAxis].
         */
        suspend fun closeAllOpenAxisIntervals(now: Long, dao: SanctumEventDao) {
            if (openIntervals.isEmpty()) return
            val snapshot = openIntervals.toMap()
            openIntervals.clear()
            for ((axis, oi) in snapshot) {
                if (now <= oi.startTs) continue
                dao.insert(
                    SanctumEventEntity(
                        startTs = oi.startTs,
                        endTs = now,
                        dayKey = SanctumTime.localDayKey(oi.startTs),
                        localHour = LocalDateTime.ofInstant(
                            Instant.ofEpochMilli(oi.startTs),
                            ZoneId.systemDefault(),
                        ).hour,
                        axis = axis, value = oi.value,
                        deviceKey = oi.deviceKey,
                    )
                )
            }
        }
    }

    private data class OpenInterval(
        val value: String,
        val startTs: Long,
        val deviceKey: String?,
    )

    private data class TrackInfo(
        val songId: Long,
        val albumId: Long,
        val artistId: String,
        val trackDurationMs: Long,
        val sampleRateAtStart: Int,
        /**
         * Album art URI captured at track-start time from [SongEntity.albumArtUri].
         * Null when no art is associated or the song row was unavailable.
         * Consumed by the relic-art snapshotter — captured here so the
         * snapshotter can read it AFTER [WriterState.currentTrack] is set to
         * null inside [closeMutex].
         */
        val albumArtUri: String? = null,
        /**
         * Album display name (title) captured at track-start from [SongEntity.album].
         * Forward-denormalized onto the
         * `whole_track` and `session_start` `sanctum_events` rows so the Refrain
         * survives a future album-identity re-key that orphans the frozen `albumId`.
         *
         * **Staleness caveat (by analogy):** this string reflects the album identity
         * AT WRITE TIME; a later retag does not update prior rows. Identical to the
         * denormalization-staleness tradeoff on
         * [com.voxmachinaaudio.player.share.SanctumArchive.SongWitnessRow]'s
         * `title`/`artist` fields, captured at last-witness rather than live-joined.
         * Null when the song row was unavailable at track-start.
         */
        val albumDisplayName: String? = null,
        /**
         * Album display artist captured at track-start from the ALBUM-IDENTITY
         * artist expression `albumArtist?.takeUnless{isBlank} ?: artist`, companion to [albumDisplayName]. The
         * Refrain album line renders `"$albumDisplayName — $albumDisplayArtist"`.
         *
         * **Why the identity-artist, not the raw per-track [SongEntity.artist]:**
         * this is the SAME second component that derives the row's `albumId` hash
         * (`album + U+001F + (albumArtist ?? artist)`; see the stamp-site comment at
         * the [TrackInfo] construction). Sourcing both display fields from the hash
         * components makes them constant within any `albumId` group, so `topAlbums'`
         * `MAX(displayName)`/`MAX(displayArtist)` resolve against the same constant
         * rather than splicing a title from one row with an artist from another. A
         * raw-`artist` stamp broke this for compilations (shared `albumArtist` → one
         * `albumId`, but per-track `artist` differs). Same staleness caveat as
         * [albumDisplayName].
         */
        val albumDisplayArtist: String? = null,
        /**
         * Song-identity stable-anchor stamp, captured at track-start. Computed inline via
         * [com.voxmachinaaudio.player.data.dedup.fingerprintOf] from the SAME
         * `(title, artist, durationMs)` triple that [SongEntity]-keyed
         * `logical_song.fingerprint` is built from — the write side and the read
         * side's `logical_song` lookup MUST share this one primitive (see
         * `SanctumEventEntity.songFingerprint` KDoc).
         *
         * **Live-tag truth, not a two-query round-trip.** Chosen over resolving the
         * fingerprint deferred/post-insert (the `snapshotSongWitness` two-query path
         * `song_logical_membership → logical_song`, which runs OUTSIDE the mutex and
         * would leave a null-stamp hole in the retag-before-regroup window). Stamping
         * inline at [TrackInfo] construction from the just-resolved [SongEntity]
         * closes that window: the fingerprint reflects the tag state the writer
         * actually observed at track-start, matching the [albumDisplayName] /
         * [albumDisplayArtist] precedent's live-tag-truth posture.
         *
         * Null when the song row was unavailable at track-start (same Open-Hand
         * posture as [albumDisplayName]).
         */
        val songFingerprint: String? = null,
    )

    companion object {
        private const val TAG = "SanctumWriter"

        /** `render_route` value of a modulated-DSD session. */
        internal const val ROUTE_DSD_MODULATED = "DSD_MODULATED"

        /**
         * Whether a session at [fidelity] stops being "BP pure" for the Sanctum's per-session flag.
         * Every tier but BIT_PERFECT and DIGITALLY_ATTENUATED breaks it, so a modulated session
         * ([RenderFidelity.DSD_MODULATED]) NEVER counts as bpPure, by construction.
         */
        internal fun breaksBpPure(fidelity: RenderFidelity): Boolean =
            fidelity != RenderFidelity.BIT_PERFECT && fidelity != RenderFidelity.DIGITALLY_ATTENUATED

        /**
         * The `render_route` axis value for a render truth, or null when there is no render.
         * A modulated session routes to [ROUTE_DSD_MODULATED] - never `DSD_NATIVE` (so it can
         * never feed `native_wire`, the strict subset of bp_path), never a PCM route.
         */
        internal fun renderRouteFor(render: RenderTruth?): String? =
            when (render) {
                null -> null
                is RenderTruth.DsdRender -> when (render.transportMode) {
                    DsdTransportMode.NATIVE -> "DSD_NATIVE"
                    DsdTransportMode.DOP -> "DSD_DOP"
                }
                is RenderTruth.ModulatedDsdRender -> ROUTE_DSD_MODULATED
                // Exhaustive per-variant branches (NOT `else`) so any future
                // PipelineDomain addition surfaces as a compile error here —
                // forces the render_route vocabulary to be revisited
                // rather than silently bucketed into PCM_FLOAT.
                is RenderTruth.PcmRender -> when (render.pipelineDomain) {
                    PipelineDomain.INTEGER_PASSTHROUGH -> "PCM_INTEGER"
                    PipelineDomain.FLOAT32 -> "PCM_FLOAT"
                    // DOP / DSD_NATIVE / DSD_MODULATED cannot legally appear under PcmRender
                    // (DsdRender / ModulatedDsdRender are the publishers for DSD-domain sessions),
                    // but enumerate them so the `when` is exhaustive and
                    // attribute defensively to PCM_FLOAT if ever observed.
                    PipelineDomain.DOP -> "PCM_FLOAT"
                    PipelineDomain.DSD_NATIVE -> "PCM_FLOAT"
                    PipelineDomain.DSD_MODULATED -> "PCM_FLOAT"
                }
            }

        // These constants feed recordOneShotIfAbsent / recordCodexXxviiRead (write path).
        // The DAO @Query annotations in SanctumEventDao.codexXxviiReadFlow and
        // SanctumEventDao.existsForAxisValue embed 'one_shot' / 'codex_xxvii_read'
        // as hardcoded SQL string literals — Room @Query cannot reference Kotlin
        // const val declarations. Parity is maintained BY CONVENTION: a rename here
        // must also update both DAO @Query strings manually. No compile-time check
        // enforces parity.

        /**
         * Axis string for the XXVII viewport-dwell one-shot event row.
         *
         * Convention-only coupling to DAO `@Query` literals — see block comment above.
         */
        private const val AXIS_ONE_SHOT = "one_shot"

        /**
         * Value string for the XXVII viewport-dwell read sentinel row.
         *
         * Convention-only coupling to DAO `@Query` literals — see block comment above.
         */
        private const val VALUE_CODEX_XXVII_READ = "codex_xxvii_read"

        /**
         * Value string for the reliquarium trace-completion one-shot sentinel row.
         *
         * **Convention-only coupling** to the `@Query` literal in
         * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow]:
         * Room `@Query` cannot reference Kotlin `const val` declarations, so the SQL
         * string `'reliquarium_traced'` is duplicated in that annotation. If this
         * constant is renamed, the DAO `@Query` must also be updated manually — there
         * is no compile-time check.
         */
        internal const val VALUE_RELIQUARIUM_TRACED = "reliquarium_traced"

        /**
         * Versioned cleanup-flag key.
         * Stored in the `sanctum_maintenance` SharedPreferences file. The
         * `v1` suffix reserves the namespace for any future startup-
         * maintenance pass without colliding with this one-shot dedup.
         */
        private const val PREF_DEDUP_CLEANUP_V1 = "sanctum_dupe_cleanup_v1"

        @Volatile
        private var INSTANCE: SanctumWriter? = null

        /**
         * Double-checked-locking singleton accessor; mirrors
         * [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance].
         */
        fun getInstance(context: Context): SanctumWriter =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: SanctumWriter(context.applicationContext).also { INSTANCE = it }
            }

        /**
         * Test-only teardown seam.
         *
         * **Why this exists.** [getInstance] is a true process-lifetime singleton by
         * design (production never tears it down). A leaked [sanctumWriterThread]
         * (`newSingleThreadContext`, a real un-joined OS thread) from one Robolectric
         * test class's [SanctumWriter] instance holds a stale reference into that class's
         * Robolectric-shadowed SQLite connection pool, and a subsequent test class's
         * `AppDatabase.clearAllTables()` intermittently throws
         * `IllegalStateException: Illegal connection pointer` when Robolectric's shadow
         * layer's pointer registry (not classloader-scoped) is touched by both the leaked
         * thread and the fresh test class concurrently.
         *
         * **What this does.** Shuts down [sanctumWriterThread] (closing the coroutine
         * dispatcher's backing thread) and clears [INSTANCE], so the NEXT [getInstance]
         * call constructs a fresh [SanctumWriter] bound to whatever [AppDatabase]
         * instance is current at that time. Test-only: no production call site exists
         * or should ever be added — production relies on [SanctumWriter] living for the
         * process lifetime.
         *
         * **Call from `@After` in any Robolectric test that constructs a
         * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel] against the
         * real [getInstance] singleton**, so the next such test class in the same JVM
         * fork starts from a well-formed state, not a leaked one.
         */
        @VisibleForTesting
        internal fun resetForTest() {
            synchronized(this) {
                INSTANCE?.sanctumWriterThread?.close()
                INSTANCE = null
            }
        }

        /**
         * Test-only factory: bypasses the process singleton and accepts a
         * caller-provided [AppDatabase] (typically an in-memory Room
         * database). Paired with [bindEngineFlows] to drive the four
         * engine-collector seams from instrumented tests without
         * constructing a real [PlaybackEngine]. See
         * `SanctumWriterBindEngineTest`.
         *
         * Accepts optional DAO overrides for the snapshotters so unit tests
         * can inject fakes without a full Room database.
         */
        @VisibleForTesting
        internal fun newTestInstance(
            context: Context,
            database: AppDatabase,
            relicArtDao: SanctumRelicArtDao? = null,
            songWitnessDao: SanctumSongWitnessDao? = null,
            logicalSongDao: LogicalSongDao? = null,
        ): SanctumWriter = SanctumWriter(
            context.applicationContext,
            database,
            relicArtDaoOverride = relicArtDao,
            songWitnessDaoOverride = songWitnessDao,
            logicalSongDaoOverride = logicalSongDao,
        )

        /** `relicKey` value for the Tier-1 cornerstone relic slot (first whole-track play). */
        const val RELIC_KEY_FIRST_SONG_WHOLE = "first_song_whole"

    }
}

/**
 * Adapt this [SanctumWriter] as a [com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter].
 *
 * The returned emitter delegates the three heretical-emission helpers to this writer's
 * implementations, allowing [com.voxmachinaaudio.player.heretical.HereticalLifecycleManager]
 * to accept the interface rather than a concrete [SanctumWriter] — enabling pure-JVM unit
 * tests to inject a fake emitter without an Android `Context` or Room database.
 *
 * This function lives in `data.sanctum` (not `heretical/`) so the import direction is
 * data→heretical, which does NOT violate the C1 segregation invariant (only heretical→engine
 * and heretical→audio are forbidden).
 */
fun SanctumWriter.asHereticalEmitter(): com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter =
    object : com.voxmachinaaudio.player.heretical.HereticalSanctumEmitter {
        override fun recordHereticalListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            sourceFormatLabel: String?,
        ) = this@asHereticalEmitter.recordHereticalListening(startTs, endTs, deviceKey, sourceFormatLabel)

        override fun recordHereticalSessionStart(ts: Long, deviceKey: String?) =
            this@asHereticalEmitter.recordHereticalSessionStart(ts, deviceKey)

        override fun recordHereticalCompletion(naturalEosTs: Long, songId: Long?, deviceKey: String?) =
            this@asHereticalEmitter.recordHereticalCompletion(naturalEosTs, songId, deviceKey)

        override fun recordPenitentSessionStart(ts: Long, deviceKey: String?) =
            this@asHereticalEmitter.recordPenitentSessionStart(ts, deviceKey)

        override fun recordPenitentListening(
            startTs: Long,
            endTs: Long,
            deviceKey: String?,
            grantState: com.voxmachinaaudio.player.heretical.PenitentGrantState,
            sourceFormatLabel: String?,
        ) = this@asHereticalEmitter.recordPenitentListening(startTs, endTs, deviceKey, grantState, sourceFormatLabel)

        override fun recordPenitentCompletion(
            naturalEosTs: Long,
            songId: Long?,
            deviceKey: String?,
            grantState: com.voxmachinaaudio.player.heretical.PenitentGrantState,
        ) = this@asHereticalEmitter.recordPenitentCompletion(naturalEosTs, songId, deviceKey, grantState)
    }
