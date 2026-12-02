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

// Pure native-DSD eligibility predicate.
// Zero engine.* or audio.* imports (charter.H1 hermeticity — heretical segregation).
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection

/**
 * Pure decision: should a DSD source be played NATIVE (via `AudioFormat.ENCODING_DSD` on an
 * `AudioTrack`) rather than decimated to PCM?
 *
 * This is the SELECTING-time gate for the pre-emptive native-DSD fork in
 * [HereticalSessionFactory]. It is a pure function — no I/O, no Android calls —
 * so it is unit-testable in isolation. The Android-coupled capability probe lives separately in
 * [HereticalNativeDsdProbe]; its result is threaded in here as the [probeSupported] boolean,
 * keeping this predicate pure (mirrors how [SinkSelector] receives `dspActive`/`rgActive` as flags).
 *
 * ## Route gate — first cut: WiredHeadset only
 *
 * Native DSD targets a device whose own DAC can clock a DSD bitstream — in practice a DAP's
 * internal hi-fi DAC, which presents to Android as a wired headphone output
 * ([HereticalRouteSelection.WiredHeadset]). The other routes are excluded:
 *  - [HereticalRouteSelection.Bt] — Bluetooth carries only its own lossy codecs; never DSD.
 *  - [HereticalRouteSelection.BuiltInSpeaker] — the user explicitly chose the built-in speaker,
 *    which is not a DSD-capable line.
 *  - [HereticalRouteSelection.UsbShared] — USB DACs are the USB-iso transport's domain
 *    (I-USBISO-ISOLATED); this predicate never competes for them.
 *
 * On a plain phone the wired output is the phone's built-in DAC, which does NOT support
 * `ENCODING_DSD` — so [probeSupported] is false there and the predicate yields false (decimate),
 * exactly as today. On a DAP the same wired route IS the hi-fi DAC and the probe passes. The probe
 * is the discriminator; this route gate is the safety pre-filter against BT/speaker.
 *
 * Widening the allow-list to other routes — in particular [HereticalRouteSelection.BuiltInSpeaker]
 * — is REJECTED under the current probe architecture. [HereticalNativeDsdProbe] issues
 * `AudioTrack.getMinBufferSize(ENCODING_DSD, ...)` which is a GLOBAL platform capability
 * query, not per-route: a supported result does not mean the target route's transducer can
 * clock a DSD bitstream. The route gate here is therefore the SOLE per-route defence against
 * `ENCODING_DSD` reaching a non-DSD transducer (full-scale noise). Any future widening requires
 * a per-route construct-and-verify probe (build a silent AudioTrack routed to the candidate
 * device and confirm it starts without error) — a predicate-only change is insufficient.
 *
 * ## Channel gate — stereo only
 *
 * Native DSD via `ENCODING_DSD` is **stereo-only** on this path. [HereticalDsdAudioTrackSink.open]
 * builds the AudioTrack with `CHANNEL_OUT_STEREO` when `channelCount != 1` and `CHANNEL_OUT_MONO`
 * when `channelCount == 1`. Pushing 6-channel-interleaved DSD bytes into a 2-channel-masked
 * AudioTrack produces channel-smeared noise — not a graceful downmix. Mono (`CHANNEL_OUT_MONO`)
 * would be end-to-end coherent, but native DSD is declared stereo-only, and the
 * existing decimation path already handles multichannel DSD → stereo downmix correctly. Therefore
 * the gate is exactly `sourceChannelCount == 2`; mono and multichannel both decline to decimation.
 *
 * This is a **DECLINE, NOT a rejection** — the track still plays via the existing decimation path.
 * No `RejectionReason` is added; the predicate returns false and execution falls through.
 *
 * Parallel precedents:
 *  - WVDSD reader's `channelCount > `[com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge.MAX_CHANNELS]
 *    refusal in `DsdStreamUtils.chooseDsdByteSource` is a hard track rejection once the
 *    Engine's multichannel ceiling (6 channels) is exceeded — WVDSD
 *    CAN decode multichannel up to that ceiling; this gate is softer regardless — decline to the
 *    decimation fallback, not a full stop.
 *  - The BIT_PERFECT path's `channelCount > 2` guard (`DsdRegimeRouter.kt:94`) is also a
 *    decline-to-next-tier in intent (though that path ultimately rejects — the heretical path
 *    always has decimation as a working fallback).
 *
 * ## ReplayGain is deliberately NOT a term
 *
 * Native DSD OUTRANKS ReplayGain: a 1-bit bitstream cannot carry a float gain, so when native is
 * taken RG is simply absent from the path (and the witness discloses it). RG is therefore
 * NOT a disqualifier — `rgActive` does not appear here. DSP, by contrast, DOES disqualify: DSP
 * requires the float domain, so DSP active → decimate (the DSP-capable path).
 */
