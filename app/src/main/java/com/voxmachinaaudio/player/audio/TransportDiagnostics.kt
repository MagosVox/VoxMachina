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

package com.voxmachinaaudio.player.audio

/**
 * Typed mirror of the native
 * `g_feedback_discovery` state machine (`usb_iso_transport.cpp`,
 * `kFeedbackDiscoveryNotPermitted`/`Undiscovered`/`Locked` = 0/1/2).
 * Decoded ONCE at the sink boundary ([NativeUsbByteSink], as `transportStrategy`
 * already is) rather than carried as a bare `Int` and re-mapped at every
 * consumer — the same discipline the classified-state siblings in this file's
 * neighbourhood already follow.
 *
 * There is no fourth value: discovery cycles only between NOT_PERMITTED/
 * UNDISCOVERED/LOCKED for the life of an open.
 */
enum class FeedbackDiscoveryState {
    NOT_PERMITTED,
    UNDISCOVERED,
    LOCKED,
    ;

    companion object {
        /** Maps native's raw 0-2 encoding; any other value (a misaligned or
         *  unrecognised slot — including the retired 3) fails closed to
         *  [NOT_PERMITTED], matching the native ABI's own fail-closed default. */
        fun fromNative(v: Int): FeedbackDiscoveryState = when (v) {
            1 -> UNDISCOVERED
            2 -> LOCKED
            else -> NOT_PERMITTED
        }
    }
}

/**
 * Runtime transport diagnostics — updated periodically during streaming.
 *
 * Contains only counters and state that change during active streaming.
 * Static transport configuration lives in [TransportConfig], which is
 * settled at session assembly time and never changes.
 *
 * Sub-charter Law T4: static configuration is not a periodic diagnostic.
 */
