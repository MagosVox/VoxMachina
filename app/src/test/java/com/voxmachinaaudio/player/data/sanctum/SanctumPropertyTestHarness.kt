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

package com.voxmachinaaudio.player.data.sanctum

import kotlin.random.Random

/**
 * SanctumPropertyTestHarness — event-generator and stateful Writer simulation for
 * Sanctum invariant property testing under the Rite of the Tributary Sanctum
 * event-log spine (rev6.4.1).
 *
 * ## Purpose
 *
 * Property tests don't enumerate specific scenarios — they generate scenarios and
 * assert invariants hold across the generated space. This harness provides:
 *
 *  1. A deterministic [WriterEventSequence] generator seeded by a [Long] —
 *     identical seeds reproduce identical sequences, making failures reproducible
 *     without full shrinking.
 *
 *  2. A [SimulatedWriterState] that replays event sequences through a faithful
 *     in-process analog of [SanctumWriter]'s `WriterState` machine
 *     (per-axis open-interval slots, per-session BP/Convolver flags, fault
 *     watermark, drain-swap memo) and emits the same `SanctumEventEntity`-shaped
 *     rows the live writer would persist. No Room, no coroutines, no Android.
 *
 *  3. A [SequenceShrinker] that, given a failing [WriterEventSequence],
 *     binary-searches for the minimum-reproducing subsequence that still
 *     violates a given invariant predicate.
 *
 * ## Architecture note — pure-function scope
 *
 * Per [memory/feedback_no_async_integration_tests_for_diagnostic_ui.md]: UI state
 * machines observing session lifecycle StateFlows are flaky-by-design across
 * runTest/Turbine choices. This harness stays in pure-function territory; the
 * androidTest DAO suite covers Room integration.
 *
 * ## Concurrency note
 *
 * The harness runs single-threaded. [SimulatedWriterState] is NOT thread-safe by
 * design — it models the single-threaded serialization enforced by
 * [SanctumWriter]'s `Dispatchers.IO.limitedParallelism(1)` scope.
 */

// ---------------------------------------------------------------------------
// Emitted row (simplified analog of SanctumEventEntity)
// ---------------------------------------------------------------------------

/**
 * One emitted row from the simulated writer. Matches the surface columns of
 * `SanctumEventEntity` that property invariants actually inspect; identity
 * columns (songId/albumId/artistId/dayKey/localHour) are elided.
 */
data class SimulatedEventRow(
    val startTs: Long,
    val endTs: Long,
    val axis: String,
    val value: String,
    val intValue: Long? = null,
    val deviceKey: String? = null,
)

// ---------------------------------------------------------------------------
// Event model
// ---------------------------------------------------------------------------

/**
 * Abstract events the spine-writer collectors can observe. Maps to the four
 * declared seams (engine sample, trackTransitions, sessionCompleted,
 * sessionPaused) plus the three direct call-site helpers (UI gesture, library
 * scan, faults observed via engine sample).
 */
sealed class WriterEvent {

    /**
     * One playback diagnostic sample. The writer's onSample handler advances
     * every per-axis slot from this snapshot.
     */
    data class Sample(
        val fidelity: String?,           // "BIT_PERFECT" | "LOSSLESS_PROCESSING" | "DSP_ACTIVE" | …
        val renderRoute: String?,        // "PCM_INTEGER" | "PCM_FLOAT" | "DSD_NATIVE" | "DSD_DOP"
        val codec: String?,              // "FLAC" | "WAV" | "DSD" | …
        val deviceKey: String?,
        val eqValue: String?,            // "ACTIVE" | "GAIN_STAGING_ONLY" | null
        val resampled: Boolean?,
        val bitDepth: Int?,
        val deviceName: String?,
        val convolverActive: Boolean = false,
        val deployedFrames: Long = 0L,
        val sampleRate: Int = 0,
        val dwellMs: Long = 1_000L,      // wall-clock advance for this sample
    ) : WriterEvent()

