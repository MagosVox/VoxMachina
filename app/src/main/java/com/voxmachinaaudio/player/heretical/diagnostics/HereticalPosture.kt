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

// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.diagnostics

/**
 * Canonical sealed-interface representing the posture of the heretical pipeline's sink.
 *
 * Single source of truth. All other sections and consumers cite this
 * declaration. Two policies produce postures here:
 *
 * - `HERETICAL` policy: only ever emits [Resigned] (AudioTrack path, mixer accepted).
 *   [PenitentGranted] / [PenitentDenied] / [Selecting] / [Reconnecting] are exclusively
 *   emitted under `PENITENT` policy.
 * - `PENITENT` policy: emits the full range — [Selecting] at pre-bind, [PenitentGranted] on
 *   EXCLUSIVE confirmation, [PenitentDenied] on refusal or mid-session failure,
 *   [Reconnecting] during disconnect-recovery, [Closed] on session end.
 *
 * C2 (Confession axiom) constraint: no variant may claim a fidelity property that cannot be
 * witnessed by the Engine. [PenitentGranted] names transport posture, not bit-perfect truth.
 *
 * Rendering contract: UI composables branch on [HereticalPosture] subtypes to produce
 * the badge vocabulary. Load-bearing rendering notes are preserved in
 * each variant's KDoc below.
 */
public sealed interface HereticalPosture {

    /**
     * Pre-bind / pre-decision; emitted briefly during session construction before
     * [PenitentGranted] or [PenitentDenied] arrives.
     *
     * **UI rendering:**
     * The locked badge vocabulary reserves `DENIED` for "exclusive not honored,
     * AudioTrack continues" — using it for a transient in-decision state violates the grammar.
     * Two-tier rendering instead:
     *   - If a prior badge exists (mid-session transition, e.g., HERETICAL→PENITENT mini-flip),
     *     retain it via `remember`-of-last-good-value until the first non-Selecting emission
     *     replaces it (same retention pattern as [Closed]).
     *   - At cold start (no prior badge), render NOTHING in the badge row — leave the POSTURE
     *     row blank with a sub-line "evaluating petition" — until the first [PenitentGranted]
     *     or [PenitentDenied] emission arrives. The 100-700 ms cold-start window is disclosed
     *    Blank-until-resolved is honest.
     *
     * [Reconnecting] (a separate state) uses `PENITENT · DENIED` legitimately because exclusive
     * WAS already lost; [Selecting] carries no such loss claim.
     */
    public data object Selecting : HereticalPosture

    /**
     * AudioTrack path under `HERETICAL` policy only (Resigned-by-listener-intent).
     *
     * Default value of [com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot.posture]
     * for all pre-existing construction sites, preserving their behavior unchanged.
     *
     * **UI rendering:** `HERETICAL · ROUTE` badge. Under `PENITENT` policy, AudioTrack
     * fallback is [PenitentDenied] with the appropriate reason — NEVER [Resigned]. This prevents
     * the C2 lie of showing a HERETICAL-named badge to a listener who selected `PENITENT`.
     *
     * @param routeKind The active output route for this Resigned session.
     */
    public data class Resigned(val routeKind: RouteKind) : HereticalPosture

    /**
     * Petition granted. The Engine's prepared bits reached the MMAP buffer and the platform
     * confirmed an exclusive binding past it.
     *
     * **UI rendering:**
     * - Null [transformation] → strictest claim: `PENITENT · GRANTED` (2-word badge — no
     *   [Transformation]: no resample, repack, or DSP; channel conform, when present, is
     *   source preparation disclosed on the card's CHANNEL CONFORM row). No sub-line required.
     * - Non-null [transformation] → the badge gains a third-position modifier per the
     *   the precedence rule (`DSP > RESAMPLE > REPACK`); the Pipeline Card sub-line
     *   carries the full transformation description.
     *
     * @param transformation Null when the source rate and format both matched the realized HAL
     *   endpoint and DSP is inactive (no resample or repack either). Non-null
     *   describes what the Engine had to do — resampling, repacking, DSP, or a combination.
     *   Channel conform is upstream source preparation, never carried here.
     */
    public data class PenitentGranted(val transformation: Transformation?) : HereticalPosture

