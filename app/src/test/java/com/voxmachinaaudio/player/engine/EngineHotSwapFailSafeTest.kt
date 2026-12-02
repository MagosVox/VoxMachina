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
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Constitutional Amendment Phase II Gate II.3 (FIX PASS) — HC1 fail-safe
 * primitive-level regression. Proves the force/mark-if-diverged asymmetry
 * contract and pins it against future drift.
 *
 * Gate II.6 renamed `recomputeStructuralConfigStale` to
 * `markStructuralConfigStaleIfDiverged` and made it OR-up only (never writes
 * false). Tests in this file updated accordingly; the HC1 contract is
 * unchanged — the rename strengthens it.
 *
 * **What this test covers — and what it deliberately does not.** These are
 * primitive-level contract tests, not end-to-end catch-path tests. They
 * exercise [PlaybackEngine.forceStructuralConfigStale] and
 * [PlaybackEngine.markStructuralConfigStaleIfDiverged] directly via reflection
 * with both structural axes aligned (the state in which the two primitives
 * produce different flag values). They do NOT throw inside native
 * ConvolverProcessor or EqProcessor construction — that path is not
 * reachable from JVM unit tests. HC1 closure is therefore proven by TWO
 * independent artifacts, not by this test alone:
 *
 *   (a) this test, which confirms the force primitive's unconditional
 *       write-true contract and the mark-if-diverged primitive's 2-axis
 *       OR-up contract with aligned axes (the asymmetry); AND
 *   (b) the static deletion, verified by Logis grep at Gate II.3 fix pass,
 *       of every call to `markStructuralConfigStaleIfDiverged()` from the
 *       Convolver + EQ hot-swap catch blocks, replaced by
 *       `forceStructuralConfigStale()`. The catch-path wiring is a
 *       source-level fact audited at merge time, not something this test
 *       can observe at runtime.
 *
 * Together (a) + (b) prove that the catch blocks' write to
 * `structuralConfigStale` is not silently cleared by a subsequent
 * mark-if-diverged in the axes-aligned case — the precise failure mode the
 * original Gate II.3 wiring exhibited.
 *
 * Gate II.3 closes HC1 for the hot-swap failure paths. When either the
 * Convolver hot-swap ([PlaybackEngine.applyConvolverHotSwap]) or the EQ
 * hot-swap ([PlaybackEngine.updateEqConfiguration]) catches a throwable
 * from processor construction, the catch block calls
 * [PlaybackEngine.forceStructuralConfigStale] (private) — an unconditional
 * setter that publishes `structuralConfigStale = true` into the coordinator
 * regardless of whether any structural axis (DVC, DSD override) is divergent.
 *
 * The original Gate II.3 implementation used a detector that was a no-op when
 * both axes were aligned — which is the normal state during a hot-swap catch
 * path. The FIX pass introduces the dedicated `force` primitive and wires the
 * catch blocks to it instead.
 *
 * Two tests:
 *   1. `forceStructuralConfigStale primitive sets the flag unconditionally
 *      with aligned axes` — contract proof for the force primitive. Aligned
 *      DVC and aligned DSD override; flag starts false; `force` is invoked;
 *      flag must be true.
 *   2. `markStructuralConfigStaleIfDiverged primitive leaves the flag false
 *      with aligned axes (force OR-up asymmetry)` — asymmetry control. Same
 *      aligned state; `markIfDiverged` is invoked; flag must remain false.
 *      Protects the narrow Gate II.1 / Gate II.6 OR-up semantics from drift.
 *
 * The fail-safe spec (Gate II.3 Option A) explicitly permits direct
 * verification via reflection of the two primitives that the catch blocks
 * wire in.
 *
 * Cross-reference:
 *   - campaign_constitutional_amendment.md Phase II Gate II.3 + fix pass
 *   - campaign_constitutional_amendment.md Phase II Gate II.6 (HC1 latch)
 *   - PlaybackEngine.kt — Convolver fail-safe: catch block at the end of
 *     [PlaybackEngine.applyConvolverHotSwap]
 *   - PlaybackEngine.kt — EQ fail-safe: try-catch around EqProcessor
 *     construction inside [PlaybackEngine.updateEqConfiguration]
 *   - PlaybackEngine.kt — [PlaybackEngine.forceStructuralConfigStale]
 *     (private) — unconditional setter (the HC1 primitive)
 *   - PlaybackEngine.kt — [PlaybackEngine.markStructuralConfigStaleIfDiverged]
 *     (private) — 2-axis OR-up detector (DVC, DSD override; Gate II.6)
 */
class EngineHotSwapFailSafeTest {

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