    /**
     * Track boundary. Closes the prior track (firing the qualified-engagement
     * gate against the last-observed deployed-frames memo) and opens a new one.
     */
    data class TrackTransition(
        val newSongId: Long,
        val newTrackDurationMs: Long,
        val newAlbumId: Long? = null,
        val newArtistId: String? = null,
        /**
         * Cold-start sample-rate fallback — mirrors `SanctumWriter.TrackInfo
         * .sampleRateAtStart` (the third fallback in the writer's three-tier
         * chain). Default 0 = "no cold-start fallback available," matching
         * the live writer when the transition fires before any sample has
         * landed and `engine.currentSampleRateHz` is also unset.
         */
        val sampleRateAtStart: Int = 0,
    ) : WriterEvent()

    /** Pause → true cleaves every open axis at the pause timestamp. */
    object PauseStart : WriterEvent()

    /** Pause → false. NO auto-reopen; the next Sample reopens axes. */
    object PauseEnd : WriterEvent()

    /**
     * Engine session completed; flushes the open track + closes all axes.
     *
     * The simulator models the call-site sample-rate (real writer's
     * `engine.currentSampleRateHz` argument) as 0 = engine quiescent at
     * session end. The three-tier fallback chain in
     * [SimulatedWriterState.emitSessionRowIfQualified] therefore falls
     * through the second tier and only resolves a sample rate via the
     * per-sample memo (first tier) or [CurrentTrack.sampleRateAtStart]
     * (third tier).
     */
    object SessionCompleted : WriterEvent()

    /** New engine errors observed (id ordered). Watermark only counts id > seed. */
    data class EngineErrors(val errorIds: List<Long>) : WriterEvent()

    /** UI gesture row insert (value in {"integrity_open","codex_view","ten_taps"}). */
    data class UiGesture(val value: String) : WriterEvent()

    /** Library scan completion — emits three rows (total, lossless ratio, dsd ratio). */
    data class LibraryScan(
        val totalSongs: Long,
        val losslessBp: Int,
        val dsdBp: Int,
    ) : WriterEvent()
}

/** An ordered sequence of events with its generating seed (for reproduction). */
data class WriterEventSequence(val seed: Long, val events: List<WriterEvent>)

// ---------------------------------------------------------------------------
// Sequence generator
// ---------------------------------------------------------------------------

/**
 * Generates a pseudo-random [WriterEventSequence] from [seed]. Distribution
 * exercises the full seam space declared by the Tributary Sanctum rite.
 */
object WriterEventGenerator {

    private val FIDELITIES = listOf(
        "BIT_PERFECT", "DIGITALLY_ATTENUATED",
        "LOSSLESS_PROCESSING", "LOSSLESS_PROCESSING_ATT",
        "DSP_ACTIVE", "DSP_ACTIVE_ATT",
    )
    private val RENDER_ROUTES = listOf("PCM_INTEGER", "PCM_FLOAT", "DSD_NATIVE", "DSD_DOP")
    private val CODECS = listOf("FLAC", "WAV", "DSD", "ALAC", "MP3", "AAC")
    private val DEVICE_KEYS = listOf("152A:8750", "ABCD:EF01", "0BDA:0X01")
    private val DEVICE_NAMES = listOf("Topping E50", "iFi Diablo", "FiiO BTR7")
    private val EQ_VALUES = listOf<String?>(null, "ACTIVE", "GAIN_STAGING_ONLY")
    private val UI_GESTURES = listOf("integrity_open", "codex_view", "ten_taps")

