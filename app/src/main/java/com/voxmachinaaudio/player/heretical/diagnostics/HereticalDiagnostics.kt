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

// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.diagnostics

import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode

/**
 * Discriminated route type for the heretical pipeline — covers BOTH sub-pipelines.
 *
 * **Sub-pipeline 1 — AudioTrack** (speaker / wired / USB-shared):
 * - [Speaker] — built-in speaker (TYPE_BUILTIN_SPEAKER / TYPE_BUILTIN_EARPIECE).
 * - [Wired] — wired headphones or headset (TYPE_WIRED_HEADPHONES / TYPE_WIRED_HEADSET /
 *   TYPE_USB_HEADSET analog-class).
 * - [UsbShared] — USB DAC used via the Android mixer, non-exclusive
 *   (TYPE_USB_DEVICE / TYPE_USB_ACCESSORY). This is the "USB (shared)" route label.
 *
 * **Sub-pipeline 2 — Bluetooth** (A2DP / LE):
 * - [Bluetooth] — carries [codec] and [profile] witnessed from [BluetoothCodecStatus].
 *
 * Witnessed live from [android.media.AudioTrack.getRoutedDevice] in
 * [com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink] after
 * [android.media.AudioTrack.play]. Updated via [android.media.AudioRouting.OnRoutingChangedListener]
 * on any mid-session device change.
 *
 * [Speaker] is the floor — the session falls back to it when the routed device type is
 * unknown, null, or not mapped (the route never goes dead — speaker is always its floor).
 *
 * All types are [android.media.*] — no [com.voxmachinaaudio.player.engine.*] or
 * [com.voxmachinaaudio.player.audio.*] dependency (charter.H1).
 */
public sealed interface HereticalRoute {
    /** Built-in speaker output — the heretical-pipeline floor. */
    public data object Speaker : HereticalRoute

    /** Wired headphones or headset (3.5 mm / USB-class-analog). */
    public data object Wired : HereticalRoute

    /**
     * USB DAC routed via the Android AudioFlinger mixer (non-exclusive).
     * This is not the Engine's dedicated ISO transport — the Engine cannot witness the
     * downstream USB path. Badge: "HERETICAL · USB (SHARED)".
     */
    public data object UsbShared : HereticalRoute

    /**
     * Bluetooth A2DP or LE Audio output.
     *
     * @param codec Active codec display name as witnessed from [BluetoothCodecStatus], or
     *   null when codec detection failed or the API returned [BtCodec.UNKNOWN].
     * @param profile Bluetooth transport profile.
     */
    public data class Bluetooth(
        val codec: String?,
        val profile: BtProfile,
    ) : HereticalRoute
}

/**
 * Read-time witness derivation — the SINGLE source of truth for "is this session witnessing
 * native DSD." Every UI surface MUST read this, never the raw
 * [HereticalDiagnosticsSnapshot.isNativeDsd]: native DSD is only an honest claim on a wired route
 * (the only route a native DSD session can be built on), so the claim is gated on the live route
 * at READ time. This makes the badge structurally un-lie-able regardless of writer state — the
 * cross-field invariant `isNativeDsd ⇒ Wired` lives in ONE place here, instead of being maintained
 * by convention at every `_diagnostics` writer (which is what made it break four times).
 */
public val HereticalDiagnosticsSnapshot.witnessesNativeDsd: Boolean
    get() = isNativeDsd && outputRoute is HereticalRoute.Wired

/**
 * A single mid-session codec shift event.
 *
 * Recording this shift does NOT cause session teardown. The struct is observability-only.
 */
public data class HereticalCodecShift(
    /** Wall-clock time of the shift event ([System.currentTimeMillis]). */
    val timestampMs: Long,
    /**
     * Codec active before the shift. Null when the prior codec could not be read.
     */
    val fromCodec: BtCodec?,
    /**
     * Codec reported after the shift. Null when the codec identity cannot be determined.
     */
    val toCodec: BtCodec?,
)