    /**
     * Petition accepted at the source rate on a SHARED native stream.
     *
     * The platform did NOT grant an exclusive binding; the stream is SHARED, so the system mixer is
     * structurally in the path. What IS witnessed is rate equality: the Engine requested the source's
     * native rate and the platform realized that same rate (Kotlin rate-equality gate) on the source's
     * concrete format (native format-equality gate). On a DAP whose firmware reprograms its SRC
     * path, a SHARED stream presented at the native rate is carried bit-transparent by that firmware —
     * but the app cannot command or witness that bypass through AAudio.
     *
     * **This variant does NOT claim mixer bypass.** Unlike [PenitentGranted] — whose "bits reached the
     * MMAP buffer past an exclusive binding" semantics are TRUE only on the EXCLUSIVE tier — [PenitentNative]
     * names a NON-MMAP, mixer-in-path, firmware-carried posture witnessed only at the Engine's negotiation
     * layer (rate + format equality), never at the DAC pins. Do NOT reuse [PenitentGranted]'s exclusive/MMAP
     * semantics for it.
     *
     * **UI rendering:**
     * - Null [transformation] → `PENITENT · NATIVE` (the Engine added no resampling at its layer).
     * - Non-null [transformation] → third-position modifier per the precedence rule
     *   (`DSP > RESAMPLE > REPACK`); the Pipeline Card sub-line carries the full description.
     *
     * @param transformation Null when the source rate and format both matched the realized SHARED HAL
     *   endpoint and DSP is inactive (no Engine-layer DSP or repack). Non-null describes what the
     *   Engine had to do — DSP, or a repack at the sink. Channel conform is upstream source
     *   preparation, never carried here.
     */
    public data class PenitentNative(val transformation: Transformation?) : HereticalPosture

    /**
     * Disconnect-recovery in flight. Emitted while the reconnect worker re-evaluates
     * the EXCLUSIVE petition on the new route.
     *
     * **UI rendering:** `PENITENT · DENIED` with sub-line
     * "reconnecting — re-evaluating petition". Legitimate use of DENIED because exclusive
     * WAS already lost (contrast with [Selecting] where no loss claim was ever made).
     */
    public data object Reconnecting : HereticalPosture

    /**
     * Petition could not be honored on the current route — either at open-time or
     * mid-session. Audio continues via AudioTrack (Resigned-equivalent), but the badge
     * prefix remains `PENITENT` (not `HERETICAL`) because the listener selected `PENITENT`.
     *
     * **UI rendering:** `PENITENT · DENIED` badge. Sub-line is derived from
     * [phase] and [reason]:
     * - [RefusalPhase.OPEN_TIME]: `"petition refused at open — <reason detail>"`
     * - [RefusalPhase.COMMITTING]: `"<reason detail> — during startup"` (exclusive established, not yet playing)
     * - [RefusalPhase.MID_SESSION]: `"route changed mid-session — exclusive not available on new device"`
     * - [RefusalPhase.Fallback]: `"playback terminated — no transport available"`
     *   (only reachable when [reason] is [AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED])
     *
     * @param reason Structured cause of the refusal.
     * @param phase When in the session lifecycle the refusal occurred.
     */
    public data class PenitentDenied(
        val reason: AAudioRefusalReason,
        val phase: RefusalPhase,
    ) : HereticalPosture

    /**
     * Terminal value emitted at [com.voxmachinaaudio.player.heretical.session.HereticalSink.close].
     *
     * **UI rendering (load-bearing — do not alter without review):**
     * UI surfaces RETAIN the last non-Closed rendered value in composable state
     * (via `remember`-of-last-good-value or `collectAsState` with explicit filter) until
     * the next session's first non-Closed emission replaces it. The badge does NOT flicker
     * to blank; the listener sees continuous state across reopen boundaries. The 100-700 ms
     * window between `close()` and the next session's first emission renders as the prior
     * badge held steady.
     *
     * **Exception — `AUDIOTRACK_OPEN_FAILED` terminal:** when [Closed] follows a
     * `PenitentDenied(reason=AUDIOTRACK_OPEN_FAILED, phase=Fallback)` emission (the named
     * ceiling on the audio-always-plays invariant), the retention rule
     * does NOT hold the prior badge. Instead, the POSTURE row continues to render the terminal
     * `PENITENT · DENIED` with sub-line "playback terminated — no transport available" until
     * the listener initiates a new session (tap play). A new session emits [Selecting] first,
     * which clears the retained terminal per [Selecting] rendering above. This makes the
     * terminal genuinely terminal — no silent reversion to a prior healthy badge.
     */
    public data object Closed : HereticalPosture
}

/**
 * Output route taxonomy for [HereticalPosture.Resigned].
 *
 * Maps to the heretical pipeline's route kinds at the posture layer. Distinct from
 * [com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute] (the witnessed
 * discriminator used in the full diagnostics snapshot) — this is a lightweight posture-layer
 * enum that does not carry BT codec / profile payloads.
 */
public enum class RouteKind { Speaker, WiredHeadset, Bluetooth, UsbShared, Unknown }

/**
 * Structured cause for [HereticalPosture.PenitentDenied].
 *
 * Sealed interface to allow the [Other] variant to carry a platform error code while keeping
 * the well-known refusal reasons as objects (zero allocation in the common path).
 */
