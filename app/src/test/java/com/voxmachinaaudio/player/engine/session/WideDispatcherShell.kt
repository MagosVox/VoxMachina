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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.queue.ModulatedBuilderHarness
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.usb.AcControlThread
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import sun.misc.Unsafe
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The shared shell of the Wide production-path rigs (Second Coda of the Wide Measure, I6): a REAL
 * [SessionCreationDispatcher] (`executeCreateSession`, its caller-thread preamble, the real provisional SET_CUR branch, the
 * baseline re-classify, the BASELINE_LOCKED re-entry and the first, in-lock part of `runLaunch`) over an Unsafe-allocated
 * shell. What is real: the dispatcher body, the real [SetCurHelper][com.voxmachinaaudio.player.audio.SetCurHelper]
 * call (an Unsafe `UsbDevice` with no interfaces is the DAC that refuses the clock write), the real
 * [com.voxmachinaaudio.player.engine.usb.AcControlThread] funnel, `RegimeClassifier`, `maybeOverrideDsdSpecForDsp`,
 * `buildDsdPcmFallbackRegime` and `structuralLatchClearable`. DECLARED fakes (TA3): the allocated dispatcher / USB manager /
 * DSP manager / gain controller shells, the `UsbDevice` and `UsbDeviceConnection` shells, and every engine seam lambda
 * (each unstubbed seam throws by name, so an unexpected reach is loud). The build that follows the in-lock revalidation
 * (the session builders and `installBuild`) is NOT run: [prewarmSourceMetadata] is the stopping seam.
 */