internal object NativeDsdEligibility {

    /** True only for routes that plausibly terminate at a DSD-capable converter. See class KDoc. */
    fun isRouteEligible(route: HereticalRouteSelection): Boolean =
        route is HereticalRouteSelection.WiredHeadset

    /**
     * The full SELECTING-time predicate.
     *
     * @param isDsd True when the source is a DSD stream (`dsdInfo != null` at the fork).
     * @param sourceChannelCount Channel count of the decoded DSD source. Must be exactly 2
     *   (stereo) for native to be eligible. Mono and multichannel decline to decimation — see
     *   class KDoc "Channel gate" for the full rationale.
     * @param route The user-selected heretical route.
     * @param dspActive True when DSP is structurally engaged — disqualifies (decimate so DSP applies).
     * @param probeSupported The [HereticalNativeDsdProbe] result for the source's bit-clock rate:
     *   the device accepts an `ENCODING_DSD` `AudioTrack` at that rate.
     * @return True → take the native-DSD session; false → fall to the existing decimation path.
     */
    fun shouldAttemptNativeDsd(
        isDsd: Boolean,
        sourceChannelCount: Int,
        route: HereticalRouteSelection,
        dspActive: Boolean,
        probeSupported: Boolean,
    ): Boolean = isDsd && sourceChannelCount == 2 && !dspActive && probeSupported && isRouteEligible(route)

    /**
     * Runtime route-departure stop predicate — called from the LIVE [OnRoutingChangedListener]
     * during an active native-DSD session (the wired-only contract is only
     * enforced at SELECTING time; this closes the runtime gap).
     *
     * Returns `true` only when the routed device is DEFINITE (non-null, i.e. [deviceNonNull]=true)
     * AND the mapped [HereticalRoute] is NOT [HereticalRoute.Wired] — the only route class that
     * plausibly carries a DSD bitstream (see [isRouteEligible] class KDoc).
     *
     * Returning `false` on a null device ([deviceNonNull]=false) mirrors the DEFINITE-mismatch-only
     * discipline in [HereticalStreamingSession.recoverDeadAudioTrack] and
     * [HereticalDsdStreamingSession.recoverDeadAudioTrack]: the `OnRoutingChangedListener` can fire
     * with a null/unknown device in the async window right after `start()`. Treating that transient
     * null as a violation would cause a false-stop.
     *
     * Implemented as a pure function (no Android calls, no I/O) so it is JVM-unit-testable without
     * an emulator. The caller supplies `deviceNonNull = (device != null)` from the listener.
     *
     * @param deviceNonNull `true` when the routing callback's `routedDevice` was non-null.
     * @param mappedRoute   The [HereticalRoute] derived from the routing callback's device via
     *   [HereticalAudioTrackSink.mapDeviceInfoToRoute].
     * @return `true` → stop the DSD session immediately; `false` → no action (transient or eligible).
     */
    fun shouldStopDsdOnRouteChange(
        deviceNonNull: Boolean,
        mappedRoute: HereticalRoute,
    ): Boolean = deviceNonNull && mappedRoute !is HereticalRoute.Wired
}
