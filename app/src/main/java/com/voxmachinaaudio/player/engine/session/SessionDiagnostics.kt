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

package com.voxmachinaaudio.player.engine.session

/**
 * Result of CS_CLOCK_VALID_CONTROL polling after SET_CUR.
 */
enum class ClockValidPollResult {
    /** Device confirmed clock is locked. */
    VALID,
    /** Device gave at least one real (non-STALL, non-zero-length) `bValid=0` reading. */
    NOT_VALID,
    /**
     * Either of two distinct facts, both non-fatal and both meaning "no poll data was
     * obtained":
     * 1. The descriptor declares `CS_CLOCK_VALID_CONTROL` absent (D3:D2 = `00`) for this
     *    clock entity — the poll was never even attempted (zero transfers, zero interface
     *    claim/release). Descriptor-gated; this is
     *    NOT "the device STALLed" — a present-but-STALLing control is [TIMED_OUT_UNKNOWN].
     * 2. The descriptor declares the control **present**, but claiming the AC interface
     *    itself failed — the control transfer was never attempted either, but the control
     *    may well be physically present; only the claim attempt (one, non-fatal) was spent.
     * Both collapse to this one value because neither produced a usable reading; the
     * distinction between "never declared" and "claim failed" is preserved in the
     * production log line at the call site, not in this enum.
     */
    UNSUPPORTED,
    /**
     * The descriptor declares the validity control
     * **present**, the AC interface claim succeeded, but the poll budget (500 ms wall-clock,
     * 25 ms inter-poll interval) was exhausted without ever producing a usable `bValid`
     * reading — every answer in the window was either a bus STALL (transient, still-slewing
     * PLL) or a zero-length response (no `bValid` byte). Distinct from [NOT_VALID] (a real
     * "not locked" answer was seen) and from [UNSUPPORTED] (the control isn't declared
     * present at all, or its interface couldn't be claimed): here the control exists and was
     * claimed but never spoke a usable word within the wall-clock budget. Lock state is
     * genuinely unknown, not confirmed either way — never label this a "STALL" in logs,
     * since a zero-length answer is not a STALL (USB 2.0 §8.5.3), and never read the name
     * as asserting "unlocked" — budget exhaustion is not proof of an unlocked clock.
     */
    TIMED_OUT_UNKNOWN,
}

/**
 * Pacing-layer truth for a running session.
 *
 * Separate from [com.voxmachinaaudio.player.audio.TransportDiagnostics]
 * which tracks transport/wire counters. This tracks the scheduler's own
 * frame clock and drift measurements.
 */
