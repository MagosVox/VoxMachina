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
 * Constitutional Amendment Phase II Gate II.6 — HC1 monotonic-flag regression.
 *
 * ### Council finding that motivated this test
 *
 * The Forge World council audit of the Campaign Constitutional Amendment
 * (Gate II.5 HEAD, `87fcd14`) returned a [P1] correctness finding: the
 * [PlaybackEngine.forceStructuralConfigStale] primitive sets
 * `queueCoordinator.structuralConfigStale = true` unconditionally, but the
 * OR-write in `recomputeStructuralConfigStale()` (now renamed to
 * [PlaybackEngine.markStructuralConfigStaleIfDiverged]) could subsequently
 * overwrite the latch with `dvStale || overrideStale` — writing `false`
 * when both axes are aligned. Attack vector:
 *
 *   1. User changes convolver IR → hot-swap fails → `forceStructuralConfigStale()`
 *      sets the flag to `true`.
 *   2. User toggles DVC (or DSD override) → `recomputeStructuralConfigStale()`
 *      is called → both axes happen to align at that moment → writes `false`,
 *      clearing the force.
 *   3. Next track boundary: drain-swap eligibility passes (flag is false) →
 *      swap runs with incoherent processor state.
 *
 * Gate II.3's fix pass 2 deleted the caller-continuation recomputes at the
 * convolver hot-swap sites, but left the primitive clear-capable. Any OTHER
 * call site (DVC toggle handler, override toggle handler, the session-assembly
 * inline) reopened the hole. Gate II.6 closes it by making the flag monotonic:
 * once set, it stays set until an explicit [PlaybackEngine.clearStructuralConfigStale]
 * at session cold-start.
 *
 * ### What this file proves
 *
 * Five scenario tests, all via [Unsafe.allocateInstance] + reflection on the
 * actual production [PlaybackEngine] class — same pattern as
 * [EngineHotSwapFailSafeTest] and [StructuralDvcEnabledAccessorTest]:
 *
 *   1. `forceStructuralConfigStale` sets the flag to `true`.
 *   2. `markStructuralConfigStaleIfDiverged` called AFTER a force, with axes
 *      aligned (the exact attack vector), leaves the flag as `true`.
 *      **This is the primary regression gate for the [P1] finding.**
 *   3. `clearStructuralConfigStale` sets the flag to `false`.
 *   4. Force → markIfDiverged (aligned) → clear → flag is `false`
 *      (the legitimate cleaning path works end-to-end).
 *   5. `markStructuralConfigStaleIfDiverged` when DVC is diverged sets the
 *      flag to `true` (the OR-up path fires correctly on real divergence).
 *
 * Cross-reference:
 *   - campaign_constitutional_amendment.md Phase II Gate II.6
 *   - [EngineHotSwapFailSafeTest] — Gate II.3 force/mark asymmetry contract
 *   - PlaybackEngine.kt — [PlaybackEngine.forceStructuralConfigStale]
 *   - PlaybackEngine.kt — [PlaybackEngine.markStructuralConfigStaleIfDiverged]
 *   - PlaybackEngine.kt — [PlaybackEngine.clearStructuralConfigStale]
 */
class Hc1LatchRegressionTest {

    // ---- Reflection plumbing (mirrors EngineHotSwapFailSafeTest) ----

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

    // Gate 5b: queueCoordinator is now a delegating accessor to queueEventBridge.
    // Reflection must navigate through the bridge to install a coordinator.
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
    // We reach it via gainController field on PlaybackEngine → digitalVolumeEnabledLive on GainController.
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