/**
 * Read-only diagnostic snapshot for the heretical pipeline, captured at
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory.create] time
 * and updated live via the [AudioRouting.OnRoutingChangedListener] in
 * [com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink].
 *
 * ## Lifecycle
 *
 * Base fields (codec, sampleRateHz, bitsPerSample, profile) are locked at session
 * construction time per static-target rule. The following fields are updated live
 * via [HereticalDiagnostics] re-emission without session teardown:
 * - [outputRoute] — updated on every [android.media.AudioRouting.OnRoutingChangedListener]
 *   callback (initial + mid-session device change).
 * - [deviceProductName] — updated in lockstep with [outputRoute] on OS-driven route changes,
 *   carrying the new device's productName through the callback arity.
 *   Construction-frozen on the PENITENT-GRANTED/AAudio path.
 * - [replayGainLinear], [replayGainActive], [replayGainMode] — recomputed on every
 *   [HereticalPipeline.refreshGain] call via the single boundary computeRg computation
 *   ([HereticalSessionFactory.computeRgFromCache] over the @Volatile current-track primitives).
 *   Bypassed when no active session exists (explicit no-op).
 * - [posture] — updated via [HereticalLifecycleManager.onPostureChanged] on PENITENT state
 *   transitions.
 * - [resamplerFilterMode] — updated on resampler filter-mode hot-swap.
 *
 * ## Route authority
 *
 * [outputRoute] is the PRIMARY discriminator for UI branching (Pipeline Card, badge, Advanced
 * Diagnostics). It is witnessed from [android.media.AudioTrack.getRoutedDevice] —
 * the actual device the AudioTrack is playing through. The legacy [profile] field remains
 * for backward compatibility with the BT codec arm; for AudioTrack-sub-pipeline routes
 * (Speaker / Wired / UsbShared) [profile] may be set to a sentinel or null by callers
 * that construct the snapshot without a BT route.
 *
 * ## Codec-unknown surface rule (Charter §VI Anti-Pattern 1)
 *
 * When codec detection fails or returns [BtCodec.UNKNOWN], [codec] carries [BtCodec.UNKNOWN]
 * and [isCodecWitnessed] is `false`. Pipeline Card MUST NOT fabricate a codec name.
 *
 * [outputRoute] added — witnessed route discriminator covering all four sub-pipeline routes.
 */
