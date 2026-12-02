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
import com.voxmachinaaudio.player.audio.device.dsdOverrideEditActs
import com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManager
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Chosen Measure Campaign I, Gate 1 (re-pinned by the Rite of the Concordant Postures, G1, I3): I-2 / CI-3 / F-I-7 (b) at the REAL engine setter. `PlaybackEngine.setDsdTransportOverride`
 * is driven on the real class (Unsafe allocation plus reflection, the harness shape of
 * [ModulatedDsdEngineAdmissionTest]); the staged-pipeline stop (the last act of `cancelAllPendingSwaps`) is replaced by a
 * counter, and the structural latch is the real coordinator's. DECLARED fakes (TA3): the allocated engine shell and the
 * collaborators it never reaches here.
 */
class ChosenMeasureDsdOverrideEngineTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun engineField(name: String): Field =
        PlaybackEngine::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun snapshot(policy: FidelityPolicy, override: DsdTransportOverride) = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE, pipelineDomain = PipelineDomain.FLOAT32,
            sourceSampleRateHz = 48_000, channelTransforms = emptyList(), resamplerMode = null,
            resampleRatio = null, fidelityPolicy = policy,
            dsdTransportOverride = override, dvcEnabled = false,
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

    private class Rig(val engine: PlaybackEngine, val coordinator: PlaybackQueueCoordinator, val cancels: IntArray)

    /** An aligned engine whose live and session policy are [policy] and whose live and session override are [stored]. */
    private fun rig(policy: FidelityPolicy, stored: DsdTransportOverride = DsdTransportOverride.DEFAULT): Rig {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        engineField("activeFidelityPolicy").set(engine, policy)
        engineField("diagnosticsPublisher").set(engine, com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher())
        engineField("usbConnectionManager").set(engine, unsafe.allocateInstance(UsbConnectionManager::class.java))
        val ctm = unsafe.allocateInstance(ClassificationTruthManager::class.java) as ClassificationTruthManager
        engineField("classificationTruthManager").set(engine, ctm)
        ClassificationTruthManager::class.java.getDeclaredField("activeClassificationInput")
            .also { it.isAccessible = true }.set(ctm, snapshot(policy, stored))
        val coordinator = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        QueueEventBridge::class.java.getDeclaredField("queueCoordinator").also { it.isAccessible = true }.set(bridge, coordinator)
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.set(bridge, Any())
        engineField("queueEventBridge").set(engine, bridge)
        engineField("gainController").set(engine, GainController(dvcEnabled = { false }, onGainChanged = { _, _ -> }))
        engineField("dsdTransportOverrideLive").set(engine, stored)
        engineField("sessionDsdTransportOverride").set(engine, stored)
        engineField("modulatedTargetDsdRateLive").set(engine, DsdRate.DSD64)
        engineField("sessionModulatedTargetDsdRate").set(engine, DsdRate.DSD64)
        // the rig has no DAC profile, so the creed's effective rate is whatever the derivation answers: align the session capture to it (the rate leg is not the subject here)
        engineField("sessionModulatedTargetDsdRate").set(engine, engine.modulatedTargetDsdRateEffective(null))
        val slm = unsafe.allocateInstance(SessionLifecycleManager::class.java) as SessionLifecycleManager
        val cancels = IntArray(1)
        SessionLifecycleManager::class.java.getDeclaredField("stopStagedDsdPipeline")
            .also { it.isAccessible = true }.set(slm, { cancels[0]++ })
        engineField("sessionLifecycleManager").set(engine, slm)
        return Rig(engine, coordinator, cancels)
    }

    /**
     * TA1 (what tested): on the real engine, `setDsdTransportOverride(ForceDoP)` against a session built with Auto,
     *   under each live policy: WIDE, BIT_PERFECT and MODULATED_DSD (the three policies whose effective override is
     *   the collapsed Auto) must cancel no pending swap and leave the structural latch clear (the stored value still
     *   lands on `dsdTransportOverrideLive`); SOURCE_MATCHING, the one policy that honours the override, must cancel
     *   pending swaps exactly once and set the latch.
     * TA2 (user-observable): editing a DSD transport setting while on Wide, Bit Perfect or Modulated DSD (where the
     *   setting cannot act) neither tears down the gaplessly staged next track nor restarts the transport at the next
     *   boundary; under Source Matching the edit lands at the next boundary as before.
     * TA3 (semantics): Chosen Measure CI-3 (an override edit under another policy causes no transport cycle and cancels
     *   no pending swap), F-I-7 (b) "Reopen: inert edit does nothing" (Regent, 2026-11-08, superseding F-I-7 (a) by
     *   name), Concordant Postures G1 invariant I3 (an override edit acts iff its effective value changes, under
     *   every policy), CI-8, SEAMLESSNESS BEFORE EFFICIENCY, and the HC1 latch (`charter.B6`).
     */
    @Test
    fun `an override edit cancels and latches only under source matching`() {
        val expectations = listOf(
            FidelityPolicy.WIDE to false,
            FidelityPolicy.SOURCE_MATCHING to true,
            FidelityPolicy.BIT_PERFECT to false,
            FidelityPolicy.MODULATED_DSD to false,
        )
        for ((policy, acts) in expectations) {
            val r = rig(policy)
            r.engine.setDsdTransportOverride(DsdTransportOverride.ForceDoP)
            assertEquals("$policy: stored value lands", DsdTransportOverride.ForceDoP, r.engine.dsdTransportOverrideLive)
            assertEquals("$policy: pending swaps cancelled", if (acts) 1 else 0, r.cancels[0])
            assertEquals("$policy: latch", acts, r.coordinator.structuralConfigStale)
        }
    }

    /**
     * TA1 (what tested): under WIDE, a sequence of edits (ForceDoP, ForcePcm(96k), back to Auto) on the real engine;
     *   the latch stays clear and no swap is cancelled at any step; the stored value follows each edit. Then the same
     *   rig under SOURCE_MATCHING: re-writing the CURRENT value is a no-op (no cancel, no latch).
     * TA2 (user-observable): a Wide listener fiddling with the (inert) transport settings never interrupts playback,
     *   and the choice they leave is exactly what returns when they go back to Source Matching.
     * TA3 (semantics): CI-3 ("a collapse never writes its stored value"), the `setDsdTransportOverride` no-op guard.
     */
    @Test
    fun `wide edits are inert and stored while same-value edits are no-ops`() {
        val w = rig(FidelityPolicy.WIDE)
        for (o in listOf(DsdTransportOverride.ForceDoP, DsdTransportOverride.ForcePcm(96_000), DsdTransportOverride.DEFAULT)) {
            w.engine.setDsdTransportOverride(o)
            assertEquals(o, w.engine.dsdTransportOverrideLive)
            assertEquals(0, w.cancels[0])
            assertFalse(w.coordinator.structuralConfigStale)
        }
        val sm = rig(FidelityPolicy.SOURCE_MATCHING, DsdTransportOverride.ForceDoP)
        sm.engine.setDsdTransportOverride(DsdTransportOverride.ForceDoP)
        assertEquals(0, sm.cancels[0])
        assertFalse(sm.coordinator.structuralConfigStale)
    }

    /**
     * TA1 (what tested): [dsdOverrideEditActs], the decision the setter and the detector share, for every ordered
     *   pair of overrides: under WIDE, BIT_PERFECT and MODULATED_DSD it is always false (the effective values are
     *   always equal); under SOURCE_MATCHING it is true exactly when the raw values differ. Every policy value
     *   (including the wayward pair) is also checked against `effectiveDsdTransportOverride`: the decision equals
     *   "the effective values differ" for ALL policies.
     * TA2 (user-observable): see the engine test above; this is the same decision without the engine shell.
     * TA3 (semantics): CI-3 / H3 (one extracted decision), F-I-7 (b) "Reopen: inert edit does nothing" (2026-11-08),
     *   Concordant Postures G1 invariant I3.
     */
    @Test
    fun `the shared edit decision is the effective compare under every policy`() {
        val all = listOf(
            DsdTransportOverride.DEFAULT, DsdTransportOverride.Auto(preferDoP = true), DsdTransportOverride.ForceDoP,
            DsdTransportOverride.ForcePcm(96_000), DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
        )
        for (a in all) for (b in all) {
            for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
                assertFalse("$p $a -> $b is inert", dsdOverrideEditActs(p, a, b))
            }
            assertEquals("SOURCE_MATCHING $a -> $b", a != b, dsdOverrideEditActs(FidelityPolicy.SOURCE_MATCHING, a, b))
            for (p in FidelityPolicy.entries) {
                assertEquals(
                    "$p $a -> $b: the decision is the effective compare",
                    effectiveDsdTransportOverride(p, a) != effectiveDsdTransportOverride(p, b),
                    dsdOverrideEditActs(p, a, b),
                )
            }
        }
        assertTrue(dsdOverrideEditActs(FidelityPolicy.SOURCE_MATCHING, all[0], all[2]))
    }
}
