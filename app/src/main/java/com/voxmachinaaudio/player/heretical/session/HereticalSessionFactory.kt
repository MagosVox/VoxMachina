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
package com.voxmachinaaudio.player.heretical.session

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.PowerManager
import android.util.Log
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeBridge
import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.bt.BtRoute
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.common.WAV_MIME_TYPES
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.common.TempoGrid
import com.voxmachinaaudio.player.common.benedictionShaping
import com.voxmachinaaudio.player.common.benedictionSynthesisCornerHz
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder
import com.voxmachinaaudio.player.heretical.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.heretical.dsd.DsdStreamUtils
import com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.dsp.AuditoryCompConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.heretical.dsp.EqConfiguration
import com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResolver
import com.voxmachinaaudio.player.heretical.decode.HereticalDecodedDsdRefusedException
import com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.ChannelLayout
import com.voxmachinaaudio.player.heretical.transform.HereticalChannelLayoutUnsupported
import com.voxmachinaaudio.player.heretical.transform.HereticalTransformationFactory
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Factory for heretical streaming sessions.
 *
 * Resolves the target [BtRoute] only from the user's saved BT route selection,
 * captures codec configuration at
 * construction time (static-target rule), constructs the full audio pipeline
 * (BassPrint → resampler → DSP → [HereticalAudioTrackSink] on the AudioTrack path;
 * DSP → resampler → [HereticalPcmPacker] (with TPDF dither) → AAudio on the PENITENT-GRANTED
 * path; native DSD → [HereticalDsdAudioTrackSink] via the pre-emptive DSD fork),
 * and returns a ready [HereticalStreamingSession] / [HereticalAAudioStreamingSession] /
 * [HereticalDsdStreamingSession] wrapped in [CreateResult.Success] / [CreateResult.SuccessAAudio] /
 * [CreateResult.SuccessDsd] respectively.
 * Dither is NOT in the AudioTrack chain — it lives exclusively in [HereticalPcmPacker] on
 * the AAudio/GRANTED path.
 *
 * ## Route resolution order [HereticalRouteSelection]
 *
 * - [HereticalRouteSelection.BuiltInSpeaker]: short-circuit — pin TYPE_BUILTIN_SPEAKER via
 *   [resolveBuiltinSpeaker]; all BT resolution steps are skipped entirely. This is the ONLY
 *   path that guarantees speaker output while BT is connected.
 * - [HereticalRouteSelection.Bt]: resolve the saved (productName, profile) pair against
 *   [BtRouteRepository.routes.value]; if not found, fall to the speaker floor.
 * Missing/default route state is [HereticalRouteSelection.BuiltInSpeaker]. It pins the
 * built-in speaker; connected routes must be picked deliberately.
 *
 * ## Static-target rule
 *
 * Codec config is captured from the [BtRoute] at session-construction time. Mid-session
 * codec changes are NOT applied — the format snapshot is locked at factory creation time.
 */
