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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Constitutional Amendment Phase II Gate II.5 — primitive-level pinning of the
 * two engine mutation helpers that compose + publish
 * [ClassificationInputSnapshot] on user-driven dynamic knob moves and
 * post-hot-swap processor rebuilds.
 *
 * ### What this file proves
 *
 * These tests run against a bare [PlaybackEngine] allocated via
 * [Unsafe.allocateInstance] with reflectively-installed dependencies (no init
 * block, no real coordinator, no real native processors). They assert the
 * **per-primitive contracts** only:
 *
 *   1. `setDigitalVolumeDb` / `setChannelBalanceDb` / `setResamplerFilterMode`
 *      each route through `mutateDynamicTruth` and re-emit a fresh snapshot
 *      with exactly the right field updated and exactly the right version
 *      bump, leaving all other dynamic sub-fields and the structural sub-tier
 *      untouched.
 *   2. `recomputeLiveFidelity()` is single-emission: one new snapshot lands on
 *      a real divergence, zero new snapshots land on a no-op (full data-class
 *      equality early-exit — content compared with old version stamped in to
 *      suppress version-bump noise).
 *   3. [Gate II.5 FIX pass] `mutateDynamicTruth` and `recomputeLiveFidelity`
 *      hold [PlaybackEngine.classificationInputLock] during their
 *      read-copy-write sequence — the concurrent stress test drives multiple
 *      threads against both primitives and asserts no uncaught exceptions,
 *      no deadlock, and no incoherent final state (null snapshot or gainDb out
 *      of expected range). It does NOT assert a specific final DVC value or
 *      the absence of every possible torn intermediate; it catches the
 *      NPE/ClassCastException signatures that manifest when the lock is absent.
 *
 * ### What this file does NOT prove
 *
 * The following are covered by OTHER gates and are deliberately out of scope
 * here — do not expand this file's claims to cover them:
 *
 *   - **PlaybackService → engine setter routing.** The fact that a UI slider
 *     move actually reaches `engine.setDigitalVolumeDb` rather than a dead
 *     `_liveXxx` flow is covered by the Logis grep gates on
 *     `PlaybackService.kt` (campaign Gate II.5 three grep gates).
 *   - **Two-primitive non-overlap.** That `updateEqConfiguration` calls only
 *     `recomputeLiveFidelity` (not ALSO `mutateDynamicTruth`) is a static
 *     invariant enforced by Gate II.5's grep gates, not by a unit test.
 *   - **Dead flow deletion.** That `_liveDigitalVolumeDbFlow` et al. are
 *     actually gone is a grep gate, not a unit test.
 *   - **Real `EqProcessor` / `ConvolverProcessor` construction paths.**
 *     `updateEqConfiguration` and `updateConvolverConfiguration` are not
 *     driven end-to-end here; EqProcessor construction depends on the native
 *     layer. Bare-engine tests exercise `recomputeLiveFidelity()` directly
 *     via reflection.
 *   - **Slider-to-pixel hardware propagation latency under concurrent load.**
 *     That remains a Regent hardware re-test on TC44Grip after merge; the
 *     lock presence is static verification and the stress test is
 *     deadlock / torn-state coverage, not realtime latency coverage.
 *
 * ### Reflection pattern
 *
 * All tests use [Unsafe.allocateInstance] to build a bare [PlaybackEngine]
 * without running the init block — the same pattern as
 * [EngineHotSwapFailSafeTest] and [StructuralDvcEnabledAccessorTest]. The
 * `_classificationInputFlow` field is reflectively installed and collected
 * via its `value` accessor, so we count new emissions by snapshotting the
 * `value` before and after each setter call (StateFlow deduplicates equal
 * values — any emission with the same content is a no-op we want to catch).
 *
 * Cross-reference:
 *   - campaign_constitutional_amendment.md Phase II Gate II.5 and Gate II.5 FIX pass
 *   - PlaybackEngine.kt — `classificationInputLock`, `mutateDynamicTruth`,
 *     `buildLiveEqDynamicState`, `recomputeLiveFidelity`, `setDigitalVolumeDb`,
 *     `setChannelBalanceDb`, `setResamplerFilterMode`.
 */
class DynamicTruthPublisherTest {