public sealed interface AAudioRefusalReason {
    /**
     * The platform realized the native stream at a rate other than the source's native rate. Both native tiers — EXCLUSIVE and SHARED — are accepted when the
     * rate IS honored; this reason names the one the Engine refuses to ride: a silent platform
     * resample. The heretical fallback resamples (disclosed) to the discovered realized rate.
     *
     * Replaces the retired `DOWNGRADED_TO_SHARED`: SHARED is not a refusal — a SHARED stream at
     * the native rate is an accepted [HereticalPosture.PenitentNative] tier, not a denial.
     */
    public data object RATE_NOT_HONORED : AAudioRefusalReason

    /** AAudio returned AAUDIO_ERROR_INVALID_FORMAT — the requested format is not supported. */
    public data object INVALID_FORMAT : AAudioRefusalReason

    /** AAudio returned AAUDIO_ERROR_UNAVAILABLE — resource temporarily unavailable. */
    public data object UNAVAILABLE : AAudioRefusalReason

    /** The route (BT, shared-USB) is structurally ineligible for EXCLUSIVE by HAL architecture. */
    public data object ROUTE_INELIGIBLE : AAudioRefusalReason

    /**
     * All reconnect attempts exhausted (3 attempts × 100 ms backoff).
     * Audio falls back to AudioTrack permanently for this session.
     */
    public data object RECONNECT_EXHAUSTED : AAudioRefusalReason

    /**
     * [com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink.open] failed
     * after the AAudio petition was already denied — no transport available at all. This is
     * the named ceiling on the audio-always-plays invariant (terminal-fallback
     * discipline). Only reachable with [RefusalPhase.Fallback].
     */
    public data object AUDIOTRACK_OPEN_FAILED : AAudioRefusalReason

    /**
     * The wired headset route was selected but no TYPE_WIRED_HEADPHONES or
     * TYPE_WIRED_HEADSET device is currently connected. The petition is declined before
     * any AAudio open is attempted — no audio device is present on this route.
     *
     * Distinct from [ROUTE_INELIGIBLE] (the wired route IS structurally eligible when a
     * device is connected) and [INTERNAL] (no platform error occurred — this is a
     * device-state fact: nothing is plugged in).
     *
     * Distinct from [INTERNAL] so the wired-absent abort does not
     * hide a device-state truth behind a software-fault label.
     * Axiom: hide the mechanism, never the truth.
     */
    public data object DEVICE_NOT_CONNECTED : AAudioRefusalReason

    /**
     * AAudio returned an internal error not covered by the named variants above, OR the
     * speaker floor (built-in speaker) failed to resolve to a positive AudioDeviceInfo.id —
     * a genuine internal failure with no platform error code to surface.
     *
     * NOT used for wired-absent (no device plugged in) — that is [DEVICE_NOT_CONNECTED].
     */
    public data object INTERNAL : AAudioRefusalReason

    /**
     * Platform returned an error code not mapped to any named variant.
     *
     * @param code Raw AAudio error code (negative integer per the AAudio C API contract).
     */
    public data class Other(val code: Int) : AAudioRefusalReason
}

/**
 * Phase in the session lifecycle when a [HereticalPosture.PenitentDenied] occurred.
 *
 * Governs the sub-line rendered in the POSTURE row ("DENIED distinguishes
 * open-time refusal from mid-session route loss").
 *
 * Spelling of [Fallback] (mixed-case, not ALL_CAPS) is intentional — it pairs semantically
 * with [AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED] in the terminal-fallback ceiling, and
 * distinguishes it visually from the runtime-refusal phases above.
 */
public enum class RefusalPhase {
    /** Refusal occurred at `HereticalAAudioSink.open()` — exclusive was never established. */
    OPEN_TIME,

    /**
     * Refusal occurred AFTER EXCLUSIVE was established at open() but BEFORE the stream was
     * confirmed playing — i.e. during the start()/COMMIT handoff. The exclusive binding existed;
     * what failed was bringing it into steady playback (start() error, or a COMMIT-time geometry
     * abort). Distinct from [OPEN_TIME] (exclusive never established) and [MID_SESSION] (exclusive
     * was playing then lost). Surfaced as "during startup" in the POSTURE sub-line.
     *
     * Added to end the phase lie where start()-fail
     * and the Arm-0 byte-geometry abort both emitted [OPEN_TIME] despite EXCLUSIVE being confirmed.
     */
    COMMITTING,

    /** Refusal occurred mid-session — exclusive was active then lost (disconnect / watchdog). */
    MID_SESSION,

    /**
     * The [com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink] fallback
     * itself failed — no transport available. Terminal ceiling on the audio-always-plays invariant.
     * Only valid with [AAudioRefusalReason.AUDIOTRACK_OPEN_FAILED].
     */
    Fallback,
}