internal class HereticalSessionFactory(
    private val appContext: Context,
    private val btRouteRepository: BtRouteRepository,
    private val btRoutePreferences: BtRoutePreferences,
    /** Live orchestrator display name for rejection messages. */
    private val getDisplayName: () -> String?,
    /**
     * The REQUEST's identity (songId, URI, MIME, DSD witness) the host observed for the queue's current track, supplied from ONE read of that track (the
     * queueLock read), so the four never belong to different tracks. The DSD witness is tri-state ([HereticalDsdWitness.Present], [HereticalDsdWitness.Absent],
     * [HereticalDsdWitness.ContainerRefused]; a `ContainerRefused` is refused typed in [buildAudioSource] before any decoder opens). A null songId is a SAF or
     * file-picker source with no library row (no read, the stage inert); a null mime disables the decode MIME ladder's rung 1. Read once at the top of [create].
     */
    private val readRequestIdentity: () -> RequestIdentity,
    /** Live EQ configuration. */
    private val getEqConfiguration: () -> EqConfiguration?,
    /** Live Convolver configuration. */
    private val getConvolverConfiguration: () -> ConvolverConfiguration?,
    /** Live loaded Convolver IR. */
    private val getLoadedConvolverIr: () -> ConvolverIr?,
    /** Live Crossfeed configuration. */
    private val getCrossfeedConfiguration: () -> CrossfeedConfiguration?,
    /** Live Auditory Compensation configuration. */
    private val getAuditoryCompConfiguration: () -> AuditoryCompConfiguration?,
    /** Live resampler filter mode. */
    private val getResamplerFilterMode: () -> ResamplerFilterMode,
    // Gain boundary: ONE scalar (ReplayGain, or the measured level and the credit).
    // The gain stage applies ONE scalar (ReplayGain, or the measured loudness level plus the credit the BassPrint stage took); DVC/balance are OS-level controls.
    // The computation lambda's body lives at the service boundary (outside the seal) and may import audio.*; heretical/ only receives
    // and emits primitives. RG is sourced from the heretical track's OWN decoded tags.
    /**
     * Computes the RG scalar from the heretical track's own decoded tags.
     *
     * Receives the four float primitives (NaN = absent) from [AudioSourceResult] and an
     * [isOpus] flag, and returns an [RgComputed] holding the linear scalar, active flag, and
     * mode label. The computation (ReplayGainTagParser + ReplayGainScalar + store-sourced
     * enabled/mode) lives in PlaybackService outside the seal; only primitives cross the boundary.
     *
     * Default: returns RgComputed(1.0f, false, null) — unity, inactive, no label. Safe for
     * test contexts that do not supply the full service computation.
     *
     * [creditDb] is an EXPLICIT argument of every call, the credit of the resolution the caller's own
     * `create` frame holds (never a factory field), so the seed at [buildAudioSource] carries the right credit from the first chunk. [measured] is the
     * row's loudness from this create's row read (the want's inputs), or null where the service's own cache serves (a refresh).
     */
    private val computeRg: (
        trackGainDb: Float, trackPeak: Float,
        albumGainDb: Float, albumPeak: Float,
        isOpus: Boolean,
        creditDb: Float,
        measured: HereticalMeasuredLoudness?,
    ) -> RgComputed = { _, _, _, _, _, _, _ ->
        // source = NONE matches active=false/linear=1.0 (the "no normalization" default).
        // Inert today (the card gates on `active`), but keeps the (active,source) pairing
        // consistent so a future consumer keying on `source` is never handed a false REPLAYGAIN default.
        RgComputed(
            linear = 1.0f,
            active = false,
            modeLabel = null,
            source = com.voxmachinaaudio.player.heretical.diagnostics.HereticalNormalizationSource.NONE,
        )
    },
    /**
     * Injected event dispatcher — CONTAMINATION SEVER for engine.coordinator.CoordinatorEvent +
     * engine.queue.QueueEvent. The service adapts [HereticalPipelineEvent] to its own
     * event buses at the injection site. The factory dispatches rejection events here; the
     * session dispatches completion/cancel/error events via the same lambda passed through.
     */
    private val dispatchEvent: (HereticalPipelineEvent) -> Unit,
    /**
     * Live route witnessing callback. Invoked from [HereticalAudioTrackSink] when the
     * AudioTrack's routed device is first known (after play()) and on any mid-session
     * re-routing. The pipeline uses this to re-emit [HereticalDiagnostics] with the
     * updated [HereticalRoute] and device product name so the Pipeline Card and badge
     * update live.
     *
     * Stored at factory construction time — applies to every session created by this factory.
     * Null disables live route witnessing.
     */
    private val onRouteChanged: ((HereticalRoute, String?) -> Unit)? = null,
    /**
     * Callback invoked on the pacing thread after a resampler filter-mode hot-swap
     * completes inside [HotSwappableResamplerSource.drainPendingFilterMode].
     *
     * Receives the newly-active [ResamplerFilterMode] and the source sample rate (Hz) so
     * the pipeline can re-emit [HereticalDiagnostics] with the updated filter-mode, keeping
     * the Pipeline Card RESAMPLE "Filter" row truthful without a session rebuild.
     *
     * The callback is wired to [HotSwappableResamplerSource.onFilterModeApplied] inside
     * [buildAudioSource] only when resampling actually occurs. Null when not needed.
     */
    private val onFilterModeApplied: ((ResamplerFilterMode, sourceRateHz: Int) -> Unit)? = null,
    /**
     * Callback invoked on the pacing thread when a filter-mode offer accepted at the offer-time ceiling read is refused
     * at the drain (the rate changed between offer and drain, or the native build failed). The running resampler and
     * mode are kept; this delivers the typed reason, the refused mode and both rates so the refusal is never silent.
     * Wired to [HotSwappableResamplerSource.onFilterModeRefused] beside [onFilterModeApplied].
     */
    private val onFilterModeRefused: (
        (ResamplerFilterMode, com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason,
            sourceRateHz: Int, targetRateHz: Int) -> Unit
    )? = null,
    /**
     * Callback invoked when the LIVE route on an active
     * native-DSD session departs WiredHeadset to a DEFINITE non-eligible route (BT/Speaker).
     *
     * Threaded into [HereticalDsdAudioTrackSink.onDsdRouteViolation] for every DSD session this
     * factory creates. The implementation must dispatch a stop to the pipeline on a non-blocking
     * coroutine — never block the routing callback thread. Null disables runtime enforcement.
     *
     * Provided by [HereticalPipeline] as `{ scope.launch { stop() } }`.
     */
    private val onDsdRouteViolation: (() -> Unit)? = null,
    /**
     * Suspending resolver for the covenant-witnessed
     * canonical device key (`VVVV:PPPP`) given a USB product name.
     *
     * Called inside [create] and [createForPenitent] when [HereticalRouteSelection.UsbShared]
     * is the active route. The lambda delegates to
     * [com.voxmachinaaudio.player.data.sanctum.SanctumEventDao.selectCanonicalDeviceKeyByName],
     * returning the most-recent non-null `deviceKey` from `axis='device_name'` rows for the
     * given product name, or null when the DAC has not been witnessed by the covenant or the
     * DAO is unavailable.
     *
     * Null lambda disables key resolution (non-USB routes, non-Sanctum configurations).
     * The resolved key is stored on [HereticalStreamingSession.resolvedDeviceKey] and
     * [HereticalAAudioStreamingSession.resolvedDeviceKey] and forwarded to
     * [HereticalLifecycleManager]'s wayward-telemetry helpers (honest-null posture:
     * a null key MUST NOT be stored as an empty string or a sentinel value).
     */
    private val resolveDeviceKey: (suspend (productName: String) -> String?)? = null,
    /**
     * The BassPrint slider's notch the next `create` runs at (0 = off, 0 … 10), read ONCE at the top of [create] and carried through it (never
     * re-read). At 0 [create] performs no read and the session is bit-identical to today.
     */
    private val getTemperedNotch: () -> Int = { 0 },
    /**
     * The row read for [songId] at [notch] and [policy]: ONE snapshot per call, resolved service-side (the lane imports nothing from
     * `engine.*`, `audio.*` or `data.loudness`). A suspend read per songId, bounded by [TEMPERED_READ_TIMEOUT_MS]; it never goes through the service's global
     * single-flight loudness refresh (which drops a second songId), and it never blocks a thread. Null: no row, or the read failed.
     */
    private val readTemperedSnapshot: (suspend (songId: Long, notch: Int, policy: FidelityPolicy) -> HereticalTemperedSnapshot?)? = null,
    /**
     * Abandons a startup restore of the saved room that is still pending (it is out of time: the host states
     * "not opened in time" on the card and the room stays off until re-picked). Called once at the top of [create], unconditionally, so
     * no create waits. The lane never imports `engine.*`: the host supplies it (required).
     */
    private val abandonRoomRestore: () -> Unit,
    /** The skip length set now, in seconds; 0 keeps nothing ready. */
    private val getSkipSeconds: () -> Int = { 0 },
    /** The transition length set now, in seconds; 0 joins without a blend. Read where it is used, never held. */
    private val getTransitionSeconds: () -> Int = { 0 },
    /** A track's measured beat grid, or null; a crossfade with both tracks' beats matches them. */
    private val readTempoGrid: (suspend (songId: Long) -> TempoGrid?)? = null,
) {

    /**
     * The ledger of the session being built, replaced by a fresh one at each [create] (a fresh ledger per session
     * is the reset) and read by the pipeline to publish the lane's clip counts.
     */
    @Volatile internal var clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger =
        com.voxmachinaaudio.player.common.SessionClipLedger()

    internal companion object {
        private const val TAG = "HereticalSessionFactory"

        /** Safe-fallback sample rate (48 kHz). */
        internal const val CODEC_FALLBACK_SAMPLE_RATE_HZ = 48_000

        /** Safe-fallback bit depth (16-bit). */
        internal const val CODEC_FALLBACK_BITS_PER_SAMPLE = 16

        private val CODEC_FALLBACK_ENCODING = AudioFormat.ENCODING_PCM_16BIT

        private const val CHUNK_FRAMES = HereticalStreamingSession.CHUNK_FRAMES

        /**
         * The bound on the stage's row read in [create], ms: the USB lane's own `TemperedPublisher.COLD_READ_TIMEOUT_MS` (100 ms)
         * mirrored here because the lane imports nothing from `engine.*`. A read that times out leaves the session
         * dry (the stage inert, shown); the next `create` reads again.
         */
        internal const val TEMPERED_READ_TIMEOUT_MS = 100L

        /**
         * CONTAMINATION SEVER for engine.regime.RegimeClassifier.selectDsdIntermediateRateHz.
         * MIRROR: engine/regime/RegimeClassifier.kt selectDsdIntermediateRateHz — keep in sync.
         *
         * Selects the highest candidate PCM rate that satisfies the byte-alignment constraint:
         *   ratio = (dsdRate.bitRateHz / rate).toInt()  must satisfy  ratio >= 8 && ratio % 8 == 0
         *
         * Candidates (descending): [705_600, 352_800, 176_400, 88_200, 44_100].
         * The first candidate whose ratio satisfies the constraint is returned.
         *
         * Verified outputs:
         *   DSD64  (2_822_400 Hz) → 352_800 Hz  (ratio = 8)
         *   DSD128 (5_644_800 Hz) → 705_600 Hz  (ratio = 8)
         *   DSD256 (11_289_600 Hz) → 705_600 Hz (ratio = 16)
         *   DSD512 (22_579_200 Hz) → 705_600 Hz (ratio = 32)
         *
         * Defensive floor: 88_200 Hz if no candidate satisfies the constraint (unreachable for
         * any standard DSD rate in [DsdRate], but guards future additions).
         */
        internal fun selectDsdIntermediateRateHz(dsdRate: DsdRate): Int {
            val candidates = listOf(705_600, 352_800, 176_400, 88_200, 44_100)
            return candidates.firstOrNull { rate ->
                val ratio = (dsdRate.bitRateHz / rate).toInt()
                ratio >= 8 && ratio % 8 == 0
            } ?: 88_200
        }

        /**
         * The lane typed rejection for a DSD decimator build refusal:
         * the native memory ceiling (refusal code 4) is [RejectionReason.DECIMATOR_MEMORY_CEILING], every other
         * code - a rate pair, channel count or filter no plan was designed for, or a failed allocation (0) - is
         * [RejectionReason.DECIMATOR_BUILD_FAILED]. Pure, beside [resamplerRejectionReason]'s role, so a plain-JVM test calls it per code.
         */
        internal fun decimatorRejectionReason(refusal: Int): RejectionReason =
            if (refusal == com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException.REFUSAL_MEMORY) {
                RejectionReason.DECIMATOR_MEMORY_CEILING
            } else {
                RejectionReason.DECIMATOR_BUILD_FAILED
            }

        /**
         * Probe whether [AudioFormat.ENCODING_PCM_FLOAT] is supported by the platform for
         * the given sample rate.
         *
         * Delegates to [AudioTrack.getMinBufferSize] with the float encoding; a valid
         * (> 0, non-error) result means the platform AudioTrack allocator accepts float.
         * This is the authoritative probe — `AudioManager.getProperty` keys do not cover
         * float encoding capability.
         *
         * Returns `true` when float is supported, `false` when only integer PCM is available.
         */
        internal fun isFloatEncodingSupported(sampleRateHz: Int): Boolean {
            val min = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
            return min > 0 && min != AudioTrack.ERROR && min != AudioTrack.ERROR_BAD_VALUE
        }

        /**
         * Resolve [HereticalAudioFormat] and [HereticalDiagnosticsSnapshot] from a [BtRoute].
         *
         * If the route carries confirmed format fields, those values are used as the session
         * codec target (static-target). Otherwise the safe-fallback is applied: 48 kHz /
         * 16-bit / [AudioFormat.ENCODING_PCM_16BIT].
         *
         * [HereticalDiagnosticsSnapshot.isCodecWitnessed] reflects which path was taken.
         *
         * Encoding is negotiated to [AudioFormat.ENCODING_PCM_FLOAT] where the
         * device supports it (probe via [isFloatEncodingSupported]). Falls back to
         * [AudioFormat.ENCODING_PCM_16BIT] with truthful disclosure (bitsPerSample=16 in diag).
         */
        internal fun resolveFormatAndDiagnostics(route: BtRoute): Pair<HereticalAudioFormat, HereticalDiagnosticsSnapshot> {
            val routeSampleRate = route.sampleRateHz
            val routeBps = route.bitsPerSample

            val witnessed = routeSampleRate != null && routeSampleRate > 0
                && routeBps != null && routeBps > 0
                && route.codec != null && route.codec != BtCodec.UNKNOWN

            val sampleRateHz: Int
            val encoding: Int
            val bitsPerSample: Int

            if (witnessed) {
                sampleRateHz = routeSampleRate!!
                bitsPerSample = routeBps!!
                // Negotiate encoding — prefer FLOAT where supported, else 16-bit.
                encoding = if (isFloatEncodingSupported(sampleRateHz)) {
                    AudioFormat.ENCODING_PCM_FLOAT
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
            } else {
                sampleRateHz = CODEC_FALLBACK_SAMPLE_RATE_HZ
                bitsPerSample = CODEC_FALLBACK_BITS_PER_SAMPLE
                encoding = CODEC_FALLBACK_ENCODING
            }

            val bufferSize = HereticalAudioTrackSink.computeBufferSizeBytes(sampleRateHz, encoding)

            val format = HereticalAudioFormat(
                sampleRateHz = sampleRateHz,
                encoding = encoding,
                bufferSizeBytes = bufferSize,
            )

            val diag = HereticalDiagnosticsSnapshot(
                codec = route.codec,
                sampleRateHz = sampleRateHz,
                bitsPerSample = bitsPerSample,
                isCodecWitnessed = witnessed,
                deviceProductName = route.productName,
                profile = route.profile,
            )

            return format to diag
        }

        /**
         * Pure type-selector for the wired headphone arm — single-sourced in the companion so
         * unit tests can call [HereticalSessionFactory.pickWiredDeviceType] without constructing
         * a factory instance (avoids Android context / [BtRouteRepository] dependencies in JVM
         * unit tests). The instance method [pickWiredDeviceType] delegates here.
         *
         * Selects TYPE_WIRED_HEADPHONES (4) over TYPE_WIRED_HEADSET (3) when both are present
         * (headphones = pure playback, preferred). Returns null when neither type is present.
         *
         * **PARTITION INVARIANT:** [AudioDeviceInfo.TYPE_USB_HEADSET] (22) is NEVER returned —
         * USB-C dongle DACs belong on the USB-shared road.
         */
        internal fun pickWiredDeviceType(types: List<Int>): Int? {
            // AudioDeviceInfo.TYPE_WIRED_HEADPHONES = 4; TYPE_WIRED_HEADSET = 3
            return when {
                types.contains(AudioDeviceInfo.TYPE_WIRED_HEADPHONES) -> AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                types.contains(AudioDeviceInfo.TYPE_WIRED_HEADSET)    -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                else -> null
            }
        }

        /**
         * Pure type-selector for the built-in speaker arm — single-sourced in the companion
         * (mirrors [pickWiredDeviceType] discipline) so JVM unit tests can call
         * [HereticalSessionFactory.pickSpeakerDeviceType] without constructing a factory instance.
         *
         * Preference: [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER] over
         * [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE] (plain speaker is the unconditional floor;
         * SAFE is the fallback mandated by Charter PE2 and [resolveBuiltinSpeaker]).
         *
         * Returns null when neither type is present (the caller, [resolveBuiltinSpeaker], rejects
         * the session via [RejectionReason.SPEAKER_DEVICE_NOT_FOUND]).
         */
        internal fun pickSpeakerDeviceType(types: List<Int>): Int? { // companion — single source of truth
            // AudioDeviceInfo.TYPE_BUILTIN_SPEAKER = 2; TYPE_BUILTIN_SPEAKER_SAFE = 24 (API 31+)
            return when {
                types.contains(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)      -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                types.contains(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
                else -> null
            }
        }

        /**
         * Pure discrimination for the `deviceId <= 0` abort branch in [createForPenitent].
         *
         * Single-sourced in the companion (mirror of [pickWiredDeviceType] discipline) so JVM unit
         * tests can call [HereticalSessionFactory.absentDeviceRefusalReason] without constructing a
         * factory instance (avoids Android context / [BtRouteRepository] dependencies).
         *
         * - [HereticalRouteSelection.WiredHeadset] → [AAudioRefusalReason.DEVICE_NOT_CONNECTED]:
         *   the route class is eligible; the absence of a connected device is a DEVICE-STATE fact,
         *   not a software fault.
         * - Everything else (speaker floor) → [AAudioRefusalReason.INTERNAL]:
         *   the speaker should always resolve; failure here IS a genuine internal fault.
         *
         * Phase is always [RefusalPhase.OPEN_TIME] (no AAudio open was attempted).
         */
        internal fun absentDeviceRefusalReason(route: HereticalRouteSelection): AAudioRefusalReason =
            if (route is HereticalRouteSelection.WiredHeadset) {
                AAudioRefusalReason.DEVICE_NOT_CONNECTED
            } else {
                AAudioRefusalReason.INTERNAL
            }
    }

    /**
     * Rejection reason vocabulary — Charter §VI Anti-Pattern 1: all rejection paths surface
     * an explicit reason; no silent fallback.
     *
     * Expanded with specific causes so rejection messages name the real truth
     * rather than the generic "no audio source" where the cause is known.
     */
    internal enum class RejectionReason(val displayMessage: String) {
        NO_AUDIO_SOURCE(
            "The Engine could not open this track — no audio source is available for it.",
        ),
        // An unknown future compression type is not supported on the heretical path; DST and stereo WVDSD are supported and never reach this reason.
        COMPRESSED_DSD_UNSUPPORTED(
            "This DSD file uses an unsupported compression format; " +
                "the Engine cannot decode it in this playback mode.",
        ),
        // Fires ONLY for the admission-time ceiling-exceeded refusal in chooseDsdByteSource
        // (streamInfo.channelCount > WavpackDsdNativeBridge.MAX_CHANNELS, checked BEFORE native open); never for
        // probe-vs-native divergence, which has its own reason below. The text names the real ceiling (Charter A1/B2).
        MULTICHANNEL_WVDSD_UNSUPPORTED(
            "This WavPack-DSD file declares more channels than the Engine can " +
                "decode. WavPack-DSD decoding supports up to " +
                "${WavpackDsdNativeBridge.MAX_CHANNELS} channels.",
        ),
        // A distinct WVDSD refusal cause, separate from MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE below.
        // Fires from the native open()-time layout
        // check (`kUnsupportedChannels` /`kGroupInconsistent`)
        // — the file carries no nameable speaker layout at all (e.g. no
        // ID_CHANNEL_INFO on a 5.1 file). Unlike MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE,
        // **no channel-count comparison ever occurs for this cause** — there is no
        // probe count and no native count to disagree with one another, only a
        // layout the decoder could not name.
        MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE(
            "This WavPack-DSD file's speaker layout could not be named by the " +
                "Engine's decoder when the file was opened. The Engine will not " +
                "play it under an assumed layout.",
        ),
        // Companion reason for the
        // authority-divergence refusal in chooseDsdByteSource — the probe's
        // admission-time channel count (first physical block only) disagrees with
        // what the native engine determines once the file is actually opened. This
        // is NOT a channel-count-exceeded condition (it can fire on a file the
        // probe read as 2ch) and must not share text with
        // [MULTICHANNEL_WVDSD_UNSUPPORTED] or [MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE]
        // above — the three causes are distinct and the split exists so none of the
        // three messages claims another's cause. This reason fires ONLY for the genuine post-open probe-vs-native count comparison;
        // the open-time "no layout could be named at all" cause has its own reason ([MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE]) above.
        MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE(
            "This WavPack-DSD file's channel layout could not be verified — the " +
                "declared channel count does not match what the Engine's decoder " +
                "determines once the file is opened. The Engine will not play it " +
                "under an assumed layout.",
        ),
        // No decode rung could open this file.
        // It fires only after the full ladder is exhausted — sovereign libFLAC/FFmpeg AND the
        // MediaCodec fallback all failed to open a decodable audio track.
        FORMAT_NOT_DECODABLE_ON_SHARED_PATH(
            "The Engine cannot decode this file on the shared audio path. " +
                "Connect a USB DAC to use the bit-perfect USB path, which supports additional formats.",
        ),
        SPEAKER_DEVICE_NOT_FOUND(
            "The Engine could not resolve the built-in speaker output.",
        ),
        // Fires when
        // a DSDIFF file's CHNL chunk declares a channel order that names a real speaker
        // layout the resolver does not recognize (unknown 4CC, duplicate role, missing
        // role, or count/role-set mismatch). Deliberately NOT worded like
        // MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE above — that WavPack cause means "no
        // layout could be named at all"; this DSDIFF file DID name an order, the Engine
        // just does not have a resolution-table entry for it (charter §I.1 — the Engine
        // must not pretend to know less than the file told it).
        MULTICHANNEL_DSDIFF_LAYOUT_DECLARED_NONCANONICAL(
            "This DSDIFF file declares a speaker channel order the Engine does not " +
                "recognize as a canonical layout. The Engine will not play it under an " +
                "assumed (WAVEX) order.",
        ),
        // The sovereign decoder reported a DSD codec for a
        // track the PCM path was asked to play; a DSD decode is a conversion in fact, so the
        // track is refused rather than played as PCM. The text is a LITERAL TWIN of
        // `AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY` (the heretical wall forbids
        // importing it); `HereticalSourceTruthParityTest` pins the two equal. A container the
        // header witness already refused is `DSD_CONTAINER_REFUSED` and never reaches a
        // decoder; this arm sees only a witness the header probe reported Absent.
        DECODED_DSD_REFUSED(
            "This track proved to be DSD only once a decoder opened it, so it was not " +
                "played. The Engine will not hand DSD to a decoder that would convert it to PCM.",
        ),
        // The host's DSD header witness recognised DSD magic
        // and refused the container's structure ([HereticalDsdWitness.ContainerRefused]); the
        // track is refused BEFORE any decoder opens, since the Engine already knew it was DSD.
        // The text is a LITERAL TWIN of `QueueEventBridge.DSD_CONTAINER_REFUSED_COPY` (the
        // heretical wall forbids importing it); `HereticalSourceTruthParityTest` pins the two
        // equal.
        DSD_CONTAINER_REFUSED(
            "The Engine could not accept this DSD file's container, so it was not played. " +
                "The Engine will not hand it to a decoder that would convert it to PCM.",
        ),
        // The resampler refused to be built for this track's sample-rate
        // conversion (a typed ResamplerBuildRefusedException from the one construction funnel). Two causes, two
        // reasons, so neither text claims the other's cause: the conversion would pass the resampler's memory
        // ceiling, or the native build answered with no handle.
        RESAMPLER_MEMORY_CEILING(
            "The sample-rate conversion this track needs would take more memory than the resampler may hold, " +
                "so it was not played.",
        ),
        RESAMPLER_BUILD_FAILED(
            "The sample-rate conversion this track needs could not be built, so it was not played.",
        ),
        // The DSD decimator refused to be built for this track's DSD conversion
        // (a typed DsdDecimatorBuildRefusedException from the one construction funnel). Two causes, two reasons, as
        // the resampler's: the conversion would pass the decimator's memory ceiling (native refusal code 4), or the
        // build was refused or failed for any other cause.
        DECIMATOR_MEMORY_CEILING(
            "The DSD conversion this track needs would take more memory than the decimator may hold, " +
                "so it was not played.",
        ),
        DECIMATOR_BUILD_FAILED(
            "The DSD conversion this track needs could not be built, so it was not played.",
        ),
    }

    /** Result of a [create] call. */
    internal sealed class CreateResult {
        /** AudioTrack path — HERETICAL policy, or PENITENT policy that ABORTed to AudioTrack. */
        internal data class Success(val session: HereticalStreamingSession) : CreateResult()
        /**
         * AAudio EXCLUSIVE path — PENITENT policy that reached COMMIT: EXCLUSIVE confirmed +
         * STARTED confirmed. The factory ran the two-phase commit and the platform granted.
         */
        internal data class SuccessAAudio(val session: HereticalAAudioStreamingSession) : CreateResult()
        /**
         * Native DSD path
         *
         * Returned when:
         *  - source is DSD ([RequestIdentity.dsdWitness] is [HereticalDsdWitness.Present], with
         *    [DsdStreamInfo.dsdRate] non-null),
         *  - route is eligible ([NativeDsdEligibility.isRouteEligible]),
         *  - DSP is NOT active,
         *  - the capability probe ([HereticalNativeDsdProbe.probe]) returned supported=true for
         *    the source's bit-clock rate.
         *
         * The session targets the DAP internal DAC via `AudioFormat.ENCODING_DSD` on an
         * `AudioTrack`. [SinkSelector] is NOT consulted — the fork fires before it.
         */
        internal data class SuccessDsd(val session: HereticalDsdStreamingSession) : CreateResult()
        internal data class Rejected(val reason: RejectionReason) : CreateResult()
    }

    /** Internal result of [buildAudioSource]. */
    private data class AudioSourceResult(
        /**
         * The fully-assembled PCM source: resampler → effects chain → gain stage → pcm-quantizer.
         *
         * Null when [buildAudioSource] was called with `deferOutputChain=true` (Penitent early
         * build). On the deferred path the output chain does not exist
         * yet; it is built at COMMIT time by [buildOutputChain] once the realized HAL rate is known.
         * Non-null on `deferOutputChain=false` (AudioTrack path).
         */
        val audioSource: HereticalAudioSource?, // nullable: null on deferred Penitent early build
        val dspWarnings: List<String>,
        val sourceSampleRateHz: Int,
        /** Probed track duration in ms; -1 when unknown. */
        val probedDurationMs: Long,
        /** Assembled DSP chain active-state, folded into the diagnostics snapshot. */
        val dspState: HereticalDspChainState,
        /**
         * Resampler filter mode — non-null only when resampling actually occurs.
         *
         * On the deferred Penitent path (`deferOutputChain=true`) this is null at early-build
         * time; [buildOutputChain] recomputes it at COMMIT from the realized rate.
         */
        val resamplerFilterMode: ResamplerFilterMode?, // null on deferred early build
        /**
         * Float-domain gain stage inserted between the resampler and quantizer.
         *
         * Null on the deferred Penitent early build (`deferOutputChain=true`); populated by
         * [buildOutputChain] at COMMIT. Non-null on `deferOutputChain=false` (AudioTrack path).
         */
        val gainStage: HereticalGainStage?, // null on deferred early build
        /**
         * Human-readable source format label for the Pipeline Card SOURCE "Codec" row.
         * "FLAC" / "MP3" / "AAC" / "WAV" / "Opus" / "OGG" / "ALAC" / "DSD64" / etc.
         * "PCM" as last-resort fallback for unrecognised MIME or raw PCM.
         */
        val sourceFormatLabel: String?,
        /** True when the source is a DSD file. */
        val isDsdSource: Boolean = false,
        /** True when the DSD source is DST-compressed. */
        val isDst: Boolean = false,
        /** DSD rate display label — "DSD64" etc. Non-null when [isDsdSource]. */
        val dsdRateLabel: String? = null,
        /** Raw DSD bit frequency in Hz. Non-zero when [isDsdSource]. */
        val dsdFrequencyHz: Long = 0L,
        /**
         * Decoder identity for the Pipeline Card SOURCE → DECODE "Decoder" row — in parity
         * with the standard path's `source.decoderPath` names. "libFLAC" / "FFmpeg" /
         * "MediaCodec · <codec> (fallback)" on the PCM path; the container PARSER "DSF Parser" /
         * "DFF Parser" on the DSD path (NOT "DSD Decimator" — the decimator is a decode-domain step,
         * rendered as the Decoder row's "decimator → 32-bit float" suffix). Null when the external PCM
         * override path is used (no concrete decoder identity available at factory level).
         */
        val decoderLabel: String? = null,
        /**
         * Channel count of the decoded source BEFORE channel-conform ran.
         * Captured from [PcmFloatSource.channelCount] immediately before
         * [HereticalTransformationFactory.conformChannels] is called. Defaults to 2
         * (stereo passthrough) so callers without a conform do not show the CHANNEL CONFORM stage.
         */
        val sourceChannelCount: Int = 2,
        /**
         * Human-readable channel-conform action label, or null when no conform occurred.
         * Mirrors the mapping in [HereticalTransformationFactory.conformChannels]:
         *   1ch → "Mono → stereo" | 2ch → null | 3ch → "3.0 → stereo" | 6ch → "5.1 → stereo · LFE dropped"
         */
        val channelConformLabel: String? = null,
        /**
         * True iff [channelConformLabel]'s layout was
         * derived from a WITNESSED DSDIFF declared channel order (`dsdInfo?.declaredChannelOrder
         * is DsdiffChannelOrderResolution.Resolved`), never from the count-only
         * [ChannelLayout.inferFromChannelCount] assumption. Drives the Pipeline Card's "Order"
         * caveat sub-row text: `true` → "Witnessed (declared in file)"; `false` (default) →
         * unchanged "Assumed (channel count only)" for every other multichannel cohort (DSF,
         * WavPack, or a DFF with no witnessed order). DSDIFF-only; the WavPack caveat is untouched by this flag.
         */
        val channelOrderWitnessed: Boolean = false,
        /**
         * The DSP chain that is [HotSwappableResamplerSource]'s `inner`.
         *
         * The resampler does NOT close its inner (documented contract: "inner is owned by the
         * session"), so the session must close THIS to release the base decoder's native handle
         * and dup'd FD. Equals `chainSource` from [buildAudioSource] — a [HereticalDspChainSource]
         * wrapping: conformedSource → baseSource (FlacPcmSource / FfmpegPcmSource / DsdToPcmSource).
         *
         * Non-null on BOTH paths: populated on the early deferred build (`deferOutputChain=true`)
         * as the ONLY closeable resource at that point; also populated on `deferOutputChain=false`.
         * The ABORT-path closes in [createForPenitent] use this field exclusively when deferred.
         * Null is kept as default so pre-existing non-Penitent test construction sites compile.
         */
        val resamplerInnerChain: com.voxmachinaaudio.player.heretical.session.HereticalDspChainSource? = null,
        /**
         * Live reference to the [HotSwappableResamplerSource] so the lifecycle manager
         * can call [HotSwappableResamplerSource.offerFilterMode] for hot-swap mode changes.
         *
         * Non-null only when resampling actually occurs (source rate != output rate). Null on
         * the bypass path (no resampler allocated) and on DSD (resampler present but mode
         * hot-swap is a no-op in bypass mode, so the nullable check is correct either way).
         * Also null on the deferred early build (`deferOutputChain=true`) — populated by
         * [buildOutputChain] at COMMIT on the Penitent path.
         *
         * The resampler is closed via [resamplerInnerChain] teardown in the session; this
         * reference is for live control only — the session must NOT close it directly.
         */
        val resampler: HotSwappableResamplerSource? = null, // null on deferred early build
        /**
         * True bytes-per-sample as packed by the opened decoder (not bitDepth/8).
         *
         * Populated from [FlacIntegerPcmSource.bytesPerSample] (or an equivalent field on other
         * integer-native decoders) after [buildAudioSource] opens the float decoder chain. For the
         * float path (DSD, FFmpeg float) this is set to 4 (float32 = 4 bytes), which is the
         * correct stride for the float pipeline's internal representation.
         *
         * This field is the authoritative source for [sourceBpf] in the COMMIT confirm gate —
         * replacing the [sourceFormat.bitDepth / 8] coincidence that fails for 20-bit FLAC
         * (20/8 = 2, but the decoder packs 3 bytes per sample).
         */
        val sourceBytesPerSample: Int = 2,
        /**
         * Actual bit depth as reported by the opened decoder, not the SELECTING-time
         * estimate. For float sources, 32. For integer sources, the value from the stream header
         * (e.g. 16, 24, 32 for FLAC). Used alongside [sourceBytesPerSample] for honest diagnostics
         * and correct NarrowAtSink/WidenAtDecode argument derivation.
         */
        val sourceBitDepth: Int = 16,
        /**
         * True when the decoder produces integer-native PCM bytes suitable for untouched
         * passthrough. Set at open time in [buildAudioSource]:
         *   - libFLAC path: always true (libFLAC is always integer-native).
         *   - FFmpeg path: [FfmpegPcmSource.isIntegerEligible] queried once on the opened handle
         *     before any read operations (integer eligibility is stable for the handle's lifetime).
         *   - DSD, MediaCodec: false (not eligible for integer passthrough).
         *
         * The COMMIT confirm gate reads this field — it MUST NOT call isIntegerEligible() again
         * after the float chain is assembled (the handle may have advanced its internal state).
         */
        val isIntegerEligibleDecoder: Boolean = false,
        // RG primitives sourced from the heretical decoder.
        // Plain Float fields — no audio.* types cross the seal. [Float.NaN] = tag absent.
        // Populated from the decoder's own RG fields at buildAudioSource time (libFLAC / FFmpeg).
        // DSD and MediaCodec paths leave these at NaN (no RG tags surfaced by those decoders).
        // The service boundary reads these and calls computeRg() at COMMIT and refreshGain().
        /** Track gain in dB. [Float.NaN] if absent. */
        val rgTrackGainDb: Float = Float.NaN,
        /** Track peak (linear). [Float.NaN] if absent. */
        val rgTrackPeak: Float = Float.NaN,
        /** Album gain in dB. [Float.NaN] if absent. */
        val rgAlbumGainDb: Float = Float.NaN,
        /** Album peak (linear). [Float.NaN] if absent. */
        val rgAlbumPeak: Float = Float.NaN,
        /**
         * True when the source is an Opus file. Derived from the FFmpeg decoder's [codecName]
         * at open() time (see [FfmpegPcmSource.isOpus]). Belt-and-suspenders with the native
         * NaN gate; passed to [computeRg] so [ReplayGainScalar.compute] skips RG.
         * Always false on the libFLAC / DSD / MediaCodec paths.
         */
        val isOpusSource: Boolean = false,
        // Oracle-derived source-truth fields.
        // These travel SEPARATELY from [sourceBitDepth] (the stride / integer passthrough
        // field) so the DSD stride (32) never escapes into the snapshot. Both snapshot commit
        // sites read ONLY these fields — never [sourceBitDepth] un-gated.
        /**
         * Oracle-gated source bit depth:
         * - null → lossy/unknown (LOSSY or UNKNOWN HereticalCodecClass, or missing header).
         * - 1    → DSD (1-bit PDM; [sourceBitDepth] remains 32 for the float stride).
         * - N    → lossless header depth (FLAC header bit depth, ALAC, WAV PCM, etc.).
         *
         * Populated by [HereticalSourceTruthFactory] for all decode paths. Never inferred
         * from [sourceBitDepth]. The snapshot field [HereticalDiagnosticsSnapshot.sourceBitsPerSample]
         * is set from THIS field at both commit sites.
         */
        val sourceTruthBitDepth: Int? = null,
        /**
         * Lossy source bitrate in kbps. Non-null only for LOSSY codec class when the
         * container exposes a container-level bitrate. Always null for lossless/DSD.
         * Mirrors [HereticalSourceTruth.bitrateKbps].
         */
        val sourceBitrateKbps: Int? = null,
        /**
         * Sample encoding (integer or float) witnessed from the live FFmpeg decoder for WAV, WavPack
         * and AIFF; null on every other path (libFLAC, MediaCodec fallback, DSD). Carried to
         * [HereticalDiagnosticsSnapshot.sourceSampleEncoding]; see [SampleEncoding].
         */
        val sourceSampleEncoding: com.voxmachinaaudio.player.common.SampleEncoding? = null,
        /**
         * The seekable base source on the deferred Penitent
         * path (`deferOutputChain=true`).
         *
         * Non-null whenever [buildAudioSource] was called with `deferOutputChain=true` (the
         * Penitent path) — populated UNCONDITIONALLY, independent of `seekFramePosition`.
         * [createForPenitent] guards `seekFramePosition > 0` before using it to apply the seek
         * AFTER the re-decide, once the true output rate is known from
         * `tryAAudio.request.sampleRateHz`, so [HereticalSeekMath.outputToSource] uses
         * coherent rates rather than the placeholder 48k from `provisionalPenitentFormat`.
         *
         * Null on the AudioTrack path (`deferOutputChain=false`) — seek is applied inside
         * [buildAudioSource] with correct rates on that path.
         */
        val seekableBase: com.voxmachinaaudio.player.heretical.source.SeekablePcmSource? = null,
        /**
         * The decoder source when it can state why its stream ended
         * (the FFmpeg sources); null for every other decoder. Handed to the session.
         */
        val decodeEndWitness: com.voxmachinaaudio.player.common.DecodeEndWitness? = null,
        /** The swappable source between the chain and the resampler; null on the deferred build. */
        val swappable: com.voxmachinaaudio.player.heretical.source.SwappablePcmSource? = null,
        /**
         * The credit of the stage THIS session's chain holds, dB: 0 for identity, native DSD, integer
         * passthrough, a stage that failed to build, and the deferred (Penitent) early build. The COMMIT stamp reads it.
         */
        val temperedCreditDb: Float = 0f,
        /** The level of the stage this session's chain holds: the readout's lift and net level; null when no stage is live. */
        val temperedLevel: HereticalTemperedLevel? = null,
        /** The crossfade stage under the gain stage; null on the deferred build. */
        val crossfade: HereticalCrossfadeSource? = null,
    )

    /**
     * Internal result wrapper for [buildAudioSource] that carries a named
     * [RejectionReason] on failure instead of collapsing all failures to null.
     *
     * [buildAudioSource] returns [BuildResult.Ok] on success or [BuildResult.Failed] with
     * the most specific [RejectionReason] known at the failure site. [create] unwraps this
     * to produce the user-facing rejection message.
     */
    private sealed class BuildResult {
        data class Ok(val result: AudioSourceResult) : BuildResult()
        data class Failed(val reason: RejectionReason) : BuildResult()
    }

    /**
     * Result of [buildOutputChain], the COMMIT-time output-chain
     * builder for the deferred Penitent path.
     *
     * Contains the three wrapper objects that sit above [chainSource] in the pipeline:
     *   chainSource → [ironFurnace] → [gainStage] → [pcmSource]
     *
     * [reportedFilterMode] is recomputed from the realized rate (non-null only when
     * `sourceSampleRateHz != realizedRateHz`, so the Pipeline Card hides the RESAMPLE row
     * on the passthrough-rate case, exactly as [buildAudioSource] does for the AudioTrack path).
     */
    private data class OutputChainResult(
        val ironFurnace: HotSwappableResamplerSource,
        val gainStage: HereticalGainStage,
        val pcmSource: HereticalPcmSource,
        val reportedFilterMode: ResamplerFilterMode?,
    )

    /**
     * Internal result of [createForPenitent] (two-phase FSM).
     *
     * - [Committed]: EXCLUSIVE confirmed + STARTED confirmed; contains the ready
     *   [CreateResult.SuccessAAudio] to return to the caller.
     * - [Aborted]: ABORT occurred at some phase of the FSM; carries the
     *   [HereticalPosture.PenitentDenied] that must be wired into the AudioTrack fallback
     *   session's diagnostics snapshot so the badge reads "PENITENT · DENIED" rather than
     *   "HERETICAL ·...".
     * - [SourceBuildFailed]: [buildAudioSource] returned a named failure inside
     *   [createForPenitent]; the caller must NOT attempt the AudioTrack fallback (the track is
     *   undecodable regardless of transport) and must return [CreateResult.Rejected] directly.
     *   [publishRejection] is NOT called on this path — [createForPenitent] deliberately suppresses
     *   it, and [create] returns [CreateResult.Rejected] without re-building a source. The single
     *   rejection event is dispatched downstream by the queue worker on [CreateResult.Rejected].
     */
    private sealed class PenitentDecision {
        /** COMMIT path — return this [CreateResult.SuccessAAudio] directly to the caller. */
        data class Committed(val result: CreateResult.SuccessAAudio) : PenitentDecision()
        /**
         * ABORT path — fall through to AudioTrack but embed [denial] in the fallback session's
         * diagnostics posture so the badge is "PENITENT · DENIED", not "HERETICAL ·...".
         *
         * @param discoveredRealizedRateHz The realized rate the native petition discovered before
         *   declining. Non-null + > 0 ONLY on the
         *   [AAudioRefusalReason.RATE_NOT_HONORED] exit — the heretical AudioTrack fallback resamples
         *   to this rate (disclosed) instead of the blind [CODEC_FALLBACK_SAMPLE_RATE_HZ]. Null on every
         *   other abort (no usable rate was discovered) → fallback uses the codec rate.
         */
        data class Aborted(
            val denial: HereticalPosture.PenitentDenied,
            val discoveredRealizedRateHz: Int? = null,
        ) : PenitentDecision()
        /**
         * [buildAudioSource] failed inside [createForPenitent] — the track is undecodable.
         * Return [CreateResult.Rejected] immediately; do NOT attempt the AudioTrack path.
         * [publishRejection] is NOT called on this path; the lone rejection event is dispatched
         * by the queue worker when it receives [CreateResult.Rejected]. [reason] carries it.
         */
        data class SourceBuildFailed(val reason: RejectionReason) : PenitentDecision()
    }

    // @Volatile cache for current-track RG primitives
    // Written by COMMIT (buildAudioSource result) BEFORE lifecycleManager.install() runs,
    // establishing happens-before so refreshGain() always reads the current track's values.
    // Default = all-NaN / false — maps to unity scalar (no RG) until the first COMMIT writes.
    // The tag floats and the credit the session's stage holds are ONE immutable stamp, so a refresh never reads
    // one track's tags with another's credit. Written once per create after the final arm decision (and its credit reset to 0 at the top of every create: no
    // carry-over from track A to track B); serves computeRgFromCache and refreshGain after COMMIT only.
    @Volatile private var rgStamp: HereticalRgStamp = HereticalRgStamp.EMPTY

    /**
     * Computes RG from the @Volatile stamp — used by refreshGain() for live toggle/mode recompute. The credit is the stamped credit of the session's own stage;
     * the want's measured inputs come from the service's cache (a late measurement still moves the want mid-track, with its ramp; the stamped credit
     * does not move).
     */
    internal fun computeRgFromCache(): RgComputed {
        val s = rgStamp
        return computeRg(s.trackGainDb, s.trackPeak, s.albumGainDb, s.albumPeak, s.isOpus, s.creditDb, s.measured)
    }

    /**
     * The credit of the session about to be built is 0 until its own stage says otherwise (no carry-over across a create). One clear empties the credit AND the
     * measured fallback. `launchBuild` serializes builds, so no second create writes the stamp.
     */
    private fun clearStampedCredit() {
        val s = rgStamp
        if (s.creditDb != 0f || s.measured != null) {
            rgStamp = s.copy(creditDb = 0f, measured = null)
        }
    }

    /**
     * The row read for ONE [create], at any notch (the row carries the measured loudness): a snapshot, or null. No read at all (the lambda is never invoked) under a
     * policy that refuses the stage, with no [songId] (a SAF or file-picker source), or with no reader wired.
     * Otherwise a create at the same (songId, notch, policy) as the held read reuses it with no read, as USB's same-track relaunch keeps its row; any other is a suspend read bounded by [TEMPERED_READ_TIMEOUT_MS] that never blocks a thread, and a null is never held; a read that fails or times out
     * leaves the session dry and is cured at the next [create]. [create] runs on `Dispatchers.IO` on every path (`HereticalPipeline.play` launches
     * `HereticalQueueWorker.startTrack` there: a seek, a rebuild, a natural advance and a skip-next alike; `HereticalQueueWorker.previous` hops there itself), and the service's reader moves its own DAO work to IO, so
     * the wait never holds a dispatcher thread.
     */
    private suspend fun readTemperedSnapshotForCreate(notch: Int, songId: Long?, policy: FidelityPolicy): HereticalTemperedSnapshot? {
        // A held read never outlives its song: a create for any other song (or none), whatever its early return, clears the slot, as USB's `published` is replaced at every cold start for a different song.
        if (heldTemperedRead?.songId != songId) heldTemperedRead = null
        val read = readTemperedSnapshot ?: return null
        if (songId == null || songId == 0L || policy.refusesProcessorChain()) return null
        // A same-track relaunch keeps the read already held for that song, with no read and no
        // wait (USB's `TemperedPublisher`: "A same-track relaunch ... keeps the row already held for that song"). The slot is ONE, as USB's `published`.
        heldTemperedRead?.takeIf { it.songId == songId && it.notch == notch && it.policy == policy }?.let { return it.snapshot }
        val snapshot = try {
            withTimeoutOrNull(TEMPERED_READ_TIMEOUT_MS) { read(songId, notch, policy) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "readTemperedSnapshotForCreate: the row read failed for songId=$songId — the session plays dry", e)
            null
        }
        // Only a read that landed is held; a null (timed out, failed) is never held, so the next create reads again.
        if (snapshot != null) heldTemperedRead = HeldTemperedRead(songId, notch, policy, snapshot)
        return snapshot
    }

    /**
     * The last successful row read and what it was resolved at. The reader returns a snapshot already resolved at (songId, notch, policy) and the lane
     * holds no row to re-resolve (it imports nothing from `data.loudness`), so the key is all three: a slider release re-reads, where USB holds the raw row and
     * re-resolves at the new slider. Like USB's held row it has no invalidation of its own: it is cleared by any [create] for another song, and by a join into one.
     */
    private class HeldTemperedRead(val songId: Long, val notch: Int, val policy: FidelityPolicy, val snapshot: HereticalTemperedSnapshot)

    @Volatile private var heldTemperedRead: HeldTemperedRead? = null

    /**
     * Why a session whose slider is above 0 plays without the stage, for the readout ([HereticalDiagnosticsSnapshot.temperedDryReason]); null when
     * the stage is live or the slider is at 0 (the readout then states "off"). Pure: the lane's own facts, in the order a listener would ask them.
     */
    internal fun temperedDryReasonOf(
        notch: Int,
        songId: Long?,
        snapshot: HereticalTemperedSnapshot?,
        state: HereticalDspChainState,
    ): String? = when {
        notch <= 0 || state.temperedActive -> null
        songId == null || songId == 0L -> "NO_LIBRARY_TRACK"
        snapshot == null -> "ROW_NOT_READ"
        state.temperedBuildFailed -> "BUILD_FAILED"
        !snapshot.tempered -> snapshot.identityReason ?: "NOT_MEASURED"
        else -> "STAGE_UNAVAILABLE"
    }

    /** What [placeTemperedStage] decided: the chain builder's input and the stage's level (the credit's source). */
    private class TemperedPlacement(
        val build: HereticalTemperedBuild?,
        val level: HereticalTemperedLevel?,
    ) {
        companion object {
            val NONE = TemperedPlacement(null, null)
        }
    }

    /**
     * The stage's placement for one session: the snapshot's level at the chain's TRUE source rate [sourceRateHz] (for a DSD-decimated
     * source the decimator's intermediate rate, arch.DSP.1(d)(vii); the lane's decimator is the scanner's: the same `selectDsdIntermediateRateHz` candidates and the
     * same native core, so the row's `scanSampleRateHz` is the key it was resolved against), then the reset's arguments.
     * - One rule: [HereticalTemperedBuild.fromRest] is `requestedFrame == 0L` and the reset frame is the REQUESTED source frame [requestedFrame] (0 when none was
     *   requested). A fresh stage is built per create, so frame 0 is a cold start (as USB's start rule, arch.DSP.1(d)(iii)); a seek to frame N builds the fresh stage
     *   at N with `fromRest = false`. This is NOT USB's live-seek rule: USB passes `fromRest = false` on a live seek because its stage persists across the seek.
     *   No landing is read.
     * [deferReset] true (the Penitent early build): the reset follows the applied seek, so the seek's facts are not read here.
     */
    private fun placeTemperedStage(
        snapshot: HereticalTemperedSnapshot?,
        sourceRateHz: Int,
        requestedFrame: Long,
        deferReset: Boolean,
    ): TemperedPlacement {
        val level = snapshot?.takeIf { it.tempered }?.resolveAt?.invoke(sourceRateHz) ?: return TemperedPlacement.NONE
        if (deferReset) return TemperedPlacement(HereticalTemperedBuild(level.resolution, fromRest = true, trackFrame = 0L, deferReset = true), level)
        return TemperedPlacement(HereticalTemperedBuild(level.resolution, fromRest = requestedFrame == 0L, trackFrame = requestedFrame), level)
    }

    /** Where and in what format the AudioTrack path plays [routeSelection] now. */
    private fun resolveOutput(
        routeSelection: HereticalRouteSelection,
        targetFrames: Long,
        displayName: String,
        penitentDiscoveredRateHz: Int?,
    ): ResolvedOutput {
        // Route resolution (speaker floor).
        // BuiltInSpeaker: short-circuit — do NOT attempt BT resolution at all.
        // UsbShared:     no BT; preferredDevice is resolved by USB deviceId below.
        // Bt:            resolve from preference against live route list.
        // Missing/default state is BuiltInSpeaker; the factory never auto-picks a connected route.
        // Under HERETICAL the service chooses an arrival by saving it as the selection first
        // so it reaches here as an explicit Bt selection.
        //
        // UsbShared resolves to btRoute=null + a USB preferredDevice pin.
        val explicitSpeaker = routeSelection is HereticalRouteSelection.BuiltInSpeaker
        val explicitUsb = routeSelection is HereticalRouteSelection.UsbShared
        val explicitWired = routeSelection is HereticalRouteSelection.WiredHeadset
        val btRoute: BtRoute? = when {
            explicitSpeaker -> {
                // User explicitly chose the built-in speaker — skip BT resolution entirely.
                Log.d(TAG, "create: BuiltInSpeaker selection — BT resolution skipped; " +
                    "will pin TYPE_BUILTIN_SPEAKER via resolveBuiltinSpeaker()")
                null
            }
            explicitUsb -> {
                // User explicitly chose a USB DAC via the shared mixer — skip BT resolution.
                // preferredDevice is resolved below by USB deviceId.
                Log.d(TAG, "create: UsbShared selection — BT resolution skipped; " +
                    "will pin USB device via resolveAudioDeviceInfo(deviceId)")
                null
            }
            explicitWired -> {
                // User explicitly chose the analog wired headphone output — skip BT resolution.
                // preferredDevice is resolved below via resolveWiredHeadset().
                Log.d(TAG, "create: WiredHeadset selection — BT resolution skipped; " +
                    "will pin wired device via resolveWiredHeadset()")
                null
            }
            else -> {
                // Bt only: resolve the persisted route. If stale, fall through to the speaker floor.
                val legacyPair: Pair<String, com.voxmachinaaudio.player.bt.BtProfile>? =
                    when (routeSelection) {
                        is HereticalRouteSelection.Bt ->
                            routeSelection.productName to routeSelection.profile
                        else -> null
                    }
                resolveRoute(legacyPair).also { route ->
                    if (route != null) {
                        Log.d(TAG, "create: BT route resolved — ${route.productName} " +
                            "profile=${route.profile} codec=${route.codec} " +
                            "sampleRate=${route.sampleRateHz} bitsPerSample=${route.bitsPerSample} " +
                            "targetFrames=$targetFrames")
                    } else {
                        Log.d(TAG, "create: no BT route available — using selected-device floor " +
                            "(§III.J always-available floor; not a rejection)")
                    }
                }
            }
        }

        // ── Resolve codec target + diagnostics at construction time ──────────────
        // When a BT route is available, use its codec format. Otherwise use the safe
        // fallback (48 kHz / 16-bit) which is correct for the selected-device floor.
        val format: HereticalAudioFormat
        val diagSnapshot: HereticalDiagnosticsSnapshot

        if (btRoute != null) {
            val resolved = resolveFormatAndDiagnostics(btRoute)
            format = resolved.first
            diagSnapshot = resolved.second
            if (!diagSnapshot.isCodecWitnessed) {
                Log.w(TAG, "create: BT codec unwitnessed — safe-fallback applied: " +
                    "${diagSnapshot.sampleRateHz}Hz / ${diagSnapshot.bitsPerSample}-bit " +
                    "(codec=${diagSnapshot.codec}, route.sampleRateHz=${btRoute.sampleRateHz})")
            } else {
                Log.d(TAG, "create: BT codec witnessed — ${diagSnapshot.codec?.displayName} " +
                    "${diagSnapshot.sampleRateHz}Hz / ${diagSnapshot.bitsPerSample}-bit " +
                    "encoding=${format.encoding}")
            }
        } else {
            // Speaker/wired/USB-shared floor: negotiate encoding at the fallback sample rate.
            // Float encoding is preferred where the platform supports it; 16-bit is the fallback.
            //
            // Discovered-rate threading: when the PENITENT petition declined
            // because the output realized a DIFFERENT rate (RATE_NOT_HONORED), resample the heretical
            // fallback to THAT discovered rate (witnessed, known-accepted) rather than the blind 48 kHz
            // codec fallback. penitentDiscoveredRateHz is non-null only on that decline; null on every
            // other path (HERETICAL policy, hard-fail, unsupported-format) → CODEC_FALLBACK_SAMPLE_RATE_HZ.
            val floorRateHz = penitentDiscoveredRateHz ?: CODEC_FALLBACK_SAMPLE_RATE_HZ
            val floorEncoding = if (isFloatEncodingSupported(floorRateHz)) {
                AudioFormat.ENCODING_PCM_FLOAT
            } else {
                CODEC_FALLBACK_ENCODING
            }
            val bufferSize = HereticalAudioTrackSink.computeBufferSizeBytes(
                floorRateHz, floorEncoding,
            )
            format = HereticalAudioFormat(
                sampleRateHz = floorRateHz,
                encoding = floorEncoding,
                bufferSizeBytes = bufferSize,
            )
            // Diagnostics: route witnessed live after play() via onRouteChanged callback.
            // For USB-shared, use the persisted productName as the initial device label so the
            // construction-time snapshot is honest before the AudioRouting callback fires.
            // The USB case is distinguished from Speaker/Wired in the initial snapshot;
            // WiredHeadset gets its own initial label.
            val initialDeviceName = when {
                explicitUsb -> (routeSelection as HereticalRouteSelection.UsbShared).productName
                explicitWired -> "Wired Headphones / Headset"
                else -> "Speaker"
            }
            diagSnapshot = HereticalDiagnosticsSnapshot(
                codec = null,
                // Report the floor rate actually used — the discovered realized
                // rate on a RATE_NOT_HONORED decline, else the codec fallback. The snapshot must not
                // claim 48 kHz when the AudioTrack was opened at the discovered rate.
                sampleRateHz = floorRateHz,
                bitsPerSample = CODEC_FALLBACK_BITS_PER_SAMPLE,
                isCodecWitnessed = false,
                deviceProductName = initialDeviceName,
                profile = null,
            )
            val routeLabel = when {
                explicitUsb -> "USB-shared"
                explicitWired -> "WiredHeadset"
                else -> "speaker"
            }
            Log.d(TAG, "create: $routeLabel floor — " +
                "${floorRateHz}Hz" +
                (if (penitentDiscoveredRateHz != null) " (discovered native-petition rate)" else "") +
                " / ${CODEC_FALLBACK_BITS_PER_SAMPLE}-bit / encoding=$floorEncoding " +
                "buffer=${bufferSize}B ($displayName)")
        }

        // Preferred device lookup.
        // BuiltInSpeaker: resolve the actual TYPE_BUILTIN_SPEAKER AudioDeviceInfo and pin it.
        //   This is the ONLY path that guarantees the phone speaker is reached when BT is on.
        // WiredHeadset: resolve TYPE_WIRED_HEADPHONES / TYPE_WIRED_HEADSET via resolveWiredHeadset().
        //   Device absent → fall back to TYPE_BUILTIN_SPEAKER.
        // UsbShared: resolve by deviceId (best-effort); fall through to productName scan if the
        //   id is stale. Device absent → fall back to TYPE_BUILTIN_SPEAKER.
        // Bt with resolved btRoute: resolve by deviceId (existing path).
        // Bt with unresolved btRoute: pin TYPE_BUILTIN_SPEAKER as the deterministic floor.
        val preferredDevice: AudioDeviceInfo? = when {
            explicitSpeaker -> {
                // Resolve TYPE_BUILTIN_SPEAKER from the output device list.
                // Mirrors resolveAudioDeviceInfo() but filters by type, not by id.
                val speakerDevice = resolveBuiltinSpeaker()
                if (speakerDevice == null) {
                    Log.w(TAG, "create: TYPE_BUILTIN_SPEAKER not found in output device list — " +
                        "speaker-floor rejection will follow")
                } else {
                    Log.d(TAG, "create: BuiltInSpeaker — pinning device id=${speakerDevice.id} " +
                        "type=${speakerDevice.type} productName=${speakerDevice.productName}")
                }
                speakerDevice
            }
            explicitWired -> {
                // WiredHeadset: resolve TYPE_WIRED_HEADPHONES / TYPE_WIRED_HEADSET.
                // When device is absent, fall back to the built-in speaker.
                // The honest-abort path for PENITENT is handled in createForPenitent (deviceId <= 0).
                val wiredDevice = resolveWiredHeadset()
                if (wiredDevice == null) {
                    Log.w(TAG, "create: WiredHeadset — no TYPE_WIRED_HEADPHONES/HEADSET found " +
                        "in output device list — falling back to speaker")
                    resolveBuiltinSpeaker()
                } else {
                    Log.d(TAG, "create: WiredHeadset — pinning device id=${wiredDevice.id} " +
                        "type=${wiredDevice.type} productName=${wiredDevice.productName}")
                    wiredDevice
                }
            }
            explicitUsb -> {
                // UsbShared: resolve by deviceId first (fast path); fall through to productName
                // scan if id is stale (device was reconnected and id changed).
                val usbSelection = routeSelection as HereticalRouteSelection.UsbShared
                val byId = resolveAudioDeviceInfo(usbSelection.deviceId)
                if (byId != null) {
                    Log.d(TAG, "create: UsbShared — pinned by deviceId=${usbSelection.deviceId} " +
                        "productName=${byId.productName}")
                    byId
                } else {
                    // id is stale — scan by productName among USB-type outputs.
                    val byName = resolveUsbDeviceByName(usbSelection.productName)
                    if (byName != null) {
                        Log.d(TAG, "create: UsbShared — deviceId stale; pinned by productName=" +
                            "${usbSelection.productName} newId=${byName.id}")
                    } else {
                        Log.w(TAG, "create: UsbShared — device not found by id=${usbSelection.deviceId} " +
                            "or productName=${usbSelection.productName} — falling back to speaker")
                    }
                    byName ?: resolveBuiltinSpeaker()
                }
            }
            btRoute != null -> {
                resolveAudioDeviceInfo(btRoute.deviceId) ?: run {
                    Log.w(TAG, "create: AudioDeviceInfo not found for deviceId=${btRoute.deviceId} " +
                        "(${btRoute.productName}) — falling back to speaker")
                    resolveBuiltinSpeaker()
                }
            }
            else -> {
                val speakerDevice = resolveBuiltinSpeaker()
                if (speakerDevice == null) {
                    Log.w(TAG, "create: no selected device resolved; speaker device not reported")
                } else {
                    Log.d(TAG, "create: no selected device resolved; pinning speaker floor " +
                        "id=${speakerDevice.id}")
                }
                speakerDevice
            }
        }

        return ResolvedOutput(btRoute, format, diagSnapshot, preferredDevice)
    }

    private class ResolvedOutput(
        val btRoute: BtRoute?,
        val format: HereticalAudioFormat,
        val diagnostics: HereticalDiagnosticsSnapshot,
        val preferredDevice: AudioDeviceInfo?,
    )

    /** Whether any sound effect is configured to run (the BassPrint stage is the caller's to add). */
    private fun effectsConfigured(): Boolean {
        val eqCfg        = getEqConfiguration()
        val convolverCfg = getConvolverConfiguration()
        val convolverIr  = getLoadedConvolverIr()
        val crossfeedCfg = getCrossfeedConfiguration()
        val audCompCfg   = getAuditoryCompConfiguration()
        return (eqCfg != null && eqCfg.enabled && !eqCfg.isFlat()) ||
            (convolverCfg != null && convolverCfg.enabled && convolverIr != null) ||
            (crossfeedCfg != null && crossfeedCfg.enabled) ||
            (audCompCfg != null && audCompCfg.enabled)
    }

    /** The facts of a running session a next song is admitted against. */
    private class JoinContext(
        val routeSelection: HereticalRouteSelection,
        val preferredDeviceId: Int?,
        val format: HereticalAudioFormat,
        val diagnostics: HereticalDiagnosticsSnapshot,
        val clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger,
        val crossfade: HereticalCrossfadeSource?,
    )

    /**
     * One song's facts, for a session's first song and for a next one: [base] with the song's source and stage rows,
     * and the stamp its ReplayGain is computed from.
     */
    private fun songFacts(
        base: HereticalDiagnosticsSnapshot,
        result: AudioSourceResult,
        notch: Int,
        songId: Long?,
        snapshot: HereticalTemperedSnapshot?,
        measured: HereticalMeasuredLoudness?,
        warnings: List<String>,
    ): Pair<HereticalDiagnosticsSnapshot, HereticalRgStamp> {
        val dsp = result.dspState
        val diagnostics = base.copy(
            sourceSampleRateHz = result.sourceSampleRateHz,
            // Oracle-gated truth (null = lossy/unknown; 1 = DSD; N = lossless depth), never the float stride.
            sourceBitsPerSample = result.sourceTruthBitDepth,
            sourceBitrateKbps = result.sourceBitrateKbps,
            sourceSampleEncoding = result.sourceSampleEncoding,
            dspConstructionWarnings = warnings,
            temperedActive = dsp.temperedActive,
            temperedLiftDb = result.temperedLevel?.liftDb,
            temperedNetLevelDb = result.temperedLevel?.netLevelDb,
            temperedReachesTarget = result.temperedLevel?.reachesTarget ?: true,
            temperedUpperLiftDb = result.temperedLevel?.upperLiftDb,
            temperedSynthesisCornerHz = result.temperedLevel?.resolution?.let { benedictionSynthesisCornerHz(it.sigma, it.synthesisCornerHz) },
            temperedShaping = result.temperedLevel?.resolution?.let { benedictionShaping(it.shapingGain) } ?: false,
            temperedDryReason = temperedDryReasonOf(notch, songId, snapshot, dsp),
            temperedBuiltNotch = notch,
            // True source format label (DSD rate or PCM codec name)
            sourceFormatLabel = result.sourceFormatLabel,
            // DSD source metadata for the DECIMATION stage card
            isDsdSource = result.isDsdSource,
            dsdRateLabel = result.dsdRateLabel,
            dsdFrequencyHz = result.dsdFrequencyHz,
            // Decoder identity for SOURCE → DECODE "Decoder" row
            decoderLabel = result.decoderLabel,
            // Channel-conform witness — source channel count + conform action label
            sourceChannelCount = result.sourceChannelCount,
            channelConformLabel = result.channelConformLabel,
            channelOrderWitnessed = result.channelOrderWitnessed,
        )
        // The tag floats and the credit of the stage the builder actually built, as ONE immutable object.
        val stamp = HereticalRgStamp(
            trackGainDb = result.rgTrackGainDb,
            trackPeak = result.rgTrackPeak,
            albumGainDb = result.rgAlbumGainDb,
            albumPeak = result.rgAlbumPeak,
            isOpus = result.isOpusSource,
            creditDb = result.temperedCreditDb,
            measured = measured,
        )
        return diagnostics to stamp
    }

    /**
     * Build the next song's chain (decoder, channel conform, BassPrint, at its own rate) for the running session, and
     * read its first frames. Null, with the reason logged, when a session created for it now would not play on the
     * same device, in the same format, as PCM. Every read is of [next]'s own request and no per-session slot is
     * written. The effects already run above the resampler and are not built again.
     */
    private suspend fun stageNextSong(next: HereticalNextTrack, outgoingSongId: Long?, context: JoinContext): HereticalStagedSong? {
        fun refused(reason: String): HereticalStagedSong? {
            Log.i(TAG, "join refused: $reason (entry=${next.entryId})")
            return null
        }
        val request = next.request()
        val songId = request.songId
        val notch = getTemperedNotch().coerceAtLeast(0)
        val read = readTemperedSnapshot
        // The row is read whether or not BassPrint is on: it carries the song's measured loudness.
        val row = if (read == null || songId == null || songId == 0L) {
            null
        } else {
            withTimeoutOrNull(TEMPERED_READ_TIMEOUT_MS) { read(songId, notch, FidelityPolicy.HERETICAL) }
        }
        val snapshot = row?.takeIf { notch > 0 }
        val dsdInfo = (request.dsdWitness as? HereticalDsdWitness.Present)?.info
        val dsdRate = dsdInfo?.dsdRate
        if (dsdInfo != null && dsdRate != null && dsdInfo.channelCount == 2 &&
            NativeDsdEligibility.shouldAttemptNativeDsd(
                isDsd = true,
                sourceChannelCount = dsdInfo.channelCount,
                route = context.routeSelection,
                dspActive = effectsConfigured() || snapshot?.tempered == true,
                probeSupported = HereticalNativeDsdProbe.probe(dsdRate.bitRateHz.toInt(), dsdInfo.channelCount).supported,
            )
        ) return refused("it would play as native DSD")
        val output = resolveOutput(
            context.routeSelection, Long.MAX_VALUE / 2, next.displayName ?: "unknown", penitentDiscoveredRateHz = null,
        )
        if (output.preferredDevice?.id != context.preferredDeviceId) return refused("another output device")
        // Only what describes the samples: the buffer size is asked of the system anew and may differ.
        if (output.format.sampleRateHz != context.format.sampleRateHz || output.format.encoding != context.format.encoding) return refused("another output format")
        val built = buildAudioSource(
            context.format, 0L, deferOutputChain = true, clipLedger = context.clipLedger,
            temperedSnapshot = snapshot, request = request, effectsAheadOfResampler = false,
        )
        val result = when (built) {
            is BuildResult.Ok -> built.result
            is BuildResult.Failed -> return refused(built.reason.displayMessage)
        }
        val chain = result.resamplerInnerChain as HereticalDspChainSource
        val primed = try {
            PrimedPcmFloatSource.prime(chain, CHUNK_FRAMES)
        } catch (e: Exception) {
            chain.close()
            throw e
        }
        if (primed == null) {
            chain.close()
            return refused("it gave no audio")
        }
        // The stamp names this song, measured or not, so its gain is never computed from the queue's current one.
        val measured = row?.measured ?: HereticalMeasuredLoudness(null, null, songId)
        val base = context.diagnostics
        val warnings = base.dspConstructionWarnings.filterNot { it.startsWith("TemperedProcessor") } + result.dspWarnings
        // The deferred build's result carries no credit; this chain holds the stage, so the stamp states it.
        val credited = result.copy(temperedCreditDb = result.temperedLevel?.creditDb ?: 0f)
        val (diagnostics, stamp) = songFacts(base, credited, notch, songId, snapshot, measured, warnings)
        return HereticalStagedSong(
            fade = fadeStore(outgoingSongId, songId, context),
            skipBeats = if (getSkipSeconds() > 0) skipBeats(outgoingSongId, songId) else null,
            source = primed,
            record = HereticalSongRecord(
                entryId = next.entryId,
                songId = songId,
                chain = chain,
                seekBaseFrames = 0L,
                probedDurationMs = result.probedDurationMs,
                diagnostics = diagnostics,
                decodeEndWitness = result.decodeEndWitness,
                rgStamp = stamp,
                originDepthBits = result.sourceTruthBitDepth?.takeIf { it in 2..32 } ?: 0,
                isDst = result.isDst,
            ),
            sampleRateHz = result.sourceSampleRateHz,
            durationFrames = result.probedDurationMs.coerceAtLeast(0L) * result.sourceSampleRateHz / 1000L,
        )
    }

    // The sounding song's whole grid and the chosen song's opening beat, for a skip's cut.
    private suspend fun skipBeats(outgoingId: Long?, songId: Long?): HereticalSkipBeats? {
        val read = readTempoGrid ?: return null
        if (outgoingId == null || songId == null || outgoingId == 0L || songId == 0L) return null
        val outgoing = read(outgoingId) ?: return null
        val head = read(songId)?.head ?: return null
        return HereticalSkipBeats(outgoing, head)
    }

    // Read and allocated here, off the pacing thread: the beats of both songs, and the arrays the fade will need.
    private suspend fun fadeStore(outgoingId: Long?, songId: Long?, context: JoinContext): HereticalFadeStore? {
        val crossfade = context.crossfade ?: return null
        val frames = getTransitionSeconds().toLong() * context.format.sampleRateHz
        if (frames <= 0L) return null
        val read = readTempoGrid
        var beats: PassageBeats? = null
        if (read != null && outgoingId != null && songId != null && outgoingId != 0L && songId != 0L) {
            val outgoing = read(outgoingId)?.tail
            val incoming = read(songId)?.head
            if (outgoing != null && incoming != null && outgoing.periodSec > 0.0 && incoming.periodSec > 0.0) {
                beats = PassageBeats(outgoing, incoming)
            }
        }
        return HereticalFadeStore.of(frames, beats, context.format.sampleRateHz, crossfade.capacityFrames)
    }

    /**
     * Create a [HereticalStreamingSession] for the given [targetFrames].
     *
     * ## Route resolution (speaker floor)
     *
     * [routeSelection] is the sealed [HereticalRouteSelection]:
     *
     * - [HereticalRouteSelection.BuiltInSpeaker]: user explicitly chose the phone speaker.
     *   This method SHORT-CIRCUITS all BT resolution and resolves the actual
     *   [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER] device via [resolveBuiltinSpeaker].
     *   The sink is pinned to that device; the OS BT default is NOT used.
     *
     * - [HereticalRouteSelection.Bt]: a specific BT device, chosen by the listener or, under
     *   HERETICAL, by the arrival watcher. Resolved against the
     *   live route list. Falls back to the speaker floor if the device is not found.
     *
     * The live route witnessing callback is stored at factory construction time
     * ([onRouteChanged] field) and applied to every session this factory creates.
     *
     * @param seekFramePosition Frame offset from track start at which playback begins.
     *   0 = beginning of track (default). Used by seek-via-restart so the new session
     *   opens the source and immediately seeks to the desired position before the pacing loop
     *   starts. The [MediaExtractorPcmSource] applies the seek in [MediaExtractorPcmSource.seekTo]
     *   before the first [readInterleaved] call.
     */
    // Suspend so the COMMIT critical section can use sessionStateMutex.withLock
    // directly (no runBlocking bridge). With the reconnect worker wired,
    // a live reconnect holding the mutex would block a non-suspend create() on a dispatcher
    // thread inside runBlocking for the worker's hold duration — unacceptable.
    suspend fun create(
        targetFrames: Long,
        routeSelection: HereticalRouteSelection,
        seekFramePosition: Long = 0L,
        /**
         * Active fidelity policy. [FidelityPolicy.PENITENT] triggers the two-phase
         * commit FSM, attempting AAudio EXCLUSIVE before falling through to AudioTrack.
         * [FidelityPolicy.HERETICAL] (and any non-PENITENT policy) uses the existing
         * AudioTrack path directly.
         */
        policy: FidelityPolicy = FidelityPolicy.HERETICAL,
        /**
         * Source format for the current track, for [SinkSelector.decide].
         *
         * On the HERETICAL path this value is used directly — the "conservative estimate" (i16
         * source, DSP off) applies when the caller passes null and the fallback is substituted.
         *
         * On the PENITENT path the value is provisional: [createForPenitent] passes it to the
         * initial [SinkSelector.decide] only for the seek-offset calculation inside
         * [buildAudioSource] (with [deferOutputChain]=true). After [buildAudioSource] returns, the
         * factory re-derives the [SinkSelector.decide] call from the true decoded [sourceResult]
         * (rate, depth, isFloat from the decoder). The placeholder is discarded; all
         * format-derived fields (request sampleRateHz / encoding, passthrough,
         * expectedTransformation, narrowingPlan) are replaced by that post-decode re-decide.
         */
        sourceFormat: SourceFormat? = null,
    ): CreateResult {
        // ONE ledger per session build, shared by the pcm source's clamps and (AAudio arm 2) the packer's.
        val sessionClipLedger = com.voxmachinaaudio.player.common.SessionClipLedger()
        clipLedger = sessionClipLedger
        // The stage's ONE row read, and a clean credit.
        // The previous session's credit never carries over: the stamp's credit is 0 from here until THIS create's own stage says otherwise. The slider's
        // notch and the request's songId are read ONCE here and carried through create (selection equals construction); under a refusing policy or with
        // no songId the lambda is never invoked. The Tempered bit is `resolve(row, notch, policy, tiers, null)` with THIS call's own policy
        // parameter, never a live read.
        clearStampedCredit()
        val temperedNotch = getTemperedNotch().coerceAtLeast(0)
        val request = readRequestIdentity() // The request's identity, taken ONCE, before any suspension, and used for the whole call
        val requestSongId = request.songId
        val row = readTemperedSnapshotForCreate(temperedNotch, requestSongId, policy)
        val temperedSnapshot = row?.takeIf { temperedNotch > 0 } // the stage's own input: none at notch 0
        val temperedWanted = temperedSnapshot?.tempered == true
        // Compute dspActive from live config.
        // dspActive is INTERNALLY derived from the same lambda accessors the factory holds
        // (getEqConfiguration, getConvolverConfiguration + getLoadedConvolverIr,
        // getCrossfeedConfiguration, getAuditoryCompConfiguration). This predicate MIRRORS
        // HereticalDspChainBuilder.build()'s processor-construction predicates BYTE-FOR-BYTE
        // so "DSP active" cannot front an empty chain (EXCEPT the stage's residue: a session the stage was wanted for that failed to build
        // still carries `dspActive` true, and keeps the float arm; and a SECOND residue:
        // a convolver enabled with an IR loaded that builds no processor still carries `dspActive` true: the IR's re-fit to the rate the room runs at returned null (a refused
        // or failed resample), or the ConvolverProcessor's construction threw; both are known only at build, after this read), and the SELECTING decision (SinkSelector)
        // and the actual processor construction (HereticalDspChainBuilder.build()) read the SAME
        // live lambdas — for the EQ, convolver, crossfeed and auditory-comp stages they are read here and
        // again by the builder, so a live change between the two reads is possible; it is cured by the
        // settled rebuild that change triggers, as it always was (these lambdas are read AFTER the stage's
        // suspend row read above, so that read adds no new window for them). The BassPrint
        // stage is NOT such a live read: it is decided ONCE, by the snapshot of this create, and the
        // builder is handed that same snapshot's resolution, so the answer cannot change between selection
        // and construction.
        //
        // Predicate: (EQ enabled AND not flat) OR (convolver enabled AND IR loaded)
        //            OR crossfeed enabled OR auditoryComp enabled
        //            OR the BassPrint stage resolved (temperedWanted).
        // Mirrors:
        //   EqProcessor built iff eqConfig.enabled && !eqConfig.isFlat()  (HereticalDspChainBuilder.build)
        //   ConvolverProcessor built iff convolverConfig.enabled && convolverIr != null AND the IR re-fits to the rate the room runs at and the processor constructs (the named residue above)
        //   CrossfeedProcessor built iff crossfeedConfig.enabled
        //   AuditoryCompProcessor built iff auditoryCompConfig.enabled
        //   TemperedProcessor built iff the track resolved at the call's notch and policy (the snapshot of THIS create, resolved at the
        //     true source rate for the build: the same Tempered/not answer, since the rate never changes whether a resolution is Tempered)
        //     AND the build then places it: not failed to build
        //     (the residue named above: `dspActive` is read before the source is known, so it cannot see this)
        // The ONE resolved value (temperedWanted, and its snapshot) is threaded into dspActive, buildAudioSource and the builder: joining the stage to dspActive reaches,
        // through that one value, the native-DSD demotion, SinkSelector, the passthrough disconfirmation, the DSP badge and the reconnect's captured dspActive.
        // A startup restore of the saved room still pending is out of time: abandoned here, just ahead of the first
        // room read (nothing above reads the room or returns), so this create builds without it (the card states it).
        abandonRoomRestore()
        val dspActive = effectsConfigured() || temperedWanted
        val displayName = getDisplayName() ?: "unknown"

        // PRE-EMPTIVE NATIVE-DSD FORK
        // Fires AFTER dspActive is computed, BEFORE SinkSelector / buildAudioSource.
        // When eligible: builds HereticalDsdStreamingSession and returns SuccessDsd immediately,
        // bypassing the entire PCM ladder. SinkSelector is NOT consulted — the pre-emptive fork
        // structurally prevents DSD from being classified as isFloat=true by the PCM re-decide.
        //
        // NULL-RATE GUARD: a non-null dsdInfo with a null dsdRate is
        // an unrecognized DSD rate. We MUST NOT dereference dsdRate.bitRateHz — instead we
        // decline native; buildAudioSource then refuses it (no modelled rate to decimate at).
        //
        // RG does NOT disqualify: native DSD outranks RG.
        // When native is taken, RG is simply absent (disclosed by the witness); no rgActive check.
        run {
            // A ContainerRefused witness is not Present, so it falls through the fork here;
            // buildAudioSource refuses it typed (DSD_CONTAINER_REFUSED) before any decoder opens.
            val dsdInfo = (request.dsdWitness as? HereticalDsdWitness.Present)?.info
            if (dsdInfo != null) {
                val dsdRate = dsdInfo.dsdRate
                if (dsdRate == null) {
                    // Unrecognized DSD rate — decline native; buildAudioSource refuses it
                    // (no modelled rate to decimate at).
                    Log.d(
                        TAG,
                        "create: DSD source has null dsdRate — declining native; " +
                            "buildAudioSource refuses it (no modelled rate to decimate at)",
                    )
                } else if (dsdInfo.channelCount != 2) {
                    // Channel gate (stereo-only): decline BEFORE the probe so a multichannel
                    // file does not waste a getMinBufferSize capability query. The fall-through is
                    // a DECLINE (the track still plays), not a rejection — but its downstream fate
                    // differs by subtype: raw DSD (DSF/DFF) and DST decimate to a stereo downmix
                    // (channel-order per the WAVEX write-off);
                    // multichannel WVDSD is structurally undecodable and continues to hard-reject
                    // downstream in chooseDsdByteSource (MULTICHANNEL_WVDSD_UNSUPPORTED).
                    Log.d(TAG, "create: DSD source channelCount=${dsdInfo.channelCount} — " +
                        "native DSD is stereo-only (§II); declining to decimation")
                } else {
                    val bitClockHz = dsdRate.bitRateHz.toInt()
                    val probeResult = HereticalNativeDsdProbe.probe(bitClockHz, dsdInfo.channelCount)
                    if (NativeDsdEligibility.shouldAttemptNativeDsd(
                            isDsd = true,
                            sourceChannelCount = dsdInfo.channelCount,
                            route = routeSelection,
                            dspActive = dspActive,
                            probeSupported = probeResult.supported,
                        )
                    ) {
                        // All gates pass — build the native DSD session.
                        val encodingDsd = probeResult.encodingDsd!! // non-null when supported=true
                        Log.i(TAG, "create: native DSD fork — rate=${dsdRate.displayName} " +
                            "bitClock=$bitClockHz probeMin=${probeResult.minBufferBytes} " +
                            "encodingDsd=$encodingDsd route=$routeSelection")

                        val dsdPreferredDevice = resolveWiredHeadset()
                        if (dsdPreferredDevice == null) {
                            Log.w(TAG, "create: native DSD declined - WiredHeadset selected but " +
                                "no wired output resolved; falling through to decimation/speaker floor")
                        } else {

                        // Open the DSD byte source via DsdStreamUtils.chooseDsdByteSource.
                        // Sink is constructed AFTER this check so nothing is allocated on the
                        // null-byteReader fall-through (no resource leak today since open() isn't
                        // called, but tidiness: sink allocation is deferred until we know we can
                        // proceed).
                        val uri = request.uri?.let { android.net.Uri.parse(it) }
                        val mimeType = request.mime
                        val streamFactory: () -> java.io.InputStream? = if (uri != null) {
                            { appContext.contentResolver.openInputStream(uri) }
                        } else {
                            { null }
                        }
                        val byteReader = try {
                            com.voxmachinaaudio.player.heretical.dsd.DsdStreamUtils.chooseDsdByteSource(
                                streamInfo = dsdInfo,
                                streamFactory = streamFactory,
                                context = appContext,
                                uri = uri,
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "create: DSD byte source open failed — falling through to decimation", e)
                            null
                        }
                        if (byteReader == null) {
                            Log.w(TAG, "create: chooseDsdByteSource returned null — falling through to decimation")
                        } else {
                            val dsdSink = HereticalDsdAudioTrackSink(
                                bitClockHz = bitClockHz,
                                channelCount = dsdInfo.channelCount,
                                probedMinBytes = probeResult.minBufferBytes,
                                encodingDsd = encodingDsd,
                                preferredDevice = dsdPreferredDevice,
                                onRoutingChanged = onRouteChanged,
                                // Enforce the wired-only
                                // contract at runtime — stop if the live route becomes non-wired.
                                onDsdRouteViolation = onDsdRouteViolation,
                            )

                            val dsdSource = com.voxmachinaaudio.player.heretical.dsd.HereticalNativeDsdSource(
                                reader = byteReader,
                                bitOrder = dsdInfo.bitOrder,
                            )

                            val byteRateHz = bitClockHz / 8
                            val durationMs = dsdInfo.durationMs
                            // Seek: when seekFramePosition > 0, seek the DSD reader (byte-rate frames).
                            // seekBaseFrames = seekFramePosition (byte-rate domain: 1 frame = 1 byte/channel).
                            val seekBaseFrames = seekFramePosition
                            val targetDsdFrames = if (durationMs > 0L && byteRateHz > 0) {
                                // Subtract seek base so the loop ceiling tracks frames remaining from
                                // the seek point, not from the beginning. Both terms are byte-rate frames.
                                // .coerceAtLeast(0L): a seek past (duration+1s) would produce a negative
                                // ceiling; clamp to zero so the loop exits immediately on the first
                                // framesWritten >= targetFrames check. Defensive floor — source
                                // exhaustion is the authoritative EOS; a negative target would still
                                // exit-early, but the explicit zero is the truthful ceiling.
                                ((durationMs * byteRateHz.toLong()) / 1000L + byteRateHz - seekBaseFrames)
                                    .coerceAtLeast(0L) // +1s margin; floor at zero
                            } else {
                                Long.MAX_VALUE / 2
                            }
                            if (seekFramePosition > 0L && byteReader.isSeekable) {
                                val byteOffsetPerChannel = seekFramePosition // byte-rate frame = 1 byte/channel
                                byteReader.seekTo(byteOffsetPerChannel)
                                Log.d(TAG, "create: DSD seek applied — byteOffsetPerChannel=$byteOffsetPerChannel")
                            }

                            val wakeLock = acquireSessionWakeLock(targetDsdFrames, byteRateHz)

                            // RG yield disclosure — native DSD outranks RG.
                            // The yield flag means "the user has RG enabled and
                            // the native-DSD path does not apply it." The stable signal is whether
                            // RG *would be active* for this track — but DSD sources carry no RG tags
                            // (NaN throughout), so computeRg(NaN…) returns active=false regardless of
                            // the enabled setting. No clean stable enabled-signal exists at this factory
                            // seam without threading a new lambda across the service boundary. Gating
                            // on the current-track RG (NaN tags → false) means the disclosure is always
                            // inert for DSD, which is truthful (no tags → no yielded gain).
                            // A session on native DSD carries credit 0 (the stamp's credit was cleared at the top of create and stays 0; no stage is built).
                            val dsdRgCurrentTrack = computeRg(
                                Float.NaN, Float.NaN, Float.NaN, Float.NaN, false, 0f, null,
                            )
                            val rgYieldedToNativeDsd = dsdRgCurrentTrack.active

                            // Build a minimal diagnostics snapshot for the DSD session.
                            // outputRoute is set to HereticalRoute.Wired by construction —
                            // the DSD eligibility gate requires a wired headset device, so the
                            // session is structurally born on the wired route. The AudioTrack
                            // routing callback (handleRouteChanged) updates outputRoute live if the
                            // route ever departs wired; the native claim is then dropped at READ
                            // time via witnessesNativeDsd (isNativeDsd && route is Wired). isNativeDsd
                            // itself is the immutable "built native" fact and is never mutated.
                            // This eliminates the Speaker-default over-claim.
                            val dsdDiag = HereticalDiagnosticsSnapshot(
                                codec = null,
                                sampleRateHz = byteRateHz,
                                bitsPerSample = 1, // DSD is 1-bit PDM
                                isCodecWitnessed = false,
                                deviceProductName = dsdPreferredDevice.productName?.toString()
                                    ?: "Wired Headphones / Headset",
                                profile = null,
                                outputRoute = HereticalRoute.Wired, // born-wired by eligibility gate
                                isDsdSource = true,
                                dsdRateLabel = dsdRate.displayName,
                                dsdFrequencyHz = dsdRate.bitRateHz,
                                sourceFormatLabel = dsdRate.displayName,
                                sourceBitsPerSample = 1, // DSD is 1-bit PDM
                                isNativeDsd = true,
                                replayGainYieldedToNativeDsd = rgYieldedToNativeDsd,
                                // A native-DSD session holds no stage (identity, credit 0) and says why; the notch it was built at is the
                                // stale-rail compare, so a release is "applying" only once the settled rebuild is owed.
                                temperedBuiltNotch = temperedNotch,
                                temperedDryReason = temperedDryReasonOf(temperedNotch, requestSongId, temperedSnapshot, HereticalDspChainState.INERT),
                            )

                            val dsdPreferredDeviceId = dsdPreferredDevice.id
                            val dsdDeviceStillPresentFn: () -> Boolean = {
                                try {
                                        val am = appContext.getSystemService(android.content.Context.AUDIO_SERVICE)
                                            as android.media.AudioManager
                                        am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                                            .any { it.id == dsdPreferredDeviceId }
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "dsdDeviceStillPresentFn: getDevices threw — treating as gone", t)
                                        false
                                    }
                            }

                            val dsdSession = HereticalDsdStreamingSession(
                                sink = dsdSink,
                                source = dsdSource,
                                // targetDsdFrames is a graceful loop-ceiling (duration estimate minus
                                // seek base), not the authoritative EOS. Source exhaustion is the
                                // primary stop signal; this ceiling guards against a duration-unknown
                                // infinite loop when source.isExhausted is never set.
                                targetFrames = targetDsdFrames,
                                sampleRateHz = byteRateHz,
                                bitClockHz = bitClockHz,
                                wakeLock = wakeLock,
                                diagnosticSnapshot = dsdDiag,
                                probedDurationMs = durationMs,
                                dispatchEvent = dispatchEvent,
                                seekBaseFrames = seekBaseFrames,
                                // Device-key is USB-keyed telemetry; a wired-presented
                                // internal DAC is NOT a USB device — a non-null "wired" literal
                                // is a false signal. Null is the honest value for all routes here.
                                resolvedDeviceKey = null,
                                deviceStillPresentFn = dsdDeviceStillPresentFn,
                            )

                            return CreateResult.SuccessDsd(dsdSession)
                        }
                        }
                    }
                }
            }
        }
        // ── End native DSD fork — fall through to existing PCM/decimation path ────────

        // ── PENITENT policy: two-phase commit FSM ──────────────────────────────
        // Short-circuit before legacy BT resolution: PENITENT targets AAudio EXCLUSIVE,
        // not AudioTrack. If the FSM COMMITs, SuccessAAudio is returned immediately.
        // If the FSM ABORTs, the AudioTrack fallback is built below with the denial posture
        // from the ABORT embedded in the diagnostics snapshot (under PENITENT
        // policy the AudioTrack fallback emits PenitentDenied, NEVER Resigned).
        // If buildAudioSource failed inside createForPenitent (undecodable track),
        // SourceBuildFailed is returned and we reject without attempting the AudioTrack path.
        var penitentDenial: HereticalPosture.PenitentDenied? = null
        // The realized rate the petition discovered on a RATE_NOT_HONORED
        // decline (null otherwise). The AudioTrack fallback's floor sample rate snaps to this
        // discovered rate so the heretical resample targets the rate the output actually accepts,
        // instead of the blind CODEC_FALLBACK_SAMPLE_RATE_HZ.
        var penitentDiscoveredRateHz: Int? = null
        if (policy == FidelityPolicy.PENITENT) {
            val penitentDecision = createForPenitent(
                targetFrames       = targetFrames,
                routeSelection     = routeSelection,
                seekFramePosition  = seekFramePosition,
                sourceFormat       = sourceFormat ?: SourceFormat(48_000, 16, false),
                dspActive          = dspActive,
                displayName        = displayName,
                clipLedger         = sessionClipLedger,
                temperedSnapshot   = temperedSnapshot,
                temperedNotch      = temperedNotch,
                request            = request,
            )
            when (penitentDecision) {
                is PenitentDecision.Committed       -> return penitentDecision.result
                is PenitentDecision.SourceBuildFailed -> return CreateResult.Rejected(penitentDecision.reason)
                is PenitentDecision.Aborted         -> {
                    penitentDenial = penitentDecision.denial
                    penitentDiscoveredRateHz = penitentDecision.discoveredRealizedRateHz
                }
                // penitentDenial non-null → fall through to AudioTrack path below
            }
        }

        val output = resolveOutput(routeSelection, targetFrames, displayName, penitentDiscoveredRateHz)
        val explicitSpeaker = routeSelection is HereticalRouteSelection.BuiltInSpeaker
        val explicitUsb = routeSelection is HereticalRouteSelection.UsbShared
        val explicitWired = routeSelection is HereticalRouteSelection.WiredHeadset
        val btRoute = output.btRoute
        val format = output.format
        val diagSnapshot = output.diagnostics
        val preferredDevice = output.preferredDevice

        if (preferredDevice == null) {
            val reason = RejectionReason.SPEAKER_DEVICE_NOT_FOUND
            val msg = "${reason.displayMessage} ($displayName)"
            Log.w(TAG, "create: $msg")
            publishRejection(msg)
            return CreateResult.Rejected(reason)
        }

        // buildAudioSource returns a named BuildResult so the rejection
        // message reflects the real cause (compressed DSD, undecodable format, or generic).
        // AudioTrack path: deferOutputChain=false (default) — builds the full chain at the
        // request rate. audioSource and gainStage are guaranteed
        // non-null when deferOutputChain=false; the !! asserts that contract at call time.
        val buildResult = buildAudioSource(
            format, seekFramePosition, deferOutputChain = false, clipLedger = sessionClipLedger,
            temperedSnapshot = temperedSnapshot,
            request = request,
            measured = row?.measured,
        )
        val sourceResult = when (buildResult) {
            is BuildResult.Ok -> buildResult.result
            is BuildResult.Failed -> {
                val reason = buildResult.reason
                val msg = "${reason.displayMessage} ($displayName)"
                Log.w(TAG, "create: $msg")
                publishRejection(msg)
                return CreateResult.Rejected(reason)
            }
        }
        // deferOutputChain=false: audioSource and gainStage are always populated.
        // !! asserts that contract — a null here means buildAudioSource violated the contract.
        val audioSource = sourceResult.audioSource!!  // non-null: deferOutputChain=false
        val dspWarnings = sourceResult.dspWarnings
        val sourceRateHz = sourceResult.sourceSampleRateHz
        val probedDurationMs = sourceResult.probedDurationMs
        val gainStage = sourceResult.gainStage // non-null: deferOutputChain=false

        // Populate sourceSampleRateHz (Pipeline Card RESAMPLE detection) and the
        // DSP-stage + resampler-mode witness so the card renders the heretical chain
        // truthfully.
        // Populate gain fields from computeRg(sourceResult floats) and
        // write @Volatile cache BEFORE the session is constructed — establishes happens-before
        // so refreshGain() always reads the current track's primitives.
        // Populate outputBitDepth + outputEncodingIsFloat from the realized format.
        val dsp = sourceResult.dspState
        val isFloatOutput = (format.encoding == AudioFormat.ENCODING_PCM_FLOAT)
        // Witnessed encoding map — total, no silent else→16 literal.
        // The AudioTrack factory negotiates FLOAT / 24BIT_PACKED / 16BIT; map all three explicitly.
        val outputBitDepth = when (format.encoding) {
            AudioFormat.ENCODING_PCM_FLOAT        -> 32
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_16BIT        -> 16
            else                                   -> 16  // inert for any future ENCODING_* addition
        }
        // Write the @Volatile stamp (happens-before the session install). The tag floats and the credit of the stage THIS
        // session holds are stamped as ONE immutable object after the final arm decision; the credit is 0 for a stage that failed to build and for a track whose
        // stage is identity (sourceResult.temperedCreditDb is the credit of the stage the builder actually built and reset). Under Penitent the service
        // forces REPLAYGAIN, a source with no credit arm.
        val sessionCreditDb = sourceResult.temperedCreditDb
        // The row's measured loudness serves the want with or without a credit, as a staged next song's does.
        // With a skip length set the stamp also names its song: the queue may name the next one while this one is heard.
        val sessionMeasured = row?.measured
            ?: if (getSkipSeconds() > 0) HereticalMeasuredLoudness(null, null, requestSongId) else null
        val (songDiag, songStamp) = songFacts(
            diagSnapshot, sourceResult, temperedNotch, requestSongId, temperedSnapshot, sessionMeasured, dspWarnings,
        )
        rgStamp = songStamp
        val commitRg = computeRg(
            sourceResult.rgTrackGainDb, sourceResult.rgTrackPeak,
            sourceResult.rgAlbumGainDb, sourceResult.rgAlbumPeak,
            sourceResult.isOpusSource,
            sessionCreditDb,
            sessionMeasured,
        )
        val finalDiag = songDiag.copy(
            resamplerFilterMode = sourceResult.resamplerFilterMode,
            eqActive = dsp.eqActive,
            eqBandCount = dsp.eqBandCount,
            eqPreampDb = dsp.eqPreampDb,
            crossfeedActive = dsp.crossfeedActive,
            crossfeedPreset = dsp.crossfeedPreset,
            auditoryCompActive = dsp.auditoryCompActive,
            auditoryCompReferenceLevelDb = dsp.auditoryCompReferenceLevelDb,
            convolverActive = dsp.convolverActive,
            convolverIrName = dsp.convolverIrName,
            convolverIrTaps = dsp.convolverIrTaps,
            convolverIrRateHz = dsp.convolverIrRateHz,
            convolverIrFileFrames = dsp.convolverIrFileFrames,
            convolverIrFileRateHz = dsp.convolverIrFileRateHz,
            headroomActive = dsp.headroomActive,
            // Realized output encoding fields
            outputBitDepth = outputBitDepth,
            outputEncodingIsFloat = isFloatOutput,
            // RG-only gain snapshot — from track tags.
            replayGainLinear = commitRg.linear,
            replayGainActive = commitRg.active,
            replayGainMode   = commitRg.modeLabel,
            normalizationSource = commitRg.source,
            // The returned level from the SAME call that formed the gain.
            temperedReturnedDb = commitRg.returnedDb,
            // Under PENITENT policy the AudioTrack fallback carries
            // PenitentDenied posture, NEVER Resigned. If penitentDenial is non-null, the FSM
            // ABORTed and we must embed the denial so the badge reads "PENITENT · DENIED".
            // On HERETICAL policy (or non-PENITENT) penitentDenial is null and the default
            // Resigned posture from diagSnapshot is preserved.
            posture = penitentDenial ?: diagSnapshot.posture,
        )
        if (dspWarnings.isNotEmpty()) {
            Log.w(TAG, "create: ${dspWarnings.size} DSP construction warning(s): $dspWarnings")
        }

        // ── Wake lock ──────────────────────────────────────────────────
        val wakeLock = acquireSessionWakeLock(targetFrames, format.sampleRateHz)

        // Resolve the device key by route.
        // USB-shared: reverse-lookup from covenant device_name witness.
        // BuiltInSpeaker: static sentinel "speaker".
        // WiredHeadset: static sentinel "wired".
        // Bt: static sentinel "bt:<productName>".
        // Fallback (else): null — only reachable when BT route is selected but btRoute resolved null.
        //
        // NOTE: BuiltInSpeaker is the collapsed
        // four-state floor — it covers both "user explicitly chose Speaker" and "cold-start
        // default (no preference persisted)." Both cases legitimately key as "speaker" and earn
        // P-S6 "Steadfast Supplicant" laurel credit. Speaker is speaker: cold-start and explicit
        // Speaker taps are the same route identity and the same credit is correct.
        // A separate "explicit vs floor" discriminator is deliberately not introduced.
        val resolvedDeviceKey: String? = when {
            explicitUsb && resolveDeviceKey != null -> {
                val productName = (routeSelection as HereticalRouteSelection.UsbShared).productName
                // Cancel-safe: the decode source is already open here, so a cancel must not land in this lookup (see [clearStampedCredit]).
                withContext(NonCancellable) { resolveDeviceKey.invoke(productName) }.also { key ->
                    Log.d(TAG, "create: WL-I1 device key resolved — productName=$productName key=$key")
                }
            }
            explicitSpeaker -> "speaker"
            explicitWired -> "wired"
            btRoute != null -> "bt:${btRoute.productName}"
            else -> null
        }

        // ── Construct sink and session ────────────────────────────────────────────────
        // Pass onRouteChanged down to the sink so it can notify the pipeline of
        // initial + live route changes via AudioTrack.getRoutedDevice() /
        // AudioRouting.OnRoutingChangedListener. The sink stores it and calls it from
        // start() and from the listener callback.
        // preferredDevice is non-null here. If neither TYPE_BUILTIN_SPEAKER nor
        // TYPE_BUILTIN_SPEAKER_SAFE resolved, create() rejected before sink construction.
        val sink = HereticalAudioTrackSink(
            format = format,
            preferredDevice = preferredDevice,
            onRoutingChanged = onRouteChanged,
            // Seed PENITENT fallback with PenitentDenied so the badge reads
            // "PENITENT · DENIED" immediately. When null (HERETICAL path), the sink uses
            // Resigned(Unknown) as its initial state per standard HERETICAL behaviour.
            initialPosture = penitentDenial,
            // The source's TRUTH depth the factory already holds, for a float
            // output; 0 for unknown / DSD (1-bit).
            originDepthBits = sourceResult.sourceTruthBitDepth?.takeIf { it in 2..32 } ?: 0,
        )
        // Device-presence probe for AudioTrack DEAD_OBJECT
        // recovery. Closes over the resolved preferredDevice id + AudioManager so the session stays
        // C1-hermetic (no framework device-registry import in the session). A null preferredDevice
        // means the platform did not expose the speaker device; recovery treats that rare case as
        // always "present". A query failure is treated as device-gone (safe default = STOP,
        // never a silent re-route to another endpoint).
        val recoveryDeviceId = preferredDevice?.id
        val deviceStillPresentFn: () -> Boolean = {
            if (recoveryDeviceId == null) {
                true
            } else {
                try {
                    val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.id == recoveryDeviceId }
                } catch (t: Throwable) {
                    Log.w(TAG, "deviceStillPresentFn: getDevices threw — treating device as gone (stop)", t)
                    false
                }
            }
        }
        val session = HereticalStreamingSession(
            sink = sink,
            source = audioSource,
            targetFrames = targetFrames,
            sampleRateHz = format.sampleRateHz,
            wakeLock = wakeLock,
            diagnosticSnapshot = finalDiag,
            probedDurationMs = probedDurationMs,
            dispatchEvent = dispatchEvent,
            seekBaseFrames = seekFramePosition, // offset so reported position = absolute track position
            gainStage = gainStage, // float-domain gain stage; null = legacy scalar path
            outputEncoding = format.encoding, // drives pacing loop write-path selection
            sessionSource = sourceResult.swappable ?: sourceResult.resamplerInnerChain, // resampler-unowned sub-chain; must be closed by session
            songId = requestSongId,
            firstChain = sourceResult.resamplerInnerChain as? HereticalDspChainSource,
            resampler = sourceResult.resampler, // live ref for filter-mode hot-swap
            resolvedDeviceKey = resolvedDeviceKey, // covenant-witnessed canonical device key; null for non-USB routes
            deviceStillPresentFn = deviceStillPresentFn, // DEAD_OBJECT recovery device-gone guard
            decodeEndWitness = sourceResult.decodeEndWitness,
            isDst = sourceResult.isDst,
            // Native FLAC, DSD and PCM in a WAV container seek to the exact frame.
            exactSeek = sourceResult.isDsdSource || sourceResult.decoderLabel == "libFLAC" ||
                (request.mime in WAV_MIME_TYPES && sourceResult.sourceTruthBitDepth != null),
        )

        val swappable = sourceResult.swappable
        val resampler = sourceResult.resampler
        val chain = sourceResult.resamplerInnerChain as? HereticalDspChainSource
        if (policy == FidelityPolicy.HERETICAL && swappable != null && resampler != null && chain != null && gainStage != null) {
            val crossfade = sourceResult.crossfade
            val context = JoinContext(routeSelection, preferredDevice.id, format, finalDiag, sessionClipLedger, crossfade)
            session.joinSeat = HereticalJoinSeat(
                swappable = swappable,
                resampler = resampler,
                gainStage = gainStage,
                stage = { next, outgoingSongId -> stageNextSong(next, outgoingSongId, context) },
                crossfade = crossfade,
                transitionSeconds = getTransitionSeconds,
                skipSeconds = getSkipSeconds,
                currentRequest = readRequestIdentity,
                computeGain = { song ->
                    val t = song.rgStamp
                    computeRg(t.trackGainDb, t.trackPeak, t.albumGainDb, t.albumPeak, t.isOpus, t.creditDb, t.measured)
                },
                stamp = {
                    rgStamp = it
                    // A row read for an earlier song is dropped; one a concurrent create made for this song is kept.
                    if (heldTemperedRead?.songId != it.measured?.songId) heldTemperedRead = null
                },
            )
        }

        return CreateResult.Success(session)
    }

    /**
     * Two-phase commit FSM for the PENITENT path.
     *
     * State machine:
     * ```
     * SELECTING
     *   → [SinkSelector.decide] → UseAudioTrack → Aborted(ROUTE_INELIGIBLE, OPEN_TIME)
     *   → TryAAudio
     *     → device resolve → deviceId <= 0 → Aborted(DEVICE_NOT_CONNECTED, OPEN_TIME) [WiredHeadset] / Aborted(INTERNAL, OPEN_TIME) [BuiltInSpeaker]
     *     → buildAudioSource failure → SourceBuildFailed (undecodable; no AudioTrack fallback)
     *     → AAUDIO_TENTATIVE_OPEN: [HereticalAAudioSink.open] (native owns format AND rate equality per-mode; Kotlin owns posture + a defensive rate assert)
     *       → realized rate ≠ source rate → Aborted(RATE_NOT_HONORED, OPEN_TIME) + discoveredRealizedRateHz captured
     *       → open error → Aborted(Other(code) or INTERNAL, OPEN_TIME)
     *       → rate honored (EXCLUSIVE or SHARED tier accepted)
     *         → AAUDIO_TENTATIVE_STARTED: [HereticalAAudioSink.start]
     *           → start failure → Aborted(INTERNAL, COMMITTING)
     *           → STARTED confirmed → COMMIT (under [HereticalAAudioStreamingSession.sessionStateMutex])
     *             → buildOutputChain at realizedRateHz (resampler born correct — no offerTargetRate)
     *             → install narrowingPlan if writeFloat=false
     *             → posture transition: EXCLUSIVE → PenitentGranted, SHARED → PenitentNative → Committed(SuccessAAudio)
     * ```
     *
     * On ABORT: returns [PenitentDecision.Aborted] with the appropriate [HereticalPosture.PenitentDenied].
     * The caller ([create]) threads the denial posture into the AudioTrack fallback diagnostics
     * snapshot so the badge reads "PENITENT · DENIED" (NEVER [HereticalPosture.Resigned]
     * under PENITENT policy).
     *
     * On buildAudioSource failure: returns [PenitentDecision.SourceBuildFailed]. The track is
     * undecodable regardless of transport; the caller returns [CreateResult.Rejected] directly
     * WITHOUT re-building a source and WITHOUT calling [publishRejection]. Exactly one rejection
     * event reaches the user — dispatched by the queue worker on [CreateResult.Rejected].
     *
     * On COMMIT: [buildOutputChain] is called after EXCLUSIVE AND STARTED confirmed, constructing
     * the resampler at realizedRateHz (born correct — no [HotSwappableResamplerSource.offerTargetRate]
     * mutation needed). Held under [sessionStateMutex] so the reconnect worker cannot race
     * with the state mutation.
     *
     * @return [PenitentDecision.Committed] on COMMIT;
     *         [PenitentDecision.Aborted] on ABORT;
     *         [PenitentDecision.SourceBuildFailed] when the audio source could not be built.
     */
    // Suspend: called from suspend create(); the COMMIT withLock is direct.
    private suspend fun createForPenitent(
        targetFrames: Long,
        routeSelection: HereticalRouteSelection,
        seekFramePosition: Long,
        sourceFormat: SourceFormat,
        dspActive: Boolean,
        displayName: String,
        clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger,
        temperedSnapshot: HereticalTemperedSnapshot? = null,
        temperedNotch: Int = 0,
        request: RequestIdentity,
    ): PenitentDecision {
        val requestSongId = request.songId
        Log.i(TAG, "createForPenitent: SELECTING — route=$routeSelection " +
            "sourceFormat=$sourceFormat dspActive=$dspActive displayName=$displayName")

        // ── SELECTING: SinkSelector.decide (provisional) ────────────────────────────────
        // Use cached RG from the previous track's COMMIT (or NaN defaults
        // for cold start → unity, inactive). sourceResult is not yet available at SELECTING time;
        // the selector only needs rgActive/gainOffsetLinear to gate EXCLUSIVE eligibility.
        //
        // This first decide is PROVISIONAL — it uses the sourceFormat parameter (which
        // is the placeholder 48k/16 default from the caller, since HereticalQueueWorker.startTrack
        // passes no sourceFormat). Route eligibility and RG state are determined here; format
        // fields (rate, depth, isFloat) are re-decided below after buildAudioSource produces
        // the true decoded format (sourceResult). The provisional decision drives buildAudioSource's
        // penitentFormat for the seek calculation only — the format-derived fields (request
        // sampleRateHz / encoding, passthrough, expectedTransformation, narrowingPlan) are
        // replaced by the post-buildAudioSource re-decide.
        val selectingRg = computeRgFromCache()
        val decision = SinkSelector.decide(
            policy           = FidelityPolicy.PENITENT,
            route            = routeSelection,
            format           = sourceFormat,
            dspActive        = dspActive,
            rgActive         = selectingRg.active,
            gainOffsetLinear = selectingRg.linear,
        )

        if (decision is SinkDecision.UseAudioTrack) {
            // UseAudioTrack produced by SinkSelector only for structurally ineligible routes:
            //   - BT / UsbShared (HAL architecture forbids EXCLUSIVE).
            // Eligible routes (BuiltInSpeaker/WiredHeadset) always yield TryAAudio;
            // ABORT — return Aborted so create() falls through to AudioTrack with PenitentDenied.
            val reason = AAudioRefusalReason.ROUTE_INELIGIBLE
            Log.d(TAG, "createForPenitent: ABORT at SELECTING — SinkSelector chose UseAudioTrack " +
                "for route=$routeSelection reason=$reason")
            return PenitentDecision.Aborted(HereticalPosture.PenitentDenied(reason, RefusalPhase.OPEN_TIME))
        }

        // This is the PROVISIONAL TryAAudio from the placeholder sourceFormat decide.
        // It is used only for provisionalPenitentFormat's sampleRateHz (seek calc in buildAudioSource).
        // The definitive tryAAudio is declared below after the re-decide with the decoded format.
        val provisionalTryAAudio = decision as SinkDecision.TryAAudio

        // ── Resolve preferred device (same logic as create() but AAudio needs a device id) ─
        // The AAudio sink requires a valid deviceId > 0 (Charter PE2). Resolve it now before
        // attempting the open. If we cannot resolve a device, ABORT to AudioTrack (deviceId <= 0
        // below). Every arm is EXPLICIT — no route silently floors to speaker here.
        // WiredHeadset: resolveWiredHeadset() returns null when device is absent → honest ABORT.
        // BuiltInSpeaker: speaker floor is intentional — it is the well-known Vox floor.
        val preferredDevice: AudioDeviceInfo? = when {
            routeSelection is HereticalRouteSelection.BuiltInSpeaker -> resolveBuiltinSpeaker()
            routeSelection is HereticalRouteSelection.WiredHeadset -> resolveWiredHeadset()
            routeSelection is HereticalRouteSelection.UsbShared -> {
                val byId   = resolveAudioDeviceInfo(routeSelection.deviceId)
                byId ?: resolveUsbDeviceByName(routeSelection.productName)
            }
            else -> resolveBuiltinSpeaker() // BuiltInSpeaker → speaker floor(intentional)
        }

        val deviceId = preferredDevice?.id ?: 0
        if (deviceId <= 0) {
            // Two distinct causes reach this branch — they emit DIFFERENT reasons because they
            // represent different truths (hide the mechanism, never the truth):
            //
            //   1. WiredHeadset was selected but resolveWiredHeadset() returned null — no
            //      TYPE_WIRED_HEADPHONES / TYPE_WIRED_HEADSET device is currently connected.
            //      This is a DEVICE-STATE fact, not a software fault. Reason: DEVICE_NOT_CONNECTED.
            //
            //   2. BuiltInSpeaker failed to resolve a positive
            //      AudioDeviceInfo.id (resolveBuiltinSpeaker() returned null or id ≤ 0).
            //      This IS a genuine internal failure — the speaker should always be resolvable.
            //      Reason: INTERNAL.
            //
            // ROUTE_INELIGIBLE is not appropriate for either cause:
            // the route classes ARE eligible; this abort reflects device-resolution, not a
            // structural HAL cap. Phase OPEN_TIME is correct (no AAudio open was attempted).
            // Discrimination delegated to the single-source companion helper so it is unit-testable
            // without constructing the factory.
            val refusalReason = absentDeviceRefusalReason(routeSelection)
            if (refusalReason == AAudioRefusalReason.DEVICE_NOT_CONNECTED) {
                Log.w(TAG, "createForPenitent: ABORT — WiredHeadset selected but no wired device " +
                    "is connected (resolveWiredHeadset returned null); Charter PE2")
            } else {
                Log.w(TAG, "createForPenitent: ABORT — deviceId <= 0 for route=$routeSelection " +
                    "(preferredDevice=$preferredDevice); speaker floor resolution failed (Charter PE2)")
            }
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(refusalReason, RefusalPhase.OPEN_TIME)
            )
        }

        // Resolve the device key by route.
        // USB-shared: reverse-lookup from covenant device_name witness.
        // BuiltInSpeaker: static sentinel "speaker".
        // WiredHeadset: static sentinel "wired".
        // Bt: structurally ABORTs before reaching this point (UseAudioTrack at line 1905);
        //     the arm is included defensively — value is never reached in production.
        // Resolved here — before buildAudioSource / aaudioSink.open() — so the key is in hand
        // for session construction regardless of which COMMIT branch is taken.
        // Fallback (else): null — only reachable when no arm matched (e.g. a Bt selection
        //   that reached this point would key as "bt:..."; the else arm is effectively dead in normal flow).
        //
        // NOTE: BuiltInSpeaker is the collapsed
        // four-state floor — it covers both "user explicitly chose Speaker" and "cold-start
        // default (no preference persisted)." Both cases legitimately key as "speaker" and earn
        // P-S6 "Steadfast Supplicant" laurel credit. Speaker is speaker: cold-start and explicit
        // Speaker taps are the same route identity and the same credit is correct.
        // A separate "explicit vs floor" discriminator is deliberately not introduced.
        val resolvedDeviceKey: String? = when {
            routeSelection is HereticalRouteSelection.UsbShared && resolveDeviceKey != null -> {
                resolveDeviceKey.invoke(routeSelection.productName).also { key ->
                    Log.d(TAG, "createForPenitent: WL-I1 device key resolved — " +
                        "productName=${routeSelection.productName} key=$key")
                }
            }
            routeSelection is HereticalRouteSelection.BuiltInSpeaker -> "speaker"
            routeSelection is HereticalRouteSelection.WiredHeadset -> "wired"
            routeSelection is HereticalRouteSelection.Bt -> "bt:${routeSelection.productName}"
            else -> null
        }

        // ── Build audio source — same pipeline as AudioTrack path ───────────────────────
        // provisionalPenitentFormat is built from the PROVISIONAL tryAAudio.request
        // (placeholder rate) only to satisfy buildAudioSource's signature. In deferOutputChain=true
        // mode the output chain (resampler/gain/pcm-quantizer) is NOT built from this format — those
        // are deferred to buildOutputChain() at COMMIT with realizedRateHz — so the provisional rate
        // does NOT contaminate the output chain. The seek-via-restart is ALSO deferred: buildAudioSource
        // SKIPS the seek on this path (converting with the placeholder 48k would mis-land a native
        // non-48k seek — overshoot at 96k/192k), and createForPenitent re-applies it below, AFTER the
        // re-decide, at the true source rate (see the deferred-seek block).
        //
        // After buildAudioSource, the TRUE decoded format (sourceSampleRateHz, sourceBitDepth,
        // isFloat, channelCount) is extracted from sourceResult and used to re-invoke
        // SinkSelector.decide wholesale below — that re-decided tryAAudio drives everything that
        // follows: penitentFormat (rebuilt), HereticalAAudioSink construction, and reconnect fields.
        //
        // Encoding: UNSPECIFIED request means integer-passthrough attempt — build the float chain
        // with ENCODING_PCM_FLOAT (the float chain always produces float; the HAL format is only
        // confirmed at COMMIT when the realized format is known).
        //
        // Double-rejection prevention: do NOT call publishRejection
        // here if buildAudioSource fails. Returning SourceBuildFailed signals create() to return
        // CreateResult.Rejected directly — it does NOT re-build a source and does NOT call
        // publishRejection. The lone rejection event is dispatched by the queue worker when it
        // receives CreateResult.Rejected. Net: exactly ONE rejection reaches the user.
        val provisionalPenitentFormat = HereticalAudioFormat(
            sampleRateHz    = provisionalTryAAudio.request.sampleRateHz,
            encoding        = AudioFormat.ENCODING_PCM_FLOAT, // float chain regardless of request
            bufferSizeBytes = 0, // unused on AAudio path (no AudioTrack buffer)
        )

        // Pass deferOutputChain=true so buildAudioSource builds ONLY
        // the decode→channel-conform→DSP chain (chainSource) + source metadata. The resampler,
        // gain stage, and pcm-quantizer wrappers are deferred to buildOutputChain() at COMMIT,
        // where the realized HAL rate is known and the resampler can be born with outputRateHz
        // set to the realized rate — correct from construction, no mutation needed.
        val buildResult = buildAudioSource(
            provisionalPenitentFormat, seekFramePosition, deferOutputChain = true, clipLedger = clipLedger,
            temperedSnapshot = temperedSnapshot,
            request = request,
        )
        val sourceResult = when (buildResult) {
            is BuildResult.Ok     -> buildResult.result
            is BuildResult.Failed -> {
                // Track is undecodable — no transport will help. Return SourceBuildFailed so
                // create() rejects exactly once (via CreateResult.Rejected → queue-worker event)
                // rather than twice. We do NOT publishRejection here.
                Log.w(TAG, "createForPenitent: buildAudioSource failed: ${buildResult.reason} " +
                    "($displayName) — returning SourceBuildFailed (caller rejects once)")
                return PenitentDecision.SourceBuildFailed(buildResult.reason)
            }
        }

        // RE-DECIDE with the TRUE decoded source format.
        // sourceResult now carries the real decoded format:
        //   sourceSampleRateHz — from the opened decoder (e.g. 192000 for a 192k FLAC)
        //   sourceBitDepth     — from the decoder stream header (16 / 24 / 32 for integer PCM)
        //   isDsdSource        — true when the source is DSD→PCM (float domain internally)
        //   isIntegerEligibleDecoder — true for libFLAC and integer-eligible FFmpeg codecs
        //   sourceChannelCount — channel count from the decoder (BEFORE channel-conform)
        //
        // The initial decide used the placeholder sourceFormat (48k/16) and was FORMAT-WRONG
        // for every track that is not exactly 48k/16. Re-invoke SinkSelector.decide wholesale
        // with the real decoded format so the full SinkDecision (request, passthrough,
        // expectedTransformation, readFloat/writeFloat, narrowingPlan, EXCLUSIVE-eligibility)
        // is coherent with the actual source. Route eligibility is format-independent
        // (SinkSelector:119 — only BT/UsbShared are ineligible), so the re-decide cannot
        // newly return UseAudioTrack on a route that was eligible at SELECTING time.
        //
        // isFloat derivation: DSD→PCM is always float-domain. Non-integer-eligible decoders
        // (MediaCodec, float FFmpeg) produce float. Integer-eligible decoders produce integer.
        val decodedIsFloat = sourceResult.isDsdSource || !sourceResult.isIntegerEligibleDecoder
        // bitDepth=0 is the SinkSelector.SourceFormat float-sentinel (see passthroughEligible
        // gate: format.bitDepth > 0). For integer sources, use the real decoded bit depth.
        val decodedBitDepth = if (decodedIsFloat) 0 else sourceResult.sourceBitDepth
        val decodedSelectorFormat = SourceFormat(
            sampleRateHz = sourceResult.sourceSampleRateHz,
            bitDepth     = decodedBitDepth,
            isFloat      = decodedIsFloat,
            channelCount = sourceResult.sourceChannelCount,
        )
        // Re-use the same non-format inputs (route, RG) the initial decide used.
        val redecidedDecision = SinkSelector.decide(
            policy           = FidelityPolicy.PENITENT,
            route            = routeSelection,
            format           = decodedSelectorFormat,
            dspActive        = dspActive,
            rgActive         = selectingRg.active,
            gainOffsetLinear = selectingRg.linear,
        )
        // Invariant: route eligibility is format-independent — a re-decide on an eligible route
        // cannot return UseAudioTrack. If it somehow does, the engine state is inconsistent;
        // treat as internal error and abort rather than silently mishandling.
        if (redecidedDecision is SinkDecision.UseAudioTrack) {
            Log.e(TAG, "createForPenitent: invariant violation — re-decide on eligible route " +
                "$routeSelection returned UseAudioTrack after buildAudioSource; aborting")
            try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(
                    AAudioRefusalReason.INTERNAL, RefusalPhase.OPEN_TIME
                )
            )
        }
        // Overwrite tryAAudio with the re-decided result. Everything downstream
        // (HereticalAAudioSink construction, reconnect fields, and the COMMIT output chain
        // born at realizedRateHz) uses this real-format decision. No penitentFormat is rebuilt
        // here — the output chain is born at COMMIT via buildOutputChain(realizedRateHz), not
        // from a penitentFormat constructed at this site.
        val tryAAudio = redecidedDecision as SinkDecision.TryAAudio

        Log.i(TAG, "createForPenitent: re-decide — decoded format: " +
            "rate=${sourceResult.sourceSampleRateHz}Hz bitDepth=$decodedBitDepth " +
            "isFloat=$decodedIsFloat; petition will request " +
            "rate=${tryAAudio.request.sampleRateHz}Hz encoding=${tryAAudio.request.encoding} " +
            "passthrough=${tryAAudio.passthrough}")

        // Apply the deferred seek now that the true output rate is known.
        // buildAudioSource was called with deferOutputChain=true and seekFramePosition was
        // NOT applied inside (the seek was deferred, logged there). Now that tryAAudio holds
        // the re-decided request (true source rate == output rate for a native petition),
        // apply outputToSource with coherent rates. For a native petition output==source so
        // the conversion is identity — seekFramePosition (in the previous session's rate domain)
        // maps cleanly because a seek-via-restart is always on the SAME track, decoded from the SAME
        // file at the SAME source rate as the session being replaced (the rate is the decoder's, not the
        // output's; a rebuilt session re-decodes the file). The stage's reset relies on
        // this too: the frame its follower phase is aligned to is the requested frame, in the
        // decoder's own frames, which are the stage's frames (the stage runs at the source rate), so the
        // identity conversion here is a premise of the stage's reset, not only of the seek.
        //
        // Arithmetic check:
        //   44.1k seek to 3:00 → seekFramePosition = 3*60*44100 = 7938000
        //   outputToSource(7938000, sourceRateHz=44100, outputRateHz=44100) = 7938000 ✓ (3:00 exact)
        //   96k seek to 1:00 → seekFramePosition = 1*60*96000 = 5760000
        //   outputToSource(5760000, sourceRateHz=96000, outputRateHz=96000) = 5760000 ✓ (1:00 exact)
        //   (With the wrong output rate: outputToSource(5760000, 96000, 48000) = 11520000 → 2:00 overshoot)
        //
        // The stage built with its reset deferred is reset HERE, after the seek is applied and before the sink starts, at the REQUESTED source frame
        // (as on the USB lane). The conversion above is an identity (the source rate is the request's), so the frame is in the stage's own frames.
        var penitentSeekFrame = 0L
        if (seekFramePosition > 0L) {
            val seekBase = sourceResult.seekableBase
            if (seekBase != null) {
                val srcSeek = HereticalSeekMath.outputToSource(
                    outputFrames = seekFramePosition,
                    sourceRateHz = tryAAudio.request.sampleRateHz,
                    outputRateHz = tryAAudio.request.sampleRateHz,
                )
                // DSD seekTo can throw; handle same as the non-deferred path.
                try {
                    seekBase.seekTo(srcSeek)
                    penitentSeekFrame = srcSeek
                    Log.d(TAG, "createForPenitent: deferred seek-via-restart applied — " +
                        "seekFramePosition=$seekFramePosition srcSeek=$srcSeek " +
                        "(rate=${tryAAudio.request.sampleRateHz}Hz)")
                } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstDecodeFailure) {
                    Log.e(TAG, "createForPenitent: deferred DSD seek failed (DST)", e)
                    try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
                    return PenitentDecision.SourceBuildFailed(RejectionReason.NO_AUDIO_SOURCE)
                } catch (e: com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException) {
                    Log.e(TAG, "createForPenitent: deferred DSD seek failed (WVDSD)", e)
                    try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
                    return PenitentDecision.SourceBuildFailed(RejectionReason.NO_AUDIO_SOURCE)
                }
            } else {
                Log.w(TAG, "createForPenitent: seekFramePosition=$seekFramePosition > 0 but " +
                    "seekableBase is null — seek not applied (source may not be seekable)")
            }
        }
        // The deferred stage's reset, after the applied seek and before the sink starts. Position 0 is from rest at frame 0 (arch.DSP.1(d)(iii)); above
        // 0 it is at the requested frame, `fromRest = false`.
        run {
            val stage = sourceResult.resamplerInnerChain?.temperedStage
            val level = sourceResult.temperedLevel
            if (stage != null && level != null) {
                stage.reset(level.resolution, fromRest = penitentSeekFrame == 0L, trackFrame = penitentSeekFrame)
            }
        }

        // ── AAUDIO_TENTATIVE_OPEN ────────────────────────────────────────────────────────
        // requestedSampleRateHz and requestedFormat now come from the RE-DECIDED
        // tryAAudio.request — they carry the true decoded source rate and format, not the
        // placeholder 48k/I16. The petition will genuinely probe the device for the source's
        // native rate and depth. (Output chain is built at COMMIT by buildOutputChain with
        // realizedRateHz; deferred seek was applied above using the re-decided output rate.)
        val aaudioSink = HereticalAAudioSink(
            requestedSampleRateHz = tryAAudio.request.sampleRateHz,
            requestedFormat       = tryAAudio.request.encoding,
            channelCount          = 2,
            deviceId              = deviceId,
            // Same value and filter as the AudioTrack site.
            originDepthBits       = sourceResult.sourceTruthBitDepth?.takeIf { it in 2..32 } ?: 0,
        )

        val openResult = aaudioSink.open()
        if (openResult.isFailure) {
            val err = openResult.exceptionOrNull()?.message ?: "open() failed"
            // Consume the structured reason open() recorded at its failure exit — the authoritative
            // truth (rate-mismatch→RATE_NOT_HONORED, unsupported-format→INVALID_FORMAT, hard native
            // fail→Other(realCode)/INTERNAL). Do NOT re-infer from lastErrorCode(): the handle is
            // already zeroed by open(), so it reads 0 and would collapse EVERY refusal to INTERNAL —
            // the exact Galaxy-S24-Ultra "internal error at open" lie.
            // Phase is OPEN_TIME: these are genuine open-time refusals (no stream established).
            val openReason = aaudioSink.consumeRefusalReason()
            // On the RATE_NOT_HONORED decline open() captured the realized
            // rate before close; thread it so the heretical AudioTrack fallback resamples to the rate
            // the petition discovered, not the blind 48 kHz codec fallback. 0 = sentinel (no rate
            // discovered: hard fail / unsupported format) → maps to null → CODEC_FALLBACK downstream.
            val discoveredRate = aaudioSink.consumeDiscoveredRealizedRate().takeIf { it > 0 }
            Log.w(TAG, "createForPenitent: ABORT at AAUDIO_TENTATIVE_OPEN — $err reason=$openReason " +
                "discoveredRate=$discoveredRate; falling through to AudioTrack")
            aaudioSink.close()
            // Deferred construction: audioSource is null (output chain not yet built).
            // Only resamplerInnerChain (= chainSource, the decode+DSP chain) exists at this point.
            // Close it to release the native decoder handle; the two-close pattern collapses to one.
            try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(openReason, RefusalPhase.OPEN_TIME),
                discoveredRealizedRateHz = discoveredRate,
            )
        }

        val realizedFormat = openResult.getOrThrow()
        // open() now accepts BOTH native tiers (EXCLUSIVE and SHARED) once the
        // realized rate matches the source rate (the Kotlin rate-equality gate); a rate mismatch is
        // converted to Result.failure above (RATE_NOT_HONORED). So getOrThrow() yields a rate-honored
        // realization on EITHER tier — realizedFormat.sharingMode tells which, and selects the posture
        // (EXCLUSIVE → PenitentGranted, SHARED → PenitentNative) at COMMIT below.
        val isExclusiveTier =
            realizedFormat.sharingMode == HereticalAAudioSink.AAUDIO_SHARING_MODE_EXCLUSIVE

        Log.i(TAG, "createForPenitent: native petition accepted — " +
            "tier=${if (isExclusiveTier) "EXCLUSIVE" else "SHARED"} " +
            "realizedRate=${realizedFormat.sampleRateHz} " +
            "sharingMode=${realizedFormat.sharingMode} " +
            "bytesPerFrame=${realizedFormat.bytesPerFrame}")

        // ── AAUDIO_TENTATIVE_STARTED ─────────────────────────────────────────────────────
        val startResult = aaudioSink.start()
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()?.message ?: "start() failed"
            Log.w(TAG, "createForPenitent: ABORT at AAUDIO_TENTATIVE_STARTED — $err; " +
                "falling through to AudioTrack")
            aaudioSink.close()
            // Deferred construction: audioSource is null (output chain not yet built).
            // Only resamplerInnerChain (= chainSource) exists here. Close it to release the handle.
            try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
            // Phase = COMMITTING, not OPEN_TIME: the native-petition rate-honored stream (EXCLUSIVE or
            // SHARED tier) was already established at open() (confirmed above); what failed was bringing
            // the stream into playback. OPEN_TIME would lie ("stream never established"). Reason stays
            // INTERNAL — start() exposes no finer cause.
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(AAudioRefusalReason.INTERNAL, RefusalPhase.COMMITTING)
            )
        }

        // ── COMMIT ───────────────────────────────────────────────────────────────────────
        // The native-petition rate-honored stream (EXCLUSIVE or SHARED tier) was established AND
        // STARTED confirmed.
        // INVARIANT 1: buildOutputChain called ONLY after the stream is established + STARTED confirmed — never speculative.
        //   (Resampler born at realizedRateHz; offerTargetRate
        //   is NOT called at first COMMIT. offerTargetRate is retained only as an input-rate lever
        //   for legitimate input-rate changes, not called here.)
        // INVARIANT 2: held under sessionStateMutex — the reconnect worker acquires
        //   the same mutex before installing a new sink, so no race occurs.
        val realizedRateHz = realizedFormat.sampleRateHz
        val realizedBpf    = realizedFormat.bytesPerFrame
        // Read framesPerBurst via the public accessor on the open+started sink.
        // [HereticalAAudioSink.getFramesPerBurst] delegates to nativeGetFramesPerBurst(nativeHandle).
        // Defensive floor: 256 frames (~5 ms at 48 kHz) in case the native getter returns 0.
        val framesPerBurst = aaudioSink.getFramesPerBurst().takeIf { it > 0 } ?: 256

        // Determine narrowing plan from the selector's decision.
        // At COMMIT we confirm the narrowing plan matches the realized format (integer vs float).
        val effectiveNarrowingPlan: NarrowingPlan? = if (tryAAudio.readFloat && !tryAAudio.writeFloat) {
            // Third arm — packing float → integer at sink.
            tryAAudio.narrowingPlan ?: NarrowingPlan(HereticalPcmSpec.S16_LE, com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode.TPDF)
        } else null

        // Build the float output chain at COMMIT.
        // The output chain (resampler → gain → pcm-quantizer) was intentionally NOT built by
        // buildAudioSource (deferOutputChain=true). Build it NOW with outputRateHz=realizedRateHz
        // so the resampler is born at the correct rate — no mutation needed, no stale target.
        //
        // The chain is built unconditionally here (before passthrough confirmation) because:
        //  1. We need resamplerFilterMode for diagSnapshot (built below).
        //  2. Case C (passthrough disconfirmed) REQUIRES the float chain.
        //  3. On confirmed passthrough (Case A, integer open SUCCESS) the chain is closed
        //     by closeFloat() inside resolvePassthroughSource → no resource leak.
        //
        // Gain seed uses computeRg(sourceResult.floats) — from the track's
        // own decoded tags, not engine-state. @Volatile cache written here (COMMIT, before install).
        // outputEncoding: always FLOAT on the AAudio path (the float pipeline produces float32).
        val commitOutputEncoding = OutputEncoding.fromAudioFormatEncoding(AudioFormat.ENCODING_PCM_FLOAT)
        // Write @Volatile cache at PENITENT COMMIT (happens-before install).
        // The deferred early build holds no credit (its result carries none), and Penitent forces REPLAYGAIN at the service.
        rgStamp = HereticalRgStamp(
            trackGainDb = sourceResult.rgTrackGainDb,
            trackPeak   = sourceResult.rgTrackPeak,
            albumGainDb = sourceResult.rgAlbumGainDb,
            albumPeak   = sourceResult.rgAlbumPeak,
            isOpus      = sourceResult.isOpusSource,
            creditDb    = 0f,
        )
        val commitRg = computeRg(
            sourceResult.rgTrackGainDb, sourceResult.rgTrackPeak,
            sourceResult.rgAlbumGainDb, sourceResult.rgAlbumPeak,
            sourceResult.isOpusSource,
            0f,
            null,
        )
        val commitGainSeed = GainState(rgLinear = commitRg.linear)
        // The realized HAL rate is only known here, after the sink started, so a
        // conversion the resampler refuses (memory ceiling, or no native handle) surfaces here: the started sink and
        // the decode chain are released and the track is rejected typed, never played as silence.
        val commitChain: OutputChainResult = try {
            buildOutputChain(
                chainSource        = sourceResult.resamplerInnerChain!!,  // non-null: deferred build always populates this
                sourceSampleRateHz = sourceResult.sourceSampleRateHz,
                realizedRateHz     = realizedRateHz,
                filterMode         = getResamplerFilterMode(),
                gainSeed           = commitGainSeed,
                outputEncoding     = commitOutputEncoding,
                clipLedger         = clipLedger,
            )
        } catch (e: com.voxmachinaaudio.player.heretical.transform.ResamplerBuildRefusedException) {
            Log.w(TAG, "createForPenitent: ABORT at COMMIT — resampler build refused — ${e.message}")
            aaudioSink.close()
            try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
            return PenitentDecision.SourceBuildFailed(resamplerRejectionReason(e.reason))
        }
        // Wrap the output chain in an AudioSourceResult-compatible view so the rest of the
        // COMMIT code can reference commitChain.gainStage / commitChain.ironFurnace etc.
        // The resamplerInnerChain is unchanged (still sourceResult.resamplerInnerChain).
        Log.d(TAG, "createForPenitent: COMMIT — output chain built: " +
            "sourceRate=${sourceResult.sourceSampleRateHz} realizedRate=$realizedRateHz " +
            "reportedFilterMode=${commitChain.reportedFilterMode}")

        // Populate diagnostics snapshot with AAudio fields.
        // NOTE: floatSource / byteSource are determined AFTER the passthrough-confirm gate below
        // (effectiveFloatSource / effectiveByteSource). The session receives the correct sources
        // directly at construction time — no post-construction swap required.
        val dsp = sourceResult.dspState
        val isFloatOutput = (realizedFormat.encoding == AudioFormat.ENCODING_PCM_FLOAT)
        // Witnessed output depth from the realized encoding constant —
        // not the bytesPerFrame/2 geometry heuristic. aaudioFormat (= realizedFormat.encoding)
        // is captured at HSF:1529 as the AudioFormat ENCODING_* constant (translated from AAudio
        // format by HereticalAAudioSink at COMMIT). Total map — no silent else→16 literal.
        // The ENCODING_PCM_32BIT arm is needed here: without it a realized 32-bit-int EXCLUSIVE stream falls to `else -> 16` and the card shows "16-bit".
        // It sits at the derivation point so bitsPerSample / outputBitDepth (and every consumer, incl. the bare pre-34 Rate row) agree.
        // The gated Stream/Endpoint Rate rows render via the shared encodingDisplayLabel() helper, which carries the same 32-bit truth.
        val outputBitDepth = when (realizedFormat.encoding) {
            AudioFormat.ENCODING_PCM_FLOAT        -> 32
            AudioFormat.ENCODING_PCM_32BIT        -> 32
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_16BIT        -> 16
            else                                   -> 16  // inert for any future ENCODING_* addition
        }
        val diagSnapshot = HereticalDiagnosticsSnapshot(
            codec = null,  // PENITENT path — no BT codec; AAudio route has no BtCodec concept.
            // Initial posture = Selecting (the session's _stablePostureFlow initial), NOT the
            // data-class default Resigned (a HERETICAL-only posture). This is a PENITENT AAudio
            // session snapshot; defaulting to Resigned would briefly mislabel the card as the
            // AudioTrack/HERETICAL path in the window before emitPosture(PenitentGranted) lands.
            posture = HereticalPosture.Selecting,
            sampleRateHz = realizedRateHz,
            bitsPerSample = outputBitDepth,
            // Oracle-gated truth — never reads un-gated sourceBitDepth.
            sourceBitsPerSample = sourceResult.sourceTruthBitDepth,
            sourceBitrateKbps   = sourceResult.sourceBitrateKbps,
            sourceSampleEncoding = sourceResult.sourceSampleEncoding,
            isCodecWitnessed = false,
            // Use blank ("") when productName is null so the card's ifBlank { "System default" }
            // guard fires uniformly — "System default" is the sentinel winner across both card branches.
            deviceProductName = preferredDevice?.productName?.toString() ?: "",
            profile = null,
            sourceSampleRateHz = sourceResult.sourceSampleRateHz,
            outputBitDepth = outputBitDepth,
            outputEncodingIsFloat = isFloatOutput,
            // RG-only gain snapshot — from track tags.
            replayGainLinear = commitRg.linear,
            replayGainActive = commitRg.active,
            replayGainMode   = commitRg.modeLabel,
            normalizationSource = commitRg.source,
            // The stage's truth (Penitent returns no level, so its returned level is 0).
            temperedActive = dsp.temperedActive,
            temperedLiftDb = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.liftDb,
            temperedNetLevelDb = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.netLevelDb,
            temperedReturnedDb = 0f,
            temperedReachesTarget = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.reachesTarget ?: true,
            temperedUpperLiftDb = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.upperLiftDb,
            temperedSynthesisCornerHz = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.resolution
                ?.let { benedictionSynthesisCornerHz(it.sigma, it.synthesisCornerHz) },
            temperedShaping = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.resolution
                ?.let { benedictionShaping(it.shapingGain) } ?: false,
            temperedDryReason = temperedDryReasonOf(temperedNotch, requestSongId, temperedSnapshot, dsp),
            temperedBuiltNotch = temperedNotch,
            dspConstructionWarnings = sourceResult.dspWarnings,
            // resamplerFilterMode recomputed at COMMIT from the realized rate (not the early-
            // build request rate). commitChain.reportedFilterMode is non-null only when
            // sourceSampleRateHz != realizedRateHz (Pipeline Card hides RESAMPLE row otherwise).
            resamplerFilterMode = commitChain.reportedFilterMode,
            eqActive = dsp.eqActive,
            eqBandCount = dsp.eqBandCount,
            eqPreampDb = dsp.eqPreampDb,
            crossfeedActive = dsp.crossfeedActive,
            crossfeedPreset = dsp.crossfeedPreset,
            auditoryCompActive = dsp.auditoryCompActive,
            auditoryCompReferenceLevelDb = dsp.auditoryCompReferenceLevelDb,
            convolverActive = dsp.convolverActive,
            convolverIrName = dsp.convolverIrName,
            convolverIrTaps = dsp.convolverIrTaps,
            convolverIrRateHz = dsp.convolverIrRateHz,
            convolverIrFileFrames = dsp.convolverIrFileFrames,
            convolverIrFileRateHz = dsp.convolverIrFileRateHz,
            // The heretical path applies NO default headroom, so
            // dsp.headroomActive is always false.
            headroomActive = dsp.headroomActive,
            sourceFormatLabel = sourceResult.sourceFormatLabel,
            isDsdSource = sourceResult.isDsdSource,
            dsdRateLabel = sourceResult.dsdRateLabel,
            dsdFrequencyHz = sourceResult.dsdFrequencyHz,
            decoderLabel = sourceResult.decoderLabel,
            sourceChannelCount = sourceResult.sourceChannelCount,
            channelConformLabel = sourceResult.channelConformLabel,
            channelOrderWitnessed = sourceResult.channelOrderWitnessed,
            // AAudio-specific fields.
            aaudioSharingMode = realizedFormat.sharingMode,
            aaudioSampleRate  = realizedRateHz,
            aaudioFormat      = realizedFormat.encoding,
            framesPerBurst    = framesPerBurst,
            // Witness fields for the GRANTED card.
            // performanceMode = asserted-register; frameworkConversion = witnessed-negative (API 34+).
            aaudioPerformanceMode    = realizedFormat.performanceMode,
            aaudioFrameworkConversion = realizedFormat.frameworkConversion,
            // The hardware-endpoint rate/format (API 34+;
            // 0 = unknown / pre-34). The raw aaudio_format_t is translated ONCE here via the shared
            // top-level [aaudioFormatToEncoding]; an unrecognized/unsupported endpoint format → null →
            // stored 0 (the Endpoint row fail-closes on absent format). Frozen at COMMIT.
            aaudioHardwareSampleRate = realizedFormat.hardwareSampleRateHz,
            aaudioHardwareFormat     = aaudioFormatToEncoding(realizedFormat.hardwareFormat) ?: 0,
        )

        // ── COMMIT-time passthrough confirm ─────────────────────────────────────────────
        // (Precedes session construction — the session receives effectiveFloatSource /
        // effectiveByteSource directly; no post-construction source swap is needed.)
        // tryAAudio.passthrough is TENTATIVE (set by SinkSelector at SELECTING time, before the
        // HAL was opened). At COMMIT both the realized HAL parameters AND the decoded source
        // identity are known, so the AUTHORITATIVE confirm runs here.
        //
        // The gate itself is the pure seam [confirmPenitentPassthrough] (in ResolvePassthroughSource.kt)
        // — see its KDoc for the full condition list. It is exercised directly by the COMMIT-matrix
        // tests (no re-modelled predicate). Two points load-bearing enough to restate:
        //   • The codec condition is `isIntegerEligibleDecoder`(libFLAC
        //     OR an FFmpeg integer-eligible codec settled by FfmpegNativeBridge.isIntegerEligible at
        //     open), NOT a `decoderLabel == "libFLAC"` string match.
        //   • sourceBpf is derived from the decoder's REAL stride (sourceResult.sourceBytesPerSample,
        //     NOT bitDepth/8 — a 20-bit FLAC packs 3 bytes though 20/8=2); realizedIsIntegerFormat is
        //     decided via the shared PENITENT_INTEGER_ENCODINGS set (I16/I24_PACKED/I32).
        //
        // decodedSourceRateHz / decodedSourceChannelCount are the REAL decoded values from
        // sourceResult (post-buildAudioSource), not the SELECTING-time SourceFormat estimate.
        // A wrong confirm = silent fidelity lie. STRICT equality only.
        val decodedSourceRateHz = sourceResult.sourceSampleRateHz
        val decodedSourceChannelCount = sourceResult.sourceChannelCount
        val isLibFlac = sourceResult.decoderLabel == "libFLAC"  // used only in the disconfirm log below
        val confirm = confirmPenitentPassthrough(
            PassthroughConfirmInputs(
                selectorPassthrough      = tryAAudio.passthrough,
                decoderLabel             = sourceResult.decoderLabel,
                isIntegerEligibleDecoder = sourceResult.isIntegerEligibleDecoder,
                decodedChannelCount      = decodedSourceChannelCount,
                decodedSampleRateHz      = decodedSourceRateHz,
                sourceBytesPerSample     = sourceResult.sourceBytesPerSample,
                realizedSampleRateHz     = realizedRateHz,
                realizedEncoding         = realizedFormat.encoding,
                realizedBytesPerFrame    = realizedBpf,
                // commitRg is the track's own decoded RG (computed at
                // ~:1665 from sourceResult floats, before this call). If RG is active, the float
                // gain stage must handle the session — integer passthrough would silently drop it.
                rgActive                 = commitRg.active,
            )
        )
        val sourceBpf = confirm.sourceBpf
        val realizedIsIntegerFormat = confirm.realizedIsIntegerFormat
        val passthroughConfirmed = confirm.confirmed

        if (passthroughConfirmed) {
            Log.i(TAG, "createForPenitent: COMMIT — passthrough CONFIRMED " +
                "decoderLabel=${sourceResult.decoderLabel} " +
                "decodedRate=$decodedSourceRateHz realizedRate=$realizedRateHz " +
                "sourceBpf=$sourceBpf realizedBpf=$realizedBpf " +
                "realizedIsInteger=$realizedIsIntegerFormat")
        } else if (tryAAudio.passthrough) {
            Log.i(TAG, "createForPenitent: COMMIT — passthrough DISCONFIRMED " +
                "(tentative=true but strict equality failed: " +
                "decoderLabel=${sourceResult.decoderLabel} isLibFlac=$isLibFlac " +
                "decodedSourceChannels=$decodedSourceChannelCount " +
                "realizedRate=$realizedRateHz vs decodedRate=$decodedSourceRateHz, " +
                "realizedIsInteger=$realizedIsIntegerFormat, " +
                "realizedBpf=$realizedBpf vs sourceBpf=$sourceBpf, " +
                // Log rgActive so the disconfirm reason is visible.
                "rgActive=${commitRg.active} [RG-active track must use float path]) — " +
                "falling back to float path with honest modifier")
        }

        // Build the integer source ONLY on confirmed passthrough — avoid two-decoder-on-one-FD.
        // The float output chain is commitChain (built at COMMIT above). commitChain.pcmSource
        // is the top-level closeable source on the float arm; it is kept alive if the integer open
        // fails (the open-then-swap contract: integer-open failure leaves the float source alive).
        //
        // OPEN-THEN-SWAP (use-after-close prevention):
        //   Step 1: Open the integer source on a FRESH FD (before touching the float source).
        //   Step 2: On SUCCESS → close the float source, install the integer source.
        //   Step 3: On FAILURE (integer open throws) → keep the float source ALIVE and unchanged;
        //           disconfirm to the float path with an honest transformation modifier.
        //           The float source is NOT closed and NOT in a dead state — it is safe to use.
        //
        // The brief window where BOTH sources hold an open FD on the same URI is acceptable:
        // they are different FDs obtained from separate openFileDescriptor() calls. This is
        // momentary (only on the confirmed-passthrough happy path) and far safer than a
        // close-then-fail pattern where integer open failure left the float source dead.
        //
        // The integer source is constructed HERE (before the session is wired below), so the
        // session constructor receives the correct byteSource directly — no post-construction swap.
        //
        // The swap decision logic is extracted into [resolvePassthroughSource] for JVM-testability.
        // URI-null-check is performed HERE: a null URI produces
        // confirmedByteSource=null without calling resolvePassthroughSource, which is equivalent
        // to passthroughConfirmed=false on that guard.
        val confirmedByteSource: HereticalAudioSource? = if (passthroughConfirmed) {
            val intUriString = request.uri
            if (intUriString == null) {
                Log.w(TAG, "createForPenitent: COMMIT — the request URI is null on " +
                    "passthrough-confirm path; disconfirming (float source kept alive)")
                null
            } else {
                val intUri = android.net.Uri.parse(intUriString)
                // Delegate the open-then-swap decision to the testable seam.
                // openInteger: open fresh FD, apply seek if needed, wrap in HereticalIntegerByteSource.
                // closeFloat: close both the float source and the resampler inner chain (the
                //   two-close sequence; try/catch at each close site).
                // floatSource argument is commitChain.pcmSource (the top of the COMMIT-built
                // float chain). resolvePassthroughSource only needs it for the non-owning reference
                // to know "the float source"; the actual close is performed by the closeFloat lambda.
                val swapResult = resolvePassthroughSource(
                    passthroughConfirmed = true,  // already guarded above
                    floatSource          = commitChain.pcmSource,  // COMMIT-built top-level source
                    openInteger          = {
                        // Dispatch integer source by decoder kind — EXPLICIT branches only.
                        // libFLAC → FlacIntegerPcmSource (integer JNI via libFLAC native bridge).
                        // FFmpeg  → FfmpegIntegerPcmSource (integer JNI via FFmpeg native bridge).
                        // The COMMIT gate already confirmed isIntegerEligibleDecoder=true, so only a
                        // decoder that BOTH sets that flag AND has an integer source class is reachable.
                        // A future integer-eligible decoder added without an integer source class must
                        // SURFACE here (fail-fast), not silently fall through to the FFmpeg source for a
                        // non-FFmpeg URI — hence the explicit `else -> error(...)` rather than a default arm.
                        val intSrc: com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource =
                            when (sourceResult.decoderLabel) {
                                "libFLAC" -> {
                                    val s = com.voxmachinaaudio.player.heretical.decode.FlacIntegerPcmSource(
                                        context = appContext,
                                        uri     = intUri,
                                    )
                                    s.open()
                                    s
                                }
                                "FFmpeg" -> {
                                    val s = com.voxmachinaaudio.player.heretical.decode.FfmpegIntegerPcmSource(
                                        context = appContext,
                                        uri     = intUri,
                                    )
                                    s.open()
                                    s
                                }
                                else -> error(
                                    "createForPenitent: integer-eligible decoder '${sourceResult.decoderLabel}' " +
                                        "has no integer source class — refusing to guess (fail-fast guard). " +
                                        "This throw is caught by resolvePassthroughSource → float arm."
                                )
                            }
                        // Cross-decoder geometry witness.
                        // The COMMIT gate confirmed rate/channels/bpf against the FLOAT chain.
                        // Now assert the INTEGER source (separate decoder, separate FD) reports the
                        // same geometry — if the two decoders disagree, trusting the swap would silently
                        // deliver the wrong byte geometry to the pacing loop.
                        //
                        // Mismatch disconfirms to the float arm rather than corrupting the ring.
                        // The integer source is closed by resolvePassthroughSource on throw.
                        val intRate = intSrc.sampleRateHz
                        val intChannels = intSrc.channelCount
                        val intBytesPerSample = intSrc.bytesPerSample
                        if (intRate != decodedSourceRateHz ||
                            intChannels != decodedSourceChannelCount ||
                            intBytesPerSample != sourceResult.sourceBytesPerSample) {
                            Log.w(TAG, "createForPenitent: COMMIT — cross-decoder geometry MISMATCH: " +
                                "integer decoder reports rate=$intRate ch=$intChannels bps=$intBytesPerSample " +
                                "but float chain reported rate=$decodedSourceRateHz ch=$decodedSourceChannelCount " +
                                "bps=${sourceResult.sourceBytesPerSample} — disconfirming passthrough (float arm)")
                            intSrc.close()
                            // Throw to signal resolvePassthroughSource to use the float arm.
                            throw IllegalStateException(
                                "Cross-decoder geometry mismatch: integer and float sources disagree on stream parameters"
                            )
                        }
                        Log.d(TAG, "createForPenitent: COMMIT — cross-decoder geometry OK: " +
                            "integer decoder ${sourceResult.decoderLabel} rate=$intRate ch=$intChannels " +
                            "bps=$intBytesPerSample matches float chain")
                        // Apply seek-via-restart on the integer source if seekFramePosition > 0.
                        // Rate-equality is a passthrough precondition so outputToSource is identity.
                        if (seekFramePosition > 0L) {
                            intSrc.seekTo(seekFramePosition)
                        }
                        HereticalIntegerByteSource(intSrc)
                    },
                    closeFloat = {
                        // Step 2: integer open SUCCEEDED — close float chain (one FD per decoder).
                        // The integer source is ready; the float source is no
                        // longer needed.
                        // The float chain is the COMMIT-built commitChain. Two-close sequence:
                        //   1. commitChain.pcmSource → closes gainStage → closes ironFurnace →
                        //      closes the native resampler (but NOT chainSource, non-owning wrapper).
                        //   2. sourceResult.resamplerInnerChain (= chainSource) → closes the
                        //      native decoder handle and the DSP chain above it.
                        try { commitChain.pcmSource.close() } catch (_: Throwable) {}
                        try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
                    },
                )
                if (swapResult.byteSource != null) {
                    Log.i(TAG, "createForPenitent: COMMIT — integer source opened successfully; " +
                        "float source closed (open-then-swap complete)")
                } else if (swapResult.useFloatArm) {
                    Log.w(TAG, "createForPenitent: COMMIT — integer source open FAILED; " +
                        "disconfirming passthrough, keeping float source alive.")
                }
                swapResult.byteSource
            }
        } else null

        // Effective passthrough: both selector-confirmed AND integer source opened successfully.
        val effectivePassthrough = passthroughConfirmed && confirmedByteSource != null

        // Compute the honest transformation modifier for the posture emission.
        // Confirmed passthrough → null (genuine 2-word badge).
        // Disconfirmed or non-passthrough → use selector's pre-computed modifier, OR recompute
        // an honest modifier if passthrough was tentative but the HAL diverged.
        val commitTransformation: Transformation? = if (effectivePassthrough) {
            null  // Genuine 2-word badge — no transformation (resample/repack/DSP; conform, when present, is disclosed on the card)
        } else if (tryAAudio.passthrough && !effectivePassthrough) {
            // Disconfirmed: SinkSelector expected null (tentative passthrough) but HAL diverged.
            // Compute the honest modifier based on realized divergence.
            //
            // Float-HAL disconfirm modifier:
            // When the HAL realized a FLOAT format (!realizedIsIntegerFormat), the engine path
            // is a widen-at-decode (integer source → float pipeline → float sink). The honest
            // modifier is WidenAtDecode(sourceBitDepth), NOT NarrowAtSink — NarrowAtSink is only
            // correct when the HAL is integer AND the source depth is wider than the HAL depth.
            // Using NarrowAtSink on a float HAL realization would be a lie (it described narrowing
            // that does not occur on the float path).
            val rateMatch = realizedRateHz == decodedSourceRateHz
            when {
                !realizedIsIntegerFormat -> {
                    // Float HAL: integer source is widened to float at decode.
                    // Use actual decoded bit depth (sourceResult.sourceBitDepth),
                    // not the SELECTING-time estimate (sourceFormat.bitDepth).
                    val widen = Transformation.Repack.WidenAtDecode(sourceResult.sourceBitDepth)
                    if (!rateMatch) {
                        Transformation.ResampleAndRepack(
                            Transformation.Resample(decodedSourceRateHz, realizedRateHz), widen
                        )
                    } else {
                        widen
                    }
                }
                !rateMatch ->
                    // Integer HAL, rate diverged (and possibly depth — rate dominates the label).
                    Transformation.Resample(decodedSourceRateHz, realizedRateHz)
                realizedBpf != sourceBpf -> {
                    // Derive NarrowAtSink from REAL decoded/realized depths.
                    // sourceBitDepth from sourceResult (actual header value); realizedBitsPerSample
                    // derived from realizedBpf / decodedSourceChannelCount.
                    val realizedBitsPerSample = (realizedBpf / decodedSourceChannelCount) * 8
                    // Integer HAL, rate matched, depth diverged → narrow at sink (TPDF dither).
                    Transformation.Repack.NarrowAtSink(
                        sourceBits = sourceResult.sourceBitDepth,
                        targetBits = realizedBitsPerSample,
                    )
                }
                else ->
                    // Integer HAL, rate + depth both matched on disconfirm — codec gate (not libFLAC)
                    // was the only failing condition. No transformation occurs in this edge case.
                    null
            }
        } else {
            tryAAudio.expectedTransformation  // Non-passthrough path: use selector's pre-computed value
        }

        // Wire sources and arm flags into the session.
        //
        // Three cases:
        //
        // A. Confirmed passthrough (effectivePassthrough=true):
        //    readFloat=false, writeFloat=false, byteSource=confirmedByteSource (Arm 0).
        //    floatSource=null (integer path — no float chain needed).
        //
        // B. Non-passthrough from SELECTING (tryAAudio.passthrough=false):
        //    Arm as selected by SinkSelector: readFloat/writeFloat from tryAAudio.
        //    floatSource=gainStage when readFloat=true; byteSource=audioSource when readFloat=false.
        //
        // C. Passthrough disconfirmed at COMMIT (tryAAudio.passthrough=true, effectivePassthrough=false):
        //    The original SinkSelector decision was Arm 0 (readFloat=false, writeFloat=false).
        //    The float source was built and is ALIVE (open-then-swap preserved it on integer-open
        //    failure; strict-equality failure also leaves the float source alive).
        //    We MUST NOT route Arm 0 with the float HereticalPcmSource as byteSource — that
        //    misuses the float source contract. Force the session into float mode (Arm 1):
        //    readFloat=true, writeFloat=true (if HAL is float) or readFloat=true, writeFloat=false
        //    with TPDF narrowing (if HAL is integer). The floatSource is commitChain.gainStage.
        //
        // Note: Case C forces a switch from Arm 0 to Arm 1/2 at COMMIT. This is safe because
        // the float source pipeline (resampler → gain stage) was already built by buildAudioSource.
        val isPassthroughDisconfirmedAtCommit = tryAAudio.passthrough && !effectivePassthrough

        val effectiveReadFloat: Boolean = if (effectivePassthrough) false else {
            if (isPassthroughDisconfirmedAtCommit) true  // Case C: force float arm
            else tryAAudio.readFloat
        }
        val effectiveWriteFloat: Boolean = if (effectivePassthrough) false else {
            if (isPassthroughDisconfirmedAtCommit) {
                // Float-arm write: use float when HAL is float, integer packing when HAL is integer.
                realizedIsIntegerFormat.not()
            } else tryAAudio.writeFloat
        }
        val effectiveNarrowingPlanFinal: NarrowingPlan? = if (effectivePassthrough) {
            null
        } else if (isPassthroughDisconfirmedAtCommit && realizedIsIntegerFormat) {
            // Case C, integer HAL: need TPDF narrowing from float to integer (Arm 2).
            // Derive spec from REALIZED encoding via the
            // single-source-of-truth helper [narrowingSpecFor].
            // This keeps Case B and Case C from drifting.
            // Selects S24_3LE for I24_PACKED, S32_LE for I32, S16_LE otherwise.
            NarrowingPlan(narrowingSpecFor(realizedFormat.encoding), com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode.TPDF)
        } else if (isPassthroughDisconfirmedAtCommit) {
            null  // Case C, float HAL: Arm 1, no narrowing
        } else if (effectiveReadFloat && !effectiveWriteFloat) {
            // Case B, Arm 2 (float read → packer → integer write): derive the narrowing spec
            // from the REALIZED format via [narrowingSpecFor].
            //
            // The SinkSelector's narrowingPlan carries S16_LE as a SELECTING HINT: it is
            // correct for the common (I16) case but NOT authoritative when the HAL realizes
            // I24_PACKED or I32 under AAUDIO_FORMAT_UNSPECIFIED. The packer's bpf must match
            // realizedBpf; using narrowingSpecFor ensures the packer spec is born correct at
            // COMMIT. The Arm-2 geometry witness below asserts concordance unconditionally.
            //
            // When realized==I16: narrowingSpecFor → S16_LE → same result as the old hint.
            // When realized==I24_PACKED or I32: corrects to S24_3LE / S32_LE (bpf = 6 / 8).
            val realizedSpec = if (realizedIsIntegerFormat) {
                narrowingSpecFor(realizedFormat.encoding)
            } else {
                // Float HAL realized on a SinkSelector-chosen Arm-2 path is structurally
                // impossible (Arm 2 is selected only when effectiveI16Supported; float HALs
                // are detected and routed to Arm 1/Case C). Route through narrowingSpecFor
                // so it is the SOLE spec derivation path for ALL Arm-2 cells — for a float
                // encoding it returns S16_LE (the safe conservative default), matching the
                // former selector-hint fallback result. The Arm-2 geometry witness below
                // guards this path unconditionally.
                narrowingSpecFor(realizedFormat.encoding)
            }
            NarrowingPlan(realizedSpec, com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode.TPDF)
        } else {
            effectiveNarrowingPlan  // Case B Arm 0 / Arm 1: use selector's plan (or null)
        }

        val effectiveFloatSource: PcmFloatSource? = when {
            effectivePassthrough -> null  // Case A: integer path, no float source
            // Case B Arm 1/2 and Case C use the COMMIT-built gain stage (realized rate).
            // sourceResult.gainStage is null on the deferred path; use commitChain.gainStage.
            effectiveReadFloat   -> commitChain.gainStage  // Case B Arm 1/2, or Case C
            else                 -> null  // Case B Arm 0: readFloat=false, no float source
        }
        val effectiveByteSource: HereticalAudioSource? = when {
            effectivePassthrough -> confirmedByteSource  // Case A: integer byte source
            effectiveReadFloat   -> null  // Case B Arm 1/2, Case C: float path, no byte source
            // Case B Arm 0 (readFloat=false): the pcmSource quantizer is the byte source.
            // sourceResult.audioSource is null on the deferred path; use commitChain.pcmSource.
            else                 -> commitChain.pcmSource  // Case B Arm 0: byte source
        }

        // Construct the session with the confirmed sources.
        val wakeLock = acquireSessionWakeLock(targetFrames, realizedRateHz)

        // Arm-2 byte-geometry witness.
        //
        // Arm 2 (readFloat=true, writeFloat=false) reads float frames, quantizes them via
        // HereticalPcmPacker using effectiveNarrowingPlanFinal, and writes:
        //     byteCount = packed.frameCount × bytesPerFrame   (bytesPerFrame = realizedBpf)
        // to the AAudio sink. If the packer's targetSpec.bytesPerFrame() != realizedBpf, the
        // write is a torn-frame overrun — same damage as unguarded Arm 0.
        //
        // effectiveNarrowingPlanFinal for Case B Arm 2 was re-derived from
        // narrowingSpecFor(realizedEncoding) above, so packerBpf == realizedBpf on any
        // well-behaved HAL. This witness fires only if a HAL firmware inconsistency causes the
        // ENCODING_* constant to disagree with the actual bpf — honest-deny rather than torn frames.
        //
        // Abort semantics: BEFORE session construction (sessionSource / resamplerInnerChain
        // never exists on abort). Two-close pattern mirrors Arm-0: outer float-source chain
        // (commitChain.pcmSource) + inner resampler chain (sourceResult.resamplerInnerChain).
        val armTwoPlanBpf = effectiveNarrowingPlanFinal?.targetSpec?.bytesPerFrame() ?: 0
        val armTwoGeometry = resolveArmTwoByteGeometry(
            isArmTwo          = effectiveReadFloat && !effectiveWriteFloat,
            packerBpf         = armTwoPlanBpf,
            realizedBpf       = realizedBpf,
            // Two-close: outer float-source chain (the pcmSource top of the COMMIT chain, which
            // wraps gainStage → ironFurnace) THEN the resampler inner chain (the decoder source).
            // commitChain.pcmSource owns the float chain; sourceResult.resamplerInnerChain owns
            // the decoder handle. Neither has been handed to a session yet on this abort path.
            closeFloatSource  = { commitChain.pcmSource.close() },
            closeInnerChain   = { sourceResult.resamplerInnerChain?.close() },
        )
        if (armTwoGeometry.shouldAbort) {
            Log.e(TAG, "createForPenitent: Arm-2 byte-geometry mismatch — " +
                "packerBpf=$armTwoPlanBpf (narrowingSpec.bytesPerFrame) != realizedBpf=$realizedBpf; " +
                "aborting to AudioTrack to avoid torn frames. " +
                "This indicates a HAL firmware inconsistency between ENCODING_* and actual bpf.")
            // Source chains already closed by the seam. Abort: tear down the AAudio sink and
            // wake lock, then fall through to AudioTrack. Same posture as Arm-0 abort above:
            // COMMITTING phase (native-petition rate-honored stream (EXCLUSIVE or SHARED tier) was
            // confirmed; this is a COMMIT geometry failure),
            // INTERNAL reason (HAL bpf/encoding inconsistency is a firmware oddity, not a user
            // refusal class).
            aaudioSink.close()
            try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(AAudioRefusalReason.INTERNAL, RefusalPhase.COMMITTING)
            )
        }

        // Arm-0 byte-geometry assertion.
        //
        // Arm 0 (readFloat=false, writeFloat=false) is the integer BYTE path — either the confirmed
        // passthrough source (Case A) or the non-passthrough integer source selected directly by
        // SinkSelector (Case B). The pacing loop sizes `byteBuf` as `framesToProcess × bytesPerFrame`
        // where `bytesPerFrame` comes from [realizedBpf] (the HAL's reported bytes-per-frame).
        //
        // armZeroExpectedBpf is derived from the ACTUAL decoded source parameters
        // (decodedSourceChannelCount × sourceResult.sourceBytesPerSample), not the hardcoded 2×2.
        // This handles 24-bit (3 bps → 6 bpf) and 32-bit (4 bps → 8 bpf) integer passthrough.
        // The confirmed-passthrough arm (Case A) proves realizedBpf == sourceBpf at the COMMIT
        // passthrough gate. The float arm (effectiveReadFloat=true) is excluded — it uses frame
        // counts, not bytesPerFrame.
        val armZeroExpectedBpf = decodedSourceChannelCount * sourceResult.sourceBytesPerSample
        val byteGeometry = resolveArmZeroByteGeometry(
            isArmZero          = !effectiveReadFloat && !effectiveWriteFloat,
            byteSourcePresent  = effectiveByteSource != null,
            realizedBpf        = realizedBpf,
            expectedBpf        = armZeroExpectedBpf,
            // Two-close: close the outer byte-source chain AND the resampler
            // inner chain — the established two-close pattern at the other abort sites. On Case B
            // Arm 0 effectiveByteSource IS commitChain.pcmSource (COMMIT-built top of the float
            // chain). Close it via the captured reference for clarity; resamplerInnerChain was NOT
            // touched on this path (no open-then-swap ran — that only happens on the confirmed-
            // passthrough branch), so it would leak without this second close.
            closeByteSource    = { effectiveByteSource?.close() },
            closeInnerChain    = { sourceResult.resamplerInnerChain?.close() },
        )
        if (byteGeometry.shouldAbort) {
            Log.e(TAG, "createForPenitent: byte-geometry mismatch on Arm 0 — " +
                "realizedBpf=$realizedBpf expected $armZeroExpectedBpf (channels × decoded bytes-per-sample); " +
                "aborting to AudioTrack to avoid torn frames. " +
                "This indicates the HAL realized an unexpected integer format depth.")
            // Source chains already closed by the seam (byteSource + resamplerInnerChain). Abort the
            // session entirely: this Arm-0 byte source cannot drive the realized HAL geometry, and
            // it was the only source built on this path — there is no live float fallback to recover
            // (Case B never built a float chain). Tear down the AAudio sink and wake lock, then fall
            // through to AudioTrack.
            aaudioSink.close()
            try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
            // Phase = COMMITTING, not OPEN_TIME: a native-petition
            // rate-honored stream (EXCLUSIVE or SHARED tier) + STARTED were both confirmed far above;
            // this abort is a COMMIT-time geometry failure. OPEN_TIME would
            // lie. Reason stays INTERNAL — a HAL realizing an unexpected integer depth is a genuine
            // internal/firmware oddity, not a user-actionable refusal class.
            return PenitentDecision.Aborted(
                HereticalPosture.PenitentDenied(AAudioRefusalReason.INTERNAL, RefusalPhase.COMMITTING)
            )
        }

        // Derive ditherActive from the final narrowing plan.
        // Non-null plan AND targetSpec != S32_LE → TPDF dither ran (§PK1: S32_LE is never
        // dithered, even though its NarrowingPlan carries TPDF). Plain non-null would over-assert.
        val ditherActive = effectiveNarrowingPlanFinal != null &&
            effectiveNarrowingPlanFinal.targetSpec != HereticalPcmSpec.S32_LE

        // Compute the "blocked by gain/RG alone" signal.
        //
        // True when the SOLE reason this session landed on the float arm is that commitRg.active==true
        // at COMMIT time — i.e. ALL other passthrough-eligibility conditions hold simultaneously:
        //   1. SinkSelector pre-qualified this session for passthrough (tryAAudio.passthrough)
        //   2. The decoder is integer-eligible (isIntegerEligibleDecoder)
        //   3. The source is stereo (decodedSourceChannelCount == 2)
        //   4. HAL realized the source rate (realizedRateHz == decodedSourceRateHz)
        //   5. HAL realized an integer format (confirm.realizedIsIntegerFormat)
        //   6. Byte-geometry matched (realizedBpf == confirm.sourceBpf)
        //   7. DSP is off (implied by tryAAudio.passthrough, stated explicitly for clarity)
        //   8. BUT: RG IS active (commitRg.active == true) — the one failing condition.
        //
        // When this flag is true and the listener subsequently disables RG, refreshGain() will
        // launch a restore-rebuild back to the integer-passthrough arm.
        //
        // False on confirmed-passthrough sessions (effectivePassthrough=true: already on Arm 0,
        // no restore needed), and false when the float arm is required for structural reasons
        // independent of RG (resampling, DSP, mono, codec ineligible, depth/format mismatch).
        //
        // Note on rate-domain consistency for the float→integer rebuild: when this flag is
        // true, conditions 4+5+6 together prove realizedRateHz == decodedSourceRateHz AND the
        // HAL is integer at the source bit-geometry. The restored integer session will target
        // the same sample rate as the float session. Therefore currentPlaybackHeadFrames()
        // (output-domain: seekBaseFrames + _framesWritten, both at the realized rate) is
        // output-domain-consistent across the arm transition — no rate conversion is needed for
        // the captured seek position. This is the same domain the DSP-rebuild path uses.
        // Call the extracted pure function.
        // Conditions mirror confirmPenitentPassthrough's structural sub-expression (conditions
        // 4–9 in ResolvePassthroughSource.kt:computePenitentPassthroughBlockedByGainOnly KDoc;
        // condition 3 / !dspActive is an extra conservative guard not in confirmPenitentPassthrough)
        // using the post-confirm derived values confirm.realizedIsIntegerFormat + confirm.sourceBpf.
        // Both functions must be kept in lockstep — see computePenitentPassthroughBlockedByGainOnly
        // KDoc for the cross-reference rationale.
        val passthroughBlockedByGainOnly = computePenitentPassthroughBlockedByGainOnly(
            effectivePassthrough     = effectivePassthrough,
            rgActive                 = commitRg.active,
            dspActive                = dspActive,
            selectorPassthrough      = tryAAudio.passthrough,
            isIntegerEligibleDecoder = sourceResult.isIntegerEligibleDecoder,
            decodedChannelCount      = decodedSourceChannelCount,
            realizedSampleRateHz     = realizedRateHz,
            decodedSampleRateHz      = decodedSourceRateHz,
            realizedIsIntegerFormat  = confirm.realizedIsIntegerFormat,
            realizedBpf              = realizedBpf,
            sourceBpf                = confirm.sourceBpf,
        )
        if (passthroughBlockedByGainOnly) {
            Log.d(TAG, "createForPenitent: COMMIT — passthroughBlockedByGainOnly=true " +
                "(all passthrough conditions met except rgActive=${commitRg.active}; " +
                "the restore-rebuild will fire when RG is disabled)")
        }

        val diagSnapshotFinal = diagSnapshot.copy(
            ditherActive = ditherActive,
            passthroughBlockedByGainOnly = passthroughBlockedByGainOnly,
        )

        val aaudioSession = HereticalAAudioStreamingSession(
            clipLedger         = clipLedger,
            sink               = aaudioSink,
            floatSource        = effectiveFloatSource,
            byteSource         = effectiveByteSource,
            targetFrames       = targetFrames,
            sampleRateHz       = realizedRateHz,
            framesPerBurst     = framesPerBurst,
            wakeLock           = wakeLock,
            diagnosticSnapshot = diagSnapshotFinal,
            probedDurationMs   = sourceResult.probedDurationMs,
            dispatchEvent      = dispatchEvent,
            seekBaseFrames     = seekFramePosition,
            readFloat          = effectiveReadFloat,
            writeFloat         = effectiveWriteFloat,
            narrowingPlan      = effectiveNarrowingPlanFinal,
            bytesPerFrame      = realizedBpf,
            // Use the COMMIT-built gain stage and resampler (realized rate).
            // sourceResult.gainStage / .resampler are null on the deferred path; commitChain holds them.
            // On confirmed passthrough (Case A) neither is needed — pass null.
            gainStage          = if (effectivePassthrough) null else commitChain.gainStage,
            resampler          = if (effectivePassthrough) null else commitChain.ironFurnace,
            // Pass the resampler's unowned inner chain so the session can close it
            // on teardown. HotSwappableResamplerSource.close() is a no-op on its inner by design;
            // without this the native decoder handle leaks on every non-abort Penitent session.
            //
            // Null on Case A (confirmed passthrough): closeFloat inside resolvePassthroughSource
            // already called sourceResult.resamplerInnerChain?.close() before session construction,
            // so passing it here would double-close. On Cases B and C the session owns teardown.
            sessionSource      = if (effectivePassthrough) null else sourceResult.resamplerInnerChain,
            // Reconnect-context params — threaded through so the lifecycle
            // manager's reconnect observer can invoke HereticalReconnectWorker.runReconnect
            // with the correct parameters without holding a factory reference.
            // reconnectRequestedFormat uses the RE-DECIDED tryAAudio.request.encoding
            // (the true source format encoding, not the placeholder I16). reconnectSourceFormat
            // uses decodedSelectorFormat — the SinkSelector.SourceFormat built from the
            // true decoded source (rate/depth/isFloat from sourceResult), so
            // SinkSelector.computeReconnectTransformation reads honest source-format fields
            // for the post-reconnect transformation badge.
            reconnectRoute           = routeSelection,
            reconnectRequestedFormat = tryAAudio.request.encoding,
            reconnectOriginDepthBits = sourceResult.sourceTruthBitDepth?.takeIf { it in 2..32 } ?: 0,
            reconnectDeviceId        = deviceId,
            reconnectSourceFormat    = decodedSelectorFormat,
            reconnectDspActive       = dspActive,
            resolvedDeviceKey        = resolvedDeviceKey, // covenant-witnessed canonical device key; null for non-USB routes
            // On confirmed passthrough the session plays the integer decoder, not the float one.
            decodeEndWitness         = if (effectivePassthrough) {
                effectiveByteSource as? com.voxmachinaaudio.player.common.DecodeEndWitness
            } else {
                sourceResult.decodeEndWitness
            },
        )

        // Hold sessionStateMutex across the COMMIT divergence-log + posture transition.
        // create() is suspend: a direct withLock, with no runBlocking bridge.
        // Cancel-safe: the AAudio stream is open and the session built, and nothing owns them yet; a cancel must not land in this lock.
        withContext(NonCancellable) { aaudioSession.sessionStateMutex.withLock {
            // The resampler was born at COMMIT with
            // outputRateHz = realizedRateHz (via buildOutputChain above). There is no output-rate
            // mutation needed — the Iron Furnace already targets the realized rate from construction.
            //
            // shouldRetargetResamplerAtCommit is the realized-vs-requested divergence probe: a diagnostic predicate for the COMMIT build
            // target decision. It is logged here for audit; it does not gate any mutation.
            val requestedRateHz = tryAAudio.request.sampleRateHz
            if (shouldRetargetResamplerAtCommit(realizedRateHz, requestedRateHz, effectivePassthrough)) {
                Log.i(TAG, "createForPenitent: COMMIT — Example F divergence: realized rate " +
                    "$realizedRateHz ≠ requested rate $requestedRateHz; output chain was built at " +
                    "realizedRate=$realizedRateHz (resampler born correct, no mutation needed)")
            }

            // Posture transition: emit the accepted tier's posture.
            // EXCLUSIVE tier → PenitentGranted (exclusive/MMAP witnessed at the API layer).
            // SHARED tier    → PenitentNative (native rate, mixer in path, firmware-carried — NOT a
            //                  bypass claim; see HereticalPosture.PenitentNative KDoc).
            // commitTransformation is null on confirmed passthrough (genuine 2-word badge);
            // non-null on float path (honest modifier).
            aaudioSink.emitPosture(
                if (isExclusiveTier) HereticalPosture.PenitentGranted(commitTransformation)
                else HereticalPosture.PenitentNative(commitTransformation)
            )
        } }

        Log.i(TAG, "createForPenitent: COMMIT → SuccessAAudio — " +
            "passthrough=$effectivePassthrough " +
            "arm=(readFloat=$effectiveReadFloat, writeFloat=$effectiveWriteFloat) " +
            "disconfirmedAtCommit=$isPassthroughDisconfirmedAtCommit " +
            "realizedRate=${realizedRateHz}Hz framesPerBurst=$framesPerBurst " +
            "narrowingPlan=$effectiveNarrowingPlanFinal transformation=$commitTransformation")

        return PenitentDecision.Committed(CreateResult.SuccessAAudio(aaudioSession))
    }

    /**
     * COMMIT-time output-chain builder for the deferred Penitent path.
     *
     * Called **at COMMIT** after `aaudioSink.open()` succeeds and the realized HAL rate is known.
     * Constructs the resampler → gain stage → pcm-quantizer wrappers above [chainSource],
     * using [realizedRateHz] as the resampler's `outputRateHz` — born correct at COMMIT.
     *
     * ## Why this is deferred
     *
     * [buildAudioSource] is shared with the AudioTrack path. On the AudioTrack path it builds
     * the full chain eagerly at the request rate (correct — AudioTrack honors the requested rate).
     * On the Penitent path the resampler must target the **realized** HAL rate, which is only
     * known after `aaudioSink.open()`. Deferring the wrapper build to COMMIT — when the realized
     * rate is in hand — produces a resampler born at the correct `outputRateHz`, with no mutation
     * needed and no stale target to self-revert to during a filter-mode hot-swap.
     *
     * ## Real-time budget
     *
     * This build runs after `start()` on the COMMIT path (the factory's suspend coroutine, not the
     * pacing thread). It allocates three pure Kotlin wrappers above [chainSource]; there is no JNI
     * open, no FD dup, and no blocking I/O. [HotSwappableResamplerSource] allocates the native
     * resampler lazily on the first [readInterleaved] call (inside `reconfigure` via `resamplerFactory`
     * → `NativeResamplingPcmSource`), so the COMMIT build itself is allocation-only. The first-write
     * budget absorbs it. The integer-open path already performs post-start FD opens (decoder open for
     * the confirmed-passthrough swap), so this is structurally within the established pattern.
     *
     * ## Hermeticity
     *
     * Zero `engine.*` / `audio.*` imports. All types are heretical copies.
     *
     * @param chainSource  the decode→channel-conform→DSP chain opened by [buildAudioSource].
     *   This is the `inner` of the [HotSwappableResamplerSource] (not owned by the resampler).
     * @param sourceSampleRateHz  the decoded source rate (resampler INPUT).
     * @param realizedRateHz  the HAL's realized sample rate (resampler OUTPUT — born correct).
     * @param filterMode  current filter mode from [getResamplerFilterMode].
     * @param gainSeed  initial [GainState] seeded from the live RG lambda at COMMIT time.
     * @param outputEncoding  [OutputEncoding] derived from [HereticalAudioFormat.encoding]
     *   for the [HereticalPcmSource] quantizer.
     */
    // SYNC-REF: parallel construction to the AudioTrack path in [buildAudioSource]'s
    // deferOutputChain=false branch (ironFurnace → gainStage → pcmSource wrapper stack).
    // Any change to the order or wiring of these three wrappers must be reflected there.
    //
    // Perf note: on MINIMUM_PHASE or APODIZING filter modes, the native resampler
    // (NativeResamplingPcmSource) allocates a 3× FFT-32768 filter kernel on first construction.
    // On a 96-frame-burst EXCLUSIVE device this occurs in the COMMIT window (after start(), before
    // the first pacing burst). The budget should be measured under those filter modes — if the
    // first-write deadline fires before the resampler lazy-allocates, consider pre-warming.
    private fun buildOutputChain(
        chainSource: HereticalDspChainSource,
        sourceSampleRateHz: Int,
        realizedRateHz: Int,
        filterMode: ResamplerFilterMode,
        gainSeed: GainState,
        outputEncoding: OutputEncoding,
        clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger,
    ): OutputChainResult {
        val ironFurnace = HotSwappableResamplerSource(
            inner        = chainSource,
            inputRateHz  = sourceSampleRateHz,
            outputRateHz = realizedRateHz,      // born at realized rate — no mutation needed
            filterMode   = filterMode,
        )
        ironFurnace.droppedInputSink = clipLedger::addResamplerDroppedInput
        if (onFilterModeApplied != null) {
            ironFurnace.onFilterModeApplied = onFilterModeApplied
        }
        if (onFilterModeRefused != null) {
            ironFurnace.onFilterModeRefused = { mode, reason ->
                onFilterModeRefused.invoke(mode, reason, ironFurnace.inputRateHz, realizedRateHz)
            }
        }
        if (onFilterModeRefused != null) {
            // A pair the preference cannot be built for plays under the fit mode: the divergence is published like the engine lane's.
            ironFurnace.onModeFallback = { preferred, _, sourceRateHz ->
                onFilterModeRefused.invoke(
                    preferred, com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason.MEMORY_CEILING,
                    sourceRateHz, ironFurnace.sampleRateHz,
                )
            }
            if (ironFurnace.filterMode != ironFurnace.preferredFilterMode) {
                ironFurnace.onModeFallback?.invoke(ironFurnace.preferredFilterMode, ironFurnace.filterMode, ironFurnace.inputRateHz)
            }
        }
        val gainStage = HereticalGainStage(
            upstream         = ironFurnace,
            initialGainState = gainSeed,
        )
        val pcmSource = HereticalPcmSource(
            upstream       = gainStage,
            framesPerChunk = CHUNK_FRAMES,
            outputEncoding = outputEncoding,
            clipLedger     = clipLedger,
        )
        // reportedFilterMode: non-null only when resampling actually occurs (card hides RESAMPLE row
        // when source rate == realized rate). Recomputed here from the REALIZED rate — not carried
        // from the early-build request rate.
        val reportedFilterMode = if (sourceSampleRateHz != realizedRateHz) filterMode else null
        return OutputChainResult(
            ironFurnace         = ironFurnace,
            gainStage           = gainStage,
            pcmSource           = pcmSource,
            reportedFilterMode  = reportedFilterMode,
        )
    }

    /**
     * Construct the audio source for the current track — PCM or DSD.
     *
     * Path 1 — PCM track: opens [MediaExtractorPcmSource] on the request's URI via the
     *   sovereign decode ladder (libFLAC / FFmpeg primary, MediaCodec fallback). This makes
     *   FLAC, MP3, AAC, WAV, OGG/Vorbis, ALAC, and all other platform-supported codecs
     *   available via the heretical pipeline without importing any engine.* type.
     * Path 2 — DSD track: constructs [DsdToPcmSource] from the [HereticalDsdWitness.Present]
     *   info of the request's DSD witness + the request's URI (DSD→PCM transcode path).
     *   DSD→PCM at intermediate rate selected by [selectDsdIntermediateRateHz].
     *   The DSD path is taken when the request's DSD witness is [HereticalDsdWitness.Present].
     *   A [HereticalDsdWitness.ContainerRefused] witness returns
     *   [RejectionReason.DSD_CONTAINER_REFUSED] before either path runs; an
     *   [HereticalDsdWitness.Absent] witness takes Path 1.
     *
     * Returns [BuildResult] carrying (audioSource, dspWarnings, sourceSampleRateHz,
     * probedDurationMs):
     * - [sourceSampleRateHz] is the rate of the decoded source BEFORE Iron Furnace resampling.
     *   Surfaced in [HereticalDiagnosticsSnapshot.sourceSampleRateHz] for the Pipeline Card
     *   RESAMPLE stage when [sourceSampleRateHz] != [HereticalAudioFormat.sampleRateHz].
     * - [probedDurationMs] is the track duration probed from [MediaFormat.KEY_DURATION].
     *   -1 when unknown. Threaded to [HereticalStreamingSession.probedDurationMs].
     *
     * [seekFramePosition] is applied to [MediaExtractorPcmSource] immediately after open,
     * before the first [PcmFloatSource.readInterleaved] call (seek-via-restart).
     *
     * @param deferOutputChain  When **true** (Penitent early build),
     *   only the decode→channel-conform→DSP chain ([chainSource]) and source metadata are built;
     *   the resampler+gain+pcm wrappers are SKIPPED. [AudioSourceResult.audioSource],
     *   [AudioSourceResult.gainStage], [AudioSourceResult.resampler], and
     *   [AudioSourceResult.resamplerFilterMode] are null in the returned result; only
     *   [AudioSourceResult.resamplerInnerChain] (= [chainSource]) is non-null.
     *   Call [buildOutputChain] at COMMIT with the realized HAL rate to build the output chain.
     *
     *   When **false** (AudioTrack path `create()`, or any caller that needs the full chain
     *   at the request rate): all output-chain fields populated.
     */
    private fun buildAudioSource(
        format: HereticalAudioFormat,
        seekFramePosition: Long = 0L,
        deferOutputChain: Boolean = false, // true on Penitent early build; false on AudioTrack path
        clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger,
        temperedSnapshot: HereticalTemperedSnapshot? = null, // the ONE snapshot of this create
        request: RequestIdentity, // the request's identity, taken once by [create]
        /** Whether EQ, crossfeed, compensation and room run in the chain ahead of the resampler. */
        effectsAheadOfResampler: Boolean = deferOutputChain,
        measured: HereticalMeasuredLoudness? = null, // the row's loudness, for the gain seed
    ): BuildResult { // returns a named BuildResult
        val sourceSampleRateHz: Int
        val baseSource: PcmFloatSource
        var probedDurationMs: Long = -1L
        var sourceFormatLabel: String? = null
        var isDsdSource = false
        var isDst = false
        var dsdRateLabel: String? = null
        var dsdFrequencyHz: Long = 0L
        var decoderLabel: String? = null
        // True bytes-per-sample and bit depth from the opened decoder — not bitDepth/8.
        // Set from baseSource after the decoder opens; DSD path uses float (4 bytes); PCM path uses
        // the source's own reported values. Defaults to 2 / 16.
        var sourceBytesPerSample: Int = 2
        var sourceBitDepthActual: Int = 16
        // Integer eligibility settled at open time for the FFmpeg path; libFLAC is always
        // true; DSD and MediaCodec are always false. Read once here and carried in AudioSourceResult;
        // the COMMIT gate reads that field — it never calls isIntegerEligible() a second time.
        var isIntegerEligibleDecoder: Boolean = false
        // RG primitives from the heretical decoder.
        // Populated on the PCM path from the opened FlacPcmSource / FfmpegPcmSource.
        // DSD and MediaCodec paths leave these NaN (no RG tags surfaced by those decoders).
        var srcRgTrackGainDb: Float = Float.NaN
        var srcRgTrackPeak: Float = Float.NaN
        var srcRgAlbumGainDb: Float = Float.NaN
        var srcRgAlbumPeak: Float = Float.NaN
        var srcIsOpus: Boolean = false
        // Oracle-gated source-truth fields.
        // Carried separately from sourceBitDepthActual so the DSD float stride (32) never leaks
        // into the snapshot. Both AudioSourceResult construction sites read ONLY these.
        var sourceTruthBitDepth: Int? = null
        var sourceBitrateKbps: Int? = null
        // The live FFmpeg decoder's sample encoding (WAV/WavPack/AIFF);
        // null on every other path (libFLAC, MediaCodec fallback, DSD).
        var sourceSampleEncoding: com.voxmachinaaudio.player.common.SampleEncoding? = null
        // The source frame the applied seek requested (0: no seek applied here); the stage resets at it, as on the USB lane.
        var seekRequestedFrame = 0L

        // Resolve the DSD witness and track URI once; the DSD path is taken when the witness is
        // Present (dsdInfo non-null).
        val dsdWitness = request.dsdWitness
        val dsdUri = request.uri

        // The host witness recognised DSD magic and refused the
        // container's structure. The Engine already knows this is DSD, so refuse it typed HERE -
        // BEFORE the no-URI check and before HereticalDecodeResolver opens anything - rather than
        // letting it fall to the PCM ladder and be refused only once a decoder has opened it.
        if (dsdWitness is HereticalDsdWitness.ContainerRefused) {
            Log.w(TAG, "buildAudioSource: DSD container structurally refused - refusing before " +
                "any decoder opens, uri=$dsdUri: ${dsdWitness.detail}")
            return BuildResult.Failed(RejectionReason.DSD_CONTAINER_REFUSED)
        }
        val dsdInfo: DsdStreamInfo? = (dsdWitness as? HereticalDsdWitness.Present)?.info

        if (dsdInfo != null) {
            Log.d(TAG, "buildAudioSource: DSD stream info present — taking DSD→PCM path (§H7)")
        }

        if (dsdInfo == null) {
            // ── Path 1: PCM track ────────────────────────────────────────────────────────
            // Open the track via MediaExtractorPcmSource (sovereign decode ladder:
            // libFLAC / FFmpeg primary, MediaCodec fallback). This is the unconditional
            // PCM path — no external source override exists at this call site.
            val trackUri = dsdUri // the request's URI, read once by [readRequestIdentity]
            if (trackUri == null) {
                Log.w(TAG, "buildAudioSource: no active track URI — cannot build PCM source")
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            }
            // Sovereign decode ladder — libFLAC / FFmpeg primary,
            // MediaCodec fallback. HereticalDecodeResolver implements the three-rung ladder
            // and returns a named decoderLabel that is always honest about which rung served
            // (fidelity-truth: the (fallback) marker is mandatory when MediaCodec was used).
            val decodeResult = try {
                HereticalDecodeResolver.open(appContext, trackUri, request.mime)
            } catch (e: HereticalDecodedDsdRefusedException) {
                // The decoder reported DSD; refuse typed.
                Log.w(TAG, "buildAudioSource: decoder reported DSD codec ${e.codecName} — refusing, uri=$trackUri")
                return BuildResult.Failed(RejectionReason.DECODED_DSD_REFUSED)
            }
            if (decodeResult == null) {
                // All decode paths exhausted — no decodable audio track found.
                Log.w(TAG, "buildAudioSource: HereticalDecodeResolver.open failed — uri=$trackUri")
                return BuildResult.Failed(RejectionReason.FORMAT_NOT_DECODABLE_ON_SHARED_PATH)
            }
            val resolvedSource = decodeResult.source
            (resolvedSource as? com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource)
                ?.catalogDurationMs = request.catalogDurationMs
            // Apply seek-via-restart offset immediately after open, before the first read.
            // Convert output-domain seekFramePosition to source-domain frames
            // before passing to seekTo. The Iron Furnace resampler may be active when
            // source rate ≠ format (output) rate. Passing raw output-domain frames to
            // seekTo when upsampling (e.g. 44.1 → 48 kHz) overshoots the source, a near-end
            // seek runs past source end → exhaustion → false track-complete → skip.
            // seekBaseFrames (the reported position) STAYS output-domain — do NOT convert it.
            if (seekFramePosition > 0L) {
                if (deferOutputChain) {
                    // Seek deferred: the output rate is unknown until after the re-decide.
                    // createForPenitent applies the seek post-re-decide via seekableBase
                    // using the true tryAAudio.request.sampleRateHz as outputRateHz. This avoids
                    // the regression where format.sampleRateHz (placeholder 48k) was used as
                    // outputRateHz even when seekFramePosition was in a non-48k domain
                    // (e.g. 44.1k native → seekFramePosition in 44100-domain → 48k divide → undershoot).
                    Log.d(TAG, "buildAudioSource: seek-via-restart deferred (deferOutputChain) — " +
                        "seekFramePosition=$seekFramePosition will be applied post-re-decide")
                } else {
                    val srcSeek = HereticalSeekMath.outputToSource(
                        outputFrames = seekFramePosition,
                        sourceRateHz = resolvedSource.sampleRateHz,
                        outputRateHz = format.sampleRateHz,
                    )
                    resolvedSource.seekTo(srcSeek)
                    seekRequestedFrame = srcSeek // the stage's reset frame
                    Log.d(TAG, "buildAudioSource: seek-via-restart applied — " +
                        "outputFrame=$seekFramePosition srcFrame=$srcSeek " +
                        "(sourceRate=${resolvedSource.sampleRateHz} outputRate=${format.sampleRateHz})")
                }
            }
            // Probed duration from the resolver (from container MIME probe or
            // MediaExtractorPcmSource.probedDurationMs on the fallback path).
            probedDurationMs = decodeResult.probedDurationMs
            baseSource = resolvedSource
            sourceSampleRateHz = resolvedSource.sampleRateHz
            // MIME-derived codec label — correct for libFLAC and MediaCodec-fallback paths.
            // Overridden below for the FFmpeg path (after sourceTruth
            // is computed) to consume the already-built canonical label from sourceTruth.codecLabel.
            sourceFormatLabel = decodeResult.sourceCodecLabel
            // Decoder identity from the resolver — truthful: "libFLAC", "FFmpeg",
            // or "MediaCodec · <FMT> (fallback)" when sovereign decode failed.
            decoderLabel = decodeResult.decoderLabel
            // Capture true bit-depth and bytes-per-sample from the opened decoder.
            // PcmFloatSource.sourceBitDepth is the native header value (e.g. 16, 24 for FLAC).
            // Bytes-per-sample derived by the same ladder FlacIntegerPcmSource uses to stride
            // its output: ≤8→1, ≤16→2, ≤24→3, else→4. This is the real packing stride, NOT
            // bitDepth/8 (which would give 2 for a 20-bit FLAC that actually packs 3 bytes).
            sourceBitDepthActual = resolvedSource.sourceBitDepth
            sourceBytesPerSample = when {
                sourceBitDepthActual <= 8  -> 1
                sourceBitDepthActual <= 16 -> 2
                sourceBitDepthActual <= 24 -> 3
                else                       -> 4
            }
            // Settle integer eligibility at open time.
            // libFLAC always produces integer-native PCM.
            // FFmpeg: query isIntegerEligible() on the opened FfmpegPcmSource; eligibility is
            // stable for the handle's lifetime and must be captured before any reads occur.
            // MediaCodec (fallback): not integer-eligible for passthrough.
            // The NULL GUARD. The witness handed to the sample-encoding
            // classifier is the real bool only when the resolved source is the live FFmpeg decoder;
            // otherwise null. [isIntegerEligibleDecoder] below is false on the MediaCodec/unknown
            // arm and when there is no FFmpeg source (true on libFLAC); it must never be passed
            // raw, since for WavPack a false reads as float. One read, reused by both consumers.
            val ffmpegIntegerWitness: Boolean? =
                (resolvedSource as? com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource)
                    ?.isIntegerEligible()
            isIntegerEligibleDecoder = when (decoderLabel) {
                "libFLAC" -> true
                "FFmpeg"  -> ffmpegIntegerWitness ?: false
                else      -> false  // MediaCodec fallback or unknown decoder
            }
            // Capture RG floats from the opened heretical decoder.
            // libFLAC path: FlacPcmSource properties populated at open() above.
            // FFmpeg path: FfmpegPcmSource properties populated at open() above.
            // MediaCodec fallback: no RG surface — leave NaN defaults.
            when (decoderLabel) {
                "libFLAC" -> {
                    val flacSrc = resolvedSource as? com.voxmachinaaudio.player.heretical.decode.FlacPcmSource
                    if (flacSrc != null) {
                        srcRgTrackGainDb = flacSrc.rgTrackGainDb
                        srcRgTrackPeak   = flacSrc.rgTrackPeakLinear
                        srcRgAlbumGainDb = flacSrc.rgAlbumGainDb
                        srcRgAlbumPeak   = flacSrc.rgAlbumPeakLinear
                        srcIsOpus        = false // FLAC is never Opus
                    }
                }
                "FFmpeg" -> {
                    val ffmpegSrc = resolvedSource as? com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource
                    if (ffmpegSrc != null) {
                        srcRgTrackGainDb = ffmpegSrc.rgTrackGainDb
                        srcRgTrackPeak   = ffmpegSrc.rgTrackPeakLinear
                        srcRgAlbumGainDb = ffmpegSrc.rgAlbumGainDb
                        srcRgAlbumPeak   = ffmpegSrc.rgAlbumPeakLinear
                        srcIsOpus        = ffmpegSrc.isOpus
                    }
                }
                else -> { /* MediaCodec fallback — no RG surface; NaN defaults remain. */ }
            }
            // Derive oracle-gated source truth.
            // All three decoder paths route through HereticalSourceTruthFactory — no hand-rolling.
            // The derived truth lives in sourceTruthBitDepth/sourceBitrateKbps/codecLabel (never in
            // sourceBitDepthActual, which is the float pipeline stride and must stay 32 for DSD).
            // For the FFmpeg path, sourceTruth.codecLabel is the
            // canonical codec name (Law-SR6 mirror via ffmpegCodecToEngineName — "Vorbis", "WavPack",
            // etc.); it is harvested into sourceFormatLabel below alongside bitDepth/bitrateKbps.
            val sourceTruth = when (decoderLabel) {
                "libFLAC" -> HereticalSourceTruthFactory.forFlac(
                    rawBitDepth = resolvedSource.sourceBitDepth,
                )
                "FFmpeg" -> {
                    val ffmpegSrc = resolvedSource as? com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource
                    HereticalSourceTruthFactory.forFfmpeg(
                        ffmpegCodecName = ffmpegSrc?.codecName ?: "",
                        profile = ffmpegSrc?.profile ?: com.voxmachinaaudio.player.heretical.decode.FfmpegNativeSourceInfo.PROFILE_UNKNOWN,
                        rawBitDepth = resolvedSource.sourceBitDepth,
                        bitrateBps = ffmpegSrc?.bitrateBps ?: 0,
                        // No FFmpeg source: container null, witness null, so the encoding is null
                        // outright (never derived from the "" codec name above).
                        containerFormat = ffmpegSrc?.containerFormat,
                        integerEligible = ffmpegIntegerWitness,
                    )
                }
                else -> {
                    // MediaCodec fallback — feed the forge-witnessed container MIME (resolved by
                    // HereticalDecodeResolver's 4-rung ladder and carried on the result) straight to
                    // the oracle's MIME path. No lossy label→MIME reverse-map: the real witness is
                    // threaded through HereticalDecodeResult.sourceMime. Bitrate from MediaFormat
                    // KEY_BIT_RATE on the fallback source.
                    val meSrc = resolvedSource as? com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource
                    // Feed the REPORTED depth (null→0 when the container omitted the key),
                    // NOT resolvedSource.sourceBitDepth (the stride, which carries a fabricated 16).
                    // forMediaCodec's `> 0` gate maps the absent 0 → null for a lossless source, so a
                    // depth-key-less lossless fallback confesses unknown instead of lying "16-bit".
                    HereticalSourceTruthFactory.forMediaCodec(
                        mime = decodeResult.sourceMime,
                        rawBitDepth = meSrc?.reportedBitDepth ?: 0,
                        bitrateBps = meSrc?.bitrateBps ?: 0,
                    )
                }
            }
            sourceTruthBitDepth = sourceTruth.bitDepth
            sourceBitrateKbps   = sourceTruth.bitrateKbps
            sourceSampleEncoding = sourceTruth.sampleEncoding
            // Consume the canonical codec label from the
            // already-built sourceTruth for the FFmpeg path. The MIME-derived
            // decodeResult.sourceCodecLabel (set above) maps audio/vorbis→"OGG" and lacks
            // audio/x-wavpack; sourceTruth.codecLabel routes through ffmpegCodecToEngineName
            // (Law-SR6 mirror) → "Vorbis", "WavPack", etc. libFLAC and MediaCodec-fallback
            // paths are left unchanged — libFLAC's MIME is unambiguous ("FLAC"); the fixed
            // MIME map is the correct source of truth when only the container is known.
            // FRAGILITY NOTE: "FFmpeg" is matched by exact string — the literal returned by
            // HereticalDecodeResolver (decoder identity) when the FFmpeg sovereign decoder
            // is the active path. Any FUTURE sovereign decoder added to
            // HereticalDecodeResolver.attemptSovereign that should consume codec-derived labels
            // (rather than the MIME-derived decodeResult.sourceCodecLabel) MUST extend this
            // condition. The sibling isIntegerEligibleDecoder `when` arm at line ~3339 also keys
            // on "FFmpeg" and must be updated in the same change.
            if (decoderLabel == "FFmpeg") {
                sourceFormatLabel = sourceTruth.codecLabel
            }
            Log.d(TAG, "buildAudioSource: PCM path — resolved source " +
                "uri=$trackUri decoder=${decodeResult.decoderLabel} " +
                "rate=${sourceSampleRateHz}Hz channels=${resolvedSource.channelCount} " +
                "sourceBits=${resolvedSource.sourceBitDepth} bps=$sourceBytesPerSample " +
                "sourceTruthBitDepth=$sourceTruthBitDepth sourceBitrateKbps=$sourceBitrateKbps " +
                "durationMs=$probedDurationMs codecLabel=$sourceFormatLabel")
        } else {
            // ── Path 2: DSD→PCM transcode ─────────────────────────────────────────
            // dsdInfo and dsdUri are already resolved above (non-null by branch predicate).
            if (dsdUri == null || dsdInfo.dsdRate == null) {
                Log.w(TAG, "buildAudioSource: DSD track URI or dsdRate null — cannot build source")
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            }

            val decimatorByteSource = try {
                // Called with (streamInfo, streamFactory, context, uri).
                // DST/WVDSD arms open via ContentResolver PFD + native bridge; streamFactory
                // is only consumed on the raw "DSD" arm. dsdUri is non-null by branch predicate.
                DsdStreamUtils.chooseDsdByteSource(
                    streamInfo = dsdInfo,
                    streamFactory = {
                        appContext.contentResolver.openInputStream(android.net.Uri.parse(dsdUri))
                    },
                    context = appContext,
                    uri = android.net.Uri.parse(dsdUri),
                )
            } catch (e: com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdUnsupportedException) {
                // Typed multichannel refusal — subclass caught BEFORE
                // WavpackDsdNativeException (Kotlin catch order: most-specific first).
                // THREE distinct firing sites in chooseDsdByteSource share this
                // exception type but are NOT the same cause — [e.refusalCause]
                // discriminates them (no message-string inspection) so the
                // listener-facing reason names the real cause instead of a
                // one-size-fits-all claim (Charter A1/B2):
                //  - CEILING_EXCEEDED  → admission-time ceiling exceeded (declared
                //                        channel count > WavpackDsdNativeBridge.MAX_CHANNELS),
                //                        fired before native open.
                //  - LAYOUT_UNNAMEABLE → native open()-time layout refusal
                //                        (kUnsupportedChannels / kGroupInconsistent) —
                //                        the file carries no nameable speaker layout at
                //                        all; NOT a channel-count comparison.
                //  - COUNT_DIVERGENCE  → authority-divergence refusal (probe vs.
                //                        native channel count disagree), fired after
                //                        native open with handle closed.
                val reason = when (e.refusalCause) {
                    com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause.CEILING_EXCEEDED ->
                        RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED
                    com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause.LAYOUT_UNNAMEABLE ->
                        RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE
                    com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause.COUNT_DIVERGENCE ->
                        RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE
                }
                Log.w(TAG, "buildAudioSource: WavPack-DSD channel count rejected — ${e.message}")
                return BuildResult.Failed(reason)
            } catch (e: com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException) {
                // Generic WVDSD open failure — native bridge
                // returned handle 0. MultichannelWvdsdUnsupportedException is already handled
                // above; this arm covers true open failures only.
                Log.e(TAG, "buildAudioSource: WVDSD native bridge open failed", e)
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstDecodeFailure) {
                // Typed DST failure — first-match, before generic.
                // Native bridge returned null PFD or handle 0.
                Log.e(TAG, "buildAudioSource: DST native bridge open failed", e)
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            } catch (e: Exception) {
                Log.e(TAG, "buildAudioSource: DSD byte source open failed", e)
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            } ?: run {
                Log.w(TAG, "buildAudioSource: chooseDsdByteSource returned null for $dsdUri")
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            }

            // Uses the lean heretical helper over the heretical.dsd.DsdRate constants for the intermediate rate;
            // no engine.* import.
            val dsdRate = dsdInfo.dsdRate!!
            val intermediateRateHz = selectDsdIntermediateRateHz(dsdRate)

            // Defensive zero-guard: decimation ratio = dsdRateHz / intermediateRateHz must be > 0.
            if (dsdRate.bitRateHz <= intermediateRateHz.toLong()) {
                Log.e(TAG, "buildAudioSource: DSD decimation ratio would be ≤0 — " +
                    "dsdBitRateHz=${dsdRate.bitRateHz} intermediateRateHz=$intermediateRateHz; refusing session")
                return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
            }

            Log.d(TAG, "buildAudioSource: DSD→PCM transcode — ${dsdRate.displayName} " +
                "→ ${intermediateRateHz}Hz (§H7 minimal-change path)")

            // dsdInfo.bitOrder is already DsdBitOrder (non-nullable default MSB_FIRST per DsdStreamInfo).
            val bitOrder = dsdInfo.bitOrder
            // A decimator the native core refuses to build (a rate pair no plan was designed for, a channel
            // count or memory ceiling) is a typed refusal, never a source that reads zeros; the constructor has
            // already closed the byte source it was handed.
            // The decimator is fed no further than the container
            // declared sample count (the DSF block pad is never integrated). The twin of the engine clamp,identical.
            // No hold is permitted here: this lane never joins and its sessions end on any zero read.
            val dsdToPcm = try {
                DsdToPcmSource(
                    dsdSource = com.voxmachinaaudio.player.heretical.dsd.clampedAtDeclaredSamples(
                        decimatorByteSource, dsdInfo.sampleCountPerChannel,
                    ),
                    bitOrder = bitOrder,
                    targetOutputRateHz = intermediateRateHz,
                )
            } catch (e: com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBuildRefusedException) {
                Log.w(TAG, "buildAudioSource: DSD decimator build refused — ${e.message}")
                return BuildResult.Failed(decimatorRejectionReason(e.refusal))
            }
            // Reorders file-declared
            // DSDIFF channel order into canonical (WAVEX) order at the sole heretical
            // decimator-construction site, BEFORE conformChannels reads it.
            // A null declaredChannelOrder (non-DFF source, or no CHNL IDs
            // witnessed) → baseSource is dsdToPcm unchanged, zero regression. A
            // Refused order throws DsdiffChannelOrderRefusedException — caught here
            // and converted to an honest BuildResult.Failed rather than folding a
            // guessed order onto the downmix.
            baseSource = try {
                com.voxmachinaaudio.player.heretical.transform
                    .wrapDsdiffChannelReorder(dsdToPcm, dsdInfo.declaredChannelOrder)
            } catch (e: com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderRefusedException) {
                Log.w(TAG, "buildAudioSource: DSDIFF declared channel order refused — ${e.message}")
                dsdToPcm.close()
                return BuildResult.Failed(RejectionReason.MULTICHANNEL_DSDIFF_LAYOUT_DECLARED_NONCANONICAL)
            }
            sourceSampleRateHz = dsdToPcm.sampleRateHz
            // Surface container duration so seekbar / lock-screen show real track length
            // instead of -1. DsdStreamInfo carries durationMs parsed from DSF/DFF headers.
            probedDurationMs = dsdInfo.durationMs
            // DSD source format label and metadata for snapshot + DECIMATION card stage.
            sourceFormatLabel = dsdRate.displayName  //  "DSD64" / "DSD128" / etc.
            isDsdSource = true
            isDst = dsdInfo.compressionType.trimEnd() == "DST"
            dsdRateLabel = dsdRate.displayName
            dsdFrequencyHz = dsdRate.bitRateHz
            // Two-axis decoder label.
            // Axis 1: compressionType — names the decompression step for DST/WVDSD.
            // Axis 2: interleaveMode — names the container parser for raw DSD.
            // The Pipeline Card MUST confess the DST/WVDSD decompression step so the
            // listener witnesses the full decode chain (charter.H2).
            // Container parser identity (DSF/DFF)
            // is the correct identity for raw DSD.
            decoderLabel = when (dsdInfo.compressionType.trimEnd()) {
                "DST"   -> "DST → DSD (DFF)"
                "WVDSD" -> "WavPack-DSD → DSD"
                else    -> when (dsdInfo.interleaveMode) {
                    DsdInterleaveMode.BLOCK_PER_CHANNEL -> "DSF Parser"
                    DsdInterleaveMode.BYTE_INTERLEAVED  -> "DFF Parser"
                }
            }

            // DSD→PCM produces float32 internally — 4 bytes / 32 bits.
            // The stride (32/4) is load-bearing for sourceBytesPerSample + WidenAtDecode.
            // Source TRUTH travels separately.
            sourceBitDepthActual = 32
            sourceBytesPerSample = 4
            // DSD source truth — 1-bit PDM, no bitrate.
            // sourceTruthBitDepth = 1 (from forDsd); sourceBitDepthActual remains 32 (stride).
            val dsdTruth = HereticalSourceTruthFactory.forDsd(dsdRate.displayName)
            sourceTruthBitDepth = dsdTruth.bitDepth // == 1
            sourceBitrateKbps   = null              // DSD has no bitrate
            // Apply seek-via-restart to the DSD source, converting from
            // output-domain frames to source-domain frames (same conversion as the PCM branch).
            // DsdToPcmSource.sampleRateHz is the intermediate PCM rate (post-decimation);
            // format.sampleRateHz is the AudioTrack output rate. When these differ, the
            // conversion prevents overshoot at the DSD byte-address level.
            // seekBaseFrames stays output-domain — not passed here.
            if (seekFramePosition > 0L) {
                if (deferOutputChain) {
                    // Seek deferred — same rationale as PCM branch.
                    // createForPenitent applies the seek post-re-decide via seekableBase.
                    Log.d(TAG, "buildAudioSource: DSD seek-via-restart deferred (deferOutputChain) — " +
                        "seekFramePosition=$seekFramePosition will be applied post-re-decide")
                } else {
                    val srcSeekDsd = HereticalSeekMath.outputToSource(
                        outputFrames = seekFramePosition,
                        sourceRateHz = dsdToPcm.sampleRateHz,
                        outputRateHz = format.sampleRateHz,
                    )
                    // dsdToPcm.seekTo can throw DstDecodeFailure /
                    // WavpackDsdNativeException now that the DSD source may be a native DST/WVDSD
                    // decoder. Without this wrap the exception escapes as an uncaught coroutine
                    // exception instead of a clean BuildResult.Failed.
                    try {
                        dsdToPcm.seekTo(srcSeekDsd)
                    } catch (e: com.voxmachinaaudio.player.heretical.dsd.DstDecodeFailure) {
                        Log.e(TAG, "buildAudioSource: DSD seek-via-restart failed (DST)", e)
                        return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
                    } catch (e: com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException) {
                        Log.e(TAG, "buildAudioSource: DSD seek-via-restart failed (WVDSD)", e)
                        return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
                    }
                    seekRequestedFrame = srcSeekDsd // the stage's reset frame, in the stage's own (decimator-rate) frames
                    Log.d(TAG, "buildAudioSource: DSD seek-via-restart applied — " +
                        "outputFrame=$seekFramePosition srcFrame=$srcSeekDsd " +
                        "(dsdPcmRate=${dsdToPcm.sampleRateHz} outputRate=${format.sampleRateHz})")
                }
            }
        }

        // Phase-0 channel-conform (mono→stereo, multichannel→stereo).
        // Inserted BEFORE the DSP chain + resampler (mirrors the engine's TransformationFactory
        // ordering). Guarantees stereo downstream — without it a mono file plays at 2× speed,
        // truncated, and multichannel mis-frames. Refuses cleanly (null → SessionRejected) for
        // channel layouts with no lawful conform path; never crashes.
        //
        // Capture source channel count BEFORE conform (after conform it is always 2).
        // Derive the conform label using ChannelLayout for consistent layout names; only the
        // "· LFE dropped" suffix and "→ stereo" connector are card-copy added here.
        val sourceChannelCount = baseSource.channelCount // read before conform
        // A DSDIFF file's declared order is
        // WITNESSED iff the resolver actually resolved it — computed ONCE here and reused for
        // both the layout-name derivation below AND the Pipeline Card's "Order" caveat row text
        // (never re-derived independently — that duplication is exactly the drift risk
        // exists to close).
        val resolvedDsdiffOrder = (dsdInfo?.declaredChannelOrder as?
            com.voxmachinaaudio.player.heretical.transform.DsdiffChannelOrderResolution.Resolved)
        val channelOrderWitnessed = resolvedDsdiffOrder != null
        val channelConformLabel: String? = when (sourceChannelCount) {
            1 -> "Mono → stereo"
            2 -> null // stereo passthrough — card hides CHANNEL CONFORM
            else -> {
                // Derive the layout from the SAME
                // resolved {layout, permutation} the reorder wrapper just consumed —
                // never re-derive independently. A DSDIFF file with a witnessed,
                // resolved declared order takes its layout name from THAT resolution;
                // every other multichannel source (DSF, WavPack, or a DFF with no
                // witnessed order) falls back to the inferFromChannelCount
                // assumption. Without this collapse the Card
                // could confess a layout the matrix did not actually apply — the drift
                // risk.
                val layout = resolvedDsdiffOrder?.layout ?: ChannelLayout.inferFromChannelCount(sourceChannelCount)
                when (layout) {
                    ChannelLayout.THREE_POINT_ZERO -> "3.0 → stereo"
                    ChannelLayout.FIVE_POINT_ONE -> "5.1 → stereo · LFE dropped"
                    // Any other layout that inferFromChannelCount resolves (none currently) or
                    // unsupported counts that will throw below — use a truthful fallback string.
                    else -> "${sourceChannelCount}ch → stereo"
                }
            }
        }
        val conformedSource = try {
            HereticalTransformationFactory.conformChannels(baseSource, CHUNK_FRAMES)
        } catch (e: HereticalChannelLayoutUnsupported) {
            Log.w(TAG, "buildAudioSource: channel layout cannot be conformed — ${e.message}")
            baseSource.close()
            return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)
        }

        // The stage's placement.
        // Resolved NOW, after the decoder opened and any seek applied, at the chain's TRUE source rate (for a DSD-decimated source the decimator's intermediate
        // rate), from the ONE snapshot of this create. The Penitent early build defers the reset to the factory's applied seek (deferReset).
        val temperedPlacement = placeTemperedStage(
            snapshot = temperedSnapshot,
            sourceRateHz = sourceSampleRateHz,
            requestedFrame = seekRequestedFrame,
            deferReset = deferOutputChain && effectsAheadOfResampler,
        )

        // ── DSP chain ahead of the resampler, at SOURCE rate ────────────────
        // The BassPrint stage always runs here. EQ, crossfeed, compensation and room run here only on the deferred (AAudio) build; on the AudioTrack
        // path they are built below, over the resampler's output, once per session: a next song's chain carries none.
        fun <T> aheadOfResampler(get: () -> T?): () -> T? = if (effectsAheadOfResampler) get else ({ null })
        val (chainSource, dspWarnings, dspState) = HereticalDspChainBuilder.build(
            baseSource = conformedSource,
            sourceSampleRateHz = sourceSampleRateHz,
            getEqConfiguration = aheadOfResampler(getEqConfiguration),
            getConvolverConfiguration = aheadOfResampler(getConvolverConfiguration),
            getLoadedConvolverIr = aheadOfResampler(getLoadedConvolverIr),
            getCrossfeedConfiguration = aheadOfResampler(getCrossfeedConfiguration),
            getAuditoryCompConfiguration = aheadOfResampler(getAuditoryCompConfiguration),
            temperedBuild = temperedPlacement.build,
        )
        // The credit is the credit of the stage THIS session's chain actually holds, and of no other: 0 for identity and a stage that failed to build.
        // (The credit is read here for the deferred Penitent build too; its early return below simply does not carry it on its result.)
        val temperedLevel = temperedPlacement.level?.takeIf { dspState.temperedActive }
        val temperedCreditDb = temperedLevel?.creditDb ?: 0f

        // Deferred construction split.
        // When deferOutputChain=true (Penitent early build): return ONLY chainSource + metadata.
        // The resampler+gain+pcm wrappers are built at COMMIT by buildOutputChain(), once the
        // realized HAL rate is known. audioSource / gainStage / resampler / resamplerFilterMode
        // are null in the returned result; resamplerInnerChain (= chainSource) IS populated so
        // the ABORT-path closes work correctly with only a single close call.
        //
        // When deferOutputChain=false (AudioTrack path): build the full chain immediately at
        // format.sampleRateHz (the request rate).
        if (deferOutputChain) {
            // Penitent early build: decode+conform+DSP chain only.
            // resamplerInnerChain = chainSource is the ONLY closeable resource at this point.
            return BuildResult.Ok(AudioSourceResult(
                audioSource         = null,          // not yet built; call buildOutputChain at COMMIT
                dspWarnings         = dspWarnings,
                sourceSampleRateHz  = sourceSampleRateHz,
                probedDurationMs    = probedDurationMs,
                dspState            = dspState,
                resamplerFilterMode = null,           // recomputed at COMMIT from realized rate
                gainStage           = null,           // built at COMMIT
                sourceFormatLabel   = sourceFormatLabel,
                isDsdSource         = isDsdSource,
                isDst               = isDst,
                dsdRateLabel        = dsdRateLabel,
                dsdFrequencyHz      = dsdFrequencyHz,
                decoderLabel        = decoderLabel,
                sourceChannelCount  = sourceChannelCount,
                channelConformLabel = channelConformLabel,
                channelOrderWitnessed = channelOrderWitnessed,
                resamplerInnerChain = chainSource,   // the closeable decode chain — MUST be closed on ABORT
                resampler           = null,           // built at COMMIT
                sourceBytesPerSample = sourceBytesPerSample,
                sourceBitDepth      = sourceBitDepthActual, // stride (DSD=32; stays load-bearing)
                isIntegerEligibleDecoder = isIntegerEligibleDecoder,
                // Carry RG primitives through to COMMIT site
                rgTrackGainDb       = srcRgTrackGainDb,
                rgTrackPeak         = srcRgTrackPeak,
                rgAlbumGainDb       = srcRgAlbumGainDb,
                rgAlbumPeak         = srcRgAlbumPeak,
                isOpusSource        = srcIsOpus,
                // Oracle-gated truth
                sourceTruthBitDepth = sourceTruthBitDepth,
                sourceBitrateKbps   = sourceBitrateKbps,
                sourceSampleEncoding = sourceSampleEncoding,
                // seekableBase carries the seek handle so createForPenitent
                // can apply the seek post-re-decide with the true output rate from tryAAudio.
                // baseSource is SeekablePcmSource on both PCM (resolvedSource) and DSD (dsdToPcm)
                // paths. The conformedSource wrapper that sits ABOVE baseSource does not implement
                // SeekablePcmSource — cast the pre-conform base, not chainSource.
                seekableBase        = baseSource as? com.voxmachinaaudio.player.heretical.source.SeekablePcmSource,
                decodeEndWitness    = baseSource as? com.voxmachinaaudio.player.common.DecodeEndWitness,
                // The deferred stage is reset by createForPenitent after the applied seek, from the level carried here.
                temperedLevel       = temperedLevel,
            ))
        }

        // AudioTrack path (deferOutputChain=false): build full chain at request rate.
        // SYNC-REF: parallel construction to [buildOutputChain] (Penitent COMMIT path): ironFurnace → gainStage → pcmSource.
        // The one deliberate difference is the effects chain between ironFurnace and gainStage here; there it runs ahead of the resampler.
        val filterMode = getResamplerFilterMode()
        // A resampler that cannot be built (memory ceiling, or no native handle) is a
        // typed rejection, never a source that plays silence. The decode chain opened above is released first.
        // The swappable source sits under the resampler, so a next song's chain can take this one's place.
        val swappable = com.voxmachinaaudio.player.heretical.source.SwappablePcmSource(chainSource)
        val ironFurnace = try {
            HotSwappableResamplerSource(
                inner = swappable,
                inputRateHz = sourceSampleRateHz,
                outputRateHz = format.sampleRateHz,
                filterMode = filterMode,
            )
        } catch (e: com.voxmachinaaudio.player.heretical.transform.ResamplerBuildRefusedException) {
            Log.w(TAG, "buildAudioSource: resampler build refused — ${e.message}")
            try { chainSource.close() } catch (_: Throwable) {}
            return BuildResult.Failed(resamplerRejectionReason(e.reason))
        }
        // Wire the pacing-thread callback so a hot-swap mode change updates the
        // Pipeline Card RESAMPLE "Filter" row immediately without a session rebuild.
        // Only wired when the onFilterModeApplied factory lambda is provided (non-null).
        ironFurnace.droppedInputSink = clipLedger::addResamplerDroppedInput
        if (onFilterModeApplied != null) {
            ironFurnace.onFilterModeApplied = onFilterModeApplied
        }
        if (onFilterModeRefused != null) {
            ironFurnace.onFilterModeRefused = { mode, reason ->
                onFilterModeRefused.invoke(mode, reason, ironFurnace.inputRateHz, ironFurnace.sampleRateHz)
            }
        }
        if (onFilterModeRefused != null) {
            // A pair the preference cannot be built for plays under the fit mode: the divergence is published like the engine lane's.
            ironFurnace.onModeFallback = { preferred, _, sourceRateHz ->
                onFilterModeRefused.invoke(
                    preferred, com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason.MEMORY_CEILING,
                    sourceRateHz, ironFurnace.sampleRateHz,
                )
            }
            if (ironFurnace.filterMode != ironFurnace.preferredFilterMode) {
                ironFurnace.onModeFallback?.invoke(ironFurnace.preferredFilterMode, ironFurnace.filterMode, ironFurnace.inputRateHz)
            }
        }

        // EQ, crossfeed, compensation and room, at the OUTPUT rate (the engine lane's order: resample, then the chain). Closing this wrapper closes
        // the resampler and destroys the processors.
        val (effectsSource, effectsWarnings, effectsState) = HereticalDspChainBuilder.build(
            baseSource = ironFurnace,
            sourceSampleRateHz = format.sampleRateHz,
            getEqConfiguration = getEqConfiguration,
            getConvolverConfiguration = getConvolverConfiguration,
            getLoadedConvolverIr = getLoadedConvolverIr,
            getCrossfeedConfiguration = getCrossfeedConfiguration,
            getAuditoryCompConfiguration = getAuditoryCompConfiguration,
        )

        // Float-domain gain stage: the last float stage before quantization.
        // GainState is RG-only; DVC and balance are not on the heretical path.
        // Seeds the GainState from computeRg(src RG locals) — not engine state.
        // RG is per-track → the per-track session rebuild automatically refreshes the seed.
        // The seed carries this session's credit from the first chunk (the credit is an explicit argument, from the resolution held in this frame).
        val initialGainState = GainState(
            rgLinear = computeRg(srcRgTrackGainDb, srcRgTrackPeak, srcRgAlbumGainDb, srcRgAlbumPeak, srcIsOpus, temperedCreditDb, measured).linear,
        )
        // The crossfade sits between the effects and the gain: idle, it passes the chain through.
        val effectsDelay = effectsSource as? HereticalDspChainSource
        val crossfade = HereticalCrossfadeSource(effectsSource, chainDelayFrames = { effectsDelay?.delayFrames ?: 0 })
        val gainStage = HereticalGainStage(
            upstream = crossfade,
            initialGainState = initialGainState,
        )

        // Parameterize HereticalPcmSource by the negotiated output encoding.
        val outputEncoding = OutputEncoding.fromAudioFormatEncoding(format.encoding)
        val pcmSource2 = HereticalPcmSource(
            upstream = gainStage, // gain stage inserted before quantizer
            framesPerChunk = CHUNK_FRAMES,
            outputEncoding = outputEncoding,
            clipLedger = clipLedger,
        )
        // Report the resampler mode only when resampling actually occurs
        // (source rate != output rate) — the card hides the RESAMPLE row otherwise.
        val reportedFilterMode =
            if (sourceSampleRateHz != format.sampleRateHz) filterMode else null
        return BuildResult.Ok(AudioSourceResult(
            audioSource = pcmSource2,
            dspWarnings = dspWarnings + effectsWarnings,
            sourceSampleRateHz = sourceSampleRateHz,
            probedDurationMs = probedDurationMs,
            dspState = effectsState.copy(temperedActive = dspState.temperedActive, temperedBuildFailed = dspState.temperedBuildFailed),
            resamplerFilterMode = reportedFilterMode,
            gainStage = gainStage,
            sourceFormatLabel = sourceFormatLabel,
            isDsdSource = isDsdSource,
            isDst = isDst,
            dsdRateLabel = dsdRateLabel,
            dsdFrequencyHz = dsdFrequencyHz,
            decoderLabel = decoderLabel,
            sourceChannelCount = sourceChannelCount,
            channelConformLabel = channelConformLabel,
            channelOrderWitnessed = channelOrderWitnessed,
            resamplerInnerChain = chainSource, // session owns this so native handle is released on teardown
            resampler = ironFurnace, // live ref for offerFilterMode hot-swap
            swappable = swappable,
            sourceBytesPerSample = sourceBytesPerSample, // true decoder stride, not bitDepth/8
            sourceBitDepth = sourceBitDepthActual, // actual header bit depth (stride; DSD=32)
            isIntegerEligibleDecoder = isIntegerEligibleDecoder, // integer eligibility settled at open
            // Carry RG primitives through to the COMMIT gain-seed site
            rgTrackGainDb = srcRgTrackGainDb,
            rgTrackPeak   = srcRgTrackPeak,
            rgAlbumGainDb = srcRgAlbumGainDb,
            rgAlbumPeak   = srcRgAlbumPeak,
            isOpusSource  = srcIsOpus,
            // Oracle-gated truth — never reads un-gated sourceBitDepthActual
            sourceTruthBitDepth = sourceTruthBitDepth,
            sourceBitrateKbps   = sourceBitrateKbps,
            sourceSampleEncoding = sourceSampleEncoding,
            temperedCreditDb    = temperedCreditDb,
            temperedLevel       = temperedLevel,
            decodeEndWitness    = baseSource as? com.voxmachinaaudio.player.common.DecodeEndWitness,
            crossfade           = crossfade,
        ))
    }

    /** The lane's typed rejection for a resampler build refusal: total over the reasons. */
    private fun resamplerRejectionReason(
        reason: com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason,
    ): RejectionReason = when (reason) {
        com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason.MEMORY_CEILING ->
            RejectionReason.RESAMPLER_MEMORY_CEILING
        com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason.BUILD_FAILED ->
            RejectionReason.RESAMPLER_BUILD_FAILED
    }

    private fun acquireSessionWakeLock(targetFrames: Long, sampleRateHz: Int): PowerManager.WakeLock {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "VoxMachina::HereticalPlaybackSession",
        )

        // Guard Long overflow when targetFrames == UNKNOWN_DURATION_FRAMES
        // (Long.MAX_VALUE / 2). The product targetFrames * 1000L overflows for any targetFrames
        // larger than Long.MAX_VALUE / 1000. Use a sane cap of 12 h for unknown-duration tracks.
        val UNKNOWN_DURATION_FRAMES = Long.MAX_VALUE / 2
        val WAKE_LOCK_DURATION_CAP_MS = 12L * 60L * 60L * 1000L   // 12 hours
        val sessionDurationMs: Long = when {
            sampleRateHz <= 0 -> 0L
            targetFrames >= UNKNOWN_DURATION_FRAMES -> WAKE_LOCK_DURATION_CAP_MS
            // Overflow check: targetFrames * 1000 overflows if targetFrames > Long.MAX_VALUE / 1000
            targetFrames > Long.MAX_VALUE / 1000L -> WAKE_LOCK_DURATION_CAP_MS
            else -> (targetFrames * 1000L) / sampleRateHz
        }
        // Clamp to cap in case computed duration is still unreasonably large.
        val clampedMs = minOf(sessionDurationMs, WAKE_LOCK_DURATION_CAP_MS)
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(clampedMs + 10_000L)
        Log.d(TAG, "acquireSessionWakeLock: acquired for ${clampedMs + 10_000L}ms " +
            "(session=${clampedMs}ms + 10s margin, targetFrames=$targetFrames)")
        return wakeLock
    }

    private fun resolveRoute(
        lastSelectedRoute: Pair<String, com.voxmachinaaudio.player.bt.BtProfile>?,
    ): BtRoute? {
        if (lastSelectedRoute == null) {
            Log.d(TAG, "resolveRoute: no explicit BT preference; refusing implicit BT selection")
            return null
        }

        val allRoutes = btRouteRepository.routes.value

        val (savedName, savedProfile) = lastSelectedRoute
        val preferred = allRoutes.firstOrNull {
            it.productName == savedName && it.profile == savedProfile
        }
        if (preferred != null) {
            Log.d(TAG, "resolveRoute: matched user preference ${preferred.productName}/${preferred.profile}")
            return preferred
        }

        Log.d(TAG, "resolveRoute: saved preference $savedName/$savedProfile not in current routes; speaker fallback required")
        return null
    }

    private fun resolveAudioDeviceInfo(deviceId: Int): AudioDeviceInfo? {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.id == deviceId }
    }

    /**
     * Resolve the [AudioDeviceInfo] for the built-in phone speaker.
     *
     * Scans the output device list for [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER]. Used by [create]
     * when [HereticalRouteSelection.BuiltInSpeaker] is the active selection to produce a
     * [preferredDevice] pin that guarantees speaker output even when BT is connected.
     *
     * Mirrors [resolveAudioDeviceInfo] (id-based) but filters by device type instead of id,
     * using the type table already present in [HereticalAudioTrackSink.mapDeviceInfoToRoute].
     *
     * Returns null when neither TYPE_BUILTIN_SPEAKER nor TYPE_BUILTIN_SPEAKER_SAFE is reported
     * by the platform (unusual; the caller rejects).
     */
    private fun resolveBuiltinSpeaker(): AudioDeviceInfo? { // type-priority via pickSpeakerDeviceType
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val preferredType = Companion.pickSpeakerDeviceType(devices.map { it.type }) ?: return null
        return devices.firstOrNull { it.type == preferredType }
    }

    /**
     * Select the first wired output device from a caller-supplied list, by scanning device types.
     *
     * Pure function — no AudioManager I/O, takes only integer types — so it is JVM-testable
     * without Android framework stubs.
     *
     * Preference: [AudioDeviceInfo.TYPE_WIRED_HEADPHONES] (4) over
     * [AudioDeviceInfo.TYPE_WIRED_HEADSET] (3) because headphones are pure playback with no
     * microphone complications; headset is accepted as the secondary match.
     *
     * **PARTITION INVARIANT:** [AudioDeviceInfo.TYPE_USB_HEADSET] (22) is a USB-C dongle DAC
     * and belongs on the USB-shared road — this function must NEVER select it. Only
     * TYPE_WIRED_HEADPHONES (4) and TYPE_WIRED_HEADSET (3) are eligible.
     *
     * Returns the first matching [AudioDeviceInfo] from [devices], or null when neither type
     * is present. The input list may contain any device type; non-wired types are ignored.
     *
     * AudioDeviceInfo.TYPE_WIRED_HEADPHONES = 4 (SDK constant — symbolic usage preferred).
     * AudioDeviceInfo.TYPE_WIRED_HEADSET    = 3 (SDK constant).
     * AudioDeviceInfo.TYPE_USB_HEADSET      = 22 (USB-C dongle — excluded by design).
     */
    internal fun pickWiredDevice(devices: List<AudioDeviceInfo>): AudioDeviceInfo? { // JVM-testable seam
        return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
        // Explicit: TYPE_USB_HEADSET (22) is never returned — it matches neither condition above.
    }

    /**
     * Same logic as [pickWiredDevice] operating on device-type integers instead of [AudioDeviceInfo]
     * instances — exists purely for tests that cannot construct [AudioDeviceInfo] without Robolectric.
     *
     * Delegates to [Companion.pickWiredDeviceType] so the logic is single-sourced in the companion
     * and unit tests can call [HereticalSessionFactory.pickWiredDeviceType] directly without
     * constructing a factory instance.
     *
     * NEVER call from production code. Production callers use [pickWiredDevice].
     *
     * Returns null when neither TYPE_WIRED_HEADPHONES (4) nor TYPE_WIRED_HEADSET (3) is present.
     * TYPE_USB_HEADSET (22) and all other types are silently excluded (partition invariant).
     */
    @Suppress("VisibleForTests")
    internal fun pickWiredDeviceType(types: List<Int>): Int? = // delegates to companion
        Companion.pickWiredDeviceType(types)

    /**
     * Same logic as the production [resolveBuiltinSpeaker] operating on device-type integers
     * instead of [AudioDeviceInfo] instances — exists purely for tests that cannot construct
     * [AudioDeviceInfo] without Robolectric.
     *
     * Delegates to [Companion.pickSpeakerDeviceType] so the logic is single-sourced in the
     * companion and unit tests can call [HereticalSessionFactory.pickSpeakerDeviceType] directly
     * without constructing a factory instance.
     *
     * NEVER call from production code. Production callers use [resolveBuiltinSpeaker].
     *
     * Returns null when neither TYPE_BUILTIN_SPEAKER (2) nor TYPE_BUILTIN_SPEAKER_SAFE (24) is
     * present; the caller ([resolveBuiltinSpeaker]) returns null → factory rejects with
     * [RejectionReason.SPEAKER_DEVICE_NOT_FOUND].
     */
    @Suppress("VisibleForTests")
    internal fun pickSpeakerDeviceType(types: List<Int>): Int? = // delegates to companion
        Companion.pickSpeakerDeviceType(types)

    /**
     * Resolve the [AudioDeviceInfo] for the user-selected wired headphone output.
     *
     * Scans output devices for [AudioDeviceInfo.TYPE_WIRED_HEADPHONES] (preferred — pure
     * playback) then [AudioDeviceInfo.TYPE_WIRED_HEADSET]. Returns null when neither is found.
     *
     * **PARTITION INVARIANT:** never returns [AudioDeviceInfo.TYPE_USB_HEADSET] (22) — that type
     * is a USB-C dongle DAC and is served by the USB-shared road, not the wired road.
     *
     * Mirrors [resolveBuiltinSpeaker]: filters by device type, not by id. The concrete type
     * selection logic is delegated to [pickWiredDevice] for JVM-testability.
     */
    private fun resolveWiredHeadset(): AudioDeviceInfo? {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        return pickWiredDevice(outputs)
    }

    /**
     * Resolve a USB audio output [AudioDeviceInfo] by [productName].
     *
     * Used as a fallback when [resolveAudioDeviceInfo] by deviceId fails because the USB device
     * was reconnected and the session-volatile id has changed. Scans only
     * [AudioDeviceInfo.TYPE_USB_DEVICE] and [AudioDeviceInfo.TYPE_USB_HEADSET] outputs.
     *
     * Returns the first match by [productName] equality, or null if the device is no longer
     * connected. The caller logs appropriately; this method does not log.
     */
    private fun resolveUsbDeviceByName(productName: String): AudioDeviceInfo? {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { info ->
                (info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    info.type == AudioDeviceInfo.TYPE_USB_HEADSET) &&
                    info.productName.toString() == productName
            }
    }

    /**
     * Publish a rejection event via the injected [dispatchEvent] lambda.
     *
     * Charter §VI Anti-Pattern 1: no silent fallback — every rejection is named and dispatched.
     */
    private fun publishRejection(message: String) {
        try {
            dispatchEvent(HereticalPipelineEvent.SessionRejected(message))
        } catch (t: Throwable) {
            Log.e(TAG, "publishRejection: dispatchEvent threw — event channel suppressed", t)
        }
    }
}

// ── Passthrough-swap seam — see ResolvePassthroughSource.kt ─────────────────────────────
// PassthroughSwapResult and resolvePassthroughSource are declared in
// ResolvePassthroughSource.kt (a separate file so the JVM class
// ResolvePassthroughSourceKt is addressable by PenitentGate8ReconnectTest test 8).

// resolvePassthroughSource is in ResolvePassthroughSource.kt