    private val forceMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("forceStructuralConfigStale")
        m.isAccessible = true
        m
    }

    private val markIfDivergedMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("markStructuralConfigStaleIfDiverged")
        m.isAccessible = true
        m
    }

    private val clearMethod by lazy {
        val m = PlaybackEngine::class.java.getDeclaredMethod("clearStructuralConfigStale")
        m.isAccessible = true
        m
    }

    private fun nativeDsd64Dac(): com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile {
        val alt = com.voxmachinaaudio.player.audio.DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 3, endpointAddress = 0x02,
            feedbackEndpointAddress = 0x82, syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32, maxPacketSize = 1024,
            sampleRates = setOf(176400, 352800), endpointInterval = 1,
            vendorId = 0x1234, productId = 0x5678,
            formatType = com.voxmachinaaudio.player.audio.DescriptorProfile.FORMAT_TYPE_RAW_DATA,
        )
        return com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
            nativeProfiles = mapOf(com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64 to alt),
        )
    }

    private fun allocateBareEngine(): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        // Install a bare CTM so activeClassificationInput is accessible.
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
        // Gates 2-B and 3: the detector compares the EFFECTIVE rate, which reads the connected DAC's
        // profile. TA note (modified setup, Gate 3): the Gate 3 derivation has a DAC leg, so a manager
        // whose profile is null yields NO effective rate (no DAC, no rate) and would diverge from any
        // session rate; the manager here therefore carries a DAC witnessed with a native DSD64
        // alternate, which is what the creed scenarios below (live and session rate DSD64) presuppose.
        val usb = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.usb.UsbConnectionManager::class.java)
        com.voxmachinaaudio.player.engine.usb.UsbConnectionManager::class.java.getDeclaredField("currentDsdProfile")
            .also { it.isAccessible = true }.set(usb, nativeDsd64Dac())
        PlaybackEngine::class.java.getDeclaredField("usbConnectionManager").also { it.isAccessible = true }
            .set(engine, usb)
        return engine
    }

    /**
     * Install a GainController on the engine (Unsafe skips constructors so the
     * field is null without this). Uses real constructor with no-op lambdas —
     * no native calls in unit tests; digitalVolumeEnabledLive is set via
     * reflection after install to control divergence state under test.
     */
    private fun installGainController(engine: PlaybackEngine): GainController {
        val gc = GainController(dvcEnabled = { false }, onGainChanged = { _, _ -> })
        gainControllerField.set(engine, gc)
        return gc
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
        return coord
    }

    private fun setSnapshot(engine: PlaybackEngine, snapshot: ClassificationInputSnapshot?) {
        val ctm = classificationTruthManagerField.get(engine)
        activeClassificationInputField.set(ctm, snapshot)
    }

    /** Set both axes to the ALIGNED state: DVC captured = live, DSD override session = live. */
    private fun alignAllAxes(engine: PlaybackEngine, dvcEnabled: Boolean = false) {
        // digitalVolumeEnabledLive now lives on GainController (Great Fragmentation Gate 1).
        val gc = gainControllerField.get(engine) as GainController
        gainControllerDveField.setBoolean(gc, dvcEnabled)
        dsdTransportOverrideLiveField.set(engine, DsdTransportOverride.DEFAULT)
        sessionDsdTransportOverrideField.set(engine, DsdTransportOverride.DEFAULT)
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = dvcEnabled))
    }

    /** Set DVC axis DIVERGED: live=true, captured=false. */
    private fun divergeDvcAxis(engine: PlaybackEngine) {
        // digitalVolumeEnabledLive now lives on GainController (Great Fragmentation Gate 1).
        val gc = gainControllerField.get(engine) as GainController
        gainControllerDveField.setBoolean(gc, true)
        dsdTransportOverrideLiveField.set(engine, DsdTransportOverride.DEFAULT)
        sessionDsdTransportOverrideField.set(engine, DsdTransportOverride.DEFAULT)
        // snapshot has dvcEnabled=false; live is true → diverged
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = false))
    }

    private fun snapshotWithDvc(
        dvcEnabled: Boolean,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
    ): ClassificationInputSnapshot =
        ClassificationInputSnapshot(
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
                fidelityPolicy = policy,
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

    // ---- Regression tests ----

    /**
     * **Test 6 - the detector compares the SESSION-keyed effective volume (F-M).**
     *
     * TA1 (what tested): on the real engine class (Unsafe), with the STORED digital-volume flag ON
     *   and the snapshot's structural policy as the session's policy, `markStructuralConfigStaleIfDiverged`
     *   (a) leaves the latch clear for a creed session whose snapshot captured `dvcEnabled = false`,
     *   whatever the live policy; (b) leaves it clear INSIDE THE WINDOW - live policy flipped to the
     *   creed while the playing session is WIDE with `dvcEnabled = true` captured; (c) raises it
     *   (control) for a WIDE session whose snapshot captured `dvcEnabled = false` against a stored ON
     *   flag - a real divergence.
     *
     * TA2 (user-observable): choosing the creed while a track plays neither rebuilds that track nor
     *   moves its volume; the change lands at the next track. A listener whose volume setting really
     *   diverges from what the track was built with is rebuilt at the next boundary as before.
     *
     * TA3 (semantics): campaign ruling F-M (a policy change takes effect at the next track; the
     *   effective derivation keys on the session's policy), F-H (the detector compares the EFFECTIVE
     *   value, never the stored flag) and `charter.B6` (the HC1 latch rises only on real divergence).
     */
    @Test
    fun `detector compares the session-keyed effective volume - creed session and the window stay clear`() {
        val policyField = PlaybackEngine::class.java.getDeclaredField("activeFidelityPolicy")
            .also { it.isAccessible = true }
        fun fresh(sessionPolicy: FidelityPolicy, capturedDvc: Boolean, livePolicy: FidelityPolicy): Pair<PlaybackEngine, PlaybackQueueCoordinator> {
            val engine = allocateBareEngine()
            val coord = installCoordinator(engine)
            val gc = GainController(dvcEnabled = { false }, onGainChanged = { _, _ -> })
            gainControllerField.set(engine, gc)
            gainControllerDveField.setBoolean(gc, true) // STORED ON
            dsdTransportOverrideLiveField.set(engine, DsdTransportOverride.DEFAULT)
            sessionDsdTransportOverrideField.set(engine, DsdTransportOverride.DEFAULT)
            PlaybackEngine::class.java.getDeclaredField("modulatedTargetDsdRateLive")
                .also { it.isAccessible = true }.set(engine, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64)
            PlaybackEngine::class.java.getDeclaredField("sessionModulatedTargetDsdRate")
                .also { it.isAccessible = true }.set(engine, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64)
            setSnapshot(engine, snapshotWithDvc(dvcEnabled = capturedDvc, policy = sessionPolicy))
            policyField.set(engine, livePolicy)
            return engine to coord
        }

        val (creedEngine, creedCoord) = fresh(FidelityPolicy.MODULATED_DSD, capturedDvc = false, livePolicy = FidelityPolicy.MODULATED_DSD)
        markIfDivergedMethod.invoke(creedEngine)
        assertFalse(
            "A creed session's effective DVC is off and matches its captured flag; the stored ON flag " +
                "must not latch HC1 (the detector compares the EFFECTIVE value).",
            creedCoord.structuralConfigStale,
        )

        val (windowEngine, windowCoord) = fresh(FidelityPolicy.WIDE, capturedDvc = true, livePolicy = FidelityPolicy.MODULATED_DSD)
        markIfDivergedMethod.invoke(windowEngine)
        assertFalse(
            "Inside the window (live policy = creed, session = WIDE built with DVC on) the session-keyed " +
                "effective value agrees with the captured flag; the policy flip alone must not raise the " +
                "latch through the DVC axis (the policy change forces it separately, at the boundary).",
            windowCoord.structuralConfigStale,
        )

        val (controlEngine, controlCoord) = fresh(FidelityPolicy.WIDE, capturedDvc = false, livePolicy = FidelityPolicy.WIDE)
        markIfDivergedMethod.invoke(controlEngine)
        assertTrue(
            "Control: a WIDE session built with DVC off against a stored ON flag is a real divergence " +
                "(effective ON != captured OFF) and must raise the latch.",
            controlCoord.structuralConfigStale,
        )
    }

    /**
     * **Test 1 — force sets the flag.**
     *
     * Baseline: the force primitive unconditionally writes true regardless of
     * axis alignment. This is unchanged from Gate II.3.
     */
    @Test
    fun `forceStructuralConfigStale sets the flag to true`() {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        installGainController(engine)
        alignAllAxes(engine)

        assertFalse("Precondition: flag starts false.", coord.structuralConfigStale)

        forceMethod.invoke(engine)

        assertTrue(
            "forceStructuralConfigStale must set structuralConfigStale = true " +
                "unconditionally, even with both structural axes aligned.",
            coord.structuralConfigStale,
        )
    }

    /**
     * **Test 2 — Gate II.6 PRIMARY REGRESSION: markIfDiverged after force leaves
     * the flag true.**
     *
     * This is the exact attack vector the [P1] council finding describes:
     * 1. Force sets the flag (hot-swap failure).
     * 2. Axes align (user toggles DVC or override, net-zero change).
     * 3. Under the PRE-Gate-II.6 code, a call to `recomputeStructuralConfigStale`
     *    would write `dvStale || overrideStale = false || false = false`, clearing
     *    the force.
     * 4. Under the Gate II.6 monotonic-flag doctrine,
     *    `markStructuralConfigStaleIfDiverged` is OR-up only and NEVER writes false.
     *    The flag must remain true.
     */
    @Test
    fun `markStructuralConfigStaleIfDiverged after force with aligned axes leaves flag true`() {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        installGainController(engine)
        alignAllAxes(engine)

        // Step 1: force the flag (simulates a hot-swap failure).
        forceMethod.invoke(engine)
        assertTrue("Precondition: force set the flag.", coord.structuralConfigStale)

        // Step 2: call markIfDiverged with axes aligned (both sub-expressions false).
        // Pre-Gate-II.6 this would write false, clearing the force.
        // Post-Gate-II.6 it must leave the flag true.
        markIfDivergedMethod.invoke(engine)

        assertTrue(
            "markStructuralConfigStaleIfDiverged must NOT clear a prior force. " +
                "Under the Gate II.6 monotonic-flag doctrine the helper is OR-up only " +
                "— it may not write false. If this assertion fails, the [P1] council " +
                "finding has regressed: a hot-swap failure followed by a net-zero DVC " +
                "toggle would silently allow the next drain-swap to proceed with an " +
                "incoherent processor state.",
            coord.structuralConfigStale,
        )
    }

    /**
     * **Test 3 — clear sets the flag to false.**
     *
     * Verifies the sole legitimate clearing path works.
     */
    @Test
    fun `clearStructuralConfigStale sets the flag to false`() {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        installGainController(engine)
        alignAllAxes(engine)

        // Set flag first so the clear has something to clear.
        forceMethod.invoke(engine)
        assertTrue("Precondition: force set the flag.", coord.structuralConfigStale)

        clearMethod.invoke(engine)

        assertFalse(
            "clearStructuralConfigStale must set structuralConfigStale = false.",
            coord.structuralConfigStale,
        )
    }

    /**
     * **Test 4 — legitimate cleaning path: force → markIfDiverged (aligned) →
     * clear → flag is false.**
     *
     * Verifies the full Gate II.6 lifecycle: the force is sticky through an
     * aligned markIfDiverged call, then cleared explicitly at session cold-start.
     */
    @Test
    fun `force then markIfDiverged aligned then clear produces false`() {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        installGainController(engine)
        alignAllAxes(engine)

        forceMethod.invoke(engine)
        markIfDivergedMethod.invoke(engine)   // axes aligned — must not clear
        assertTrue(
            "Intermediate: flag must be true after force + aligned markIfDiverged.",
            coord.structuralConfigStale,
        )

        clearMethod.invoke(engine)

        assertFalse(
            "After clearStructuralConfigStale the flag must be false. " +
                "This is the session cold-start path: a new session absorbed all " +
                "prior pending intent so the latch is legitimately reset.",
            coord.structuralConfigStale,
        )
    }

    /**
     * **Test 5 — markIfDiverged on a real DVC divergence sets the flag to true.**
     *
     * Verifies the OR-up path fires correctly on genuine axis divergence. Ensures
     * that the monotonic constraint did not accidentally make the helper a pure no-op.
     */
    @Test
    fun `markStructuralConfigStaleIfDiverged sets flag when DVC axis is diverged`() {
        val engine = allocateBareEngine()
        val coord = installCoordinator(engine)
        installGainController(engine)
        // Set up: DVC diverged (live=true, captured=false).
        divergeDvcAxis(engine)

        assertFalse("Precondition: flag starts false.", coord.structuralConfigStale)

        markIfDivergedMethod.invoke(engine)

        assertTrue(
            "markStructuralConfigStaleIfDiverged must set the flag when DVC is " +
                "diverged (live != captured). The OR-up path must still fire correctly.",
            coord.structuralConfigStale,
        )
    }
}