public data class HereticalDiagnosticsSnapshot(
    /**
     * Active codec on this session. [BtCodec.UNKNOWN] when detection failed.
     * Null when the route carried no codec information (e.g. AudioTrack non-BT routes).
     */
    val codec: BtCodec?,

    /**
     * Session-construction-time target sample rate in Hz.
     */
    val sampleRateHz: Int,

    /**
     * Session-construction-time target bit depth (bits per sample).
     */
    val bitsPerSample: Int,

    /**
     * True decoded source bit depth — mirrors
     * [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.bitDepth].
     *
     * Nullable contract:
     * - **null** — lossy codec (MP3, AAC, Vorbis, Opus, etc.) or unknown header: provenance
     *   cannot be proven; the `0 / > 0` sentinel is deleted.
     * - **1** — DSD source (1-bit PDM; the 32-bit float stride is in [bitsPerSample] / the
     *   integer passthrough path). The Pipeline Card DSD branch reads [dsdRateLabel] directly
     *   and does NOT reach this field, but the badge/provenance line uses it for truth.
     * - **positive integer** — lossless source (FLAC, ALAC, WAV, APE, etc.): the header bit
     *   depth exactly as reported by the decoder.
     *
     * Distinct from [outputBitDepth] / [bitsPerSample] (the realized sink depth). For a
     * 24-bit FLAC narrowed to a 16-bit sink: this field == 24, [bitsPerSample] == 16.
     *
     * Default null — inert for all earlier callers (emptyDiagnosticsSnapshot,
     * tests that do not populate this field); the render surfaces treat null as "lossy/unknown".
     */
    val sourceBitsPerSample: Int? = null,

    /**
     * Lossy source bitrate in kbps — non-null only when the source codec is lossy
     * (MP3, AAC, Vorbis, Opus, etc.) and the container exposes a bitrate.
     *
     * Mirrors [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.bitrateKbps].
     * Null for lossless sources (bitrate is not meaningful) and when the lossy container
     * does not expose a container-level bitrate (some VBR files).
     *
     * Rendered only when [sourceBitsPerSample] is null. The Pipeline Card Format row appends
     * the rate unconditionally — `"$codec · ${bitrateKbps ?: "—"} kbps · $rate"`; the
     * NowPlayingScreen provenance line mirrors its own standard shape and OMITS the rate in the
     * lossy branch — `"$codec · $bitrateKbps kbps"` (and renders the bare codec when this is null too).
     */
    val sourceBitrateKbps: Int? = null,

    /**
     * Sample encoding (integer or float) of the source, witnessed from the live FFmpeg decoder
     * for WAV, WavPack and AIFF; null everywhere else (libFLAC, MediaCodec fallback, DSD, no
     * witness). The Pipeline Card Format row adds "float" / "integer" to the depth part when this
     * and [sourceBitsPerSample] are both present. See [SampleEncoding].
     */
    val sourceSampleEncoding: com.voxmachinaaudio.player.common.SampleEncoding? = null,

    /**
     * True when [sampleRateHz] and [bitsPerSample] were obtained from a successful
     * codec query on the [com.voxmachinaaudio.player.bt.BtRoute].
     * False when safe-fallback values were applied or when the route is non-BT.
     */
    val isCodecWitnessed: Boolean,

    /**
     * Display name of the connected device ([android.media.AudioDeviceInfo.productName]).
     */
    val deviceProductName: String,

    /**
     * Bluetooth transport profile for this session. Null for AudioTrack non-BT routes
     * (Speaker / Wired / UsbShared). Kept for backward compatibility with the BT arm.
     *
     * UI branching MUST use [outputRoute], not this field.
     */
    val profile: BtProfile?,

    /**
     * Witnessed output route — the actual [android.media.AudioDeviceInfo] type the
     * AudioTrack is routed to after [android.media.AudioTrack.play].
     *
     * This is the PRIMARY discriminator for Pipeline Card, badge, and Advanced Diagnostics
     * branching. Defaults to [HereticalRoute.Speaker] (the floor) until the AudioTrack
     * reports its routed device. Updated live via [android.media.AudioRouting.OnRoutingChangedListener].
     *
     * See [HereticalRoute] for the full type hierarchy.
     */
    val outputRoute: HereticalRoute = HereticalRoute.Speaker,

    /**
     * Source file sample rate in Hz — the rate at which the decoded audio was produced
     * by the source (MediaExtractor, DSD decimator, or external PCM override) BEFORE
     * any resampling by the Iron Furnace.
     *
     * When [sourceSampleRateHz] != [sampleRateHz], the Engine resampled the audio before
     * handing it to AudioTrack. The Pipeline Card RESAMPLE stage is shown only in this case.
     *
     * Defaults to [sampleRateHz] (no resampling) for backward-compatible callers that do
     * not populate this field.
     */
    val sourceSampleRateHz: Int = sampleRateHz,

    /**
     * DSP processor construction warnings captured at session-creation time.
     *
     * Non-empty when one or more DSP processors failed to construct. The session
     * continues without the failed processor.
     */
    val dspConstructionWarnings: List<String> = emptyList(),

    /**
     * Chronological log of mid-session codec renegotiation events.
     *
     * Entries do NOT cause session teardown (static-target rule).
     */
    val codecShiftHistory: List<HereticalCodecShift> = emptyList(),

    // ── DSP-stage + gain + output witness ───────────────────────────────────────
    // The snapshot was structurally blind to the heretical DSP chain and gain stage — the
    // Pipeline Card could not render any DSP row or the real resampler mode (it hardcoded
    // "Engine resampler"). These fields carry what HereticalSessionFactory already reads at
    // build time but previously discarded. All default to inert so earlier call sites
    // (emptyDiagnosticsSnapshot, tests) compile unchanged.

    /**
     * The active resampler filter mode (the four: MATHEMATICAL / MINIMUM_PHASE / APODIZING /
     * BRICKWALL). Null when no resampling occurs ([sourceSampleRateHz] == [sampleRateHz]).
     * The card renders this in place of the former hardcoded "Engine resampler" label.
     */
    val resamplerFilterMode: ResamplerFilterMode? = null,

    /**
     * Realized AudioTrack output bit depth (16 / 24 / 32). Defaults to [bitsPerSample].
     * The single source of truth for the card's output bit-depth row — truthful when
     * hi-res content is carried at PCM_FLOAT/24-bit, and when it is downmixed to 16-bit.
     */
    val outputBitDepth: Int = bitsPerSample,

    /** True when the AudioTrack output encoding is `ENCODING_PCM_FLOAT` (vs integer PCM). */
    val outputEncodingIsFloat: Boolean = false,

    /** EQ stage active on this session (enabled, non-flat). */
    val eqActive: Boolean = false,
    /** Number of active EQ bands (0 when EQ inactive). */
    val eqBandCount: Int = 0,
    /** EQ preamp in dB (0 when EQ inactive). */
    val eqPreampDb: Float = 0f,

    /** Crossfeed stage active on this session. */
    val crossfeedActive: Boolean = false,
    /** Crossfeed preset display label, or null when crossfeed inactive. */
    val crossfeedPreset: String? = null,

    /** Auditory-compensation stage active on this session. */
    val auditoryCompActive: Boolean = false,
    /** Auditory-compensation reference level in dB, or null when inactive. */
    val auditoryCompReferenceLevelDb: Float? = null,

    /** Convolver stage active on this session. */
    val convolverActive: Boolean = false,
    /** Loaded impulse-response display name, or null when convolver inactive. */
    val convolverIrName: String? = null,
    /** The built room's taps and rate, and its file's frames and rate. Null without one. */
    val convolverIrTaps: Int? = null,
    val convolverIrRateHz: Int? = null,
    val convolverIrFileFrames: Int? = null,
    val convolverIrFileRateHz: Int? = null,

    /**
     * Headroom stage active — **always `false` on the heretical/penitent path**: there is no default −2 dB headroom.
     * The Engine plays the phone's own output through
     * Android and hands the bits off; level (volume, headroom) is the phone's domain, not the Engine's.
     * No default float-domain attenuation runs on any heretical arm, so this field is uniformly false and
     * the Pipeline Card never renders a heretical HEADROOM stage. A clamp the Engine's own source
     * conversion or packer meets is NOT the phone's: it is counted per session (G-CLIP,
     * `HereticalPipeline.clipCounts()`, the heretical ledger) and confessed on the heretical Pipeline Card, in Advanced Diagnostics and in the
     * export, which read that ledger while the heretical lane plays (never the engine's).
     *
     * The `transformation==null` witness (no resample/repack/DSP) now covers BOTH the
     * integer passthrough AND the float-source same-rate passthrough — channel conform, when
     * present, is disclosed separately on the card's CHANNEL CONFORM row, outside this field's
     * claim. (When EQ is engaged,
     * EqProcessor owns its own preamp/auto-attenuation; that is user DSP gain, not this default field.)
     *
     * The field is retained for the diagnostics-snapshot shape; it may be retired in a later cleanup.
     */
    val headroomActive: Boolean = false,

    /** ReplayGain/Loudness linear scalar applied to this track (1.0 = no normalization). */
    val replayGainLinear: Float = 1.0f,
    /** A normalization source (RG or Loudness) is active on this session. */
    val replayGainActive: Boolean = false,
    /** Normalization mode display label (Track / Album / Loudness), or null when inactive. */
    val replayGainMode: String? = null,
    /**
     * Which [HereticalNormalizationSource]
     * produced [replayGainLinear]/[replayGainActive]/[replayGainMode]. Lets the Pipeline
     * Card's heretical stage pick a source-aware title ("REPLAY GAIN" vs "LOUDNESS NORM")
     * instead of the pre-fold-in RG-only hardcode. Additive — defaults to
     * [HereticalNormalizationSource.REPLAYGAIN], matching the pre-fold-in meaning of the
     * three fields above for any caller (including tests) that has not been updated to
     * populate it explicitly.
     */
    val normalizationSource: HereticalNormalizationSource = HereticalNormalizationSource.REPLAYGAIN,

    // ── The stage's truth, from the build that holds it ─────────
    // The readout, the Pipeline Card row and the export read these (displayed equals applied): the stage THIS session's chain holds, and the level the
    // gain applied, from the same call that formed it. Primitives only (the lane imports nothing from the engine); defaults keep every other construction site as it was.
    /** The Basshead's Benediction's stage is live in this session's chain (built and reset with a resolution that changes the signal). */
    val temperedActive: Boolean = false,
    /** Tier 1's lift, dB, of the live stage; null when no stage is live. */
    val temperedLiftDb: Double? = null,
    /** The stage's modelled loudness change, dB, of the live stage; null when no stage is live. */
    val temperedNetLevelDb: Double? = null,
    /** The part of the stage's level cost that loudness normalization returned, dB: `RgComputed.returnedDb` of the call that formed the applied gain. */
    val temperedReturnedDb: Float = 0f,
    /** False when tier 1 stopped short of the notch's target (the shelf's bound). */
    val temperedReachesTarget: Boolean = true,
    /** The fourth term's lift at the top of the band, dB, of the live stage; null when no stage is live, 0 where the term is withheld. */
    val temperedUpperLiftDb: Double? = null,
    /** The corner tier 2's synthesis runs at, Hz, of the live stage; null when no stage is live or synthesis does not run. */
    val temperedSynthesisCornerHz: Double? = null,
    /** Tier 3's onset shaping runs in the live stage; false when no stage is live. */
    val temperedShaping: Boolean = false,
    /**
     * Why a session plays without the stage though the listener's slider is above 0, or null: `NO_LIBRARY_TRACK` (a SAF or file-picker source), `ROW_NOT_READ` (the
     * bounded row read failed or timed out), `BUILD_FAILED` (the stage's construction threw), or the engine's
     * `IdentityReason` name for a track that resolved identity. The readout words each.
     */
    val temperedDryReason: String? = null,
    /** The notch the session was built at (0 = off): the stale-rail compare of the readout's applying signal (the live notch against the one this session holds). */
    val temperedBuiltNotch: Int = 0,

    // ── Digital-volume and channel-balance REMOVED from heretical gain stage ───
    // DVC and balance are redundant with OS-level controls on the Android
    // mixer path (hardware volume; Accessibility audio-balance — would double-apply).
    // ReplayGain remains as the ONLY float-domain gain component on the heretical path.

    /**
     * Human-readable label for the decoded SOURCE format (not the BT output codec).
     *
     * DSD branch: "DSD64" / "DSD128" / "DSD256" / "DSD512" — from [DsdRate.displayName].
     * PCM branch: "FLAC" / "MP3" / "AAC" / "WAV" / "Opus" / "OGG" / "ALAC" etc. —
     * derived from [android.media.MediaFormat.KEY_MIME] inside [MediaExtractorPcmSource].
     * "PCM" as the last-resort fallback for raw / unrecognised MIME types.
     *
     * Null until populated by the factory; UI renders [sourceFormatLabel ?: "PCM"].
     */
    val sourceFormatLabel: String? = null,

    /**
     * True when the source is a DSD file (DSF or DFF). When true, the Pipeline Card
     * shows a DECIMATION stage before DSP/RESAMPLE. False for all PCM sources.
     */
    val isDsdSource: Boolean = false,
    /**
     * DSD rate display label — "DSD64" / "DSD128" / "DSD256" / "DSD512".
     * Non-null only when [isDsdSource] is true.
     */
    val dsdRateLabel: String? = null,
    /**
     * Raw DSD bit frequency in Hz — e.g. 2_822_400 for DSD64.
     * Non-null only when [isDsdSource] is true. Used to render "2.82 MHz" in the
     * DECIMATION stage "Convert" row.
     */
    val dsdFrequencyHz: Long = 0L,

    /**
     * True when the source is being played via the native-DSD AudioTrack path
     * ([com.voxmachinaaudio.player.heretical.session.HereticalDsdStreamingSession]).
     *
     * Distinct from [isDsdSource]:
     * - [isDsdSource] is true for ALL DSD sources, whether decimated or native.
     * - [isNativeDsd] is true ONLY when the native DSD path was taken (the Engine
     *   handed the bitstream to Android as [android.media.AudioFormat.ENCODING_DSD]).
     *
     * When true: the Pipeline Card shows a NATIVE DSD sink stage (not AUDIOTRACK or DECIMATION);
     * the badge reads "HERETICAL · NATIVE DSD · <route>" (not "HERETICAL · DECIMATED · <route>").
     *
     * Defaults false — safe trailing default; all earlier callers compile unchanged.
     * Set to true only by [HereticalSessionFactory] on the [CreateResult.SuccessDsd] path.
     */
    val isNativeDsd: Boolean = false,

    /**
     * True when RG would be active for this track but the Engine yielded RG to the native-DSD
     * path (native DSD outranks RG; RG cannot apply to a 1-bit bitstream).
     *
     * **Exact meaning:** "the current DSD track's RG tags, fed to
     * [HereticalSessionFactory.computeRg], return active=true." DSD sources carry no RG tags
     * (NaN primitives) — so [computeRg](NaN, NaN, NaN, NaN, false) always returns active=false,
     * making this field always false in the current implementation. That is correct and truthful:
     * a tag-less DSD file has nothing to yield. If a future DSD format exposes RG tags, the
     * factory call-site will naturally surface them and this flag will activate.
     *
     * Only meaningful when [isNativeDsd] is true. When true, the Pipeline Card discloses:
     * "ReplayGain not applied — native DSD". The yield is NEVER silent.
     *
     * Contrast: when [isNativeDsd] is false (decimation fallback), RG runs normally on the float
     * chain and [replayGainActive] carries the live state.
     *
     * Defaults false — safe trailing default; all earlier callers compile unchanged.
     */
    val replayGainYieldedToNativeDsd: Boolean = false,

    // ── DECODE witness — decoder identity for SOURCE → DECODE stage ─────────────
    /**
     * Human-readable decoder identity for the Pipeline Card SOURCE → DECODE "Decoder" row,
     * in parity with the standard path's `source.decoderPath` names.
     *
     * PCM path:  "libFLAC" / "FFmpeg" (sovereign decoders), or "MediaCodec · <FMT> (fallback)"
     *   when the platform MediaCodec fallback served.
     *   DSD path:  the container PARSER — "DSF Parser" / "DFF Parser". NOT "DSD Decimator": the decimator is a DECODE-domain step, rendered as the
     *   Decoder row's "decimator → 32-bit float" suffix, not the decoder identity.
     *
     * Null default for backward-compatible callers (emptyDiagnosticsSnapshot, tests).
     * The card falls back: null + !isDsdSource → "—" (honest unknown); null + isDsdSource →
     * "DSD Parser" (generic container fallback).
     */
    val decoderLabel: String? = null,

    // ── Channel-conform witness ─────────────────────────────────────────────────
    // The conform stage (mono→stereo duplicate / multichannel→stereo downmix) runs between
    // the decoded baseSource and the DSP chain. Without these fields the snapshot is blind to it —
    // the Pipeline Card showed nothing for a real, potentially lossy transformation (5.1/3.0
    // downmix drops the LFE channel and blends). These two fields surface it.

    /**
     * Channel count of the decoded source BEFORE channel-conform ran.
     *
     * Captured from [com.voxmachinaaudio.player.heretical.source.PcmFloatSource.channelCount]
     * immediately before [com.voxmachinaaudio.player.heretical.transform.HereticalTransformationFactory.conformChannels]
     * is called. After conform the count is always 2 (stereo).
     *
     * Defaults to 2 (stereo passthrough) for backward-compatible callers that do not
     * populate this field — so the CHANNEL CONFORM stage is hidden for older snapshots,
     * which is correct (no conform label, no card stage).
     *
     * Zero [engine.*] / [audio.*] imports (charter.H1).
     */
    val sourceChannelCount: Int = 2,

    /**
     * Human-readable description of the channel-conform action performed on this session,
     * or null when no conform occurred (already-stereo source — passthrough, card stage hidden).
     *
     * Mapping (mirrors what [com.voxmachinaaudio.player.heretical.transform.HereticalTransformationFactory.conformChannels] does):
     * - 1ch (mono)  → `"Mono → stereo"` (lossless L = R duplicate)
     * - 2ch (stereo) → `null` (passthrough — card hides CHANNEL CONFORM)
     * - 3ch (3.0)   → `"3.0 → stereo"` (coefficient downmix)
     * - 6ch (5.1)   → `"5.1 → stereo · LFE dropped"` (lossy — LFE channel discarded)
     * - other counts → refused upstream ([com.voxmachinaaudio.player.heretical.transform.HereticalChannelLayoutUnsupported])
     *
     * Null default for backward-compatible callers. The card uses null as the visibility gate:
     * `if (snap.channelConformLabel != null)` — so absent snapshots are inert.
     *
     * Zero [engine.*] / [audio.*] imports.
     */
    val channelConformLabel: String? = null,

    /**
     * Confession collapse: true iff
     * [channelConformLabel]'s layout was derived from a WITNESSED DSDIFF declared channel
     * order, never the count-only assumption. Drives `RenderPipelineCard`'s "Order" caveat
     * sub-row: `true` → "Witnessed (declared in file)"; `false` (default) → unchanged
     * "Assumed (channel count only)". DSDIFF-only — WavPack's own caveat is untouched.
     *
     * Zero [engine.*] / [audio.*] imports (charter.H1).
     */
    val channelOrderWitnessed: Boolean = false,

    /**
     * Current posture of the heretical sink for this session.
     *
     * Carries [com.voxmachinaaudio.player.heretical.session.HereticalSink.postureFlow] into
     * the snapshot type. It is CONSUMED for rendering: `hereticalBadgeText()` in
     * RenderPipelineCard + the NowPlayingScreen badge derive the PENITENT verdict/modifier from it,
     * and the widget badge gates on it.
     *
     * Default [HereticalPosture.Resigned] with [RouteKind.Unknown] preserves the prior
     * behavior at every existing construction site — they compile unchanged with the
     * trailing default. Under `HERETICAL` policy the posture is always [HereticalPosture.Resigned];
     * under `PENITENT` policy the factory emits the full posture range via
     * [com.voxmachinaaudio.player.heretical.session.HereticalSink.postureFlow].
     */
    val posture: HereticalPosture = HereticalPosture.Resigned(RouteKind.Unknown),

    // ── AAudio transport diagnostics ─────────────────────
    // All fields default to inert values (0 / false / -1L) so the 16 existing construction
    // sites and all existing callers compile unchanged. The factory populates these at
    // COMMIT when `PENITENT` policy is active and a native AAudio tier (EXCLUSIVE or SHARED) is realized.

    /**
     * Realized AAudio sharing mode (raw NDK AAudio.h value, unremapped through the JNI):
     * `0` = `AAUDIO_SHARING_MODE_EXCLUSIVE` (Penitent EXCLUSIVE/MMAP tier — [HereticalPosture.PenitentGranted]).
     * `1` = `AAUDIO_SHARING_MODE_SHARED` — an ACCEPTED native tier ([HereticalPosture.PenitentNative]):
     *   native rate, mixer in path, NOT a bypass claim.
     * Default `-1` (NO AAudio session — not populated on the HERETICAL/AudioTrack path or before COMMIT).
     *   The sentinel is DISTINCT from every real tier (0,1), so an uninitialized session can never
     *   render as a real tier. The PENITENT-AAUDIO section additionally gates on POSTURE
     *   (PenitentGranted || PenitentNative) — see `AdvancedDiagnosticsScreen`.
     *
     * FROZEN AT COMMIT: this captures the realized tier at COMMIT and is NOT updated on a later
     * reconnect that changes tier (EXCLUSIVE↔SHARED). Such a reconnect updates the posture via
     * emitPosture but this field retains its COMMIT-time value — a reconnect-staleness carry (see
     * [com.voxmachinaaudio.player.heretical.session.HereticalReconnectWorker]).
     *
     * NOT RENDERED AS A TIER: the rendered tier surfaces (badge, AdvancedDiagnostics "Sharing Mode" row,
     * SignalPathVerdict) all derive their label from the LIVE [posture], NOT this field, so they cannot diverge from the badge across a reconnect.
     * This field is retained as the raw COMMIT-time witness value (ABI-pinned by TruthfulTierSharingModeAbiTest);
     * the Pipeline Card reads only whether it is set (an AAudio session runs DSP ahead of the resampler).
     */
    val aaudioSharingMode: Int = -1, // (-1 = no AAudio session; 0 = EXCLUSIVE, 1 = SHARED)

    /**
     * Realized AAudio sample rate in Hz as reported by the platform at COMMIT time.
     * May differ from the requested 48000 Hz on HALs that realize at their own native rate
     * (e.g., Qualcomm stacks that report 44100 Hz after an EXCLUSIVE-at-48k open).
     * Default `0` (inert).
     */
    val aaudioSampleRate: Int = 0,

    /**
     * Realized AAudio format constant stored as an [android.media.AudioFormat] `ENCODING_*` value
     * (e.g. [android.media.AudioFormat.ENCODING_PCM_FLOAT]=4, [android.media.AudioFormat.ENCODING_PCM_16BIT]=2)
     * — NOT the raw AAudio format enum (I16=1, FLOAT=2). Translated at COMMIT by [HereticalAAudioSink].
     * Default `0` (inert — `AAUDIO_FORMAT_INVALID`).
     */
    val aaudioFormat: Int = 0,

    /**
     * Frames per burst of the EXCLUSIVE AAudio stream, as reported by the platform.
     * Used to size the SPSC ring and the pacing-loop's offer-chunk. The Advanced Diagnostics
     * surface exposes this so the listener can see the hardware's burst cadence.
     * Default `0` (inert).
     */
    val framesPerBurst: Int = 0,

    /**
     * Realized AAudio performance mode (`AAUDIO_PERFORMANCE_MODE_LOW_LATENCY`=12, `POWER_SAVING`=11,
     * `NONE`=10), or `0` = not-applicable (HERETICAL/AudioTrack path or pre-COMMIT).
     *
     * An ASSERTED-register witness for the GRANTED card —
     * a realized LOW_LATENCY stream may still be FastMixer-served inside AudioFlinger, so this NEVER
     * proves mixer bypass (C2 axiom). The card renders it as a probable-not-proven signal.
     */
    val aaudioPerformanceMode: Int = 0,

    /**
     * Framework-conversion disqualifier: `0` = unknown / not-applicable (pre-API-34 or HERETICAL
     * path), `1` = hardware params match realized (no format/rate/channel conversion at the
     * framework→HAL interface — does NOT prove absence of mixing/effects), `2` = hardware params
     * diverge (framework IS converting → the mixer is definitively in the path; a WITNESSED-NEGATIVE).
     *
     * The only witnessable signal about mixer presence on
     * a granted EXCLUSIVE stream. Value `2` lets the card state a witnessed-negative; value `1` is
     * "matched", never "bypassed" (mixer bypass is unwitnessable in this NDK).
     */
    val aaudioFrameworkConversion: Int = 0,

    /**
     * Hardware-endpoint sample rate in Hz (API 34+; `0` = unknown / pre-34 / non-AAudio path).
     *
     * A REPORTED lower-layer witness (AAudio testimony
     * from below the mixer, NOT a wire measurement) — disclosed as the Endpoint Rate row beside the
     * realized stream rate. **Frozen at COMMIT** like every snapshot field; staleness after a
     * param-changing reconnect is unreachable by construction (vanished endpoint → PenitentDenied
     * suppresses the block; same-endpoint re-open carries identical params; a genuine new endpoint is
     * a user-driven rebuild → fresh snapshot).
     */
    val aaudioHardwareSampleRate: Int = 0,

    /**
     * Hardware-endpoint format as an [android.media.AudioFormat] `ENCODING_*` value (API 34+; `0` =
     * unknown / pre-34 / non-AAudio path / unrecognized format). Translated once at COMMIT from the
     * raw `aaudio_format_t` via [HereticalAAudioSink.aaudioFormatToEncoding].
     *
     * **Frozen at COMMIT** (see [aaudioHardwareSampleRate]).
     */
    val aaudioHardwareFormat: Int = 0,

    /**
     * True when [HereticalPcmPacker] applies TPDF dither on this session — i.e. when the
     * AAudio EXCLUSIVE stream targets a sub-32-bit integer format (S16_LE / S24_3LE / S24In32).
     *
     * Sourced at COMMIT time from [effectiveNarrowingPlanFinal]: non-null AND
     * [NarrowingPlan.targetSpec] != [HereticalPcmSpec.S32_LE]. S32_LE carries TPDF in the
     * plan but [HereticalPcmPacker.packS32_LE] applies NO dither (float32→int32 is lossless
     * for practical amplitudes, §PK1) — a non-null plan alone would over-assert.
     *
     * Always `false` on the AudioTrack path (the OS narrows float→int invisibly; the Engine
     * does not own that packer). Default `false` (trailing default — safe for all earlier
     * call sites).
     */
    val ditherActive: Boolean = false,

    /**
     * True when this session is on the float arm SOLELY because `commitRg.active == true`
     * (the track carries active ReplayGain) — i.e. every passthrough-eligibility condition
     * would hold EXCEPT that RG is active.
     *
     * When this is true and RG is subsequently disabled, [HereticalPipeline.refreshGain]
     * will launch a restore-rebuild so the session returns to the integer-passthrough arm
     * and the passthrough badge is reinstated (no resample/repack/DSP — conform disclosed separately).
     *
     * False (the safe default) in all cases where the session is on the float arm for
     * structural reasons (resampling, DSP active, mono source, float source, codec
     * ineligible for integer passthrough, rate/depth mismatch at COMMIT). In those cases
     * disabling RG would NOT restore passthrough — a rebuild would simply re-land on the
     * float arm at a waste of an audible gap.
     *
     * Populated at the COMMIT disconfirm site in [HereticalSessionFactory.createForPenitent];
     * remains `false` on confirmed-passthrough sessions (Arm 0 is already passthrough, no
     * restore needed) and on all AudioTrack (HERETICAL) sessions.
     *
     * Default `false` — trailing default, all earlier construction sites compile unchanged.
     */
    val passthroughBlockedByGainOnly: Boolean = false,

    /**
     * The epoch-ms stamp `launchSession` mints when this session is installed: set at birth by the three install sites, carried unchanged by every re-emit
     * (`withLiveFields`). The VM's edge for "the first snapshot of a new session" (USB's `!wasReservoir && isReservoir`). 0 = not stamped.
     */
    val sessionStartTs: Long = 0L,
) {
    /**
     * The measured passband ripple, -3 dB point and phase deviation of the running pair under a minimum-phase mode, read from the
     * native `describe` when first asked. A `copy` (the publish on a rate change or a filter-mode hot-swap) is a new instance, so the
     * figures always follow the pair and the mode that RUN. Null for the other modes, a pair that does not convert, or no native layer.
     * The conform leaves two channels before the chain, so the pair is described at two.
     */
    internal val measuredFigures: com.voxmachinaaudio.player.heretical.transform.HereticalMeasuredFigures? by lazy {
        resamplerFilterMode?.let {
            com.voxmachinaaudio.player.heretical.transform.hereticalMeasuredFigures(sourceSampleRateHz, sampleRateHz, 2, it)
        }
    }
}

/**
 * [PipelineDiagnostics] implementation for the heretical pipeline.
 *
 * Carries [HereticalDiagnosticsSnapshot] for consumption by the UI layer via the
 * service-level [kotlinx.coroutines.flow.Flow]<[PipelineDiagnostics]>. The UI does
 * `when (diag) { is HereticalDiagnostics -> … }` to branch on pipeline type.
 *
 * Does not use a separate `audio.diagnostics.HereticalRouteDiagnosticsSnapshot` publisher type;
 * complete segregation prohibits importing that package.
 */
public data class HereticalDiagnostics(
    val snapshot: HereticalDiagnosticsSnapshot,
) : PipelineDiagnostics {
    /**
     * True when this carries an installed session's snapshot, false for the pipeline's
     * "no session yet" sentinel (whose [HereticalDiagnosticsSnapshot.sessionStartTs] is 0). A
     * plain marker for the diagnostics card's gate, so no
     * caller compares this data class against the pipeline's private sentinel. Every install
     * stamps the birth timestamp and every re-emit of an installed session carries it
     * (`withLiveFields`); only the pre-install emits (the sentinel) carry 0.
     */
    val hasSession: Boolean get() = snapshot.sessionStartTs != 0L
}
