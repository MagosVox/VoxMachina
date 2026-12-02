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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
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
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Shaped Bit, Gates 0 to 2-B - engine admission (I8), the target-rate divergence (I3 / Iron
 * Seal), and the engine seams of the modulated family that follow them: the step-down restart (pause
 * and position carriers preserved), the cap and its bubble, and the admission step-down.
 *
 * Harness: [Unsafe.allocateInstance] plus reflection on the real [PlaybackEngine], the shape of
 * [Hc1LatchRegressionTest]. Only the fields each path reads are installed.
 */
class ModulatedDsdEngineAdmissionTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun engineField(name: String): Field =
        PlaybackEngine::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private val nativeProfile = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 3, endpointAddress = 0x02,
        feedbackEndpointAddress = 0x82, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32, maxPacketSize = 1024,
        sampleRates = setOf(176400, 352800), endpointInterval = 1,
        vendorId = 0x1234, productId = 0x5678,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private val nativeCapable = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64),
        nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
    )
    private val dopOnly = DsdCapabilityScanner.DacDsdProfile(dopCapableRates = setOf(DsdRate.DSD64))

    // ---- I8: the pure admission verdict ----

    /**
     * TA1 (what tested): [fidelityPolicyRefusalFor] returns NO_WITNESSED_NATIVE_DSD_ALT for the creed
     *   when the profile is null, empty, DoP-only, native only ABOVE the modulator's targets (DSD2048), or
     *   native at a target rate with no witnessed profile; returns null for the creed when a native
     *   modulator-target rate is witnessed with its profile; and returns null for every other policy against
     *   every profile.
     *
     * TA2 (user-observable): the creed is admitted only on a DAC whose native DSD alternate, at a rate the
     *   modulator produces, has been witnessed (DoP acceptance cannot be witnessed); the ordinary policies
     *   are admitted on every DAC exactly as before.
     *
     * TA3 (semantics): campaign invariant I8 (typed refusal at the engine, never swallowed), ruling
     *   F-G (dark until the picker gate), invariant I9, Regent ruling F-X (a) (the predicate keys on the
     *   admissible set).
     */
    @Test
    fun `admission verdict - creed needs a witnessed native alternate, others always admitted`() {
        val aboveTargets = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD2048),
            nativeProfiles = mapOf(DsdRate.DSD2048 to nativeProfile),
        )
        val nativeNoProfile = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = setOf(DsdRate.DSD64))
        val profiles = listOf(null, DsdCapabilityScanner.DacDsdProfile(), dopOnly, aboveTargets, nativeNoProfile, nativeCapable)
        for (profile in profiles) {
            for (p in FidelityPolicy.values()) {
                val expected =
                    if (p == FidelityPolicy.MODULATED_DSD && profile !== nativeCapable) {
                        FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT
                    } else {
                        null
                    }
                assertEquals("policy=$p profile=$profile", expected, fidelityPolicyRefusalFor(p, profile))
            }
        }
    }

    private fun engineWithDsdProfile(profile: DsdCapabilityScanner.DacDsdProfile?): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val usb = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        UsbConnectionManager::class.java.getDeclaredField("currentDsdProfile")
            .also { it.isAccessible = true }.set(usb, profile)
        engineField("usbConnectionManager").set(engine, usb)
        engineField("activeFidelityPolicy").set(engine, FidelityPolicy.WIDE)
        return engine
    }

    /**
     * TA1 (what tested): on the real engine, [PlaybackEngine.setFidelityPolicy] for the creed against a
     *   DoP-only DAC RETURNS the typed refusal and mutates nothing (the active policy stays WIDE);
     *   [PlaybackEngine.fidelityPolicyRefusal] agrees; a wayward policy is still rejected by the
     *   allowlist guard with IllegalArgumentException.
     *
     * TA2 (user-observable): a persisted or injected creed value that cannot be honoured on the
     *   attached DAC never becomes the engine's policy: the picker stays on the policy the
     *   listener was already on, and nothing is persisted.
     *
     * TA3 (semantics): campaign invariant I8 and the Wayward Rite backstop (`charter.I.2`, the engine
     *   only drives the USB route).
     */
    @Test
    fun `engine refuses the creed without mutating and still guards the wayward pair`() {
        val engine = engineWithDsdProfile(dopOnly)
        assertEquals(
            FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT,
            engine.setFidelityPolicy(FidelityPolicy.MODULATED_DSD),
        )
        assertEquals(FidelityPolicy.WIDE, engineField("activeFidelityPolicy").get(engine))
        assertEquals(
            FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT,
            engine.fidelityPolicyRefusal(FidelityPolicy.MODULATED_DSD),
        )
        assertNull(engine.fidelityPolicyRefusal(FidelityPolicy.BIT_PERFECT))

        assertThrows(IllegalArgumentException::class.java) { engine.setFidelityPolicy(FidelityPolicy.HERETICAL) }
        assertThrows(IllegalArgumentException::class.java) { engine.setFidelityPolicy(FidelityPolicy.PENITENT) }

        assertNull(engineWithDsdProfile(nativeCapable).fidelityPolicyRefusal(FidelityPolicy.MODULATED_DSD))
    }

    // ---- I3 / Iron Seal: the target-rate divergence ----

    private fun snapshot(): ClassificationInputSnapshot = ClassificationInputSnapshot(
        structural = StructuralTruth(
            outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE, pipelineDomain = PipelineDomain.FLOAT32,
            sourceSampleRateHz = 48_000, channelTransforms = emptyList(), resamplerMode = null,
            resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE,
            dsdTransportOverride = DsdTransportOverride.DEFAULT, dvcEnabled = false,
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

    /** An engine with every structural axis ALIGNED, the live policy [policy], and a fresh latch. */
    private fun alignedEngine(policy: FidelityPolicy): Pair<PlaybackEngine, PlaybackQueueCoordinator> {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        engineField("activeFidelityPolicy").set(engine, policy)
        engineField("diagnosticsPublisher").set(engine, com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher())
        // The effective-rate derivation reads the connected DAC's profile (none here: the aligned engine
        // only needs the stored rate and the divergence).
        engineField("usbConnectionManager").set(engine, unsafe.allocateInstance(UsbConnectionManager::class.java))

        val ctm = unsafe.allocateInstance(ClassificationTruthManager::class.java) as ClassificationTruthManager
        engineField("classificationTruthManager").set(engine, ctm)
        ClassificationTruthManager::class.java.getDeclaredField("activeClassificationInput")
            .also { it.isAccessible = true }.set(ctm, snapshot())

        val coordinator = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        QueueEventBridge::class.java.getDeclaredField("queueCoordinator")
            .also { it.isAccessible = true }.set(bridge, coordinator)
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock")
            .also { it.isAccessible = true }.set(bridge, Any())
        // RE-CAST 2026-11-05 (Rite of the Sounding Track G1-c): the restart sites now read the bridge's pending count
        // before restarting (inside a commit window they resolve against the audible track first). The shell bridge is
        // allocated without its constructor, so the count is set here: zero pending, no window, today's restart.
        QueueEventBridge::class.java.getDeclaredField("pendingTransitionCount")
            .also { it.isAccessible = true }.set(bridge, java.util.concurrent.atomic.AtomicInteger(0))
        engineField("queueEventBridge").set(engine, bridge)

        val gc = GainController(
            dvcEnabled = { false },
            onGainChanged = { _, _ -> },
        )
        engineField("gainController").set(engine, gc)

        engineField("dsdTransportOverrideLive").set(engine, DsdTransportOverride.DEFAULT)
        engineField("sessionDsdTransportOverride").set(engine, DsdTransportOverride.DEFAULT)
        engineField("modulatedTargetDsdRateLive").set(engine, DsdRate.DSD64)
        engineField("sessionModulatedTargetDsdRate").set(engine, DsdRate.DSD64)

        // cancelAllPendingSwaps() is reached by a creed-time rate change; a bare lifecycle manager
        // with its staged-pipeline stop lambda stubbed is all that path touches.
        val slm = unsafe.allocateInstance(SessionLifecycleManager::class.java) as SessionLifecycleManager
        SessionLifecycleManager::class.java.getDeclaredField("stopStagedDsdPipeline")
            .also { it.isAccessible = true }.set(slm, { })
        engineField("sessionLifecycleManager").set(engine, slm)
        return engine to coordinator
    }

    /**
     * TA1 (what tested): under the creed, a target-rate change that diverges from the session's
     *   captured rate latches the structural-stale flag; the same change under WIDE, SOURCE_MATCHING
     *   and BIT_PERFECT leaves it clear; re-writing the current rate is a no-op under the creed.
     *
     * TA2 (user-observable): choosing another DSD rate while the creed plays takes effect at the next
     *   track boundary through the transport cycle; a listener on any other policy is never cycled by
     *   a setting that does not apply to them.
     *
     * TA3 (semantics): campaign invariants I3 and I9; the Iron Seal doctrine (`charter.I.2`:
     *   divergence latches at the boundary, HC1 monotonic latch); the `setDsdTransportOverride`
     *   DETECTOR precedent.
     */
    @Test
    fun `target rate change latches stale only under the creed`() {
        val (creedEngine, creedCoordinator) = alignedEngine(FidelityPolicy.MODULATED_DSD)
        creedEngine.setModulatedTargetDsdRate(DsdRate.DSD64)
        assertFalse("same rate is a no-op", creedCoordinator.structuralConfigStale)
        creedEngine.setModulatedTargetDsdRate(DsdRate.DSD128)
        assertTrue("creed + diverged rate must latch", creedCoordinator.structuralConfigStale)
        assertEquals(DsdRate.DSD128, creedEngine.modulatedTargetDsdRateLive)

        for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            val (engine, coordinator) = alignedEngine(p)
            engine.setModulatedTargetDsdRate(DsdRate.DSD128)
            assertFalse("policy $p must not latch on a rate change", coordinator.structuralConfigStale)
            assertEquals("the live value is still recorded under $p", DsdRate.DSD128, engine.modulatedTargetDsdRateLive)
        }
    }

    /**
     * TA1 (what tested): under the creed on a DAC carrying DSD64/128/256 with a counting stub in place of the
     *   staged-pipeline stop (the last act of `cancelAllPendingSwaps`): (a) stored DSD256 -> DSD128 changes
     *   the EFFECTIVE rate and cancels the staged swaps exactly once; (b) an UNSET store -> DSD64 (unset
     *   resolves to the DAC's lowest, DSD64) changes the stored value but not the effective rate and cancels
     *   nothing; (c) stored DSD512 (clamped to DSD256 by the DAC) -> DSD256 likewise cancels nothing; in (b)
     *   and (c) the stored write still lands (`modulatedTargetDsdRateLive` carries the new value) and the
     *   published stored rate follows.
     * TA2 (user-observable): A listener's first explicit rate choice, or a choice the DAC resolves to the
     *   rate already in force, does not tear down the staged next track and so costs no audible seam.
     * TA3 (semantics): SEAMLESSNESS BEFORE EFFICIENCY (Regent 2026-10-20); G3 Veritas R7 (Logis P2:
     *   `setModulatedTargetDsdRate` cancelled the staged swap on every stored change although the effective
     *   rate, which is what the staged session was built for, had not moved); the one-derivation rule.
     */
    @Test
    fun `a stored rate change cancels staged swaps only when the effective rate moves`() {
        fun counted(stored: DsdRate?): Pair<Stepped, IntArray> {
            val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
            engineField("modulatedTargetDsdRateLive").set(s.engine, stored)
            val calls = IntArray(1)
            SessionLifecycleManager::class.java.getDeclaredField("stopStagedDsdPipeline")
                .also { it.isAccessible = true }.set(s.slm, { calls[0]++ })
            return s to calls
        }

        val (moved, movedCalls) = counted(DsdRate.DSD256)
        moved.engine.setModulatedTargetDsdRate(DsdRate.DSD128)
        assertEquals("the effective rate moved 256 -> 128: staged swaps cancelled once", 1, movedCalls[0])

        val (unset, unsetCalls) = counted(null)
        unset.engine.setModulatedTargetDsdRate(DsdRate.DSD64)
        assertEquals("unset -> DSD64 resolves to the same effective DSD64: nothing cancelled", 0, unsetCalls[0])
        assertEquals("the stored write still lands", DsdRate.DSD64, unset.engine.modulatedTargetDsdRateLive)

        val (clamped, clampedCalls) = counted(DsdRate.DSD512)
        clamped.engine.setModulatedTargetDsdRate(DsdRate.DSD256)
        assertEquals("DSD512 clamps to DSD256 on this DAC, so 512 -> 256 moves nothing in force", 0, clampedCalls[0])
        assertEquals(DsdRate.DSD256, clamped.engine.modulatedTargetDsdRateLive)
    }

    // ---- Gate 2-B: the Engine-held step-down cap ----

    private val allProfiles = mapOf(
        DsdRate.DSD64 to nativeProfile,
        DsdRate.DSD128 to nativeProfile,
        DsdRate.DSD256 to nativeProfile,
        DsdRate.DSD512 to nativeProfile,
    )

    private val nativeLadder = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        nativeProfiles = allProfiles.filterKeys { it != DsdRate.DSD512 },
    )

    private val nativeLadder512 = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512),
        nativeProfiles = allProfiles,
    )

    private val wireSpec = com.voxmachinaaudio.player.audio.StreamSpec(
        sampleRateHz = 88_200, channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.DSD_RAW, endpointAddress = 0x07, feedbackEndpointAddress = 0x87,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private class Stepped(
        val engine: PlaybackEngine,
        val queue: PlaybackQueueCoordinator,
        val coordinator: com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator,
        val events: MutableList<com.voxmachinaaudio.player.engine.queue.QueueEvent>,
        val slm: SessionLifecycleManager,
    )

    private fun setField(target: Any, owner: Class<*>, name: String, value: Any?) {
        owner.getDeclaredField(name).also { it.isAccessible = true }.set(target, value)
    }

    /**
     * An aligned engine (stored rate [stored], session rate [session]) with the REAL step-down wiring
     * ([PlaybackEngine.newModulatorStepDown]) installed over a real coordinator, publisher and a
     * connection manager carrying [dac]; the command-context hop runs the act inline
     * (`commandContext = { it() }`), the queue dispatch is captured in `events` (`queueEventTap`), the
     * queue generation and the bridge's session generation both read 5, the lifecycle manager carries
     * an active DSD64 wire spec and the pause flag [paused], and - when [modulatedSession] - an active
     * session of the modulated DSD family (a never-run `PacedStreamingSession` allocated without its
     * constructor, with only its pipeline domain set: the one fact the Engine's session predicate reads).
     * [modulatedSession] false is a plain session of another family.
     */
    private fun steppedEngine(
        policy: FidelityPolicy,
        stored: DsdRate,
        dac: DsdCapabilityScanner.DacDsdProfile?,
        session: DsdRate = stored,
        paused: Boolean = false,
        modulatedSession: Boolean = true,
    ): Stepped {
        val (engine, queue) = alignedEngine(policy)
        engineField("modulatedTargetDsdRateLive").set(engine, stored)
        engineField("sessionModulatedTargetDsdRate").set(engine, session)
        val coordinator = com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator()
        engineField("coordinator").set(engine, coordinator)
        val usb = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        UsbConnectionManager::class.java.getDeclaredField("currentDsdProfile")
            .also { it.isAccessible = true }.set(usb, dac)
        engineField("usbConnectionManager").set(engine, usb)
        engineField("modulatorStepDown").set(engine, engine.newModulatorStepDown())

        queue.currentGeneration.set(5L)
        val bridge = engineField("queueEventBridge").get(engine) as QueueEventBridge
        setField(bridge, QueueEventBridge::class.java, "queueSessionGeneration", java.util.concurrent.atomic.AtomicLong(5L))
        val slm = engineField("sessionLifecycleManager").get(engine) as SessionLifecycleManager
        val flow = kotlinx.coroutines.flow.MutableStateFlow(paused)
        setField(slm, SessionLifecycleManager::class.java, "_sessionPaused", flow)
        setField(slm, SessionLifecycleManager::class.java, "sessionPaused", flow)
        slm.activeSessionSpec = wireSpec
        val paced = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java)
        com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java.getDeclaredField("pipelineDomain")
            .also { it.isAccessible = true }
            .set(paced, if (modulatedSession) PipelineDomain.DSD_MODULATED else PipelineDomain.FLOAT32)
        slm.activeSession = paced as com.voxmachinaaudio.player.engine.session.PacedStreamingSession

        val events = mutableListOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>()
        engine.commandContext = { block -> block() }
        engine.queueEventTap = { events += it }
        return Stepped(engine, queue, coordinator, events, slm)
    }

    private fun cost() = com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.CostStarvation(0.9)

    /**
     * TA1 (what tested): Under the creed with stored/session DSD256 and a DAC carrying DSD64/128/256, a
     *   CostStarvation verdict judged under the current generation (5) sets the cap to DSD128; the STORED
     *   rate (`modulatedTargetDsdRateLive`) is still DSD256, the effective rate (44 100 Hz source) is
     *   DSD128; exactly one E18 error is in the inbox, naming DSD256 and DSD128; the structural-stale
     *   latch is set (effective 128 differs from the session's captured 256); and exactly ONE queue
     *   event was dispatched, RestartCurrentAtPositionMs(0) (no pacing snapshot yet: the track-start
     *   fallback), through the real `requestRegimeRebuild`.
     * TA2 (user-observable): The listener's choice is never rewritten: the picker still reads DSD256;
     *   the Engine plays DSD128, says so once, and restarts the track at the audible position.
     * TA3 (semantics): The Engine never lowers a persisted user value (effective = min(stored, cap)),
     *   HC1 monotonic latch on the EFFECTIVE divergence; the verdict -> step-down -> restart chain of
     *   Gate 2-B item 4, behaviourally (the source pin is `ModulatorCostPinsTest`).
     */
    @Test
    fun `a certain starvation caps the effective rate leaves the stored rate alone and restarts once`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        assertFalse(s.queue.structuralConfigStale)
        assertNull(s.engine.modulatedTargetDsdRateCap)
        s.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD256, s.engine.modulatedTargetDsdRateLive)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateEffective(44_100))
        val errors = s.coordinator.snapshot().errors
        assertEquals(1, errors.size)
        assertEquals(ErrorCode.MODULATOR_STEPPED_DOWN, errors.single().code)
        assertTrue(errors.single().summary.contains("DSD256") && errors.single().summary.contains("DSD128"))
        assertTrue(s.queue.structuralConfigStale)
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtPositionMs(0L),
            ),
            s.events,
        )
    }

    /**
     * TA1 (what tested): COUNTEREXAMPLE A. The session runs DSD256 and starves; the listener has since
     *   stored DSD512 (the DAC carries DSD512). A certain verdict steps from the SESSION's DSD256 to
     *   DSD128: the cap is DSD128 (not DSD256), the stored rate stays DSD512, the effective rate is
     *   DSD128, the E18 bubble names DSD256 and DSD128 and never DSD512, and one restart is dispatched.
     * TA2 (user-observable): The bubble reports what actually starved, and the listener's later choice
     *   is neither rewritten nor reported as the failing rate.
     * TA3 (semantics): The step is session-relative (Gate 2-B item 2), not effective-relative.
     */
    @Test
    fun `counterexample A - a listener selection after the session started does not move the step`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD512, nativeLadder512, session = DsdRate.DSD256)
        s.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD512, s.engine.modulatedTargetDsdRateLive)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateEffective(44_100))
        val summary = s.coordinator.snapshot().errors.single().summary
        assertTrue(summary.contains("DSD256") && summary.contains("DSD128"))
        assertFalse(summary.contains("DSD512"))
        assertEquals(1, s.events.size)
    }

    /**
     * TA1 (what tested): COUNTEREXAMPLE B. The session runs DSD256 and starves; the stored rate was
     *   lowered to DSD128 meanwhile. The Engine steps to DSD128 (one below the session's rate), NOT to
     *   DSD64 (one below the effective rate): the effective rate is DSD128, the cap is never DSD64, the
     *   bubble names DSD256 and DSD128 and not DSD64, one restart is dispatched.
     * TA2 (user-observable): A listener who had already lowered the rate is not stepped a second time by
     *   a verdict about the rate they left.
     * TA3 (semantics): The step is session-relative; a cap does not sink below what it needs to.
     */
    @Test
    fun `counterexample B - a stored rate lowered meanwhile is not stepped a second time`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD128, nativeLadder, session = DsdRate.DSD256)
        s.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateEffective(44_100))
        assertTrue(s.engine.modulatedTargetDsdRateCap != DsdRate.DSD64)
        val summary = s.coordinator.snapshot().errors.single().summary
        assertTrue(summary.contains("DSD256") && summary.contains("DSD128"))
        assertFalse(summary.contains("DSD64"))
        assertEquals(1, s.events.size)
    }

    /**
     * TA1 (what tested): A verdict judged under generation 5 when the queue coordinator's current
     *   generation has since moved to 6 (a skip or seek-restart landed) is dropped at the act: no cap, no
     *   error, no queue event; the same when only the bridge's session generation moved; and with the
     *   generations equal it acts (one event).
     * TA2 (user-observable): A verdict about a session that has been replaced never restarts the new one.
     * TA3 (semantics): The generation guard at the Engine act (Gate 2-B fixup item 15b), the command
     *   context hop re-checking after the hop.
     */
    @Test
    fun `a verdict whose generation has moved is dropped at the engine act`() {
        val moved = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        moved.queue.currentGeneration.set(6L)
        moved.engine.handleModulatorCostVerdict(cost(), 5L)
        assertNull(moved.engine.modulatedTargetDsdRateCap)
        assertTrue(moved.coordinator.snapshot().errors.isEmpty())
        assertTrue(moved.events.isEmpty())

        val bridgeMoved = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        val bridge = engineField("queueEventBridge").get(bridgeMoved.engine) as QueueEventBridge
        bridge.queueSessionGeneration.set(6L)
        bridgeMoved.engine.handleModulatorCostVerdict(cost(), 5L)
        assertNull(bridgeMoved.engine.modulatedTargetDsdRateCap)
        assertTrue(bridgeMoved.events.isEmpty())

        val live = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        live.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(1, live.events.size)
    }

    /**
     * TA1 (what tested): The restart's pause preservation: with the lifecycle manager reporting the
     *   session paused, the step-down's restart leaves `pendingStartPaused` true (read at the act); with
     *   it playing, false.
     * TA2 (user-observable): A rate step-down on a paused track does not resume it.
     * TA3 (semantics): Gate 2-B item 10 (`pendingStartPaused` snapshotted at the act, not at the verdict).
     */
    @Test
    fun `the step-down restart preserves the pause state at the act`() {
        for (paused in listOf(true, false)) {
            val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder, paused = paused)
            s.engine.handleModulatorCostVerdict(cost(), 5L)
            assertEquals("paused=$paused", paused, engineField("pendingStartPaused").get(s.engine))
        }
    }

    /**
     * TA1 (what tested): Stored rate DSD256 with a cap of DSD128 placed by a verdict: re-writing the SAME
     *   stored rate leaves the cap in place (effective stays DSD128); writing a DIFFERENT rate (DSD64)
     *   clears the cap and the effective rate becomes DSD64; with a fresh cap, writing DSD128 clears the
     *   cap and the stored value is DSD128; `clearModulatedRateCap()` (the dropdown selection door and the
     *   connection reset) clears a cap without changing the stored rate, publishes the cleared figure,
     *   and is a no-op when none is set (no pending-swap cancellation, no latch under a non-creed policy).
     * TA2 (user-observable): An unrelated preference write does not lift a cap the Engine placed;
     *   selecting a rate, or a new DAC connection, starts clean.
     * TA3 (semantics): "Cleared when the listener selects" (the Regent's ruling) and the cap's
     *   connection scope; the stored value is byte-identical throughout.
     */
    @Test
    fun `selecting a rate or resetting the connection clears the cap and re-writing the same rate does not`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        s.engine.handleModulatorCostVerdict(cost(), 5L)
        s.engine.setModulatedTargetDsdRate(DsdRate.DSD256)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateEffective(44_100))
        s.engine.setModulatedTargetDsdRate(DsdRate.DSD64)
        assertNull(s.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD64, s.engine.modulatedTargetDsdRateEffective(44_100))

        val t = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        t.engine.handleModulatorCostVerdict(cost(), 5L)
        t.engine.setModulatedTargetDsdRate(DsdRate.DSD128)
        assertNull(t.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD128, t.engine.modulatedTargetDsdRateEffective(44_100))
        assertEquals(DsdRate.DSD128, t.engine.modulatedTargetDsdRateLive)

        // The dropdown / connection-reset door: the cap goes, the stored rate stays, the figure is published.
        val u = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        u.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(DsdRate.DSD128, u.engine.modulatedTargetDsdRateCap)
        u.engine.clearModulatedRateCap()
        assertNull(u.engine.modulatedTargetDsdRateCap)
        assertEquals(DsdRate.DSD256, u.engine.modulatedTargetDsdRateLive)
        assertEquals(DsdRate.DSD256, u.engine.modulatedTargetDsdRateEffective(44_100))
        val published = (engineField("diagnosticsPublisher").get(u.engine) as com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher)
            .diagnostics.value
        assertNull(published.modulatedRateCap)
        assertEquals(DsdRate.DSD256, published.modulatedStoredRate)
        u.engine.clearModulatedRateCap() // no cap: a no-op, not a crash
        assertNull(u.engine.modulatedTargetDsdRateCap)
    }

    /**
     * TA1 (what tested): A cap of DSD64 placed on one DAC, with stored DSD256: a 384 000 Hz track's
     *   effective rate is DSD128 (never DSD64: 2 822 400 < 8 x 384 000 = 3 072 000, hand-figured), so the
     *   classifier would not refuse it (no E36); a 44 100 Hz track's is DSD64; after the connection reset
     *   door `clearModulatedRateCap()` (a different DAC starts clean) both read the stored DSD256.
     * TA2 (user-observable): A stall relief on one track never turns a high-rate track into a refusal, and
     *   never follows the listener to another DAC.
     * TA3 (semantics): The one effective-rate derivation as the Engine's lambdas read it, and the cap's
     *   connection scope (stale cap on a new DAC cleared).
     */
    @Test
    fun `a cap never refuses a high rate track and does not survive the connection`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        engineField("modulatedTargetDsdRateCap").set(s.engine, DsdRate.DSD64)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateEffective(384_000))
        assertEquals(DsdRate.DSD64, s.engine.modulatedTargetDsdRateEffective(44_100))
        s.engine.clearModulatedRateCap()
        assertEquals(DsdRate.DSD256, s.engine.modulatedTargetDsdRateEffective(384_000))
        assertEquals(DsdRate.DSD256, s.engine.modulatedTargetDsdRateEffective(44_100))
    }

    /**
     * TA1 (what tested): An UncertainStarvation (each cause) under the creed raises ONE E40 error per
     *   verdict (four causes, four confessions: foldable by the inbox) and leaves the cap null, the
     *   structural latch clear and no queue event; a CostStarvation at the floor (session DSD64) raises one
     *   E40 error naming DSD64 with the same nothing-else; a Healthy verdict and a verdict (certain or
     *   uncertain) on a session that is NOT the modulated family (a plain session under WIDE) leave the inbox
     *   empty.
     * TA2 (user-observable): Starvation is never silent, never blamed on a cause the Engine cannot prove,
     *   and only a certain modulator limit under the creed ever changes the rate.
     * TA3 (semantics): The certainty gate, the no-silence law (Regent, 2026-10-23) and the session-keyed
     *   scope of the confessions (Primus P1-2), at the Engine seat.
     */
    @Test
    fun `uncertain and floor verdicts are confessed typed and change nothing - healthy and off-creed say nothing`() {
        val creed = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        for (cause in com.voxmachinaaudio.player.engine.regime.UncertainCause.values()) {
            creed.engine.handleModulatorCostVerdict(
                com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.UncertainStarvation(cause), 5L,
            )
        }
        val uncertain = creed.coordinator.snapshot().errors
        assertEquals("the four confessions fold into one tallied entry", 1, uncertain.size)
        assertEquals(com.voxmachinaaudio.player.engine.regime.UncertainCause.values().size, uncertain.single().count)
        assertTrue(uncertain.all { it.code == ErrorCode.MODULATED_STARVATION })

        val floor = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD64, nativeLadder)
        floor.engine.handleModulatorCostVerdict(cost(), 5L)
        val floorErrors = floor.coordinator.snapshot().errors
        assertEquals(1, floorErrors.size)
        assertEquals(ErrorCode.MODULATED_STARVATION, floorErrors.single().code)
        assertTrue(floorErrors.single().summary.contains("DSD64"))

        for (s in listOf(creed, floor)) {
            assertNull(s.engine.modulatedTargetDsdRateCap)
            assertFalse(s.queue.structuralConfigStale)
            assertTrue(s.events.isEmpty())
        }

        val quiet = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        quiet.engine.handleModulatorCostVerdict(com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.Healthy, 5L)
        val wide = steppedEngine(FidelityPolicy.WIDE, DsdRate.DSD256, nativeLadder, modulatedSession = false)
        wide.engine.handleModulatorCostVerdict(cost(), 5L)
        wide.engine.handleModulatorCostVerdict(
            com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.UncertainStarvation(
                com.voxmachinaaudio.player.engine.regime.UncertainCause.DECODER_TIME_SHARE,
            ),
            5L,
        )
        for (s in listOf(quiet, wide)) {
            assertNull(s.engine.modulatedTargetDsdRateCap)
            assertTrue(s.coordinator.snapshot().errors.isEmpty())
            assertFalse(s.queue.structuralConfigStale)
            assertTrue(s.events.isEmpty())
        }
    }

    /**
     * TA1 (what tested): The creed is LEFT mid-track: the live policy is WIDE while the running session is still
     *   the modulated family (stored/session DSD256, DAC DSD64/128/256), through the real
     *   `handleModulatorCostVerdict` and the real wiring. A CostStarvation raises ONE E40 confession naming DSD256
     *   and saying the policy was changed, sets NO cap, dispatches NO queue event and leaves the structural latch
     *   clear; an UncertainStarvation (each of four causes) raises the uncertain E40 (folded into one tallied
     *   entry) with the same nothing-else. A Healthy verdict says nothing.
     * TA2 (user-observable): A listener who changes the fidelity policy while a creed track is playing and
     *   whose track then starves is told so, truthfully, and the track is not torn down and restarted by a cap
     *   the new policy cannot use.
     * TA3 (semantics): Primus P1-2 (the confession is keyed on the SESSION, not the live policy); the no-silence law
     *   for sustained starvation (F-SL-3); F-M (a policy change takes effect at the next track).
     */
    @Test
    fun `a starvation on a creed session whose policy was left is confessed and acts on nothing`() {
        val costS = steppedEngine(FidelityPolicy.WIDE, DsdRate.DSD256, nativeLadder, modulatedSession = true)
        costS.engine.handleModulatorCostVerdict(cost(), 5L)
        val errors = costS.coordinator.snapshot().errors
        assertEquals(1, errors.size)
        assertEquals(ErrorCode.MODULATED_STARVATION, errors.single().code)
        assertTrue(errors.single().summary.contains("DSD256"))
        assertTrue(errors.single().summary.contains("has since been changed"))

        val uncertain = steppedEngine(FidelityPolicy.WIDE, DsdRate.DSD256, nativeLadder, modulatedSession = true)
        for (cause in com.voxmachinaaudio.player.engine.regime.UncertainCause.values()) {
            uncertain.engine.handleModulatorCostVerdict(
                com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.UncertainStarvation(cause), 5L,
            )
        }
        uncertain.engine.handleModulatorCostVerdict(com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.Healthy, 5L)
        val uncertainErrors = uncertain.coordinator.snapshot().errors
        assertEquals(1, uncertainErrors.size)
        assertEquals(com.voxmachinaaudio.player.engine.regime.UncertainCause.values().size, uncertainErrors.single().count)
        assertTrue(uncertainErrors.single().summary.contains("could not be determined"))

        for (s in listOf(costS, uncertain)) {
            assertNull(s.engine.modulatedTargetDsdRateCap)
            assertFalse(s.queue.structuralConfigStale)
            assertTrue(s.events.isEmpty())
        }
    }

    /**
     * TA1 (what tested): The admission door when the live policy LEFT the creed during the first fill (WIDE live,
     *   launched at DSD256 on a DAC with lower rates): `stepDownModulatorAtAdmission` returns a restart thunk (NOT
     *   null, which would make the dispatcher halt with the floor copy), sets NO cap and raises NO error; invoking
     *   the thunk dispatches the same restart the step-down uses (RestartCurrentAtPositionMs(0) here; the frame
     *   carrier wins when one is pending). At the real floor (creed live, DSD64) it still returns null, caps nothing
     *   and says nothing here (the dispatcher's E17 floor copy is that null's only consumer).
     * TA2 (user-observable): A listener who changed the fidelity policy while a creed track was starting gets that
     *   track on the new policy, not a halt that says "no lower DSD rate is available" about a floor that was never
     *   reached; the true floor still halts with its true copy.
     * TA3 (semantics): Primus P2-1 (no false cause in a message); the step-down's own restart path is reused, no
     *   event is new.
     */
    @Test
    fun `the admission door rebuilds cold when the creed was left and keeps the floor for the floor`() {
        val left = steppedEngine(FidelityPolicy.WIDE, DsdRate.DSD256, nativeLadder)
        val thunk = left.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))
        assertTrue("a creed left during the fill is not the floor", thunk != null)
        assertNull(left.engine.modulatedTargetDsdRateCap)
        assertTrue(left.coordinator.snapshot().errors.isEmpty())
        assertTrue(left.events.isEmpty())
        thunk!!.invoke()
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtPositionMs(0L),
            ),
            left.events,
        )

        val seek = steppedEngine(FidelityPolicy.WIDE, DsdRate.DSD256, nativeLadder)
        engineField("pendingStartSeekFrame").set(seek.engine, 12_345L)
        seek.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))!!.invoke()
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtFrame(12_345L),
            ),
            seek.events,
        )

        val floor = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD64, nativeLadder)
        assertNull(floor.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD64)))
    }

    private fun unsustainable(rate: DsdRate, sourceHz: Int = 44_100) =
        com.voxmachinaaudio.player.engine.session.ModulatorUnsustainableAtAdmission(rate, sourceHz, 1.4)

    /**
     * TA1 (what tested): The pre-admission door `stepDownModulatorAtAdmission(DSD256 at 44 100 Hz)` under
     *   the creed returns a restart thunk, has already set the cap to DSD128 and confessed one E18, and
     *   dispatched NOTHING yet; at the floor (DSD64) it returns null and changes nothing. Invoking the
     *   thunk dispatches the restart: with a pending seek FRAME of 12 345 it is RestartCurrentAtFrame(12
     *   345) (the frame carrier wins); with only a pending position of 4 200 ms it is
     *   RestartCurrentAtPositionMs(4 200); with neither it is RestartCurrentAtPositionMs(0); and
     *   `pendingStartPaused` (set true by the launch) is still true afterwards.
     * TA2 (user-observable): A launch whose first fill proves the rate unsustainable is restarted one
     *   step lower at the position it was started for (a seek restart stays a seek, a paused start stays
     *   paused); at the lowest step it is not restarted in a loop.
     * TA3 (semantics): Gate 2-B items 3 and 10 (both carriers preserved; `pendingStartPaused` left as the
     *   launch set it); the same `ModulatorStepDown` as the mid-track door.
     */
    @Test
    fun `the admission door restarts at the launch position with both carriers preserved`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        engineField("pendingStartPaused").set(s.engine, true)
        engineField("pendingStartSeekFrame").set(s.engine, 12_345L)
        engineField("pendingStartSeekPositionMs").set(s.engine, 999L)
        val thunk = s.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))
        assertTrue(thunk != null)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)
        assertEquals(1, s.coordinator.snapshot().errors.size)
        assertTrue(s.events.isEmpty())
        thunk!!.invoke()
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtFrame(12_345L),
            ),
            s.events,
        )
        assertEquals(true, engineField("pendingStartPaused").get(s.engine))

        val ms = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        engineField("pendingStartSeekPositionMs").set(ms.engine, 4_200L)
        ms.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))!!.invoke()
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtPositionMs(4_200L),
            ),
            ms.events,
        )

        val none = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        none.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))!!.invoke()
        assertEquals(
            listOf<com.voxmachinaaudio.player.engine.queue.QueueEvent>(
                com.voxmachinaaudio.player.engine.queue.QueueEvent.RestartCurrentAtPositionMs(0L),
            ),
            none.events,
        )

        val floor = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD64, nativeLadder)
        assertNull(floor.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD64)))
        assertNull(floor.engine.modulatedTargetDsdRateCap)
        assertTrue(floor.coordinator.snapshot().errors.isEmpty())
    }

    /**
     * TA1 (what tested): The admission restart thunk is refused when the queue generation moved after the
     *   decision (generation 5 at the decision, 6 at the act): no event is dispatched, while the cap the
     *   decision set stays applied (DSD128).
     * TA2 (user-observable): A listener who skipped away while the launch was failing does not get the
     *   old track restarted; the next start classifies at the lowered rate.
     * TA3 (semantics): The admission restart's generation guard (Gate 2-B item 10).
     */
    @Test
    fun `the admission restart is refused when the generation moved but the cap stays`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        val thunk = s.engine.stepDownModulatorAtAdmission(unsustainable(DsdRate.DSD256))!!
        s.queue.currentGeneration.set(6L)
        thunk()
        assertTrue(s.events.isEmpty())
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)
    }

    /**
     * TA1 (what tested): A fault inside the act (the queue tap throws) is contained: the handler returns
     *   normally, the cap and the bubble stand; and a block handed to the command context that is never
     *   run (a context that drops it) leaves the engine untouched.
     * TA2 (user-observable): A failing restart never crashes the engine's scope or the snapshot
     *   collector; a verdict that never reaches the context changes nothing.
     * TA3 (semantics): Gate 2-B item 15c (try/catch isolation) and the command-context hop (item 10).
     */
    @Test
    fun `a fault in the act is contained and an undelivered block changes nothing`() {
        val s = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        s.engine.queueEventTap = { throw IllegalStateException("queue bridge fault") }
        s.engine.handleModulatorCostVerdict(cost(), 5L)
        assertEquals(DsdRate.DSD128, s.engine.modulatedTargetDsdRateCap)

        val dropped = steppedEngine(FidelityPolicy.MODULATED_DSD, DsdRate.DSD256, nativeLadder)
        dropped.engine.commandContext = { _ -> }
        dropped.engine.handleModulatorCostVerdict(cost(), 5L)
        assertNull(dropped.engine.modulatedTargetDsdRateCap)
        assertTrue(dropped.coordinator.snapshot().errors.isEmpty())
        assertTrue(dropped.events.isEmpty())
    }
}