    fun generate(seed: Long, length: Int = 40): WriterEventSequence {
        val rng = Random(seed)
        val events = mutableListOf<WriterEvent>()
        var nextErrorId = 1L
        var nextSongId = 1L

        repeat(length) {
            when (rng.nextInt(100)) {
                in 0..49 -> events += randomSample(rng)
                in 50..64 -> events += WriterEvent.TrackTransition(
                    newSongId = nextSongId++,
                    newTrackDurationMs = rng.nextLong(30_000L, 600_000L),
                    newAlbumId = if (rng.nextBoolean()) rng.nextLong(1L, 100L) else null,
                    newArtistId = if (rng.nextBoolean()) "artist_${rng.nextInt(20)}" else null,
                )
                in 65..69 -> events += WriterEvent.PauseStart
                in 70..74 -> events += WriterEvent.PauseEnd
                in 75..78 -> events += WriterEvent.SessionCompleted
                in 79..87 -> {
                    val count = rng.nextInt(1, 4)
                    val ids = (0 until count).map { nextErrorId++ }
                    events += WriterEvent.EngineErrors(ids)
                }
                in 88..92 -> events += WriterEvent.UiGesture(UI_GESTURES[rng.nextInt(UI_GESTURES.size)])
                else -> events += WriterEvent.LibraryScan(
                    totalSongs = rng.nextLong(0L, 10_000L),
                    losslessBp = rng.nextInt(0, 10_000),
                    dsdBp = rng.nextInt(0, 10_000),
                )
            }
        }
        return WriterEventSequence(seed = seed, events = events)
    }

    private fun randomSample(rng: Random): WriterEvent.Sample {
        val deviceKey = if (rng.nextBoolean()) DEVICE_KEYS[rng.nextInt(DEVICE_KEYS.size)] else null
        return WriterEvent.Sample(
            fidelity = if (rng.nextBoolean()) FIDELITIES[rng.nextInt(FIDELITIES.size)] else null,
            renderRoute = if (rng.nextBoolean()) RENDER_ROUTES[rng.nextInt(RENDER_ROUTES.size)] else null,
            codec = if (rng.nextBoolean()) CODECS[rng.nextInt(CODECS.size)] else null,
            deviceKey = deviceKey,
            eqValue = EQ_VALUES[rng.nextInt(EQ_VALUES.size)],
            resampled = if (rng.nextBoolean()) rng.nextBoolean() else null,
            bitDepth = if (rng.nextBoolean()) listOf(16, 24, 32).random(rng) else null,
            deviceName = if (deviceKey != null && rng.nextBoolean())
                DEVICE_NAMES[rng.nextInt(DEVICE_NAMES.size)] else null,
            convolverActive = rng.nextInt(10) == 0,
            deployedFrames = rng.nextLong(0L, 480_000L),
            sampleRate = listOf(44_100, 48_000, 96_000, 192_000).random(rng),
            dwellMs = rng.nextLong(100L, 5_000L),
        )
    }
}

// ---------------------------------------------------------------------------
// Simulated state — faithful in-process analog of SanctumWriter.WriterState
// ---------------------------------------------------------------------------

/**
 * In-process simulation of the writer's mutable state. Models:
 *  - Per-axis open intervals (`openIntervals[axis] = OpenAxisInterval`).
 *  - Per-session BP-pure / Convolver-ever flags. Reset ONLY on track transition;
 *    session-completed does NOT reset these flags. (Session-completed resets the
 *    pacing memo + open intervals + currentTrack; the BP/Convolver flags become
 *    clean only when the subsequent track-transition opens the next track.)
 *  - Fault watermark (only `id > lastFaultMaxId` emits).
 *  - Drain-swap memo (`lastObservedDeployedFrames` / `lastObservedSampleRate`
 *    updated per sample; read by onTrackEnded; reset by both onTrackTransition
 *    AND onSessionCompleted after onTrackEnded reads — fixup-3 reset symmetry).
 *  - 45s-forgiveness gate plus the `audibleMs > 0L` third conjunct.
 *  - In-memory open intervals — never persisted until close.
 *
 * Emits [SimulatedEventRow] entries into [emittedRows] mirroring the live
 * writer's DAO inserts so invariant predicates can inspect the spine output.
 */