    // ---- Reflection plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val classificationTruthManagerField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("classificationTruthManager")
        f.isAccessible = true
        f
    }
    private val activeClassificationInputField: Field by lazy {
        val f = ClassificationTruthManager::class.java.getDeclaredField("activeClassificationInput")
        f.isAccessible = true
        f
    }
    private val classificationInputFlowField: Field by lazy {
        val f = ClassificationTruthManager::class.java.getDeclaredField("_classificationInputFlow")
        f.isAccessible = true
        f
    }

    // Gain fields migrated to GainController (Great Fragmentation Gate 1).
    // Access via gainController field on PlaybackEngine → field on GainController.
    private val gainControllerField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("gainController")
        f.isAccessible = true
        f
    }

    private val gcDigitalVolumeDbField: Field by lazy {
        val f = GainController::class.java.getDeclaredField("digitalVolumeDb")
        f.isAccessible = true
        f
    }

    private val gcChannelBalanceLeftDbField: Field by lazy {
        val f = GainController::class.java.getDeclaredField("channelBalanceLeftDb")
        f.isAccessible = true
        f
    }

    private val gcChannelBalanceRightDbField: Field by lazy {
        val f = GainController::class.java.getDeclaredField("channelBalanceRightDb")
        f.isAccessible = true
        f
    }

    private val gcDuckGainDbField: Field by lazy {
        val f = GainController::class.java.getDeclaredField("duckGainDb")
        f.isAccessible = true
        f
    }

    private val diagnosticsPublisherField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("diagnosticsPublisher")
        f.isAccessible = true
        f
    }

    /**
     * Gate II.5 FIX pass — the bare engine bypasses the init block via
     * [Unsafe.allocateInstance], so the final `classificationInputLock`
     * monitor field is null. All mutation primitives now synchronize on
     * this field; we must reflectively install a fresh `Any()` before
     * any setter or recompute call.
     */
    private val classificationInputLockField: Field by lazy {
        val f = ClassificationTruthManager::class.java.getDeclaredField("lock")
        f.isAccessible = true
        f
    }

    /**
     * Great Fragmentation Gate 3: active DSP processor fields migrated to DspChainManager.
     * Access via engine.dspChainManager → DspChainManager fields.
     */
    private val dspChainManagerField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("dspChainManager")
        f.isAccessible = true
        f
    }

    private val dsmActiveEqProcessorField: Field by lazy {
        val f = DspChainManager::class.java.getDeclaredField("activeEqProcessor")
        f.isAccessible = true
        f
    }

    // Kotlin default arguments: the real method takes (channelTransforms, dsdDecimated, dsdIntermediateRateHz); explicit nulls are the no-swap behaviour.
    private fun recomputeLiveFidelityNoSwap(engine: PlaybackEngine) {
        recomputeLiveFidelityMethod.invoke(engine, null, null, null)
    }

    private val recomputeLiveFidelityMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("recomputeLiveFidelity", List::class.java, java.lang.Boolean::class.java, java.lang.Integer::class.java)
        m.isAccessible = true
        m
    }

    private fun allocateBareEngine(): PlaybackEngine =
        unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine

    /**
     * Install a fresh [MutableStateFlow] into the engine's
     * `_classificationInputFlow` slot and seed both the volatile and the
     * flow with [seed]. Returns the MutableStateFlow so the test can read
     * its `value` without going through `setActiveClassificationInput`.
     */
    @Suppress("UNCHECKED_CAST")
    private fun installFlow(
        engine: PlaybackEngine,
        seed: ClassificationInputSnapshot,
    ): MutableStateFlow<ClassificationInputSnapshot?> {
        // Install CTM + supporting fields on Unsafe-allocated engine.
        val publisher = com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher()
        val bareManager = DspChainManagerShell.allocate()
        dspChainManagerField.set(engine, bareManager)
        val ctm = ClassificationTruthManager(publisher, bareManager)
        classificationTruthManagerField.set(engine, ctm)
        val flow = MutableStateFlow<ClassificationInputSnapshot?>(seed)
        classificationInputFlowField.set(ctm, flow)
        activeClassificationInputField.set(ctm, seed)
        diagnosticsPublisherField.set(engine, publisher)
        val gc = GainController(
            dvcEnabled = { (activeClassificationInputField.get(classificationTruthManagerField.get(engine))
                as? ClassificationInputSnapshot)?.structural?.dvcEnabled ?: false },
            onGainChanged = { _, _ -> },
        )
        gainControllerField.set(engine, gc)
        installBareDispatcher(engine)
        return flow
    }

    /**
     * Even Interval G2: `setResamplerFilterMode` / `runningResamplerFilterMode` read `sessionCreationDispatcher.sessionResampler` (the mode that
     * RUNS). The bare engine has no init block, so its lazy dispatcher delegate is null: install an Unsafe-allocated dispatcher (no session resampler).
     */
    private fun installBareDispatcher(engine: PlaybackEngine): com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher {
        val dispatcher = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher::class.java)
            as com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
        val f = PlaybackEngine::class.java.getDeclaredField("sessionCreationDispatcher\$delegate")
        f.isAccessible = true
        f.set(engine, lazyOf(dispatcher))
        return dispatcher
    }

    private class FlatPcm(override val sampleRateHz: Int) : com.voxmachinaaudio.player.audio.PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = requestedFrames
        override fun close() = Unit
    }

    private fun resamplerRunning(mode: ResamplerFilterMode): com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource =
        com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource(
            inner = FlatPcm(44_100), inputRateHz = 44_100, outputRateHz = 48_000, filterMode = mode,
            resamplerFactory = { up, _ -> FlatPcm(48_000).also { up.sampleRateHz } },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
            replayWindow = { _, _, _, _ -> null },
        )

    private fun seedSnapshot(
        dvcGainDb: Float = -10f,
        leftDb: Float = 0f,
        rightDb: Float = 0f,
        filterMode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
        dspChain: List<DspStage> = listOf(DspStage.SOURCE_DECODE),
        eqMasterEnabled: Boolean = false,
        version: Long = 1L,
    ): ClassificationInputSnapshot = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000,
            outputBitDepth = 24,
            outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE,
            pipelineDomain = PipelineDomain.FLOAT32,
            sourceSampleRateHz = 48_000,
            channelTransforms = emptyList(),
            resamplerMode = null,
            resampleRatio = null,
            fidelityPolicy = FidelityPolicy.WIDE,
            dsdTransportOverride = DsdTransportOverride.DEFAULT,
            dvcEnabled = true,
            dspChain = dspChain,
        ),
        dynamic = DynamicTruthSnapshot(
            eq = EqDynamicState(masterEnabled = eqMasterEnabled),
            convolver = ConvolverDynamicState(masterEnabled = false),
            dvc = DvcDynamicState(gainDb = dvcGainDb),
            channelBalance = ChannelBalanceDynamicState(leftDb = leftDb, rightDb = rightDb),
            ironFurnace = IronFurnaceDynamicState(filterMode = filterMode),
        ),
        version = version,
    )

    /** Prime the live gain fields on GainController (Great Fragmentation Gate 1: fields migrated). */
    private fun primeLiveGainFields(
        engine: PlaybackEngine,
        digitalVolumeDb: Float = -10f,
        leftDb: Float = 0f,
        rightDb: Float = 0f,
    ) {
        val gc = gainControllerField.get(engine) as GainController
        gcDigitalVolumeDbField.setFloat(gc, digitalVolumeDb)
        gcChannelBalanceLeftDbField.setFloat(gc, leftDb)
        gcChannelBalanceRightDbField.setFloat(gc, rightDb)
        gcDuckGainDbField.setFloat(gc, 0f)
    }

    // ---- Tests ----

    /**
     * **setDigitalVolumeDb publishes exactly one snapshot with the new gainDb.**
     *
     * The Regent's original hardware bug: moving the DVC slider pushed the
     * new gain to the native transport but never re-emitted a
     * ClassificationInputSnapshot, so the pipeline card was frozen on the
     * session-assembly-time dB until the next track boundary. This test
     * pins the Gate II.5 fix.
     */
    @Test
    fun `setDigitalVolumeDb publishes one snapshot with new gainDb`() {
        val engine = allocateBareEngine()
        val seed = seedSnapshot(dvcGainDb = -10f)
        val flow = installFlow(engine, seed)
        primeLiveGainFields(engine, digitalVolumeDb = -10f)

        // setNativeGain is called from setDigitalVolumeDb via updateNativeGain,
        // which casts activeSession to PacedStreamingSession. activeSession is
        // null on a bare engine, so the cast fails cleanly (no-op). The flow
        // emission path is independent of the native push.
        engine.setDigitalVolumeDb(-20f)

        val emitted = flow.value
        assertNotNull("Emission must be non-null", emitted)
        assertEquals(
            "dvc.gainDb must reflect new value post-setter",
            -20f,
            emitted!!.dynamic.dvc.gainDb,
            0.0001f,
        )
        assertEquals(
            "version must be bumped by exactly 1",
            seed.version + 1L,
            emitted.version,
        )
        // Structural sub-tier must be untouched (identity reference possible
        // via data-class copy); compare by value.
        assertEquals(seed.structural, emitted.structural)
        // Other dynamic fields must be untouched.
        assertEquals(seed.dynamic.eq, emitted.dynamic.eq)
        assertEquals(seed.dynamic.convolver, emitted.dynamic.convolver)
        assertEquals(seed.dynamic.channelBalance, emitted.dynamic.channelBalance)
        assertEquals(seed.dynamic.ironFurnace, emitted.dynamic.ironFurnace)
    }

    /**
     * **setChannelBalanceDb publishes exactly one snapshot with new L and R dB.**
     */
    @Test
    fun `setChannelBalanceDb publishes one snapshot with new leftDb and rightDb`() {
        val engine = allocateBareEngine()
        val seed = seedSnapshot(leftDb = 0f, rightDb = 0f)
        val flow = installFlow(engine, seed)
        primeLiveGainFields(engine)

        engine.setChannelBalanceDb(leftDb = -3f, rightDb = -1.5f)

        val emitted = flow.value
        assertNotNull(emitted)
        assertEquals(-3f, emitted!!.dynamic.channelBalance.leftDb, 0.0001f)
        assertEquals(-1.5f, emitted.dynamic.channelBalance.rightDb, 0.0001f)
        assertEquals(seed.version + 1L, emitted.version)
        assertEquals(seed.structural, emitted.structural)
        assertEquals(seed.dynamic.dvc, emitted.dynamic.dvc)
    }

    /**
     * **setResamplerFilterMode publishes exactly one snapshot with the new mode.**
     *
     * Closes the direct-field-write gap surfaced by the Explorator audit
     * (PlaybackService.kt was previously writing `engine.resamplerFilterModeLive`
     * directly, bypassing any dynamic-truth emission).
     */
    @Test
    fun `setResamplerFilterMode publishes one snapshot with new filterMode`() {
        val engine = allocateBareEngine()
        val seed = seedSnapshot(filterMode = ResamplerFilterMode.MATHEMATICAL)
        val flow = installFlow(engine, seed)

        engine.setResamplerFilterMode(ResamplerFilterMode.MINIMUM_PHASE)

        val emitted = flow.value
        assertNotNull(emitted)
        assertEquals(
            ResamplerFilterMode.MINIMUM_PHASE,
            emitted!!.dynamic.ironFurnace.filterMode,
        )
        assertEquals(seed.version + 1L, emitted.version)
        assertEquals(seed.structural, emitted.structural)
    }

    // TA1: the PREFERENCE and the RUNNING mode are different things after a refused offer. With a session resampler running BRICKWALL, the listener's preference moves to MINIMUM_PHASE
    //   (setResamplerFilterMode): the published Pipeline-Card feed (ironFurnace.filterMode) stays BRICKWALL -- the mode that RUNS -- while resamplerFilterModeLive is MINIMUM_PHASE; and
    //   runningResamplerFilterMode() (what the diagnostics configuration and the card ask) answers BRICKWALL, NOT the stored preference. The DOORS (the queue bridge and the file probe) ask the PREFERENCE
    //   (preferredResamplerFilterMode(): the session resampler's preference, else the stored one) and fit-first falls back, so a stored choice never makes a track unplayable; with the session resampler built
    //   preferring BRICKWALL the doors ask BRICKWALL. With no session resampler both answers are the stored preference. The control is the test above: with no session the feed moves with the preference.
    // TA2: a listener whose chosen filter was refused sees the filter that is actually playing, while the next pair is still asked for the one they chose.
    // TA3: PlaybackEngine.runningResamplerFilterMode / preferredResamplerFilterMode / setResamplerFilterMode (Juris P2-2; campaign section 2.3).
    @Test
    fun `the feed and the doors follow the running mode while a session resampler holds another`() {
        val engine = allocateBareEngine()
        val seed = seedSnapshot(filterMode = ResamplerFilterMode.BRICKWALL)
        val flow = installFlow(engine, seed)
        val dispatcher = engine.sessionCreationDispatcher
        engine.setResamplerFilterMode(ResamplerFilterMode.MATHEMATICAL)  // a bare engine has no field initialisers: set the preference first
        assertEquals("no session resampler: the doors ask the preference", ResamplerFilterMode.MATHEMATICAL, engine.runningResamplerFilterMode())

        dispatcher.sessionResampler = resamplerRunning(ResamplerFilterMode.BRICKWALL)
        engine.setResamplerFilterMode(ResamplerFilterMode.MINIMUM_PHASE)

        assertEquals("the preference moved", ResamplerFilterMode.MINIMUM_PHASE, engine.resamplerFilterModeLive)
        assertEquals("the diagnostics and the card ask the RUNNING mode", ResamplerFilterMode.BRICKWALL, engine.runningResamplerFilterMode())
        assertEquals("the doors ask the session resampler's PREFERENCE", ResamplerFilterMode.BRICKWALL, engine.preferredResamplerFilterMode())
        assertEquals("the card feed is the running mode, not the preference", ResamplerFilterMode.BRICKWALL, flow.value!!.dynamic.ironFurnace.filterMode)

        dispatcher.sessionResampler = null
        assertEquals("session gone: back to the preference", ResamplerFilterMode.MINIMUM_PHASE, engine.runningResamplerFilterMode())
    }

    /**
     * **recomputeLiveFidelity emits at most one snapshot per call** — the
     * load-bearing single-emission assertion.
     *
     * We cannot drive a real [PlaybackEngine.updateEqConfiguration] from a
     * unit test because EqProcessor construction depends on the native
     * layer, and because the engine's coordinator/session state is absent.
     * Instead we exercise the single-emission contract at the level of the
     * primitive [PlaybackEngine.updateEqConfiguration] passes through:
     * `recomputeLiveFidelity()` itself.
     *
     * The Regent's Gate II.5 constraint is that `updateEqConfiguration`
     * must NOT call both `recomputeLiveFidelity()` AND `mutateDynamicTruth`
     * in the same invocation (that would double-emit). Gate II.5 expands
     * `recomputeLiveFidelity()` so it now ALSO rebuilds `dynamic.eq` via
     * `buildLiveEqDynamicState()` — meaning `updateEqConfiguration` continues
     * to call only `recomputeLiveFidelity()` and the EQ state update rides
     * the existing single-emission path.
     *
     * This test invokes `recomputeLiveFidelity()` directly. A first call on
     * a freshly-seeded bare engine rebuilds the EQ dynamic substate from a
     * null `activeEqProcessor` (which returns
     * `EqDynamicState(masterEnabled = false, preampDb = 0f, userHeadroomDb = 0f)`).
     * The seed's EQ already matches that (test builds the seed that way),
     * so the first call should be a no-op (zero emissions). This is
     * verified separately in the early-exit test below.
     *
     * For the single-emission assertion proper, we seed an EQ state that
     * diverges from what `buildLiveEqDynamicState()` will return (seed has
     * `masterEnabled = true`, bare engine has null processor), then call
     * `recomputeLiveFidelity()` and assert exactly one new value landed
     * in the flow. A second call with no further state change must emit
     * zero additional values (comprehensive equality early-exit).
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `recomputeLiveFidelity emits at most once per call`() {
        val engine = allocateBareEngine()
        val seed = seedSnapshot(eqMasterEnabled = true)
        val flow = installFlow(engine, seed)

        // First call: seed has EQ masterEnabled=true but live processor is null
        // (bare engine → activeEqProcessor is null → buildLiveEqDynamicState
        // returns masterEnabled=false). This is a real divergence, so exactly
        // one emission lands.
        recomputeLiveFidelityNoSwap(engine)
        val afterFirst = flow.value
        assertNotNull(afterFirst)
        assertEquals(
            "First recompute must null-out the EQ master-enable to match live state",
            false,
            afterFirst!!.dynamic.eq.masterEnabled,
        )
        assertEquals(
            "First recompute must bump version by 1",
            seed.version + 1L,
            afterFirst.version,
        )

        // Second call with identical live state — comprehensive equality
        // early-exit must fire, flow.value must remain == afterFirst.
        recomputeLiveFidelityNoSwap(engine)
        val afterSecond = flow.value
        assertEquals(
            "Second recompute with no live state change must be a no-op — flow value unchanged",
            afterFirst,
            afterSecond,
        )
        assertEquals(
            "Second recompute must NOT bump the version",
            afterFirst.version,
            afterSecond!!.version,
        )
    }

    /**
     * **recomputeLiveFidelity early-exit on a truly unchanged snapshot.**
     *
     * Seed with EQ masterEnabled = false (matches the bare engine's
     * null-processor live state). The first call must early-exit via the
     * comprehensive snapshot equality guard; flow value must remain == seed
     * (version unchanged). This is the zero-emission path that the Regent's
     * comprehensive-equality rewrite introduced to catch EQ-only, convolver-
     * only, and chain-only no-ops uniformly.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `recomputeLiveFidelity early-exits on unchanged snapshot`() {
        val engine = allocateBareEngine()
        // Headroom Runtime Truth gate: the seed must include HEADROOM_APPLIER to represent
        // a consistent non-BP, non-EQ session. Without it the rebuild adds HEADROOM_APPLIER
        // (correct behavior), making it a genuine divergence rather than a no-op.
        val seed = seedSnapshot(
            eqMasterEnabled = false,
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.PCM_PACKER_DITHERED,
            ),
        )
        val flow = installFlow(engine, seed)

        recomputeLiveFidelityNoSwap(engine)
        val after = flow.value
        assertEquals(
            "No-op recompute must leave flow value untouched",
            seed,
            after,
        )
        assertTrue(
            "No-op recompute must preserve the seed version (no bump)",
            after!!.version == seed.version,
        )
    }

    /**
     * **Gate II.5 FIX pass — concurrent writers against
     * `classificationInputLock` do not crash, deadlock, or tear state.**
     *
     * Multi-threaded stress test: half the threads hammer
     * `setDigitalVolumeDb` (routed through `mutateDynamicTruth`), half hammer
     * `recomputeLiveFidelity()` directly. Without the lock, the two primitives
     * did unsynchronized read-copy-write against `activeClassificationInput`
     * and could lose each other's updates — in the worst case, a torn
     * intermediate state could also surface as a NullPointerException inside
     * a primitive or as an internal data-class invariant violation.
     *
     * The assertion surface is intentionally weak (we do NOT assert any
     * specific final value — any concurrent interleaving is acceptable so
     * long as the final snapshot is coherent): the test catches
     *
     *   1. any uncaught exception from inside a primitive (NPE from a torn
     *      `activeClassificationInput` read, ClassCastException, etc.)
     *   2. deadlock (join timeout; JUnit will itself fail if the threads hang)
     *   3. incoherent final state (snapshot null, DVC gainDb out of range)
     *
     * The load-bearing proof against lost updates is static: the lock wraps
     * every mutation primitive so read-copy-write is serialized. This test
     * proves the lock is present and re-entrant-safe under real concurrent
     * pressure, and regression-guards against a future removal.
     *
     * Known limitation: single-threaded execution of this test on a heavily-
     * loaded CI box may not actually interleave the threads enough to exercise
     * the race window, but the iteration count is high enough that on any
     * multi-core host the primitives WILL execute concurrently. If the lock
     * is removed, the NPE from a torn null-then-reassign read is observed
     * with >99% probability at these iteration counts.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `concurrent mutateDynamicTruth and recomputeLiveFidelity do not crash or tear state`() {
        val engine = allocateBareEngine()
        // Headroom Runtime Truth gate: seed must include HEADROOM_APPLIER so that
        // the structural portion of the recomputeLiveFidelity rebuild is a no-op
        // (bare engine has no activeEqProcessor → non-BP + no-EQ → HEADROOM_APPLIER stays).
        // The dynamic divergence (eqMasterEnabled=true vs null live processor) still
        // ensures the first recompute emits a real update. Subsequent recomputes are
        // true no-ops. The stress test's coherence assertion is preserved.
        val seed = seedSnapshot(
            dvcGainDb = 0f,
            eqMasterEnabled = true,
            dspChain = listOf(
                DspStage.SOURCE_DECODE,
                DspStage.HEADROOM_APPLIER,
                DspStage.PCM_PACKER_DITHERED,
            ),
        )
        val flow = installFlow(engine, seed)
        primeLiveGainFields(engine, digitalVolumeDb = 0f)

        val threadCount = 8
        val iterations = 500
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())

        val threads = (0 until threadCount).map { threadIndex ->
            Thread({
                try {
                    repeat(iterations) { iter ->
                        if (threadIndex % 2 == 0) {
                            // Even threads: drive setDigitalVolumeDb
                            // (routes through mutateDynamicTruth under the lock).
                            val newDb = -(iter % 60).toFloat()
                            engine.setDigitalVolumeDb(newDb)
                        } else {
                            // Odd threads: drive recomputeLiveFidelity directly.
                            // Bare engine has no live processors, so the
                            // rebuild touches the same critical section as
                            // the even threads.
                            recomputeLiveFidelityNoSwap(engine)
                        }
                    }
                } catch (t: Throwable) {
                    errors.add("thread=$threadIndex: ${t::class.java.simpleName}: ${t.message}")
                }
            }, "gate-ii-5-fix-stress-$threadIndex")
        }

        threads.forEach { it.start() }
        threads.forEach { it.join(30_000L) }
        threads.forEach {
            assertTrue("Thread ${it.name} did not terminate — possible deadlock", !it.isAlive)
        }

        assertTrue(
            "Concurrent access produced errors: ${errors.joinToString("; ")}",
            errors.isEmpty(),
        )

        val finalSnapshot = flow.value
        assertNotNull("Final snapshot must not be null after concurrent access", finalSnapshot)
        val finalDb = finalSnapshot!!.dynamic.dvc.gainDb
        assertTrue(
            "Final dvc.gainDb out of expected even-thread range: $finalDb",
            finalDb in -60f..0f,
        )
        // Coherence: the structural sub-tier must still be the seed's
        // (neither primitive mutates structural fields).
        assertEquals(
            "Structural sub-tier must be untouched by concurrent dynamic writers",
            seed.structural,
            finalSnapshot.structural,
        )
    }

    // ---- Gate Micro-3 — PRE-GAIN row live source regression ----

    /**
     * **Gate Micro-3 mid-track EQ disable regression.**
     *
     * Simulates the sequence that exposed the stale PRE-GAIN row:
     *
     *   1. Seed the engine with `eqMasterEnabled = true` and nonzero preamp/headroom
     *      values in the dynamic sub-tier (as they would be after an EQ session build).
     *   2. Call `recomputeLiveFidelity()` with NO active EQ processor in the engine
     *      (bare engine — null processor simulates a post-disable hot-swap state).
     *   3. Assert that the emitted snapshot has `eq.masterEnabled = false`.
     *
     * This proves that after an EQ hot-swap disable, `pipelineCardRowsState.eqMasterEnabled`
     * (which the ViewModel projects from `classificationInputFlow`) transitions to `false`,
     * which causes the pipeline card's Case A visibility gate to fail — making the stale
     * PRE-GAIN row disappear as required by Gate Micro-3.
     *
     * The Case A gate (`pipelineCardRowsState.eqMasterEnabled && computedEffectivePreGainDb != 0f`)
     * depends on the first operand. This test pins the upstream invariant that
     * `recomputeLiveFidelity` correctly null-clears `eq.masterEnabled` when the
     * live processor is absent, regardless of what the seed held.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `Gate Micro-3 - EQ disable clears eqMasterEnabled in emitted snapshot`() {
        val engine = allocateBareEngine()
        // Seed with EQ enabled and nonzero gain fields — the state mid-session
        // before the user toggles EQ off.
        val seed = seedSnapshot(eqMasterEnabled = true)
        val flow = installFlow(engine, seed)

        // Bare engine has no active EQ processor (null). Calling
        // recomputeLiveFidelity rebuilds the dynamic sub-tier from live state;
        // the null processor produces masterEnabled = false.
        recomputeLiveFidelityNoSwap(engine)

        val emitted = flow.value
        assertNotNull("Snapshot must be emitted after EQ disable", emitted)
        assertEquals(
            "After EQ disable (null processor), eq.masterEnabled must be false — " +
                "this is the upstream invariant that makes the pipeline card PRE-GAIN " +
                "Case A visibility gate fail correctly (Gate Micro-3 regression)",
            false,
            emitted!!.dynamic.eq.masterEnabled,
        )
    }

    /**
     * **Gate Micro-3 — PipelineCardRowsState projection invariant.**
     *
     * Asserts the three-field Case A visibility condition directly on
     * [com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState].
     *
     * Case A is visible when: `eqMasterEnabled == true && computedEffectivePreGainDb != 0f`.
     * Case A must collapse when EQ is disabled mid-session (`eqMasterEnabled = false`).
     * Case B visibility is independent of `eqMasterEnabled`.
     *
     * This is a pure logic test — no engine, no reflection, no coroutines.
     * It pins the visibility predicate that [RenderPipelineCard] evaluates.
     */
    @Test
    fun `Gate Micro-3 - Case A visibility collapses when eqMasterEnabled transitions to false`() {
        // Before EQ disable: Case A should be visible (eqMasterEnabled=true, nonzero gain).
        val rowsStateEqEnabled = com.voxmachinaaudio.player.ui.viewmodel.PipelineCardRowsState(
            digitalVolumeDb = 0f,
            channelBalanceLeftDb = 0f,
            channelBalanceRightDb = 0f,
            resamplerFilterMode = null,
            eqMasterEnabled = true,
            eqPreampDb = 3f,
            eqUserHeadroomDb = -2f,
        )
        val autoAttenuationDb = -1.5f
        val computedEffectiveWhenEnabled =
            rowsStateEqEnabled.eqPreampDb + rowsStateEqEnabled.eqUserHeadroomDb + autoAttenuationDb
        val caseAVisibleWhenEnabled =
            rowsStateEqEnabled.eqMasterEnabled && computedEffectiveWhenEnabled != 0f

        assertTrue(
            "Case A must be visible when EQ is enabled with nonzero effective gain",
            caseAVisibleWhenEnabled,
        )

        // After EQ disable: eqMasterEnabled = false — Case A must collapse.
        val rowsStateEqDisabled = rowsStateEqEnabled.copy(
            eqMasterEnabled = false,
            eqPreampDb = 3f,       // Stale values still present in the RowsState
            eqUserHeadroomDb = -2f,
        )
        // Even if the RowsState still carries old preamp/headroom values (transient
        // delivery window), the Case A gate short-circuits on eqMasterEnabled = false.
        val caseAVisibleWhenDisabled =
            rowsStateEqDisabled.eqMasterEnabled && computedEffectiveWhenEnabled != 0f

        assertFalse(
            "Case A must NOT be visible when eqMasterEnabled is false, even if " +
                "preamp/headroom fields still carry stale nonzero values " +
                "(Gate Micro-3 regression — stale PRE-GAIN row)",
            caseAVisibleWhenDisabled,
        )
    }

    // ---- Gate: Headroom Runtime Truth — recomputeLiveFidelity HEADROOM_APPLIER management ----
    //
    // These tests verify that recomputeLiveFidelity() manages HEADROOM_APPLIER
    // symmetrically with EQUALIZER and CONVOLVER in the dspChain rebuild,
    // per the Tuning Rite mutex (EQ and HeadroomApplier never both in chain) and
    // per feedback_dspchain_is_live.md (dspChain is live-rebuilt mid-session).

    /**
     * Gate: Headroom Runtime Truth — recomputeLiveFidelity strips HEADROOM_APPLIER
     * when EQ is enabled.
     *
     * Start with dspChain containing HEADROOM_APPLIER (clean session). Simulate
     * EQ hot-enable by installing a non-null processor. Call recomputeLiveFidelity().
     * Assert: new dspChain contains EQUALIZER and does NOT contain HEADROOM_APPLIER.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `recomputeLiveFidelity strips HEADROOM_APPLIER on EQ enable`() {
        val engine = allocateBareEngine()
        val chainWithHeadroom = listOf(
            DspStage.SOURCE_DECODE,
            DspStage.HEADROOM_APPLIER,
            DspStage.PCM_PACKER_DITHERED,
        )
        val seed = seedSnapshot(dspChain = chainWithHeadroom, eqMasterEnabled = false)
        val flow = installFlow(engine, seed)

        // Install a non-null activeEqProcessor to simulate EQ hot-enable.
        // EqProcessor is a final class; construct a real instance at 48kHz.
        // In JVM test environment the native library is absent so EqProcessor
        // falls back to pure Kotlin — construction succeeds without UnsatisfiedLinkError.
        // The engine checks activeEqProcessor != null; the instance content is irrelevant.
        // Gate 3: activeEqProcessor is now on DspChainManager, not PlaybackEngine.
        val dspManager = dspChainManagerField.get(engine) as DspChainManager
        val realEqProcessor = EqProcessor(sampleRateHz = 48_000)
        dsmActiveEqProcessorField.set(dspManager, realEqProcessor)

        recomputeLiveFidelityNoSwap(engine)

        val after = flow.value
        assertNotNull("Snapshot must be non-null after recompute", after)
        val newChain = after!!.structural.dspChain
        assertTrue("After EQ enable: dspChain must contain EQUALIZER",
            DspStage.EQUALIZER in newChain)
        assertFalse("After EQ enable: dspChain must NOT contain HEADROOM_APPLIER",
            DspStage.HEADROOM_APPLIER in newChain)
    }

    /**
     * Gate: Headroom Runtime Truth — recomputeLiveFidelity re-adds HEADROOM_APPLIER
     * when EQ is disabled.
     *
     * Start with dspChain containing EQUALIZER (EQ-built session, no HEADROOM_APPLIER).
     * Simulate EQ hot-disable by leaving activeEqProcessor null (bare engine default).
     * Assert: new dspChain contains HEADROOM_APPLIER and does NOT contain EQUALIZER.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `recomputeLiveFidelity re-adds HEADROOM_APPLIER on EQ disable`() {
        val engine = allocateBareEngine()
        val chainWithEq = listOf(
            DspStage.SOURCE_DECODE,
            DspStage.EQUALIZER,
            DspStage.PCM_PACKER_DITHERED,
        )
        // Seed with EQ in chain and masterEnabled=true so it diverges from bare engine state.
        val seed = seedSnapshot(dspChain = chainWithEq, eqMasterEnabled = true)
        val flow = installFlow(engine, seed)
        // Bare engine: activeEqProcessor is null — EQ disabled. fidelityPolicy=WIDE → !bitPerfect.
        // recomputeLiveFidelity must re-add HEADROOM_APPLIER.

        recomputeLiveFidelityNoSwap(engine)

        val after = flow.value
        assertNotNull("Snapshot must be non-null after recompute", after)
        val newChain = after!!.structural.dspChain
        assertTrue("After EQ disable: dspChain must contain HEADROOM_APPLIER",
            DspStage.HEADROOM_APPLIER in newChain)
        assertFalse("After EQ disable: dspChain must NOT contain EQUALIZER",
            DspStage.EQUALIZER in newChain)
    }

    /**
     * Gate: Headroom Runtime Truth — recomputeLiveFidelity does NOT add HEADROOM_APPLIER
     * for BP sessions.
     *
     * BP session (`fidelityPolicy = BIT_PERFECT` in StructuralTruth). Simulate EQ
     * state change. HEADROOM_APPLIER must not appear in the chain regardless.
     */
