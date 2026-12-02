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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import android.hardware.usb.UsbDevice
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.*
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.common.WideSelectionOutcome
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.queue.ModulatedBuilderHarness
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.PrewarmController
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.heretical.HereticalControllerState
import com.voxmachinaaudio.player.heretical.HereticalPipeline
import com.voxmachinaaudio.player.persistence.WideOutputTargetStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The Wide selection door at the service: the real `wideOutputTargetSelectionIsAdmissibleNow` and the real
 * `selectWideOutputTarget` over an Unsafe-allocated service and engine (no USB playback), a real queue coordinator and
 * bridge, a real [PrewarmController], and a real [WideOutputTargetStore] over an in-memory DataStore. The reservation and
 * the in-transaction conditional save are retired (Second Coda P-J): the door checks admissibility under `flipMutex`, then
 * saves plainly, then publishes the cache, then the engine forces the structural latch.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackServiceWideRecoveryTest {
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }
    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))
    private fun field(instance: Any, name: String, value: Any?) {
        instance.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.set(instance, value) }
    }
    private val stale = WideOutputTarget(12_345, 7)

    private class FakeStore : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        var fail = false
        var transactions = 0
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            transactions++
            val next = transform(data.value)
            if (fail) throw IOException("injected disk failure")
            data.value = next
            return next
        }
    }

    private inner class Rig(
        saved: WideOutputTarget = stale,
        rates: Set<Int> = setOf(48_000),
    ) {
        val service = allocate(PlaybackService::class.java)
        val engine = allocate(PlaybackEngine::class.java)
        val usb = allocate(UsbConnectionManager::class.java)
        val device = allocate(UsbDevice::class.java).also {
            field(it, "mName", "/dev/bus/usb/001/001"); field(it, "mVendorId", 10); field(it, "mProductId", 20)
        }
        val bridge = allocate(QueueEventBridge::class.java)
        val coordinator = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val backing = FakeStore()
        val pending = AtomicInteger(0)
        val adopting = MutableStateFlow(false)
        val policy = MutableStateFlow(FidelityPolicy.WIDE)
        val flipping = MutableStateFlow(false)
        val heretical = MutableStateFlow(HereticalControllerState.Idle)
        init {
            field(bridge, "passagePublishLock", Any())
            field(bridge, "pendingTransitionCount", pending)
            field(bridge, "queueCoordinator", coordinator)
            val dsp = DspChainManagerShell.allocate()
            field(dsp, "sessionAdopting", adopting)
            val pipeline = allocate(HereticalPipeline::class.java)
            field(pipeline, "hereticalState", heretical)
            field(engine, "queueEventBridge", bridge)
            field(engine, "dspChainManager", dsp)
            field(engine, "usbConnectionManager", usb)
            field(engine, "activeFidelityPolicy", FidelityPolicy.WIDE)
            field(usb, "currentDevice", device)
            val diagnostics = DeviceDiagnostics(
                vendorId = 10, productId = 20, deviceName = "fixture", audioSpecVersion = 0x0200,
                altSettingCount = 1, chosenAltSetting = 1, endpointAddress = 1, feedbackEndpointAddress = 0,
                syncType = SyncType.ASYNCHRONOUS, clockRangeQuerySucceeded = true, setCurSucceeded = true,
                discoveredSampleRates = rates, scanLog = emptyList(),
                dacCapabilities = DacCapabilities(DsdCapabilityScanner.DacDsdProfile(),
                    listOf(TestProfiles.alt1S16().copy(sampleRates = rates))),
            )
            field(engine, "playbackDiagnostics", MutableStateFlow(PlaybackDiagnostics(device = diagnostics)))
            field(service, "engine", engine)
            field(service, "_selectedPolicy", policy)
            field(service, "_flipInProgress", flipping)
            field(service, "hereticalPipeline", pipeline)
            field(service, "flipMutex", Mutex())
            field(service, "wideOutputTargetStore", WideOutputTargetStore(backing))
            val publishedState = MutableStateFlow<WideOutputTargetState?>(null)
            field(service, "_wideOutputTargetState", publishedState)
            field(service, "wideOutputTargetState", publishedState.asStateFlow())
            saved(saved)
        }
        fun saved(target: WideOutputTarget) = field(service, "wideOutputTargetsByDevice", mapOf((10 to 20) to target))
        fun cached(): WideOutputTarget? = service.javaClass.getDeclaredField("wideOutputTargetsByDevice")
            .also { it.isAccessible = true }.get(service).let { (it as Map<*, *>)[10 to 20] as WideOutputTarget? }
        fun accept(target: WideOutputTarget) = service.wideOutputTargetSelectionIsAdmissibleNow(device, 10, 20, target)
        fun select(target: WideOutputTarget): WideSelectionOutcome = runBlocking { service.selectWideOutputTarget(10, 20, target) }
        fun published(): WideOutputTarget? = service.wideOutputTargetState.value?.target
        fun durable(): WideOutputTarget = runBlocking { WideOutputTargetStore(backing).load(10, 20) }
    }

    /** A controller whose build never completes: the controller reads Building until [gate] is released. */
    private class BuildingController {
        val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = PrewarmController(
            pipelineBuilder = { _, _ -> gate.await(); throw IllegalStateException("never completes") },
            currentGeneration = AtomicLong(0L),
        )
        fun start(): PrewarmController {
            scope.launch {
                controller.beginPrewarm(OneFilePlaybackRequest(uriString = "content://t/b", displayName = "b"), 0L, ModulatedBuilderHarness.regime)
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!controller.isPrewarmActive.value && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("the controller reached Building", controller.isPrewarmActive.value)
            return controller
        }
        fun stop() { gate.completeExceptionally(IllegalStateException("test over")); scope.cancel() }
    }

    /** A controller that has finished its build: it reads Ready. */
    private fun readyController(): PrewarmController {
        val controller = PrewarmController(
            pipelineBuilder = { _, _ ->
                PrewarmController.PipelineBuildResult(
                    payload = SessionPayload.FloatPayload(SessionLifecycleManagerFixture.floatProbe(48_000).pipeline),
                    regime = ModulatedBuilderHarness.regime,
                )
            },
            currentGeneration = AtomicLong(0L),
        )
        runBlocking { controller.beginPrewarm(OneFilePlaybackRequest(uriString = "content://t/r", displayName = "r"), 0L, ModulatedBuilderHarness.regime) }
        assertTrue("the controller reached Ready", controller.isPrewarmActive.value)
        return controller
    }

    /**
     * TA1: Calls real service acceptance with stale saved axes; clears each axis in either order, updates the current
     *   saved pair, and requires both steps to be accepted. (Modified by Chosen Measure G1: the "invalid Annex pins" leg and the
     *   two engine-pin assertions are deleted with the Bellows and the Gauge, I-4; the monotonic clearing is unchanged.)
     * TA2: The listener can recover obsolete output choices through the two existing Auto controls.
     * TA3: Channel Witness I2 recovery: strictly monotonic clearing requires no valid playback pair.
     */
    @Test fun stale_pair_can_be_cleared_one_axis_at_a_time() {
        for (first in listOf(WideOutputTarget(null, 7), WideOutputTarget(12_345, null))) {
            val rig = Rig()
            assertTrue(rig.accept(first))
            rig.saved(first)
            assertTrue(rig.accept(WideOutputTarget.AUTO))
        }
    }

    /**
     * TA1: Exercises the real service decision and engine guard while detached, for another DAC, under another policy,
     *   during flip and Heretical preparation, while the next track is Building and Ready, and during session adoption
     *   (all refused); then with a pending boundary counted and with a consumed controller (the armed-swap window), both
     *   of which must be accepted.
     * TA2: The Wide output picker is locked while the next track is being built and while a session is being adopted, and
     *   is usable while a queued track is armed or its change is pending (the choice then applies from the next track
     *   after); recovery cannot edit another DAC or bypass those locks.
     * TA3: Second Coda I1/P-B (the door locks the prewarm window and adoption only; every other window is deferred by the
     *   latch) with Channel Witness I2/I3 (the recovery exception follows all the identity and policy guards).
     */
    @Test fun the_door_refuses_identity_policy_prewarm_and_adoption_but_admits_armed_and_pending_windows() {
        val rig = Rig()
        field(rig.usb, "currentDevice", null)
        assertFalse(rig.accept(WideOutputTarget.AUTO))
        field(rig.usb, "currentDevice", rig.device)
        assertFalse(rig.service.wideOutputTargetSelectionIsAdmissibleNow(rig.device, 30, 40, WideOutputTarget.AUTO))
        rig.policy.value = FidelityPolicy.BIT_PERFECT
        assertFalse(rig.accept(WideOutputTarget.AUTO)); rig.policy.value = FidelityPolicy.WIDE
        rig.flipping.value = true
        assertFalse(rig.accept(WideOutputTarget.AUTO)); rig.flipping.value = false
        rig.heretical.value = HereticalControllerState.Preparing
        assertFalse(rig.accept(WideOutputTarget.AUTO)); rig.heretical.value = HereticalControllerState.Idle

        val building = BuildingController()
        try {
            field(rig.bridge, "prewarmController", building.start())
            assertFalse("Building locks the door", rig.accept(WideOutputTarget.AUTO))
        } finally {
            building.stop()
        }
        val ready = readyController()
        field(rig.bridge, "prewarmController", ready)
        assertFalse("Ready locks the door", rig.accept(WideOutputTarget.AUTO))
        ready.consume()
        assertTrue("a consumed controller (the swap is armed) leaves the door open", rig.accept(WideOutputTarget.AUTO))

        rig.pending.set(1)
        assertTrue("a pending boundary leaves the door open", rig.accept(WideOutputTarget.AUTO)); rig.pending.set(0)
        rig.adopting.value = true
        assertFalse("session adoption locks the door", rig.accept(WideOutputTarget.AUTO)); rig.adopting.value = false
        assertTrue(rig.accept(WideOutputTarget.AUTO))
    }

    /**
     * TA1: Requests an inadmissible new depth, the unchanged stale pair, and a previously clearing request after the live
     *   saved pair changes; requires refusal, then verifies admissible new values are accepted. (Modified by Chosen Measure
     *   G1: the pins are retired, so a new value that the DAC carries is no longer refused "effective Annex invalid"; the
     *   rows `(48k, null)` and `(48k, 16)` flip from refused to accepted because the DAC carries them, and the pin
     *   resets at the end are deleted.)
     * TA2: Auto recovery cannot smuggle in a new unsupported choice or restore a stale axis after another save.
     * TA3: Channel Witness I2: compare against the current saved pair on every acceptance, not a menu snapshot.
     */
    @Test fun recovery_cannot_add_unsupported_values_or_use_an_obsolete_saved_pair() {
        val rig = Rig()
        assertFalse(rig.accept(stale))
        assertFalse(rig.accept(WideOutputTarget(null, 24)))
        val oldClearingRequest = WideOutputTarget(null, 7)
        assertTrue(rig.accept(oldClearingRequest))
        rig.saved(WideOutputTarget(48_000, 16))
        assertFalse(rig.accept(oldClearingRequest))
        assertTrue(rig.accept(WideOutputTarget(48_000, null)))
        assertTrue(rig.accept(WideOutputTarget(48_000, 16)))
    }

    /**
     * TA1: Selects an admitted 96k/16 pair through the real `selectWideOutputTarget` on a Wide engine over a real queue
     *   coordinator and an in-memory store; reads the outcome, the durable store, the service cache, the published
     *   per-DAC state and the structural latch.
     * TA2: Choosing a Wide output format saves it for this DAC, shows it in the picker at once, and makes the next
     *   track boundary rebuild the pipeline at it, without touching the track that is playing.
     * TA3: Second Coda I1/P-J: durable save, then cache, then the latch force (the house order, formerly shared with the Bellows and Gauge);
     *   a time-of-check gap is benign because the latch defers.
     */
    @Test fun an_accepted_edit_is_saved_cached_published_and_forces_the_latch() {
        val rig = Rig(saved = WideOutputTarget.AUTO, rates = setOf(48_000, 96_000))
        val chosen = WideOutputTarget(96_000, 16)
        assertFalse(rig.coordinator.structuralConfigStale)
        assertEquals(WideSelectionOutcome.SAVED, rig.select(chosen))
        assertEquals("durable", chosen, rig.durable())
        assertEquals("cache", chosen, rig.cached())
        assertEquals("published", chosen, rig.published())
        assertTrue("the latch is forced", rig.coordinator.structuralConfigStale)
    }

    /**
     * TA1: Starts a real [PrewarmController] build, selects a pair through the real door (it must be refused, the store
     *   untouched, the latch unforced), then consumes the controller and selects again (it must be accepted).
     * TA2: While the next track is being built the output-format change is declined with nothing written, and the same
     *   tap is honoured as soon as the build is over; no half-applied format ever reaches the pipeline being built.
     * TA3: Second Coda I1: the door reads the controller's value synchronously (`isPrewarmActiveNow`), not the lagging
     *   `_isPrewarmActive` mirror (Logis P2-2).
     */
    @Test fun an_edit_during_the_prewarm_window_is_refused_unwritten_and_honoured_after() {
        val rig = Rig(saved = WideOutputTarget.AUTO, rates = setOf(48_000, 96_000))
        val building = BuildingController()
        try {
            field(rig.bridge, "prewarmController", building.start())
            assertEquals("a locked door is LOCKED, not UNAVAILABLE", WideSelectionOutcome.LOCKED, rig.select(WideOutputTarget(96_000, 16)))
            assertEquals("nothing written", 0, rig.backing.transactions)
            assertEquals(WideOutputTarget.AUTO, rig.cached())
            assertFalse(rig.coordinator.structuralConfigStale)
            rig.bridge.prewarmController!!.consume()
            assertEquals(WideSelectionOutcome.SAVED, rig.select(WideOutputTarget(96_000, 16)))
            assertTrue(rig.coordinator.structuralConfigStale)
        } finally {
            building.stop()
        }
    }

    /**
     * TA1: Selects an admitted pair through the real `selectWideOutputTarget` (a) while a prewarmed controller is Ready,
     *   (b) while a session is being adopted, and (c) while neither holds but the pair is one the DAC does not carry.
     *   Requires LOCKED, LOCKED and UNAVAILABLE respectively, with nothing written and the latch unforced in all three.
     * TA2: A Wide output change refused only because the next track is being prepared is reported as "try again once
     *   the preparation ends" (LOCKED), never as "this format is no longer available" (UNAVAILABLE): the listener is not
     *   told a perfectly good choice has vanished.
     * TA3: Second Coda I1 (the door locks the prewarm window and adoption; the two causes of a refusal are typed apart)
     *   with W10/Ergonomicus F2 (causes never conflated).
     */
    @Test fun a_refusal_by_the_lock_is_locked_and_a_refusal_by_admission_stays_unavailable() {
        val rig = Rig(saved = WideOutputTarget.AUTO, rates = setOf(48_000, 96_000))
        val ready = readyController()
        field(rig.bridge, "prewarmController", ready)
        assertEquals(WideSelectionOutcome.LOCKED, rig.select(WideOutputTarget(96_000, 16)))
        ready.consume()
        rig.adopting.value = true
        assertEquals(WideSelectionOutcome.LOCKED, rig.select(WideOutputTarget(96_000, 16)))
        rig.adopting.value = false
        assertEquals(WideSelectionOutcome.UNAVAILABLE, rig.select(WideOutputTarget(192_000, 16)))
        assertEquals("nothing written", 0, rig.backing.transactions)
        assertFalse(rig.coordinator.structuralConfigStale)
    }

    /**
     * TA1: Counts a pending boundary on the bridge (the window after a swap commits and before its audible instant) and
     *   selects a pair through the real door.
     * TA2: Changing the Wide output format while the queued track's change is pending is accepted and saved; the playing
     *   and queued tracks are untouched and the new format begins at the boundary after.
     * TA3: Second Coda P-B (latch only; the lock narrowing of Juris N-3): the pending-boundary window is no longer
     *   locked; the structural latch defers the edit.
     */
    @Test fun an_edit_with_a_pending_boundary_is_saved_and_deferred_by_the_latch() {
        val rig = Rig(saved = WideOutputTarget.AUTO, rates = setOf(48_000, 96_000))
        rig.pending.set(1)
        assertEquals(WideSelectionOutcome.SAVED, rig.select(WideOutputTarget(96_000, 16)))
        assertEquals(WideOutputTarget(96_000, 16), rig.durable())
        assertTrue(rig.coordinator.structuralConfigStale)
        assertEquals("the pending boundary was not touched", 1, rig.pending.get())
    }

    /**
     * TA1: Makes the store's next write throw a disk failure and selects an admitted pair through the real door.
     * TA2: When the Engine cannot save an output choice nothing about playback changes: the old format stays saved and
     *   shown, and the next track is not rebuilt for a choice that was never kept.
     * TA3: Second Coda P-J: a write failure throws before any publication; there is no rollback write, no cache change
     *   and no latch force (the outcome is the typed SAVE_FAILED).
     */
    @Test fun a_failed_write_publishes_nothing_and_forces_no_latch() {
        val old = WideOutputTarget(48_000, 16)
        val rig = Rig(saved = old, rates = setOf(48_000, 96_000))
        rig.backing.fail = true
        assertEquals(WideSelectionOutcome.SAVE_FAILED, rig.select(WideOutputTarget(96_000, 16)))
        assertEquals("cache unchanged", old, rig.cached())
        assertNull("nothing published", rig.published())
        assertFalse(rig.coordinator.structuralConfigStale)
    }

    /**
     * TA1: Selects pairs the DAC does not carry (a rate it does not list, and a depth it does not list) through the real
     *   door, then a valid pair.
     * TA2: A format the DAC cannot play is never saved; the listener's existing choice stays as it was.
     * TA3: Channel Witness I2/I3 and Second Coda P-J: admissibility is decided at the door under `flipMutex` and an
     *   inadmissible pair never reaches the store.
     */
    @Test fun an_inadmissible_choice_is_refused_before_any_write() {
        val rig = Rig(saved = WideOutputTarget.AUTO, rates = setOf(48_000))
        assertEquals(WideSelectionOutcome.UNAVAILABLE, rig.select(WideOutputTarget(96_000, 16)))
        assertEquals(WideSelectionOutcome.UNAVAILABLE, rig.select(WideOutputTarget(48_000, 24)))
        assertEquals("nothing written", 0, rig.backing.transactions)
        assertFalse(rig.coordinator.structuralConfigStale)
        assertEquals(WideSelectionOutcome.SAVED, rig.select(WideOutputTarget(48_000, 16)))
    }

    /**
     * TA1: Gives the service a saved pair whose only matching alternate has an assumed channel count (the scanner's
     *   sentinel), then asks the real door for the same pair, for a new concrete pair, and for the existing-axis clearing
     *   steps.
     * TA2: A saved output format that the Engine can no longer witness (the DAC's channel count was only guessed) is
     *   treated exactly like any other saved format that is no longer available: it cannot be re-saved or widened, but
     *   the listener can always step it back to Auto.
     * TA3: Second Coda I5/P-E: a saved pair that loses its witness behaves as the existing no-longer-admissible pair at the
     *   door (monotonic clearing allowed, no new concrete value).
     */
    @Test fun a_saved_pair_that_lost_its_witness_behaves_as_no_longer_admissible_at_the_door() {
        val rig = Rig(saved = WideOutputTarget(48_000, 16), rates = setOf(48_000))
        assertTrue("sanity: with a declared channel count the pair is admitted", rig.accept(WideOutputTarget(48_000, 16)))
        val diagnostics = rig.engine.playbackDiagnostics.value.device!!
        val assumed = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000), channelCountAssumed = true)
        field(rig.engine, "playbackDiagnostics", MutableStateFlow(PlaybackDiagnostics(
            device = diagnostics.copy(dacCapabilities = DacCapabilities(DsdCapabilityScanner.DacDsdProfile(), listOf(assumed))),
        )))
        assertFalse("the unchanged pair is no longer admitted", rig.accept(WideOutputTarget(48_000, 16)))
        assertFalse("no new concrete pair", rig.accept(WideOutputTarget(48_000, 24)))
        assertTrue("an axis may still be cleared", rig.accept(WideOutputTarget(null, 16)))
        assertTrue("and so may the whole pair", rig.accept(WideOutputTarget.AUTO))
    }
}