class SimulatedWriterState(
    initialFaultWatermark: Long = 0L,
    private val startWallMs: Long = 1_748_000_000_000L,
) {

    val emittedRows: MutableList<SimulatedEventRow> = mutableListOf()

    // ── public read surfaces used by invariants ──
    val sessionRows: List<SimulatedEventRow>
        get() = emittedRows.filter { it.axis == "session" && it.value == "whole_track" }
    val sessionStartRows: List<SimulatedEventRow>
        get() = emittedRows.filter { it.axis == "session_start" }
    val fidelityRows: List<SimulatedEventRow>
        get() = emittedRows.filter { it.axis == "fidelity" }
    val faultRows: List<SimulatedEventRow>
        get() = emittedRows.filter { it.axis == "fault" }

    // ── internal state ──
    private val openIntervals: MutableMap<String, OpenAxisInterval> = mutableMapOf()
    private var bpPureThisSession: Boolean = true
    private var convolverEverThisSession: Boolean = false
    private var lastFaultMaxId: Long = initialFaultWatermark
    private var currentTrack: CurrentTrack? = null
    private var currentDeviceKey: String? = null
    private var lastObservedDeployedFrames: Long = 0L
    private var lastObservedSampleRate: Int = 0
    private var paused: Boolean = false
    private var wallMs: Long = startWallMs

    // ── visibility into reset semantics for white-box invariants ──
    val currentBpPureFlag: Boolean get() = bpPureThisSession
    val currentConvolverFlag: Boolean get() = convolverEverThisSession
    val currentDeployedFramesMemo: Long get() = lastObservedDeployedFrames
    val currentSampleRateMemo: Int get() = lastObservedSampleRate
    val currentFaultWatermark: Long get() = lastFaultMaxId

    fun dispatch(event: WriterEvent) {
        when (event) {
            is WriterEvent.Sample -> onSample(event)
            is WriterEvent.TrackTransition -> onTrackTransition(event)
            WriterEvent.PauseStart -> onPaused(true)
            WriterEvent.PauseEnd -> onPaused(false)
            WriterEvent.SessionCompleted -> onSessionCompleted()
            is WriterEvent.EngineErrors -> onEngineErrors(event)
            is WriterEvent.UiGesture -> onUiGesture(event)
            is WriterEvent.LibraryScan -> onLibraryScan(event)
        }
    }

    // ── handlers ──

    private fun onSample(s: WriterEvent.Sample) {
        val now = advance(s.dwellMs)
        if (paused) return  // pause-cleave silence — handler is a no-op while paused.

        // Drain-swap memo update — every sample updates the per-track memo.
        if (s.deployedFrames > 0L) lastObservedDeployedFrames = s.deployedFrames
        if (s.sampleRate > 0) lastObservedSampleRate = s.sampleRate

        currentDeviceKey = s.deviceKey

        // Per-axis transitions.
        advanceAxis("fidelity", s.fidelity, now)
        advanceAxis("render_route", s.renderRoute, now)
        advanceAxis("codec", s.codec, now)
        advanceAxis("device", s.deviceKey, now)
        advanceAxis("eq", s.eqValue, now)
        advanceAxis("resampled", if (s.resampled == true) "true" else null, now)
        advanceAxis("bitdepth", s.bitDepth?.takeIf { it >= 16 }?.toString(), now)
        advanceAxis(
            "device_name",
            s.deviceName?.takeIf { it.isNotBlank() },
            now,
            deviceKeyOverride = s.deviceKey,
        )

        // Per-session flag updates — bit-perfect fidelity vocabulary mirrors
        // the live writer (BIT_PERFECT + DIGITALLY_ATTENUATED both preserve BP).
        s.fidelity?.let { fid ->
            if (fid != "BIT_PERFECT" && fid != "DIGITALLY_ATTENUATED") {
                bpPureThisSession = false
            }
        }
        if (s.convolverActive) convolverEverThisSession = true
    }

    private fun onTrackTransition(t: WriterEvent.TrackTransition) {
        val now = advance(1_000L)

        // Close the prior track — onTrackEnded reads from the memo (NOT the
        // transition's cold-start fallback, which is irrelevant here).
        currentTrack?.let { prev -> emitSessionRowIfQualified(prev, now) }

        // Reset the memo AFTER onTrackEnded read it but BEFORE the next sample.
        lastObservedDeployedFrames = 0L
        lastObservedSampleRate = 0

        // Open the new track + reset per-session flags.
        currentTrack = CurrentTrack(
            songId = t.newSongId,
            albumId = t.newAlbumId,
            artistId = t.newArtistId,
            trackDurationMs = t.newTrackDurationMs,
            sampleRateAtStart = t.sampleRateAtStart,
        )
        bpPureThisSession = true
        convolverEverThisSession = false

        // session_start row.
        emit(
            SimulatedEventRow(
                startTs = now, endTs = now,
                axis = "session_start", value = "1",
                deviceKey = currentDeviceKey,
            )
        )
    }

    private fun onPaused(p: Boolean) {
        val now = advance(50L)
        paused = p
        if (p) closeAllOpenAxisIntervals(now)
        // p == false: do NOT auto-reopen; next onSample opens axes from samples.
    }

    private fun onSessionCompleted() {
        val now = advance(50L)
        currentTrack?.let { emitSessionRowIfQualified(it, now) }
        currentTrack = null
        // Memo reset AFTER onTrackEnded read it (fixup-3).
        lastObservedDeployedFrames = 0L
        lastObservedSampleRate = 0
        closeAllOpenAxisIntervals(now)
    }

    private fun onEngineErrors(e: WriterEvent.EngineErrors) {
        val now = advance(50L)
        // Pause guard mirrors SanctumWriter: fault emission lives inside
        // onSample(), which returns early when sessionPaused.value is true
        // (the engine-sample collector guard at SanctumWriter.kt:317). While
        // paused, the simulator must drop fault dispatches just as the live
        // writer never observes them. (Wall-clock still advances so post-
        // resume ordering remains intact.)
        if (paused) return
        for (id in e.errorIds) {
            if (id > lastFaultMaxId) {
                emit(
                    SimulatedEventRow(
                        startTs = now, endTs = now,
                        axis = "fault", value = "err_$id", intValue = id,
                        deviceKey = currentDeviceKey,
                    )
                )
                lastFaultMaxId = id
            }
        }
    }

    private fun onUiGesture(u: WriterEvent.UiGesture) {
        val now = advance(50L)
        emit(SimulatedEventRow(startTs = now, endTs = now, axis = "ui_gesture", value = u.value))
    }

    private fun onLibraryScan(s: WriterEvent.LibraryScan) {
        val now = advance(50L)
        emit(SimulatedEventRow(startTs = now, endTs = now, axis = "library_scan_total",
            value = s.totalSongs.toString(), intValue = s.totalSongs))
        emit(SimulatedEventRow(startTs = now, endTs = now, axis = "library_scan_lossless_ratio",
            value = s.losslessBp.toString(), intValue = s.losslessBp.toLong()))
        emit(SimulatedEventRow(startTs = now, endTs = now, axis = "library_scan_dsd_ratio",
            value = s.dsdBp.toString(), intValue = s.dsdBp.toLong()))
    }

    // ── machinery ──

    /**
     * Mirrors production `SanctumWriter.advanceAxis` shape pre-G1 (Rite of
     * the Confined Witness): emit-then-remove ordering. The harness is fully
     * synchronous (no `dao.insert` suspend point — emit is a direct list
     * append), so the ordering is functionally equivalent here; the harness
     * has never been vulnerable to the production race the G1 reorder
     * closes. Production fires remove-then-suspend-insert to guarantee
     * race-freedom under concurrent observer pressure (a racing
     * `closeAllOpenAxisIntervals` during the insert's suspend window).
     * See `memory/completed/campaign_rite_of_the_confined_witness.md` G3 +
     * `feedback_audit_scope_includes_test_sources`.
     */
    private fun advanceAxis(
        axis: String,
        newValue: String?,
        now: Long,
        deviceKeyOverride: String? = null,
    ) {
        val current = openIntervals[axis]
        if (current?.value == newValue) return

        if (current != null) {
            if (now > current.startTs) {
                emit(
                    SimulatedEventRow(
                        startTs = current.startTs, endTs = now,
                        axis = axis, value = current.value, deviceKey = current.deviceKey,
                    )
                )
            }
            openIntervals.remove(axis)
        }
        if (newValue != null) {
            openIntervals[axis] = OpenAxisInterval(
                value = newValue, startTs = now,
                deviceKey = deviceKeyOverride ?: currentDeviceKey,
            )
        }
    }

    private fun closeAllOpenAxisIntervals(now: Long) {
        if (openIntervals.isEmpty()) return
        val snap = openIntervals.toMap()
        openIntervals.clear()
        for ((axis, oi) in snap) {
            if (now <= oi.startTs) continue
            emit(
                SimulatedEventRow(
                    startTs = oi.startTs, endTs = now,
                    axis = axis, value = oi.value, deviceKey = oi.deviceKey,
                )
            )
        }
    }

    private fun emitSessionRowIfQualified(track: CurrentTrack, now: Long) {
        // Three-tier sample-rate fallback chain — mirrors SanctumWriter
        // .onTrackEnded:489-496. Tier 1: per-sample memo (preferred). Tier 2:
        // the call-site `sr` arg (engine.currentSampleRateHz at the moment
        // of transition / session-completion). Tier 3: the cold-start
        // fallback captured at track-open (CurrentTrack.sampleRateAtStart).
        // Simulator's tier 2 is implicitly 0 (= unset) since the event
        // model does not carry a per-call-site sr; tier 1 → tier 3 still
        // exercises the meaningful asymmetry.
        val sr = lastObservedSampleRate.takeIf { it > 0 }
            ?: track.sampleRateAtStart.takeIf { it > 0 }
            ?: return
        val audibleFrames = lastObservedDeployedFrames
        val audibleMs = audibleFrames * 1000L / sr

        val qualified = track.trackDurationMs > 0L &&
            audibleMs > 0L &&
            audibleMs >= track.trackDurationMs - 45_000L
        if (!qualified) return

        val attrs = (if (bpPureThisSession) BP_PURE_BIT else 0L) or
            (if (convolverEverThisSession) CONVOLVER_BIT else 0L)
        val startTs = now - audibleMs
        emit(
            SimulatedEventRow(
                startTs = startTs, endTs = now,
                axis = "session", value = "whole_track", intValue = attrs,
                deviceKey = currentDeviceKey,
            )
        )
    }

    private fun emit(row: SimulatedEventRow) {
        emittedRows += row
    }

    private fun advance(ms: Long): Long {
        wallMs += ms
        return wallMs
    }
}