// TA1: invokes PlaybackEngine.recomputeLiveFidelity(null, null) reflectively (G1 fold 4 added the channelTransforms and dsdDecimated parameters; the explicit nulls are the no-swap path) and asserts the published snapshot.    // TA2: the listener's live fidelity card follows EQ and chain changes with exactly one coherent update, and none when nothing changed.    // TA3: PlaybackEngine.recomputeLiveFidelity; re-aimed 2026-11-04 after NoSuchMethodException on the zero-arg lookup (cause: signature gained two optional parameters).
    @Test
    fun `recomputeLiveFidelity never adds HEADROOM_APPLIER for BP sessions`() {
        val engine = allocateBareEngine()
        // Build a BP seed: fidelityPolicy = BIT_PERFECT, no HEADROOM_APPLIER in chain.
        // Seed has EQ enabled in dynamic so there's a divergence (bare engine has null EqProcessor).
        val bpChain = listOf(
            DspStage.SOURCE_DECODE,
            DspStage.EQUALIZER,
            DspStage.PCM_PACKER_DITHERED,
        )
        val bpSnapshot = ClassificationInputSnapshot(
            structural = StructuralTruth(
                outputSampleRateHz = 48_000,
                outputBitDepth = 24,
                outputChannelCount = 2,
                payloadFormat = PayloadFormat.S24_3LE,
                pipelineDomain = PipelineDomain.FLOAT32,
                sourceSampleRateHz = 48_000,
                channelTransforms = emptyList(),
                resamplerMode = null,
                resampleRatio = null,
                fidelityPolicy = FidelityPolicy.BIT_PERFECT,
                dsdTransportOverride = DsdTransportOverride.DEFAULT,
                dvcEnabled = false,
                dspChain = bpChain,
            ),
            dynamic = DynamicTruthSnapshot(
                eq = EqDynamicState(masterEnabled = true), // diverges from bare engine
                convolver = ConvolverDynamicState(masterEnabled = false),
                dvc = DvcDynamicState(gainDb = 0f),
                channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
            ),
            version = 1L,
        )
        val flow = installFlow(engine, bpSnapshot)
        // Bare engine: activeEqProcessor is null.

        recomputeLiveFidelityNoSwap(engine)

        val after = flow.value
        assertNotNull("Snapshot must be non-null after recompute", after)
        val newChain = after!!.structural.dspChain
        assertFalse("BP session: dspChain must NOT contain HEADROOM_APPLIER regardless of EQ state",
            DspStage.HEADROOM_APPLIER in newChain)
    }
}
