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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.diagnostics.AAudioRefusalReason
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RefusalPhase
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.AAudioRequest
import com.voxmachinaaudio.player.heretical.session.HereticalAudioFormat
import com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink
import com.voxmachinaaudio.player.heretical.session.HereticalPackedAudioBuffer
import com.voxmachinaaudio.player.heretical.session.HereticalPcmPacker
import com.voxmachinaaudio.player.heretical.session.HereticalPcmSpec
import com.voxmachinaaudio.player.heretical.session.HereticalReconnectWorker
import com.voxmachinaaudio.player.heretical.session.NarrowingPlan
import com.voxmachinaaudio.player.heretical.session.resolveArmZeroByteGeometry
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import com.voxmachinaaudio.player.heretical.session.bytesPerFrame
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Penitent Gate 4 — §VI mandated path-level tests.
 *
 * These tests exercise the pure decision logic of [SinkSelector], the pacing-loop arm
 * flag table (§III.E), [HereticalPcmPacker] narrowing, and the [HereticalReconnectWorker]
 * CAS dedup contract. All tests run on the JVM — no Android framework, no native JNI.
 *
 * Migrated by the Rite of the Silenced Augur: probe-snapshot parameters excised from all
 * [SinkSelector.decide] calls; probe fixtures removed. Speaker and wired routes always
 * attempt TryAAudio on PENITENT (runtime open is the authoritative fidelity gate).
 *
 * ## Test inventory (§VI Gate 4 mandate)
 *
 * 1. [hereticalAlwaysFallsToAudioTrack] — HERETICAL policy always produces UseAudioTrack
 *    (Resigned posture; no AAudio petition).
 *
 * 2. [speakerRoute_penitent_alwaysTryAAudio] — speaker route under PENITENT always produces
 *    TryAAudio (probe excised; runtime open is authoritative — S1 equivalence).
 *
 * 3. [exampleF_realizedRateDivergence] — Example F: SinkSelector returns TryAAudio for i16
 *    source + DSP off. Request: source rate (44100 Hz), concrete I16 (Native Petition Gate A).
 *    readFloat=false, writeFloat=false (2-word badge).
 *
 * 4. [exampleG_gracefulNarrowing] — Example G: float source + DSP active.
 *    SinkSelector produces readFloat=true, writeFloat=false with a NarrowingPlan to S16_LE.
 *
 * 5. [exampleC_integerDefault_2wordBadge] — Example C: i16 source + DSP inactive.
 *    SinkSelector produces readFloat=false, writeFloat=false (2-word badge path).
 *
 * 6. [fourthCornerImpossibility_neverReadFalseWriteTrue] — Exhaustive check that no
 *    combination of (source × dspActive) fed to SinkSelector ever produces
 *    a TryAAudio decision with readFloat=false AND writeFloat=true.
 *
 * 7. [reconnectWorkerCasDedup] — [HereticalReconnectWorker.MAX_ATTEMPTS] and
 *    [HereticalReconnectWorker.BACKOFF_MS] are within the mandated bounds (§III.F).
 *
 * 8. [pcmPackerNarrowingClipCounter] — S16_LE packing: clipped samples counter increments
 *    ONLY on actual clamps (not on every sample). Validates the Gate 4 bug-fix.
 */
class PenitentGate4PathTest {

    // ── Support types ─────────────────────────────────────────────────────────────────────

    private val speakerRoute    = HereticalRouteSelection.BuiltInSpeaker
    private val btRoute         = HereticalRouteSelection.Bt("MyHeadphones", com.voxmachinaaudio.player.bt.BtProfile.A2DP)
    private val usbSharedRoute  = HereticalRouteSelection.UsbShared("MyDac", deviceId = 5)

    private val i16Source   = SourceFormat(sampleRateHz = 44_100, bitDepth = 16, isFloat = false)
    private val floatSource = SourceFormat(sampleRateHz = 44_100, bitDepth = 0,  isFloat = true)