data class TransportDiagnostics(
    /** Last observed packet length in bytes (runtime — varies per write). */
    val packetLengthBytes: Int = 0,
    val totalBytesWritten: Long = 0,
    val totalFramesWritten: Long = 0,
    val writeCount: Long = 0,
    val lastError: String = "",
    /** Whether the UAC2 SET_CUR sample rate control request succeeded in native transport. */
    val setCurSucceeded: Boolean = false,
    /** Whether passive feedback endpoint draining is active. */
    val feedbackDrainActive: Boolean = false,
    /** Total feedback IN URBs submitted to the feedback endpoint. */
    val feedbackUrbsSubmitted: Long = 0,
    /** Total feedback IN URBs reaped from the completion queue. */
    val feedbackUrbsReaped: Long = 0,
    /** Union counter of every feedback delivery/value fault this open has seen:
     *  a non-zero URB completion status (delivery fault), a ±2% band rejection
     *  (value fault), a malformed arrived length after B1 decode-by-arrival
     *  (delivery fault), and an unowned reap in any of the three drain loops.
     *  The local-only `engine_state.txt` crash-log key `transport_feedback_anomalies`
     *  is a straight copy of this value. */
    val feedbackAnomalies: Long = 0,
    /** Last errno from a failed feedback SUBMITURB ioctl (0 = no error). */
    val feedbackLastErrno: Int = 0,
    /** Feedback rate in Hz (EMA-smoothed from feedback URB payload). 0 = drain disabled or no endpoint. */
    val feedbackRateHz: Double = 0.0,
    /** Feedback URBs reaped with actual_length == 0 (empty completions — the DAC
     *  hasn't produced a new sample this service interval; data discarded).
     * B1/B6 (was `actual_length < expected`;
     *  the width gate is now arrival-only — a non-empty reap decodes by its
     *  ARRIVED length regardless of the declared/requested width). */
    val feedbackEmptyReaps: Long = 0,
    /** Whether feedback is trusted and driving adaptive packet sizing. */
    val feedbackTrusted: Boolean = false,
    /** In-band feedback samples toward convergence. Zeroed only by a
     *  pre-trust anomaly streak of 16 or by a re-lock on a different shift
     *  than the one the credit accrued under — both fire pre-trust only
     *  STICKY-BAND:
     *  trust is a one-way latch, so trust loss does not zero it. The
     *  "CONVERGING (n/64)" screen label reads this value. */
    val feedbackConvergenceCount: Int = 0,
    /** last arrived feedback URB payload
     *  length in bytes. 0 until the first non-empty reap; then the last
     *  arrived length (may differ from the declared/requested width on a
     *  width-lying device — B1). */
    val feedbackWidthArrived: Int = 0,
    /** locked octave interpretation
     *  shift. 0 = declared interpretation (a truthful device, or discovery
     *  not yet locked / not permitted). */
    val feedbackShift: Int = 0,
    /** Interpretation
     *  discovery state, decoded at the sink boundary into [FeedbackDiscoveryState]. */
    val feedbackDiscoveryState: FeedbackDiscoveryState = FeedbackDiscoveryState.NOT_PERMITTED,
    /** Why the drain does or does not read the device's capture stream this open (native's cause code at
     *  diagnostics index 37, plus the two Kotlin-side refusals). */
    val answeringCause: AnsweringCause = AnsweringCause.OFF,
    // Sovereign Cadence: reservoir diagnostics (§TC5)
    /** Transport strategy: "INLINE" or "RESERVOIR". */
    val transportStrategy: String = "INLINE",
    /** Current reservoir fill in bytes. 0 if INLINE. */
    val reservoirFillBytes: Int = 0,
    /** Times reservoir fill dropped below low-water threshold. */
    val reservoirLowWaterEvents: Long = 0,
    /** Times reservoir was empty during active playback (producer failure). */
    val reservoirStarvationCount: Long = 0,
    /** Silence frames from producer starvation. */
    val starvationSilenceFrames: Long = 0,
    /** Silence frames from user-initiated pause. */
    val pauseSilenceFrames: Long = 0,
    /** Silence frames from engine-initiated seek gap. */
    val seekSilenceFrames: Long = 0,
    /** Silence frames from graceful drain on transport-cycle session completion (Silent Transit). */
    val gracefulDrainSilenceFrames: Long = 0,
    /** Longest Kotlin-side reservoir append stall (ns). */
    val maxAppendStallNs: Long = 0,
    /** Longest worker reap wait (ns). */
    val maxWorkerReapWaitNs: Long = 0,
    /** Longest worker submit ioctl (ns). */
    val maxWorkerSubmitNs: Long = 0,
    /** Cumulative time spent in worker reap waits (ns). Death by a thousand short stalls. */
    val totalWorkerReapWaitNs: Long = 0,
    /** Times worker hit URB queue full (backpressure events). */
    val workerBackpressureCount: Long = 0,
    /** Living Gain: actual applied per-channel gain factors
     *  (includes DV + duck + Channel Balance compound). 1.0 = unity.
     *  Per-channel pair so asymmetric balance trims surface in field debugging
     *  rather than averaging away into a single value. */
    val nativeGainLeft: Float = 1.0f,
    val nativeGainRight: Float = 1.0f,
    /** Feedback rate deviation from nominal in ppm. 0 = untrusted or no feedback.
     */
    val feedbackRateDeviationPpm: Int = 0,
    /** Drain timeout events (DISCARDURB + reap failed to clear all in-flight URBs). */
    val drainTimeoutCount: Long = 0,
    /** URBs with non-zero iso_frame_desc status (host controller delivery errors). */
    val isoFrameErrors: Long = 0,
    /** Packets the native sizer cut down to the endpoint's maximum packet size (per open). A clamped packet carries
     *  fewer frames than the rate needs, so a growing count is a geometry admission should have refused (the stream
     *  plays short of its rate); the counter makes the clamp visible. A count of a few can be adaptive feedback
     *  lawfully requesting the ceiling plus one frame on a tight endpoint. */
    val packetClampCount: Long = 0,
    /** samples the native digital volume control (`ApplyGain`) saturated at
     *  its integer clamp (per open; all five subslot arms). A DETECTOR on a FORCER: count-only, no limiter, no
     *  level change, no output-bit change. It is the transport's reading; the per-session carrier
     *  (`SessionClipCounts.dvcClamps`) folds it in at the publisher. A confession, not a tier. */
    val dvcClampCount: Long = 0,
) {
    /** True when the feedback drain reads the device's capture stream: the cause is [AnsweringCause.ARMED]. */
    val feedbackSourceCapture: Boolean get() = answeringCause == AnsweringCause.ARMED
}