internal data class OpenAxisInterval(
    val value: String,
    val startTs: Long,
    val deviceKey: String?,
)

internal data class CurrentTrack(
    val songId: Long,
    val albumId: Long?,
    val artistId: String?,
    val trackDurationMs: Long,
    /** Cold-start sample-rate fallback; mirrors `SanctumWriter.TrackInfo.sampleRateAtStart`. */
    val sampleRateAtStart: Int = 0,
)

// ---------------------------------------------------------------------------
// Sequence shrinker
// ---------------------------------------------------------------------------

/**
 * Binary-search shrinker: given a failing [WriterEventSequence], returns the
 * smallest contiguous subsequence (or sparse subset via delta-debugging) that
 * still causes [invariantPredicate] to return false.
 */
object SequenceShrinker {

    fun shrink(
        sequence: WriterEventSequence,
        invariantPredicate: (WriterEventSequence) -> Boolean,
        maxIterations: Int = 100,
    ): WriterEventSequence {
        var current = sequence
        var iterations = 0
        while (iterations < maxIterations && current.events.size > 1) {
            val candidate = tryShrink(current, invariantPredicate) ?: break
            if (candidate.events.size >= current.events.size) break
            current = candidate
            iterations++
        }
        return current
    }

    private fun tryShrink(
        seq: WriterEventSequence,
        invariantPredicate: (WriterEventSequence) -> Boolean,
    ): WriterEventSequence? {
        val events = seq.events
        val mid = events.size / 2

        val firstHalf = seq.copy(events = events.subList(0, mid))
        if (!invariantPredicate(firstHalf)) return firstHalf

        val secondHalf = seq.copy(events = events.subList(mid, events.size))
        if (!invariantPredicate(secondHalf)) return secondHalf

        for (i in events.indices) {
            val withoutI = seq.copy(events = events.toMutableList().also { it.removeAt(i) })
            if (!invariantPredicate(withoutI)) return withoutI
        }
        return null
    }
}