internal class WideDispatcherShell(
    val profiles: List<DescriptorProfile>,
    scanner: ScannerResult,
    baselineSpec: StreamSpec,
    var live: WideOutputTarget,
    var policy: FidelityPolicy = FidelityPolicy.WIDE,
    val dsdOverride: DsdTransportOverride = DsdTransportOverride.DEFAULT,
    val dsdInfo: DsdStreamInfo? = null,
    val dsdProfile: DsdCapabilityScanner.DacDsdProfile? = null,
    val sourceMeta: SourceMetadata? = null,
    var dvEnabled: Boolean = false,
    /** The pending Dv snapshot a StartTrack carried (null = none; the live flag is then read). */
    val pendingDv: Boolean? = null,
) {
    /** Raised at the stopping seam; the dispatcher's catch classifies it as a launch fault, which this rig ignores. */
    class StopHere : RuntimeException("rig stop: the in-lock revalidation was passed")

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe

    /** The engine's `currentRegimeSelection` / `sessionOverrideSpec` cells, shared with a bridge shell when one is used. */
    @Volatile var regime: RegimeSelection? = null
    @Volatile var overrideSpec: StreamSpec? = null

    val usb: UsbConnectionManager
    val opened = CopyOnWriteArrayList<StreamSpec>()
    val terminals = CopyOnWriteArrayList<String>()
    val latchCleared = AtomicInteger(0)
    val latchForced = AtomicInteger(0)
    /** The dispatcher's install lock, held-ness of which is sampled at every coordinator terminal. */
    val installLockObj = Any()
    val terminalLockHeld = CopyOnWriteArrayList<Boolean>()
    /** The per-track override spec as it stood when each coordinator terminal was dispatched. */
    val overrideAtTerminal = CopyOnWriteArrayList<StreamSpec?>()
    /** Runs when the dispatcher reads a NON-EMPTY refused set (i.e. after a refusal): lets a test cancel the launch there. */
    @Volatile var onRefusedRatesRead: (() -> Unit)? = null
    /** Runs inside the dispatcher's latch clear: models an edit landing between the compare and the clear. */
    @Volatile var onLatchClear: (() -> Unit)? = null
    /** The structural latch as the engine holds it: set by a force, reset by a clear. */
    @Volatile var latchSet: Boolean = true
    /** The engine's live BassPrint notch, as the dispatcher's `temperedSliderLive` reads it. */
    @Volatile var slider: Int = 0
    /** Runs after each `temperedSliderLive` read: lets a test move the slider just after the launch decided on it. */
    @Volatile var onSliderRead: (() -> Unit)? = null
    /** Whether the song resolves to a running stage at the notch (`temperedResolvableHeld`; unwired: no row). */
    @Volatile var resolvableHeld: (Long, FidelityPolicy, Int) -> Boolean = { _, _, _ -> false }
    /** Every `setSessionTemperedRegimeNotch` write-back, in order (the notch a session's regime was decided at). */
    val regimeNotchWrites = CopyOnWriteArrayList<Int?>()
    val reached = CountDownLatch(1)
    val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
    val dispatcher: SessionCreationDispatcher

    private fun setOn(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            val f = runCatching { c!!.getDeclaredField(name) }.getOrNull()
            if (f != null) { f.isAccessible = true; f.set(target, value); return }
            c = c.superclass
        }
        throw NoSuchFieldException("${target.javaClass.simpleName}.$name")
    }

    init {
        usb = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
        setOn(usb, "currentDevice", unsafe.allocateInstance(UsbDevice::class.java))
        setOn(usb, "currentConnection", unsafe.allocateInstance(UsbDeviceConnection::class.java))
        setOn(usb, "currentProfiles", profiles)
        setOn(usb, "currentSpec", baselineSpec)
        setOn(usb, "currentDsdProfile", dsdProfile)
        setOn(usb, "provisionalRejectedRates", emptySet<Int>())
        setOn(usb, "acControlThread", AcControlThread())

        val dsp = DspChainManagerShell.allocate()
        setOn(dsp, "convolverConfiguration", ConvolverConfiguration(enabled = false))
        setOn(dsp, "loadedConvolverIr", null)
        setOn(dsp, "adoptionLock", Any())
        setOn(dsp, "convolverHotSwapLock", Any())  // roomIntentSnapshot() reads the intent under it (Rite of the Held Room)
        setOn(dsp, "_sessionAdopting", MutableStateFlow(false))

        val d = unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher
        // Every function-typed seam first throws by name; the seams this rig needs are then stubbed over them.
        fillUnstubbedSeams(d, SessionCreationDispatcher::class.java)
        fun seam(name: String, value: Any?) = setOn(d, name, value)
        seam("scope", scope)
        seam("usbConnectionManager", usb)
        seam("dspChainManager", dsp)
        seam("gainController", unsafe.allocateInstance(GainController::class.java))
        seam("installLock", installLockObj)
        seam("classificationInputLock", Any())
        seam("diagnosticsPublisher", EngineDiagnosticsPublisher())

        val orchestrator: OneFilePlaybackOrchestrator? = sourceMeta?.let {
            ModulatedBuilderHarness.orchestratorHolding(
                ModulatedBuilderHarness.pipelineOver(
                    com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource(
                        sampleRateHz = it.sampleRateHz, channelCount = it.channelCount, totalFrames = 1_000L,
                    ),
                ),
                it, 1_000L,
            )
        }
        seam("fidelityPolicyLive", { policy })
        seam("digitalVolumeEnabledLive", { dvEnabled })
        seam("dsdTransportOverrideLive", { dsdOverride })
        seam("wideOutputTargetLive", { live })
        seam("consumePendingDvSnapshot", { pendingDv })
        seam("pendingDvSnapshot", { null as Boolean? })
        seam("activeDsdStreamInfo", { dsdInfo })
        seam("orchestrator", { orchestrator })
        seam("currentScannerResult", { scanner })
        seam("provisionalRejectedRates", { val r = usb.provisionalRejectedRates; if (r.isNotEmpty()) onRefusedRatesRead?.invoke(); r })
        seam("currentRegimeSelection", { regime })
        seam("setCurrentRegimeSelection", { s: RegimeSelection? -> regime = s })
        seam("getSessionOverrideSpec", { overrideSpec })
        seam("setSessionOverrideSpec", { s: StreamSpec? -> overrideSpec = s })
        seam("isLaunchAborted", { _: Long -> false })
        seam("modulatedTargetDsdRateEffective", { _: Int? -> null as com.voxmachinaaudio.player.audio.dsd.DsdRate? })
        seam("getActiveSessionSpec", { null as StreamSpec? })
        seam("setActiveSessionSpec", { s: StreamSpec? -> if (s != null) opened.add(s) })
        seam("getLastKnownOutputRateHz", { 0 })
        seam("setLastKnownOutputRateHz", { _: Int -> })
        seam("trialJob", { null as kotlinx.coroutines.Job? })
        seam("setSessionDsdTransportOverride", { _: DsdTransportOverride -> })
        seam("onTemperedColdStart", { _: Long, _: Boolean, _: Int, _: com.voxmachinaaudio.player.common.FidelityPolicy -> null as com.voxmachinaaudio.player.data.loudness.TemperedResolution? })
        // Basshead's Benediction G2b: the seek binder's reset and the DSD launch's deferral seams (unwired: no row).
        seam("temperedAtReset", { null as com.voxmachinaaudio.player.data.loudness.TemperedResolution? })
        seam("temperedLaunchNeedsRead", { _: Long, _: FidelityPolicy -> false })
        // Rite of the Resumed Print, three cures (L3): the launch's notch read, the notch-keyed row check and the notch write-back.
        seam("temperedResolvableHeld", { id: Long, p: FidelityPolicy, notch: Int -> resolvableHeld(id, p, notch) })
        seam("temperedSliderLive", { slider.also { onSliderRead?.invoke() } })
        seam("setSessionTemperedRegimeNotch", { n: Int? -> regimeNotchWrites.add(n); Unit })
        seam("temperedReadForLaunch", { _: Long, then: () -> Unit -> then() })
        // Rite of the Resumed Print B.2: the bridge's StartTrack song id, read when the launch has no orchestrator (none stamped here).
        seam("activeStartTrackSongId", { 0L })
        seam("setSessionModulatedTargetDsdRate", { _: com.voxmachinaaudio.player.audio.dsd.DsdRate?, _: Int? -> })
        seam("clearStructuralConfigStale", { latchCleared.incrementAndGet(); latchSet = false; onLatchClear?.invoke(); Unit })
        seam("forceStructuralConfigStale", { latchForced.incrementAndGet(); latchSet = true; Unit })
        seam("claimPrewarmPayload", { null as SessionPayload? })
        seam("prewarmSourceMetadata", { reached.countDown(); throw StopHere() })
        seam("dispatchCoordinatorEvent", { e: CoordinatorEvent ->
            if (e is CoordinatorEvent.SessionTerminated) {
                terminals.add(e.outcome.name)
                terminalLockHeld.add(Thread.holdsLock(installLockObj))
                overrideAtTerminal.add(overrideSpec)
            }
            reached.countDown()
        })
        seam("dispatchQueueEvent", { _: com.voxmachinaaudio.player.engine.queue.QueueEvent -> })
        seam("addCoordinatorError", { _: String -> })
        seam("addCoordinatorEngineError", { _: com.voxmachinaaudio.player.engine.EngineError -> })
        seam("resetRejectionLadder", { })
        seam("recordRejection", { _: com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason? ->
            null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?
        })
        seam("recordClassifyRejection", { _: com.voxmachinaaudio.player.engine.regime.TrackRejectionReason ->
            null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?
        })
        dispatcher = d
    }

    /** Runs `executeCreateSession` and waits for the launched body to reach the stopping seam (or to terminate). */
    fun createSession(epoch: Long = 1L): Boolean {
        dispatcher.executeCreateSession(epoch)
        return reached.await(10, TimeUnit.SECONDS)
    }
}

/**
 * Sets every still-null function-typed instance field of [clazz] on the Unsafe-allocated [target] to a proxy that throws
 * "unstubbed seam: <name>" when invoked, so a rig that reaches a seam it did not stub fails by name instead of by NPE.
 */
internal fun fillUnstubbedSeams(target: Any, clazz: Class<*>) {
    for (f in clazz.declaredFields) {
        if (Modifier.isStatic(f.modifiers) || !kotlin.Function::class.java.isAssignableFrom(f.type)) continue
        f.isAccessible = true
        if (f.get(target) != null) continue
        val seam = f.name
        f.set(target, Proxy.newProxyInstance(f.type.classLoader, arrayOf(f.type)) { _, m, _ ->
            if (m.name == "toString") "unstubbed seam $seam" else throw IllegalStateException("unstubbed seam: $seam")
        })
    }
}