    private val queueEventBridgeField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("queueEventBridge")
        f.isAccessible = true
        f
    }

    private val queueCoordinatorField: Field by lazy {
        val f = com.voxmachinaaudio.player.engine.queue.QueueEventBridge::class.java.getDeclaredField("queueCoordinator")
        f.isAccessible = true
        f
    }

    // digitalVolumeEnabledLive migrated to GainController (Great Fragmentation Gate 1).
    private val gainControllerField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("gainController")
        f.isAccessible = true
        f
    }

    private val gainControllerDveField: Field by lazy {
        val f = GainController::class.java.getDeclaredField("digitalVolumeEnabledLive")
        f.isAccessible = true
        f
    }

    private val dsdTransportOverrideLiveField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("dsdTransportOverrideLive")
        f.isAccessible = true
        f
    }

    private val sessionDsdTransportOverrideField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("sessionDsdTransportOverride")
        f.isAccessible = true
        f
    }

    private val markStructuralConfigStaleIfDivergedMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("markStructuralConfigStaleIfDiverged")
        m.isAccessible = true
        m
    }

    private val forceStructuralConfigStaleMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("forceStructuralConfigStale")
        m.isAccessible = true
        m
    }

    private fun allocateBareEngine(): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val ctm = unsafe.allocateInstance(ClassificationTruthManager::class.java) as ClassificationTruthManager
        classificationTruthManagerField.set(engine, ctm)
        // Rite of the Shaped Bit: markStructuralConfigStaleIfDiverged now consults the live policy
        // (the target-rate axis is structural only under the creed). Unsafe skips field initialisers,
        // so the policy the production constructor seeds (WIDE) is installed here.
        // TA note (modified setup): WIDE is installed because Unsafe skips field initialisers and
        // the detector now reads the live policy; under WIDE the creed-only rate axis is inert, so
        // what this file asserts for a listener (a pending track-boundary rebuild is never silently
        // forgotten, and the latch only rises on real divergence) is the pre-rite behaviour (I9).
        val policyField = PlaybackEngine::class.java.getDeclaredField("activeFidelityPolicy")
        policyField.isAccessible = true
        policyField.set(engine, com.voxmachinaaudio.player.common.FidelityPolicy.WIDE)
        return engine
    }

    private fun installCoordinator(engine: PlaybackEngine): PlaybackQueueCoordinator {
        val coord = PlaybackQueueCoordinator(QueueManager(emptyList()))
        // Gate 5b: install a QueueEventBridge via Unsafe, then set queueCoordinator on it.
        val bridge = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.queue.QueueEventBridge::class.java)
            as com.voxmachinaaudio.player.engine.queue.QueueEventBridge
        queueCoordinatorField.set(bridge, coord)
        com.voxmachinaaudio.player.engine.queue.QueueEventBridge::class.java.getDeclaredField("passagePublishLock")
            .also { it.isAccessible = true }.set(bridge, Any())
        queueEventBridgeField.set(engine, bridge)
        // Great Fragmentation Gate 1: gainController is null on Unsafe-allocated engine.
        // Use a real constructor with no-op lambdas — no native calls in unit tests.
        val gc = GainController(dvcEnabled = { false }, onGainChanged = { _, _ -> })
        gainControllerField.set(engine, gc)
        return coord
    }

    private fun setSnapshot(engine: PlaybackEngine, snapshot: ClassificationInputSnapshot?) {
        val ctm = classificationTruthManagerField.get(engine)
        activeClassificationInputField.set(ctm, snapshot)
    }

    private fun setLiveDvc(engine: PlaybackEngine, enabled: Boolean) {
        // digitalVolumeEnabledLive now lives on GainController (Great Fragmentation Gate 1).
        val gc = gainControllerField.get(engine) as GainController
        gainControllerDveField.setBoolean(gc, enabled)
    }

    private fun setDsdOverrides(
        engine: PlaybackEngine,
        live: DsdTransportOverride,
        session: DsdTransportOverride,
    ) {
        dsdTransportOverrideLiveField.set(engine, live)
        sessionDsdTransportOverrideField.set(engine, session)
    }

    private fun invokeMarkIfDiverged(engine: PlaybackEngine) {
        markStructuralConfigStaleIfDivergedMethod.invoke(engine)
    }

    private fun invokeForce(engine: PlaybackEngine) {
        forceStructuralConfigStaleMethod.invoke(engine)
    }

    /**
     * Build a representative [ClassificationInputSnapshot] with the supplied
     * DVC-captured value. Mirrors the fixture in StructuralDvcEnabledAccessorTest.
     */
    private fun snapshotWithDvc(dvcEnabled: Boolean): ClassificationInputSnapshot {
        return ClassificationInputSnapshot(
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
                dvcEnabled = dvcEnabled,
                dspChain = listOf(DspStage.SOURCE_DECODE),
            ),
            dynamic = DynamicTruthSnapshot(
                eq = EqDynamicState(masterEnabled = false),
                convolver = ConvolverDynamicState(masterEnabled = false),
                dvc = DvcDynamicState(gainDb = 0f),
                channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
            ),
            version = 1L,
        )
    }

    /**
     * Arrange an engine with both structural axes ALIGNED: DVC captured-vs-
     * live matching, DSD override session-vs-live matching. In this state
     * [PlaybackEngine.markStructuralConfigStaleIfDiverged] will resolve both
     * sub-expressions to `false` (OR-up only — it never writes `true`),
     * leaving the flag unchanged. Only [PlaybackEngine.forceStructuralConfigStale]
     * can flip the flag to `true` in this configuration, which is precisely
     * the HC1 fail-safe guarantee.
     */
    private fun arrangeAlignedEngine(): Pair<PlaybackEngine, PlaybackQueueCoordinator> {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = false))
        setLiveDvc(engine, enabled = false)
        setDsdOverrides(
            engine,
            live = DsdTransportOverride.DEFAULT,
            session = DsdTransportOverride.DEFAULT,
        )
        return engine to coord
    }

    // ---- Regression tests ----

    @Test
    fun `forceStructuralConfigStale primitive sets the flag unconditionally with aligned axes`() {
        // Arrange: structural axes aligned on both sides. DVC captured=false,
        // live=false. DSD override session=DEFAULT, live=DEFAULT. No
        // pre-existing stale divergence — this is the normal state during a
        // hot-swap catch path, because the user toggled neither DVC nor the
        // DSD override while the failing construction was running. If the
        // catch blocks used the OR-up detector [markStructuralConfigStaleIfDiverged]
        // in this state it would be a no-op and HC1's cold-start guarantee
        // would silently not fire.
        val (engine, coord) = arrangeAlignedEngine()

        assertFalse(
            "Precondition: coordinator starts with structuralConfigStale = false " +
                "(axes aligned, no pre-existing stale).",
            coord.structuralConfigStale,
        )

        // Act: invoke the unconditional forcer — the primitive the Convolver
        // and EQ catch blocks now call.
        invokeForce(engine)

        // Assert: coordinator flag is now true. Any future track boundary on
        // this engine will see drain-swap rejected and fall through to
        // TRANSPORT_CYCLE (cold start), which rebuilds the session from live
        // state (without the dead DSP stage that failed to construct). HC1
        // satisfied for both Convolver and EQ paths — and, crucially,
        // satisfied in the axes-aligned case, which is where the previous
        // recompute-based wiring was a silent no-op.
        assertTrue(
            "forceStructuralConfigStale must unconditionally set " +
                "structuralConfigStale = true, even with DVC and DSD-override " +
                "axes aligned. The Convolver catch block in applyConvolverHotSwap " +
                "and the EQ catch block in updateEqConfiguration both end with " +
                "this call — if this assertion fails, HC1's hot-swap fail-safe " +
                "has regressed to a no-op and the next track may run on with a " +
                "destroyed processor's dspChain.",
            coord.structuralConfigStale,
        )
    }

    @Test
    fun `markStructuralConfigStaleIfDiverged primitive leaves the flag false with aligned axes (force OR-up asymmetry)`() {
        // Arrange: identical aligned state to the force test. This is the
        // control that pins the asymmetry between force and markIfDiverged.
        val (engine, coord) = arrangeAlignedEngine()

        assertFalse(
            "Precondition: coordinator starts with structuralConfigStale = false.",
            coord.structuralConfigStale,
        )

        // Act: invoke the OR-up detector — NOT what the catch blocks call, but
        // still a load-bearing primitive for the DVC setter and the DSD override
        // setter. Its narrow Gate II.1 / Gate II.6 semantics (2-axis OR-up only)
        // must be preserved: it never writes false.
        invokeMarkIfDiverged(engine)

        // Assert: flag unchanged. The detector correctly detects that no
        // axis is divergent and leaves the flag at false (OR-up only — it
        // never writes false and never writes true when axes are aligned).
        // If this assertion fails, something in the helper has broadened
        // beyond its detector contract — possibly someone tried to fold the
        // force behavior into it, which would conflate two primitives whose
        // call sites have opposite semantic requirements (user-driven setters
        // want the OR-up detector; fail-safe catch blocks want the forcer).
        assertFalse(
            "markStructuralConfigStaleIfDiverged must remain a pure OR-up " +
                "detector. With DVC and DSD-override axes aligned it must " +
                "leave structuralConfigStale = false. If this test fails, the " +
                "Gate II.1 narrowing has been silently reverted or the helper " +
                "has acquired a new, unannounced side effect.",
            coord.structuralConfigStale,
        )
    }
}