// ---------------------------------------------------------------------------
// Invariant assertion helpers
// ---------------------------------------------------------------------------

/**
 * Evaluates core spine invariants against a [SimulatedWriterState]'s emitted
 * row set. Returns a list of violation messages; empty list = all hold.
 *
 * Invariants checked:
 *  - INV-1 every row has `endTs >= startTs` (point events allowed; close rows must
 *    have `endTs > startTs` per advanceAxis guard).
 *  - INV-2 `whole_track` session count never exceeds `session_start` count
 *    (every qualified session ended its track first; the start row precedes it).
 *  - INV-3 monotonic fault-id watermark: each new fault row carries a strictly
 *    greater `intValue` than the prior fault row.
 *  - INV-4 axis vocabulary closure: every emitted axis is in the declared
 *    closed vocabulary.
 *  - INV-5 axis='session' intValue is non-null and uses only the declared bits
 *    (BP_PURE=1, CONVOLVER_BIT=2; mask 0b11) — for session axis only; see
 *    SanctumEventEntity KDoc for per-axis intValue semantics.
 */
fun checkInvariants(state: SimulatedWriterState): List<String> {
    val violations = mutableListOf<String>()

    for ((i, row) in state.emittedRows.withIndex()) {
        if (row.endTs < row.startTs) {
            violations += "INV-1 row#$i endTs=${row.endTs} < startTs=${row.startTs} (axis=${row.axis})"
        }
    }

    if (state.sessionRows.size > state.sessionStartRows.size) {
        violations += "INV-2 whole_track sessions=${state.sessionRows.size} > " +
            "session_start rows=${state.sessionStartRows.size}"
    }

    var prevFaultId = Long.MIN_VALUE
    for (row in state.faultRows) {
        val id = row.intValue ?: -1L
        if (id <= prevFaultId) {
            violations += "INV-3 non-monotonic fault watermark: id=$id after prev=$prevFaultId"
        }
        prevFaultId = id
    }

    val allowedAxes = setOf(
        "session_start", "session", "fidelity", "render_route", "codec",
        "device", "device_name", "eq", "resampled", "bitdepth",
        "ui_gesture", "library_scan_total", "library_scan_lossless_ratio",
        "library_scan_dsd_ratio", "fault",
    )
    for (row in state.emittedRows) {
        if (row.axis !in allowedAxes) {
            violations += "INV-4 unknown axis '${row.axis}'"
        }
    }

    for (row in state.sessionRows) {
        val attrs = row.intValue ?: -1L
        if (attrs < 0L) {
            violations += "INV-5 axis='session' row missing intValue"
        } else if ((attrs and 0b11L.inv()) != 0L) {
            violations += "INV-5 axis='session' intValue=$attrs uses bits outside the declared 0b11 mask"
        }
    }

    return violations
}

/**
 * Replays a [WriterEventSequence] through a fresh [SimulatedWriterState] and
 * returns the final state.
 */
fun replaySequence(seq: WriterEventSequence): SimulatedWriterState {
    val state = SimulatedWriterState()
    for (event in seq.events) state.dispatch(event)
    return state
}