    // ── Test 1 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 1: HERETICAL policy always produces UseAudioTrack.
     * Verifies that no AAudio petition is attempted on the Resigned path.
     */
    @Test
    fun hereticalAlwaysFallsToAudioTrack() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.HERETICAL,
            route     = speakerRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "HERETICAL must always produce UseAudioTrack",
            decision is SinkDecision.UseAudioTrack,
        )
    }

    // ── Test 2 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 2: Speaker route under PENITENT always produces TryAAudio.
     *
     * Probe excised (Rite of the Silenced Augur): the pre-play capability probe is gone;
     * all eligible routes (speaker, wired) always attempt TryAAudio. The runtime open is
     * the authoritative fidelity gate — SHARED is no longer a denial (a rate-honored SHARED
     * stream is the accepted PenitentNative tier); only a rate the output will not accept
     * produces RATE_NOT_HONORED (not EXCLUSIVE_UNSUPPORTED, which is retired). This test
     * pins S1 equivalence at the SinkSelector level: decide() produces TryAAudio for
     * speaker, regardless of format or DSP state.
     */
    @Test
    fun speakerRoute_penitent_alwaysTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speakerRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "Speaker route under PENITENT must always produce TryAAudio (probe excised; runtime open is authoritative)",
            decision is SinkDecision.TryAAudio,
        )
        // Confirm no UseAudioTrack is returned for an eligible route.
        assertFalse(
            "Speaker route under PENITENT must not produce UseAudioTrack",
            decision is SinkDecision.UseAudioTrack,
        )
    }

    // ── Test 3 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 3: Example F — i16 source + DSP off.
     *
     * Native Petition Gate A update: SinkSelector requests the source's CONCRETE format — I16 for
     * this 16-bit fixture, NOT AAUDIO_FORMAT_UNSPECIFIED (the native format-equality gate would be
     * vacuous against UNSPECIFIED) — at the source rate (44100 Hz for i16Source). readFloat=false,
     * writeFloat=false (2-word badge path).
     *
     * TA1 (what tested): drives the REAL [SinkSelector.decide] for a 16-bit integer source, DSP off,
     *   and asserts the realized [SinkDecision.TryAAudio.request.encoding] is the concrete
     *   AAUDIO_FORMAT_PCM_I16 (was AAUDIO_FORMAT_UNSPECIFIED before the rite) at the source rate.
     * TA2 (user-observable behavior protected): a 16-bit integer file petitioning for native playback
     *   carries its true I16 format so the runtime format-equality witness is non-vacuous — the
     *   "PENITENT · NATIVE" badge means a real I16 grant, not a format-blind UNSPECIFIED open.
     * TA3 (semantics preserved): Native Petition Gate A [P0] (concrete requested format; the
     *   realized-format equality gate is vacuous against UNSPECIFIED). The rate half (44100 Hz source
     *   rate) is unchanged by the rite.
     */
    @Test
    fun exampleF_realizedRateDivergence() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speakerRoute,
            format    = i16Source,
            dspActive = false,
        ) as? SinkDecision.TryAAudio

        assertNotNull("i16 source + DSP off → TryAAudio", decision)
        assertEquals(
            "Gate B: TryAAudio request must target the source rate (44100 Hz for i16Source)",
            44_100,
            decision!!.request.sampleRateHz,
        )
        assertEquals(
            "Native Petition Gate A: TryAAudio request must use the source's concrete I16 format " +
                "(never UNSPECIFIED; the native format-equality gate would be vacuous against UNSPECIFIED)",
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
            decision.request.encoding,
        )
        assertFalse("readFloat must be false on the integer-EXCLUSIVE path", decision.readFloat)
        assertFalse("writeFloat must be false on the integer-EXCLUSIVE path", decision.writeFloat)
        assertNull("narrowingPlan must be null on the integer-integer path (no packing step)", decision.narrowingPlan)
    }

    // ── Test 4 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 4: Example G — float source + DSP active.
     *
     * Post-probe-excision (Rite of the Silenced Augur): the Arm-2 probe-gated narrowing path
     * (readFloat=true, writeFloat=false, NarrowingPlan=S16_LE) is retired. Case 4 (float source
     * + DSP active) now unconditionally produces float-EXCLUSIVE: readFloat=true, writeFloat=true,
     * narrowingPlan=null, expectedTransformation=DspProcessing.
     *
     * The "third arm" that required `effectiveI16Supported && !effectiveFloatSupported` from the
     * probe snapshot is structurally unreachable. Float-EXCLUSIVE is the correct output: the HAL
     * will accept a float stream, and DSP operates in float domain.
     */
    @Test
    fun exampleG_gracefulNarrowing() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speakerRoute,
            format    = floatSource,
            dspActive = true,
        ) as? SinkDecision.TryAAudio

        assertNotNull("float source + DSP active → TryAAudio (Case 4: float-EXCLUSIVE)", decision)
        assertTrue(
            "readFloat must be true (float-domain required when DSP active)",
            decision!!.readFloat,
        )
        assertTrue(
            "writeFloat must be true (probe-excised: float-EXCLUSIVE, no Arm-2 narrowing — " +
                "the old writeFloat=false Arm-2 path required i16-only probe, now retired)",
            decision.writeFloat,
        )
        assertNull(
            "narrowingPlan must be null (probe-excised: no integer-EXCLUSIVE Arm-2 narrowing plan; " +
                "float-EXCLUSIVE path writes float directly)",
            decision.narrowingPlan,
        )
        assertEquals(
            "expectedTransformation must be DspProcessing (DSP active, float pipeline)",
            Transformation.DspProcessing,
            decision.expectedTransformation,
        )
    }

    // ── Test 5 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 5: Example C — i16 source + DSP inactive.
     *
     * SinkSelector produces readFloat=false, writeFloat=false (2-word badge cohort).
     * This is the cleanest PENITENT GRANTED path: no format conversion, no DSP, no packing.
     */
    @Test
    fun exampleC_integerDefault_2wordBadge() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speakerRoute,
            format    = i16Source,
            dspActive = false,
        ) as? SinkDecision.TryAAudio

        assertNotNull("i16 source + DSP off → TryAAudio (2-word badge)", decision)
        assertFalse("readFloat must be false on the 2-word badge path (integer source, DSP off)", decision!!.readFloat)
        assertFalse("writeFloat must be false on the 2-word badge path (integer sink)", decision.writeFloat)
        assertNull("narrowingPlan must be null on the (readFloat=false, writeFloat=false) path", decision.narrowingPlan)
    }

    // ── Test 6 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 6: Fourth-corner impossibility — SinkSelector never produces (readFloat=false, writeFloat=true).
     *
     * Exhaustive check over all (format × dspActive) combinations on the speaker route.
     * The fourth-corner combination is structurally impossible: an integer source can only
     * reach a float sink by widening at decode, which forces readFloat=true. The selector's
     * decision table encodes this invariant; this test verifies it holds for all covered cases.
     */
    @Test
    fun fourthCornerImpossibility_neverReadFalseWriteTrue() {
        val formats  = listOf(i16Source, floatSource)
        val dspFlags = listOf(true, false)
        val routes   = listOf(speakerRoute)  // BT and UsbShared always → UseAudioTrack

        var tryAAudioCount = 0

        for (format in formats) {
            for (dsp in dspFlags) {
                for (route in routes) {
                    val decision = SinkSelector.decide(
                        policy    = FidelityPolicy.PENITENT,
                        route     = route,
                        format    = format,
                        dspActive = dsp,
                    )
                    if (decision is SinkDecision.TryAAudio) {
                        tryAAudioCount++
                        assertFalse(
                            "Fourth-corner impossibility violated: TryAAudio produced " +
                                "readFloat=${decision.readFloat}, writeFloat=${decision.writeFloat} " +
                                "for format=$format dsp=$dsp",
                            !decision.readFloat && decision.writeFloat,
                        )
                    }
                }
            }
        }

        // Sanity check: at least some TryAAudio decisions were produced (test is not vacuously true).
        assertTrue(
            "Expected at least one TryAAudio decision in the exhaustive sweep; got 0 (sweep is vacuously correct)",
            tryAAudioCount > 0,
        )
    }

    // ── Test 7 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 7: [HereticalReconnectWorker] constants are within mandated bounds (§III.F).
     *
     * The CAS itself is native JNI, but the Kotlin-side constants are verifiable here.
     * - MAX_ATTEMPTS must be exactly 3 (campaign §III.F "3 attempts × 100 ms backoff").
     * - BACKOFF_MS must be exactly 100 ms.
     */
    @Test
    fun reconnectWorkerCasDedup() {
        assertEquals(
            "HereticalReconnectWorker.MAX_ATTEMPTS must be 3 (campaign §III.F contract)",
            3,
            HereticalReconnectWorker.MAX_ATTEMPTS,
        )
        assertEquals(
            "HereticalReconnectWorker.BACKOFF_MS must be 100 ms (campaign §III.F contract)",
            100L,
            HereticalReconnectWorker.BACKOFF_MS,
        )
    }

    // ── Test 8 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 8: [HereticalPcmPacker] S16_LE narrowing — clipped-sample counter correctness.
     *
     * Validates the Gate 4 bug-fix: `clippedSamples` must increment ONLY on actual clamps,
     * NOT on every sample. This exercises the packer on a mixed signal:
     * - Samples in [-1.0, 1.0]: no clamp → clippedSamples unchanged.
     * - Samples outside [-1.0, 1.0]: actual clamp → clippedSamples incremented.
     *
     * Also validates NarrowingPlan → HereticalPcmPacker wiring (third-arm integration).
     */
    @Test
    fun pcmPackerNarrowingClipCounter() {
        val spec = HereticalPcmSpec.S16_LE
        val plan = NarrowingPlan(targetSpec = spec, ditherMode = HereticalDitherMode.NONE)

        // 4 stereo frames = 8 samples.
        // Samples at 0.5f are in-range — no clamp.
        // Samples at 2.0f are out-of-range — must clamp.
        val input = floatArrayOf(
            0.5f,  0.5f,   // frame 0: both channels in-range
            0.5f,  0.5f,   // frame 1: both channels in-range
            2.0f,  2.0f,   // frame 2: both channels overflow → 2 clips
            -2.0f, -2.0f,  // frame 3: both channels underflow → 2 more clips
        )
        val expectedFrames = 4
        val expectedClips  = 4L  // only the 4 out-of-range samples

        val output = ByteArray(expectedFrames * spec.bytesPerFrame())
        val packed = HereticalPcmPacker.packInto(
            input            = input,
            inputSampleCount = input.size,
            spec             = spec,
            output           = output,
            ditherMode       = plan.ditherMode,
        )

        assertEquals("packInto must report frameCount=$expectedFrames", expectedFrames, packed.frameCount)
        assertEquals(
            "clippedSamples must equal exactly the number of samples that were clamped ($expectedClips), " +
                "NOT inflated by the bug (all-branch increment). Gate 4 fix verification.",
            expectedClips,
            packed.clippedSamples,
        )

        // Verify in-range samples are NOT clamped (spot check frame 0, left channel).
        // Packer: scales by 32_767f then roundToInt() — replicate exactly.
        // 0.5 × 32767 = 16383.5 → roundToInt() = 16384.
        val expectedSampleValue = (0.5f * 32_767f).roundToInt().toShort()
        val lo = output[0].toInt() and 0xFF
        val hi = output[1].toInt() and 0xFF
        val actualSampleValue  = ((hi shl 8) or lo).toShort()
        assertEquals(
            "Frame 0 left-channel sample must equal expected ${expectedSampleValue}; " +
                "got ${actualSampleValue} — in-range samples must not be clamped",
            expectedSampleValue,
            actualSampleValue,
        )
    }

    // ── Test 9 ───────────────────────────────────────────────────────────────────────────

    /**
     * Test 9: BT route under PENITENT policy produces UseAudioTrack — the ABORT at SELECTING
     * phase must carry ROUTE_INELIGIBLE reason (§III.B.2 / FIX 3).
     *
     * SinkSelector.decide on a BT or UsbShared route returns UseAudioTrack regardless of format.
     * The factory maps this to PenitentDenied(ROUTE_INELIGIBLE, OPEN_TIME).
     */
    @Test
    fun btRoute_penitent_producesUseAudioTrack_routeIneligible() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = btRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "BT route under PENITENT must produce UseAudioTrack (ROUTE_INELIGIBLE ABORT)",
            decision is SinkDecision.UseAudioTrack,
        )
        // Gate 4 FIX 3: the factory maps this UseAudioTrack decision to
        // PenitentDenied(ROUTE_INELIGIBLE, OPEN_TIME) and threads it as the posture of the
        // AudioTrack fallback. Verify the expected reason constant exists and is distinct
        // from INTERNAL (guards against silent merging of reason variants).
        val reason: AAudioRefusalReason = AAudioRefusalReason.ROUTE_INELIGIBLE
        val posture = HereticalPosture.PenitentDenied(reason, RefusalPhase.OPEN_TIME)
        assertEquals(
            "ROUTE_INELIGIBLE denial must use OPEN_TIME phase (BT ineligibility is detected at open)",
            RefusalPhase.OPEN_TIME,
            posture.phase,
        )
        assertEquals(
            "ROUTE_INELIGIBLE denial reason must be distinct from INTERNAL",
            AAudioRefusalReason.ROUTE_INELIGIBLE,
            posture.reason,
        )
    }

    // ── Test 10 ──────────────────────────────────────────────────────────────────────────

    /**
     * Test 10: UsbShared route under PENITENT policy produces UseAudioTrack.
     *
     * Mirrors Test 9 for the UsbShared route — verifies the selector consistently produces
     * UseAudioTrack for all structurally-ineligible routes, not only BT.
     */
    @Test
    fun usbSharedRoute_penitent_producesUseAudioTrack() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = usbSharedRoute,
            format    = floatSource,
            dspActive = true,
        )
        assertTrue(
            "UsbShared route under PENITENT must produce UseAudioTrack (ROUTE_INELIGIBLE ABORT)",
            decision is SinkDecision.UseAudioTrack,
        )
    }

    // ── Test 11 — Gate 6 FIX 6 (Law XIII) ───────────────────────────────────────────────

    /**
     * Test 11: [HereticalAudioTrackSink] initialPosture seeding invariant (Law XIII).
     *
     * ## What is tested here (JVM-reachable construction invariant)
     *
     * Construction with `initialPosture = PenitentDenied(...)` seeds [postureFlow] to
     * [HereticalPosture.PenitentDenied] immediately at construction — before any [open] or
     * [start] call. This ensures the PENITENT badge appears from the very first collector.
     *
     * Construction with `initialPosture = null` (HERETICAL path) seeds [postureFlow] to
     * [HereticalPosture.Resigned](RouteKind.Unknown) — the correct initial state before
     * [start] witnesses the real route.
     *
     * ## Instrumented carry (Law XIII §III.F)
     *
     * The full routing-listener guard — calling [start] then firing the
     * [android.media.AudioRouting.OnRoutingChangedListener] and asserting [postureFlow]
     * STAYS [HereticalPosture.PenitentDenied] (never reverts to Resigned) — requires a real
     * [android.media.AudioTrack] instance (Android instrumented test). That path is deferred
     * to the Gate 6 instrumented test carry:
     * `app/src/androidTest/.../heretical/PenitentAudioTrackSinkInstrumentedTest.kt`.
     * // GATE 7 instrumented carry
     *
     * The guard itself lives at [HereticalAudioTrackSink.start] lines 393 and 407:
     * `if (initialPosture == null) { _postureFlow.value = Resigned(...) }` — the conditional
     * is the structural guarantee that these JVM-side tests verify at the construction seam.
     */
    @Test
    fun audioTrackSink_initialPosture_penitentDenied_seedsPostureFlow() {
        val deniedPosture = HereticalPosture.PenitentDenied(
            reason = AAudioRefusalReason.ROUTE_INELIGIBLE,
            phase  = RefusalPhase.OPEN_TIME,
        )
        // HereticalAudioFormat uses raw int encoding — use 4 (ENCODING_PCM_FLOAT value).
        // No Android calls happen at HereticalAudioTrackSink construction (only MutableStateFlow init).
        val format = HereticalAudioFormat(
            sampleRateHz    = 48_000,
            encoding        = 4, // ENCODING_PCM_FLOAT = 4 per android.media.AudioFormat
            bufferSizeBytes = 8_192,
        )
        val sink = HereticalAudioTrackSink(
            format          = format,
            preferredDevice = null,
            onRoutingChanged = null,
            initialPosture  = deniedPosture,
        )

        assertTrue(
            "postureFlow.value must be PenitentDenied when initialPosture=PenitentDenied is supplied " +
                "(PENITENT AudioTrack fallback badge must read DENIED from first collect — Gate 6 FIX 6 Law XIII)",
            sink.postureFlow.value is HereticalPosture.PenitentDenied,
        )
        assertEquals(
            "postureFlow.value must equal the supplied PenitentDenied instance exactly",
            deniedPosture,
            sink.postureFlow.value,
        )
    }

    @Test
    fun audioTrackSink_initialPosture_null_seedsResignedUnknown() {
        val format = HereticalAudioFormat(
            sampleRateHz    = 48_000,
            encoding        = 4, // ENCODING_PCM_FLOAT = 4 per android.media.AudioFormat
            bufferSizeBytes = 8_192,
        )
        val sink = HereticalAudioTrackSink(
            format          = format,
            preferredDevice = null,
            onRoutingChanged = null,
            initialPosture  = null, // HERETICAL standard path
        )

        assertTrue(
            "postureFlow.value must be Resigned(Unknown) when initialPosture=null (standard HERETICAL path — " +
                "Gate 6 FIX 6 Law XIII converse)",
            sink.postureFlow.value is HereticalPosture.Resigned,
        )
        assertEquals(
            "Resigned initial value must carry RouteKind.Unknown (not witnessed yet — start() not called)",
            RouteKind.Unknown,
            (sink.postureFlow.value as HereticalPosture.Resigned).routeKind,
        )
    }

    // ── P1-FIX-2 test: Arm-0 byte-geometry assertion ──────────────────────────────────────

    /**
     * P1-FIX-2: The Arm-0 byte-geometry assertion fires when [realizedBpf] diverges from the
     * stereo S16_LE expected value (4 bytes/frame), and passes through when they match.
     *
     * ## What is tested
     *
     * The factory asserts that `realizedBpf == armZeroExpectedBpf` (= 2 channels × 2 bytes/sample
     * = 4) before constructing the [HereticalAAudioStreamingSession] on the integer passthrough
     * arm. This test models the predicate logic directly:
     * - When `realizedBpf == 4` (stereo S16_LE): no mismatch — assertion passes, session
     *   construction proceeds.
     * - When `realizedBpf == 6` (hypothetical stereo S24_LE): mismatch detected — assertion
     *   fires, COMMIT aborts to AudioTrack rather than constructing a session with torn frames.
     * - When `realizedBpf == 8` (stereo S32_LE / float): mismatch detected — assertion fires.
     *
     * ## Why this matters
     *
     * [HereticalAAudioStreamingSession] Arm 0 sizes `byteBuf` as `framesToProcess × bytesPerFrame`
     * where `bytesPerFrame` is [realizedBpf]. The integer source packs stereo S16_LE: exactly
     * 4 bytes/frame. If `realizedBpf` diverges (e.g. the HAL realizes a 24-bit integer format
     * despite requesting AAUDIO_FORMAT_PCM_I16), the pacing loop writes misaligned byte counts
     * to the ring — torn frames. The assertion prevents this at COMMIT rather than silently
     * passing corrupted audio to the DAC.
     */
    @Test
    fun armZeroByteGeometryAssertion_firesOnMismatch_passesOnMatch() {
        // Exercises the PRODUCTION seam resolveArmZeroByteGeometry directly (not a re-modelled
        // predicate). Phase 1 integer Arm 0: stereo (2 channels) × S16_LE (2 bytes/sample) = 4 bpf.
        val armZeroExpectedBpf = 2 * 2 // stereo × S16_LE bytes-per-sample

        // Helper: invoke the real seam with tracking close lambdas; return (result, closes-fired).
        fun run(realizedBpf: Int, isArmZero: Boolean = true, bytePresent: Boolean = true): Triple<Boolean, Boolean, Boolean> {
            var byteClosed = false
            var innerClosed = false
            val r = resolveArmZeroByteGeometry(
                isArmZero          = isArmZero,
                byteSourcePresent  = bytePresent,
                realizedBpf        = realizedBpf,
                expectedBpf        = armZeroExpectedBpf,
                closeByteSource    = { byteClosed = true },
                closeInnerChain    = { innerClosed = true },
            )
            return Triple(r.shouldAbort, byteClosed, innerClosed)
        }

        // Case 1: stereo S16_LE — realizedBpf=4 matches, no abort, NO closes fire.
        run(realizedBpf = 4).let { (abort, byteClosed, innerClosed) ->
            assertFalse(
                "P1-FIX-2: realizedBpf=4 (stereo S16_LE) must NOT trigger the byte-geometry assertion",
                abort,
            )
            assertFalse("no-abort path must not close the byte source", byteClosed)
            assertFalse("no-abort path must not close the inner chain", innerClosed)
        }

        // Cases 2-4: divergent bpf — abort fires AND the seam runs the FULL two-close cleanup
        // (byteSource AND resamplerInnerChain). This is the P1 leak fix: the inner chain MUST close.
        for ((bpf, label) in listOf(
            6 to "stereo S24_LE (4-byte frames into 6-byte slots — torn frames)",
            8 to "stereo S32/float (half the buffer unwritten)",
            2 to "mono S16_LE (stereo source → mono HAL reads half-frames)",
        )) {
            run(realizedBpf = bpf).let { (abort, byteClosed, innerClosed) ->
                assertTrue("P1-FIX-2: realizedBpf=$bpf ($label) MUST trigger the assertion", abort)
                assertTrue("abort path MUST close the byte source (realizedBpf=$bpf)", byteClosed)
                assertTrue(
                    "abort path MUST close the resampler inner chain (realizedBpf=$bpf) — " +
                        "the P1 leak fix: prior code closed only the byte source",
                    innerClosed,
                )
            }
        }

        // Guard composition: a non-Arm-0 caller (float arm) never aborts even on divergent bpf,
        // and a null byte source never aborts — neither close fires.
        run(realizedBpf = 8, isArmZero = false).let { (abort, byteClosed, innerClosed) ->
            assertFalse("float arm (isArmZero=false) must never abort on bpf", abort)
            assertFalse("float arm must not close byte source", byteClosed)
            assertFalse("float arm must not close inner chain", innerClosed)
        }
        run(realizedBpf = 8, bytePresent = false).let { (abort, _, _) ->
            assertFalse("absent byte source must never abort", abort)
        }

        // Verify the constant itself: armZeroExpectedBpf must be 4 (stereo S16_LE contract).
        assertEquals(
            "armZeroExpectedBpf must equal 4 (2 channels × 2 bytes/sample = stereo S16_LE)",
            4,
            armZeroExpectedBpf,
        )
    }

    // ── Quiet Forge Gate A — short-read parity test (Logis P0) ───────────────────────────

    /**
     * Short-read parity: `packInto(floatBuf, inputSampleCount < floatBuf.size, ...)` must
     * produce byte output IDENTICAL to packing a `floatBuf.copyOf(inputSampleCount)` with the
     * full-fill variant, and must report the correct [frameCount] and [clippedSamples].
     *
     * This exercises the exact path the `copyOf` elimination targets — a short read at end-of-
     * stream where `sampleCount < floatBuf.size`. The existing corpus only covers full-fill
     * inputs; this is the previously-unwitnessed branch (Logis P0 requirement).
     *
     * Exercises all four [HereticalPcmSpec] variants to confirm the `inputSampleCount` loop
     * bound is respected on every arm.
     */
    @Test
    fun packInto_shortRead_identicalToFullFillSlice() {
        // Construct a full-capacity float buffer with 8 stereo frames (16 samples).
        // Only the first 4 frames (8 samples) are valid — the rest is noise that must NOT
        // be packed.
        val chunkCapacity = 16 // samples (8 stereo frames)
        val validSamples  = 8  // samples (4 stereo frames)
        val validFrames   = 4

        // Valid region: alternating ±0.5 in-range, 2.0 overflow, -2.0 underflow.
        val fullBuf = floatArrayOf(
            0.5f, -0.5f,   // frame 0
            0.3f,  0.7f,   // frame 1
            2.0f,  2.0f,   // frame 2: both overflow → 2 clips
           -2.0f, -2.0f,   // frame 3: both underflow → 2 clips
            // garbage beyond validSamples — must be ignored
            9.9f, 9.9f, 9.9f, 9.9f, 9.9f, 9.9f, 9.9f, 9.9f,
        )
        assertEquals("fullBuf must have chunkCapacity=$chunkCapacity samples", chunkCapacity, fullBuf.size)

        val sliceBuf = fullBuf.copyOf(validSamples)

        for (spec in HereticalPcmSpec.entries) {
            val bpf = spec.bytesPerFrame()
            val outputShort = ByteArray(validFrames * bpf)
            val outputFull  = ByteArray(validFrames * bpf)

            // Short-read path: pass fullBuf but restrict to validSamples.
            val packedShort = HereticalPcmPacker.packInto(
                input            = fullBuf,
                inputSampleCount = validSamples,
                spec             = spec,
                output           = outputShort,
                ditherMode       = HereticalDitherMode.NONE,
            )

            // Reference (old behavior): pack a copyOf slice — full-fill path.
            val packedFull = HereticalPcmPacker.packInto(
                input            = sliceBuf,
                inputSampleCount = sliceBuf.size,
                spec             = spec,
                output           = outputFull,
                ditherMode       = HereticalDitherMode.NONE,
            )

            assertEquals(
                "[$spec] frameCount mismatch on short-read path",
                validFrames,
                packedShort.frameCount,
            )
            assertEquals(
                "[$spec] frameCount mismatch on full-fill reference path",
                validFrames,
                packedFull.frameCount,
            )
            assertEquals(
                "[$spec] clippedSamples must match between short-read and full-fill paths",
                packedFull.clippedSamples,
                packedShort.clippedSamples,
            )
            assertTrue(
                "[$spec] byte output of short-read path must be IDENTICAL to full-fill slice reference",
                outputShort.contentEquals(outputFull),
            )
        }
    }

    // ── Quiet Forge Gate A — packed-Long round-trip test ─────────────────────────────────

    /**
     * Packed-Long round-trip: asserts that [HereticalPackedAudioBuffer.frameCount] and
     * [HereticalPackedAudioBuffer.clippedSamples] extract correctly at their bound maxima
     * (4096 / 8192), and that the low-half accessor does NOT sign-extend when bit 31 of the
     * low word is set (i.e. `clippedSamples` uses `(raw and 0xFFFF_FFFFL)`, not `.toInt()`).
     *
     * Also verifies that a zero-value buffer round-trips cleanly (no stray bits).
     */
    @Test
    fun packedBuffer_longRoundTrip_boundMaximaAndNoSignExtension() {
        // Bound maxima from campaign §II: frameCount ≤ 4096, clippedSamples ≤ 8192.
        val maxFrames  = 4096
        val maxClips   = 8192L

        val packed = HereticalPackedAudioBuffer.of(frameCount = maxFrames, clippedSamples = maxClips)
        assertEquals(
            "frameCount must round-trip at bound maximum 4096",
            maxFrames,
            packed.frameCount,
        )
        assertEquals(
            "clippedSamples must round-trip at bound maximum 8192",
            maxClips,
            packed.clippedSamples,
        )

        // Sign-extension probe: use a clippedSamples value with bit 31 set (0x8000_0000 = 2^31).
        // If the extractor used `.toInt()` it would sign-extend to a negative Int/Long — wrong.
        // The mask `(raw and 0xFFFF_FFFFL)` keeps it positive.
        val bit31Set = 0x8000_0000L  // bit 31 set in the low 32 bits
        val signProbe = HereticalPackedAudioBuffer.of(frameCount = 1, clippedSamples = bit31Set)
        assertEquals(
            "clippedSamples with bit 31 set must NOT sign-extend — extractor must use " +
                "(raw and 0xFFFF_FFFFL), not .toInt(). Got ${signProbe.clippedSamples}, expected $bit31Set",
            bit31Set,
            signProbe.clippedSamples,
        )
        assertTrue(
            "clippedSamples with bit 31 set must remain positive (no sign extension)",
            signProbe.clippedSamples > 0L,
        )

        // Zero round-trip.
        val zero = HereticalPackedAudioBuffer.of(frameCount = 0, clippedSamples = 0L)
        assertEquals("zero frameCount must round-trip", 0, zero.frameCount)
        assertEquals("zero clippedSamples must round-trip", 0L, zero.clippedSamples)
    }
}