data class SessionDiagnostics(
    /** Frames emitted by the pacing loop so far. */
    val framesEmitted: Long,
    /** Target frames for the full session (sampleRate × durationSeconds). */
    val targetFrames: Long,
    /**
     * Snapshot-captured track-offset.
     *
     * SLM-owned `trackOffsetFrames` captured by the session at snapshot emission
     * via `PacedStreamingSession.trackOffsetFramesProvider`. Publication formula
     * uses `framesEmitted - trackOffsetFrames` from the captured values.
     *
     * Important: the two reads (`framesEmitted` pacing-local + provider()) are
     * sequential, not atomic. The engine thread can write SLM.trackOffsetFrames
     * between them, producing a split-capture pair. The race is closed by
     * [immediateCutCommitPendingAtSnapshot] below — the snapshot also captures
     * the commit-pending disjunction at emission, and SLM coerces position to 0
     * when it is true, regardless of when SLM processes the snapshot. The
     * captured-offset alone covers the steady-state / drain-swap / seek cases;
     * the captured-flag covers T14 (both the resetPending path and the immediate-cut paths).
     */
    val trackOffsetFrames: Long = 0L,
    /**
     * Snapshot-captured T14 commit-pending flag.
     *
     * Captures [PacedStreamingSession.isImmediateCutCommitPending] at snapshot
     * emission time — the three-way disjunction of the legacy `resetPending`
     * flag AND the two immediate-cut slots (`_t14Request` queued +
     * `_inFlightRequest` mid-cut). Publication layer ([SessionLifecycleManager])
     * uses this instead of the live accessor so the coercion to position=0
     * happens even when SLM processes the snapshot AFTER the pacing thread has
     * already cleared the pending state.
     *
     * The semantic covers "cut commit not
     * yet proven audible," a strict superset of a "reset pending" window.
     */
    val immediateCutCommitPendingAtSnapshot: Boolean = false,
    /**
     * Snapshot-captured track-generation token.
     *
     * Captures `PacedStreamingSession.currentTrackGeneration` at snapshot
     * emission time. Propagated into `PacingDiagnostics.trackGeneration` by
     * `SessionLifecycleManager`. UI-level consumers verify
     * `pacing.trackGeneration == queue.currentGeneration` on every emission
     * to prove coherence of the (queue metadata, pacing values) pair —
     * level-triggered, closes the cross-flow race that v3's edge-triggered
     * URI-change detection left open.
     */
    val trackGenerationAtSnapshot: Long = 0L,
    /** Wall-clock elapsed time since session start, in milliseconds. */
    val elapsedMs: Long,
    /** Frames per chunk delivered to the packer each iteration. */
    val framesPerChunk: Int,
    /** Cumulative drift: (actual elapsed ns) − (expected elapsed ns based on frames emitted). */
    val driftNs: Long,
    /** Peak absolute drift observed during the session, in nanoseconds. */
    val peakDriftNs: Long,
    /** Peak positive drift observed during the session, in nanoseconds. */
    val peakPositiveDriftNs: Long = 0,
    /** Positive-drift excursions over 250µs. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver250usCount: Long = 0,
    /** Positive-drift excursions over 500µs. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver500usCount: Long = 0,
    /** Positive-drift excursions over 1ms. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver1msCount: Long = 0,
    /** Positive-drift excursions over 2ms. Scheduler-pressure indicator, not symmetric jitter. */
    val positiveDriftOver2msCount: Long = 0,
    /** Number of chunks that ran late (actual > expected by more than half a chunk period). */
    val lateChunkCount: Long,
    /** Number of empty reads (source starvation events) during the session. */
    val emptyReadCount: Long = 0,
    /** Wall-clock ms from session start to first non-zero frame read. Null if no frames read. */
    val firstFrameArrivalMs: Long? = null,
    /** Frames written during pre-roll (URB priming) before the pacing clock started. */
    val preRollFrames: Long = 0,
    /** Scheduling priority of the session thread at start. THREAD_PRIORITY_AUDIO = -16. */
    val sessionThreadPriority: Int = 0,
    /** Kernel-granted nice value of the native USB
     *  worker thread, captured via Process.getThreadPriority(workerTid) after the
     *  cross-thread elevation attempt. -19 = elevation succeeded; 0 = default (no elevation). */
    val sessionWorkerNicePriority: Int = Int.MIN_VALUE,
    /** Wall-clock ms spent in the native readiness
     *  CV wait (strictly excludes mutex-acquisition time). ~0 = prompt; ~500 = timeout ceiling.
     *  -1L = sentinel (non-USB session or pre-sink-open error path; no data). */
    val workerTidHandshakeWaitMs: Long = -1L,
    /** Whether the PARTIAL_WAKE_LOCK was held at snapshot time. */
    val wakeLockHeld: Boolean = false,
    /** Whether the Kotlin-side SET_CUR control transfer succeeded. */
    val setCurSucceeded: Boolean = false,
    /** Raw controlTransfer return code. Positive = bytes transferred, negative = errno. */
    val setCurResultCode: Int = 0,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers attempted this session. */
    val selectorControlsIssued: Int = 0,
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers that returned an error. */
    val selectorControlsFailed: Int = 0,
    /**
     * Rate (Hz) the UAC1 post-`sink.open()` endpoint
     * SET_CUR proceeded at (USB Audio 1.0 §5.2.3.2.3.1). 0 when no SET_CUR was issued
     * (UAC2 session or D0-clear) and 0 on a REFUSED witness. Captured from
     * `PacedStreamingSession.uac1RateSwitchAcceptedHz` and propagated into
     * [com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics.uac1RateSwitchAcceptedHz].
     */
    val uac1RateSwitchAcceptedHz: Int = 0,
    /**
     * The UAC1 SetCurWitness record (SET_CUR rc/elapsed,
     * settle, GET_CUR read series, verdict). Null on a UAC2 or D0-clear session. ONE nested
     * nullable field (precedent: [integrity]) so the pin gains one name, not N;
     * populated at BOTH snapshot sites, including the error path after a refusal.
     */
    val setCurWitness: SetCurWitness? = null,
    /** Clock rate read back via GET_CUR after SET_CUR, in Hz. Null if unsupported or skipped. */
    val clockReadbackRateHz: Int? = null,
    /** Whether readback matched the requested rate. Null if readback unsupported/skipped. */
    val clockReadbackMatch: Boolean? = null,
    /** CS_CLOCK_VALID_CONTROL poll result after SET_CUR (and optional readback). */
    val clockValidPollResult: ClockValidPollResult = ClockValidPollResult.UNSUPPORTED,
    /** Wall-clock ms spent polling clock lock status. */
    val clockValidPollElapsedMs: Long = 0,
    /** Pipeline depth in frames for ADAPTIVE position correction.
     *  Reservoir fill + in-flight, converted to frames. 0 for INLINE. */
    val pipelineDepthFrames: Long = 0,
    /** Transport strategy settled at sink open. */
    val isReservoirStrategy: Boolean = false,
    /** Sealed Witness: pipeline integrity running digest, populated at each snapshot
     *  emission. The final value constitutes the session-terminal integrity record.
     *  Relayed into [com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics.integrity]
     *  as the live periodic surface (diag.T2). Null for non-bit-perfect sessions. */
    val integrity: com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest? = null,
)
