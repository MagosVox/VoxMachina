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
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * DSD Structural Fallback Purification — unit tests for
 * [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp].
 *
 * ### What this file proves
 *
 * [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp] is the session-build-time gate
 * that replaces the former DSP-aware branches in [com.voxmachinaaudio.player.engine.regime.RegimeClassifier]
 * (the transitional carve-out removed by the DSD Structural Fallback campaign).
 *
 * Tests migrated from [RegimeClassifierTest] (6 of 7 tests retained; 1 removed),
 * plus 2 new P0-regression-guard tests, covering:
 *
 *  - **DSD DoP overridden to PCM when convolver forces float domain** (WIDE policy)
 *  - **DSD BIT_PERFECT + DVC Contained Heresy on Native-capable DAC** — spec
 *    rewrites from DSD_RAW to PCM, matching prior classifier effectiveDsdPolicy
 *    downgrade to SOURCE_MATCHING for PCM re-entry.
 *  - **DSD BIT_PERFECT + DVC Contained Heresy on DoP-only DAC** — spec rewrites
 *    from DOP_24 to PCM at the same fallback rate.
 *  - **DSD SOURCE_MATCHING + DVC** — spec rewrites from DSD_RAW to PCM;
 *    no policy downgrade needed for SOURCE_MATCHING (no lossless gate).
 *  - **DSD DoP overridden to PCM when convolver active (alternate perspective)**
 *  - **DVC + convolver combined log message** — verifies the returned spec is PCM
 *    when both are active.
 *  - **(REMOVED) DSD BIT_PERFECT + convolver Contained Heresy** — removed because
 *    the scenario it pinned was never reachable from live call sites. All four
 *    pre-purification call sites masked convolverActive to false under BP before
 *    the classifier saw it. Convolver is NOT a Contained Heresy (Codex Entry III /
 *    Rite of Clemency). Correct BP behaviour is now pinned by the two new tests below.
 *
 * New tests (P0 regression guard — DSD Structural Fallback):
 *  - **convolver under BP does not trigger DSD fallback** — BP gate in
 *    `convolverNeedsFloat` preserves the bit-perfect route unchanged.
 *  - **DVC under BP still triggers DSD fallback** — Contained Heresy path
 *    remains active after the convolver regression fix.
 *
 * ### Test architecture
 *
 * [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp] and
 * [SessionCreationDispatcher.buildDsdPcmFallbackRegime] are internal. [Unsafe.allocateInstance]
 * produces a bare dispatcher with no constructor side-effects (same pattern as
 * [IronGiftResurrectionGuardTest] and [Hc1LatchRegressionTest] for PlaybackEngine).
 * The five fields accessed by the two methods are injected via [Field.set] before each
 * test invocation:
 *
 *  - `usbConnectionManager` — carries the device's [currentProfiles]
 *  - `dspChainManager` — carries [convolverConfiguration] and [loadedConvolverIr]
 *  - `fidelityPolicyLive` — lambda returning the effective fidelity policy
 *  - `activeDsdStreamInfo` — lambda returning the DSD stream info for the current track
 *  - `currentScannerResult` — left null-returning to use DeviceQuirkRegistry.DEFAULT
 *
 * Gate 4 migration note: these methods were formerly on [PlaybackEngine] and accessed
 * state directly. After The Great Fragmentation Gate 4, they live on
 * [SessionCreationDispatcher] and read state through injected lambdas/component refs.
 * The test harness now targets [SessionCreationDispatcher] instead of [PlaybackEngine].
 *
 * Cross-reference:
 *   - campaign_dsd_structural_fallback.md — campaign document
 *   - [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp] — the method under test
 *   - campaign_great_fragmentation.md Gate 4 — extraction of session-creation logic
 */
class PlaybackEngineMaybeOverrideDsdSpecTest {

    // ---- Fixture constants ----

    /**
     * Weakling DAC profiles: {44100, 48000, 96000, 192000} advertised rates.
     * DSD64 intermediate rate = 352_800 Hz (not in set) → selectPcmFallbackRateHz
     * returns advertisedRates.max() = 192_000.
     */
    private val weaklingProfiles: List<DescriptorProfile> = listOf(
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 2, bitResolution = 16,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 192000),
            endpointInterval = 1, vendorId = 0x1234, productId = 0x5678,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 3, bitResolution = 24,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 192000),
            endpointInterval = 1, vendorId = 0x1234, productId = 0x5678,
        ),
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 3,
            endpointAddress = 0x01, feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 192000),
            endpointInterval = 1, vendorId = 0x1234, productId = 0x5678,
        ),
    )

    /** DoP spec: DOP_24 at 176400 Hz carrier (DSD64 / 16). */
    private val dopSpec = StreamSpec(
        alternateSetting = 2,
        sampleRateHz = 176400,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.DOP_24,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
        usbSpeedClass = UsbSpeedClass.FULL,
    )

    /** Native DSD spec: DSD_RAW at packed rate. */
    private val nativeSpec = StreamSpec(
        alternateSetting = 3,
        sampleRateHz = 352800,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        payloadFormat = PayloadFormat.DSD_RAW,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x82,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
        usbSpeedClass = UsbSpeedClass.FULL,
    )

    /** DSD64 stream info (2_822_400 bit rate = 64× DSD). */
    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 0L,
        dsdRate = DsdRate.DSD64,
        durationMs = 0L,
        blockSizePerChannel = 0,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
    )

    /** Minimal ConvolverIr with one tap, needed to satisfy ConvolverIr.init constraints. */
    private val fakeIr = ConvolverIr(
        samples = floatArrayOf(1.0f),
        rawSamples = floatArrayOf(1.0f),
        taps = 1,
        channels = 1,
        originalRateHz = 44100,
        finalRateHz = 44100,
        peakGainDb = 0.0f,
        displayName = "test",
        sourceUri = null,
    )

    // ---- Reflection / Unsafe plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    // Gate 4: methods moved from PlaybackEngine → SessionCreationDispatcher.
    // We now allocate a bare SessionCreationDispatcher and inject the five fields
    // that maybeOverrideDsdSpecForDsp / buildDsdPcmFallbackRegime actually read.

    // Field: SessionCreationDispatcher.usbConnectionManager — carries currentProfiles.
    private val dispatcherUsbConnectionManagerField: Field by lazy {
        SessionCreationDispatcher::class.java.getDeclaredField("usbConnectionManager")
            .also { it.isAccessible = true }
    }

    // Field: SessionCreationDispatcher.dspChainManager — carries convolverConfiguration / loadedConvolverIr.
    private val dispatcherDspChainManagerField: Field by lazy {
        SessionCreationDispatcher::class.java.getDeclaredField("dspChainManager")
            .also { it.isAccessible = true }
    }

    // Field: SessionCreationDispatcher.fidelityPolicyLive — () -> FidelityPolicy lambda.
    private val dispatcherFidelityPolicyLiveField: Field by lazy {
        SessionCreationDispatcher::class.java.getDeclaredField("fidelityPolicyLive")
            .also { it.isAccessible = true }
    }

    // Field: SessionCreationDispatcher.activeDsdStreamInfo — () -> DsdStreamInfo? lambda.
    private val dispatcherActiveDsdStreamInfoField: Field by lazy {
        SessionCreationDispatcher::class.java.getDeclaredField("activeDsdStreamInfo")
            .also { it.isAccessible = true }
    }

    // Field: SessionCreationDispatcher.currentScannerResult — () -> ScannerResult? lambda.
    private val dispatcherCurrentScannerResultField: Field by lazy {
        SessionCreationDispatcher::class.java.getDeclaredField("currentScannerResult")
            .also { it.isAccessible = true }
    }

    // UsbConnectionManager.currentProfiles — injected into bare UsbConnectionManager instances.
    private val usbCurrentProfilesField: Field by lazy {
        UsbConnectionManager::class.java.getDeclaredField("currentProfiles")
            .also { it.isAccessible = true }
    }

    // DspChainManager fields for convolver state.
    private val convolverConfigurationField: Field by lazy {
        DspChainManager::class.java.getDeclaredField("convolverConfiguration")
            .also { it.isAccessible = true }
    }

    private val loadedConvolverIrField: Field by lazy {
        DspChainManager::class.java.getDeclaredField("loadedConvolverIr")
            .also { it.isAccessible = true }
    }

    // Reflection access to the two methods now on SessionCreationDispatcher.
    // The two methods take the assembly-start snapshots as explicit parameters (Wide Measure: the Wide pair; the refused
    // rate set). The DSD override parameter was dropped by Chosen Measure G1 (the door never read it). The legacy cases
    // below pass the no-snapshot values (no Wide target, nothing refused), which is what they have always meant.
    private val maybeOverrideMethod: Method by lazy {
        SessionCreationDispatcher::class.java.getDeclaredMethod(
            "maybeOverrideDsdSpecForDsp",
            StreamSpec::class.java,
            Boolean::class.javaPrimitiveType,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
            Set::class.java,
            FidelityPolicy::class.java,
            Boolean::class.javaPrimitiveType, // temperedResolvable (Basshead's Benediction G2b): no tempered stage here
            DspChainManager.RoomIntent::class.java, // Rite of the Held Room: the build's one snapshot of the room's intent
        ).also { it.isAccessible = true }
    }

    private val buildDsdPcmFallbackRegimeMethod: Method by lazy {
        SessionCreationDispatcher::class.java.getDeclaredMethod(
            "buildDsdPcmFallbackRegime",
            StreamSpec::class.java,
            Boolean::class.javaPrimitiveType,
            com.voxmachinaaudio.player.common.WideOutputTarget::class.java,
            Set::class.java,
            FidelityPolicy::class.java,
        ).also { it.isAccessible = true }
    }

    /**
     * Invokes [SessionCreationDispatcher.buildDsdPcmFallbackRegime] via reflection.
     * Returns the RegimeSelection result (Selected or Rejected), or null if the helper
     * returned null (DSD-only DAC / missing activeDsdStreamInfo / missing dsdRate).
     */
    private fun invokeBuildFallbackRegime(
        dispatcher: SessionCreationDispatcher,
        spec: StreamSpec,
        dvEnabled: Boolean,
    ): RegimeSelection? =
        buildDsdPcmFallbackRegimeMethod.invoke(
            dispatcher, spec, dvEnabled, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
            emptySet<Int>(), livePolicyOf(dispatcher),
        ) as? RegimeSelection

    /** The policy snapshot argument: the dispatcher's injected live policy, which is what these cases have always meant (the snapshot parameter was added by the Rite of the Concordant Postures G1, C2). */
    @Suppress("UNCHECKED_CAST")
    private fun livePolicyOf(dispatcher: SessionCreationDispatcher): FidelityPolicy =
        (dispatcherFidelityPolicyLiveField.get(dispatcher) as () -> FidelityPolicy)()

    /**
     * The room's intent as the build snapshot carries it (Rite of the Held Room): the fixture's two intent fields (set by [buildDispatcher] through
     * reflection on the bare manager), read from the manager the dispatcher holds. The door under test takes the snapshot as an argument; its
     * oracle is the fixture's configured values, never the door's own output.
     */
    private fun roomIntentOf(dispatcher: SessionCreationDispatcher): DspChainManager.RoomIntent {
        val dsp = dispatcherDspChainManagerField.get(dispatcher) as DspChainManager
        return DspChainManager.RoomIntent(
            convolverConfigurationField.get(dsp) as ConvolverConfiguration?,
            loadedConvolverIrField.get(dsp) as ConvolverIr?,
        )
    }

    /** Allocates a bare [SessionCreationDispatcher] with no constructor side-effects. */
    private fun allocateBareDispatcher(): SessionCreationDispatcher =
        unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher

    /** Allocates a bare [UsbConnectionManager] with no constructor side-effects. */
    private fun allocateBareUsbManager(): UsbConnectionManager =
        unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager

    /** Allocates a bare [DspChainManager] with no constructor side-effects. */
    private fun allocateBareDspChainManager(): DspChainManager =
        DspChainManagerShell.allocate()

    /**
     * Constructs the minimal fixture for [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp]
     * and [SessionCreationDispatcher.buildDsdPcmFallbackRegime].
     *
     * Only the five fields accessed by these two pure functions are injected:
     *   - `usbConnectionManager` — carries the descriptor profiles
     *   - `dspChainManager` — carries convolverConfiguration and loadedConvolverIr
     *   - `fidelityPolicyLive` — () -> FidelityPolicy lambda
     *   - `activeDsdStreamInfo` — () -> DsdStreamInfo? lambda
     *   - `currentScannerResult` — null-returning lambda (DeviceQuirkRegistry.DEFAULT used internally)
     *
     * Gate 4 migration note: previously this method allocated a bare PlaybackEngine
     * and injected the analogous fields directly. After extraction to SessionCreationDispatcher,
     * the fields are accessed through the dispatcher's injected component references and lambdas.
     */
    private fun buildDispatcher(
        // Chosen Measure G1: the generic DSP-forced decimation rows (192 kHz advertised-max) are SOURCE_MATCHING's;
        // under WIDE the same coercion resolves the Wide pair (the Wide section at the foot of this file).
        policy: FidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        baselineRateHz: Int? = 48_000,
        profiles: List<DescriptorProfile> = weaklingProfiles,
        dsdInfo: DsdStreamInfo? = dsd64Info,
        convolverEnabled: Boolean = false,
        convolverIr: ConvolverIr? = null,
    ): SessionCreationDispatcher {
        val dispatcher = allocateBareDispatcher()

        // Inject a bare UsbConnectionManager carrying the profile list.
        val usbMgr = allocateBareUsbManager()
        usbCurrentProfilesField.set(usbMgr, profiles)
        // The scan baseline Wide Auto resolves to (UsbConnectionManager.currentSpec, the dispatcher's scan-time spec).
        if (baselineRateHz != null) {
            UsbConnectionManager::class.java.getDeclaredField("currentSpec").also { it.isAccessible = true }
                .set(usbMgr, nativeSpec.copy(sampleRateHz = baselineRateHz, payloadFormat = PayloadFormat.S32_LE))
        }
        dispatcherUsbConnectionManagerField.set(dispatcher, usbMgr)

        // Inject a bare DspChainManager with convolver state.
        val dspMgr = allocateBareDspChainManager()
        convolverConfigurationField.set(dspMgr, ConvolverConfiguration(enabled = convolverEnabled))
        loadedConvolverIrField.set(dspMgr, convolverIr)
        dispatcherDspChainManagerField.set(dispatcher, dspMgr)

        // Inject fidelityPolicyLive lambda.
        dispatcherFidelityPolicyLiveField.set(dispatcher, { policy })

        // Inject activeDsdStreamInfo lambda.
        dispatcherActiveDsdStreamInfoField.set(dispatcher, { dsdInfo })

        // Inject currentScannerResult as null-returning lambda → DeviceQuirkRegistry.DEFAULT used internally.
        dispatcherCurrentScannerResultField.set(dispatcher, { null })

        // Inject provisionalRejectedRates: buildDsdPcmFallbackRegime consults the connection's refused rates (I4).
        // An Unsafe shell never runs the constructor, so the seam is set here: this connection refused nothing.
        SessionCreationDispatcher::class.java.getDeclaredField("provisionalRejectedRates")
            .also { it.isAccessible = true }.set(dispatcher, { emptySet<Int>() })

        return dispatcher
    }

    /**
     * Invokes [SessionCreationDispatcher.maybeOverrideDsdSpecForDsp] via reflection.
     * Returns the method's return value (StreamSpec?) or null on exception.
     */
    private fun invokeOverride(
        dispatcher: SessionCreationDispatcher,
        spec: StreamSpec,
        dvEnabled: Boolean,
    ): StreamSpec? =
        maybeOverrideMethod.invoke(
            dispatcher, spec, dvEnabled, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
            emptySet<Int>(), livePolicyOf(dispatcher), false, roomIntentOf(dispatcher),
        ).let { (it as? com.voxmachinaaudio.player.engine.session.DspOverrideResult.Spec)?.spec }

    // ---- Tests migrated from RegimeClassifierTest ----

    /**
     * TA1 (what tested): Calls the real maybeOverrideDsdSpecForDsp on a DoP spec under SOURCE_MATCHING (the generic 192 kHz advertised-max row, no longer WIDE's after Chosen Measure G1) with the DSP named; asserts the rewritten PCM spec is 192000 Hz and S24_3LE (SM proximity to the 24-bit re-entry source). Convolver enabled with an IR loaded.
     * TA2 (user-observable): A Source Matching listener with a convolver or digital volume engaged hears a DSD file decimated to PCM and played, never refused or left silent.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `DSD64 DoP overridden to PCM when convolver forces float domain (SR cross-family to 192k)`() {
        // Convolver active on DoP spec → maybeOverrideDsdSpecForDsp rewrites to PCM.
        // SR: DSD64 intermediate (352.8 kHz) not in {44.1, 48, 96, 192} kHz set
        // → selectPcmFallbackRateHz returns advertisedRates.max() = 192_000.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull("Expected PCM spec rewrite, got null (DSD-only-DAC rejection — not expected here)", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertEquals(PayloadFormat.S24_3LE, result.payloadFormat) // SM proximity to the 24-bit re-entry source (was the Wide row: highest depth)
    }

    @Test
    fun `DSD BIT_PERFECT + DV Contained Heresy on Native-capable DAC (SR cross-family to 192k)`() {
        // BIT_PERFECT + dvEnabled on DSD_RAW spec → PCM at 192k.
        // Contained Heresy: effectivePcmPolicy = SOURCE_MATCHING for PCM re-entry.
        // SR: DSD64 intermediate not in set → 192_000.
        val dispatcher = buildDispatcher(policy = FidelityPolicy.BIT_PERFECT)
        val result = invokeOverride(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull("Expected Selected PCM spec, got null", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertTrue("Expected PCM payloadFormat, got ${result.payloadFormat}",
            result.payloadFormat != PayloadFormat.DOP_24 && result.payloadFormat != PayloadFormat.DSD_RAW)
    }

    @Test
    fun `DSD BIT_PERFECT + DV on DoP-only DAC (Contained Heresy) (SR cross-family to 192k)`() {
        // DAC has DoP only (no native). BIT_PERFECT + dvEnabled on DoP spec.
        // effectivePcmPolicy = SOURCE_MATCHING → PCM re-entry succeeds.
        // SR: DSD64 intermediate not in set → 192_000.
        val dispatcher = buildDispatcher(policy = FidelityPolicy.BIT_PERFECT)
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = true)
        assertNotNull("Expected PCM spec rewrite, got null", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertTrue("Expected PCM payloadFormat, got ${result.payloadFormat}",
            result.payloadFormat != PayloadFormat.DOP_24 && result.payloadFormat != PayloadFormat.DSD_RAW)
    }

    @Test
    fun `DSD SOURCE_MATCHING + DV forces PCM fallback (SR cross-family to 192k)`() {
        // SOURCE_MATCHING + dvEnabled on Native spec → PCM at 192k.
        // effectivePcmPolicy = SOURCE_MATCHING (no BIT_PERFECT downgrade needed).
        // SR: DSD64 intermediate not in set → 192_000.
        val dispatcher = buildDispatcher(policy = FidelityPolicy.SOURCE_MATCHING)
        val result = invokeOverride(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull("Expected PCM spec rewrite, got null", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertTrue("Expected PCM payloadFormat, got ${result.payloadFormat}",
            result.payloadFormat != PayloadFormat.DOP_24 && result.payloadFormat != PayloadFormat.DSD_RAW)
    }

    /**
     * TA1 (what tested): Calls the real maybeOverrideDsdSpecForDsp on a DoP spec under SOURCE_MATCHING (the generic 192 kHz advertised-max row, no longer WIDE's after Chosen Measure G1) with the DSP named; asserts the rewritten PCM spec is 192000 Hz and S24_3LE (SM proximity to the 24-bit re-entry source). Convolver enabled, digital volume off.
     * TA2 (user-observable): A Source Matching listener with a convolver or digital volume engaged hears a DSD file decimated to PCM and played, never refused or left silent.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `DSD64 DoP overridden to PCM when convolver active (SOURCE_MATCHING policy)`() {
        // Duplicate perspective: convolver active, SOURCE_MATCHING policy, DoP spec → PCM at 192k.
        // Validates the convolverNeedsFloat path independent of dvEnabled.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull("Expected PCM spec rewrite, got null", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertEquals(PayloadFormat.S24_3LE, result.payloadFormat) // SM proximity to the 24-bit re-entry source (was the Wide row: highest depth)
    }

    // NOTE: "DSD BIT_PERFECT + convolver Contained Heresy" test was REMOVED here.
    // That test pinned a behaviour that was never reachable from live call sites —
    // all four pre-purification call sites masked convolverActive to false under
    // BIT_PERFECT before the classifier ever saw it. The test described the
    // classifier's hypothetical world, not the engine's actual world. Convolver
    // under BIT_PERFECT is NOT a Contained Heresy (Codex Entry III / Rite of
    // Clemency); it is structurally excluded from dspChain. The correct behaviour
    // is now pinned by `convolver under BP does not trigger DSD fallback` below.

    /**
     * TA1 (what tested): Calls the real maybeOverrideDsdSpecForDsp on a DoP spec under SOURCE_MATCHING (the generic 192 kHz advertised-max row, no longer WIDE's after Chosen Measure G1) with the DSP named; asserts the rewritten PCM spec is 192000 Hz and S24_3LE (SM proximity to the 24-bit re-entry source). Digital volume and convolver both active.
     * TA2 (user-observable): A Source Matching listener with a convolver or digital volume engaged hears a DSD file decimated to PCM and played, never refused or left silent.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `DVC plus convolver both active — combined overrides spec to PCM`() {
        // Both DVC and convolver active → needsFloatDomain = true → PCM at 192k.
        // The plural-verb log message ("require float domain") is a Log.i call;
        // we verify the returned spec is PCM (the observable contract).
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = true)
        assertNotNull("Expected PCM spec rewrite with both DSP stages active, got null", result)
        assertEquals(192000, result!!.sampleRateHz)
        assertEquals(PayloadFormat.S24_3LE, result.payloadFormat) // SM proximity to the 24-bit re-entry source (was the Wide row: highest depth)
    }

    // ---- Non-DSD and no-DSP fast-path tests ----

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: a PCM spec is returned as the same reference.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `PCM spec passes through unchanged — not a DSD transport`() {
        // Fast path: payloadFormat is S32_LE — not DOP_24 or DSD_RAW.
        // Method must return the original spec reference unchanged.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val pcmSpec = StreamSpec(
            alternateSetting = 3,
            sampleRateHz = 48000,
            channelCount = 2,
            subslotSize = 4,
            bitResolution = 32,
            payloadFormat = PayloadFormat.S32_LE,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS,
            maxPacketSize = 1024,
            usbSpeedClass = UsbSpeedClass.FULL,
        )
        val result = invokeOverride(dispatcher, pcmSpec, dvEnabled = true)
        // Must return the spec unchanged (same content — equals on data class)
        assertNotNull(result)
        assertEquals(PayloadFormat.S32_LE, result!!.payloadFormat)
        assertEquals(48000, result.sampleRateHz)
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: a DoP spec is returned unchanged with no float-domain DSP.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `DoP spec passes through when no float-domain DSP active`() {
        // No DVC, no convolver → needsFloatDomain = false → DoP spec returned unchanged.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = false,
            convolverIr = null,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull(result)
        assertEquals(PayloadFormat.DOP_24, result!!.payloadFormat)
        assertEquals(176400, result.sampleRateHz)
    }

    /**
     * TA1 (what tested): with no other DSP, a resolvable tempered stage alone demotes a DoP spec to the PCM fallback
     * (192 kHz, the SOURCE_MATCHING row) and a non-resolvable one leaves it DoP; under BIT_PERFECT the stage never
     * demotes (no processor chain).
     * TA2 (user-observable): a DSD track the bass benediction would temper is heard as PCM with the stage; at slider 0, or
     * with no scanned row, it stays native DSD.
     * TA3 (semantics): Basshead's Benediction §5.3b (native DSD) and LB3: the demotion is decided once at the cold start
     * from the rows in hand, through the same door as every other float-domain DSP.
     */
    @Test
    fun `a resolvable tempered stage alone demotes DoP, and never under BIT_PERFECT`() {
        val sm = buildDispatcher(policy = FidelityPolicy.SOURCE_MATCHING)
        val demoted = (maybeOverrideMethod.invoke(
            sm, dopSpec, false, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, emptySet<Int>(), livePolicyOf(sm), true, roomIntentOf(sm),
        ) as com.voxmachinaaudio.player.engine.session.DspOverrideResult.Spec).spec
        assertEquals(PayloadFormat.S24_3LE, demoted.payloadFormat)
        assertEquals(192000, demoted.sampleRateHz)
        assertEquals(PayloadFormat.DOP_24, invokeOverride(sm, dopSpec, dvEnabled = false)!!.payloadFormat)

        val bp = buildDispatcher(policy = FidelityPolicy.BIT_PERFECT)
        val kept = (maybeOverrideMethod.invoke(
            bp, dopSpec, false, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO, emptySet<Int>(), livePolicyOf(bp), true, roomIntentOf(bp),
        ) as com.voxmachinaaudio.player.engine.session.DspOverrideResult.Spec).spec
        assertEquals(PayloadFormat.DOP_24, kept.payloadFormat)
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: a disabled convolver never forces decimation.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `convolver disabled — DoP spec not overridden even if IR is loaded`() {
        // convolverConfiguration.enabled = false → convolverNeedsFloat = false.
        // IR loaded but master-disable wins.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = false,  // master disabled
            convolverIr = fakeIr,      // but IR is present
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull(result)
        assertEquals(PayloadFormat.DOP_24, result!!.payloadFormat)
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: a convolver with no IR never forces decimation.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `convolver enabled but no IR loaded — DoP spec not overridden`() {
        // convolverConfiguration.enabled = true but loadedConvolverIr = null →
        // convolverNeedsFloat = false → no override.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = null,  // no IR
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull(result)
        assertEquals(PayloadFormat.DOP_24, result!!.payloadFormat)
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: a DAC with no PCM profile yields null so the caller rejects the track.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `DSD-only DAC (empty PCM profiles) returns null — DSD_NO_FALLBACK_RATE equivalent`() {
        // DAC advertises no PCM rates → selectPcmFallbackRateHz returns null →
        // maybeOverrideDsdSpecForDsp returns null → caller rejects the track.
        val dsdOnlyProfiles = emptyList<DescriptorProfile>()
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            profiles = dsdOnlyProfiles,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNull("Expected null (DSD-only DAC rejection), got $result", result)
    }

    // ---- BIT_PERFECT gate correctness — P0 regression guard ----

    @Test
    fun `convolver under BP does not trigger DSD fallback — BP gate preserves bit-perfect route`() {
        // Regression guard for DSD Structural Fallback P0 regression.
        //
        // Scenario: user loads an IR + enables convolver under WIDE, then switches
        // to BIT_PERFECT. Session rebuild fires. maybeOverrideDsdSpecForDsp must
        // NOT downgrade BP to a PCM fallback because:
        //   - Convolver is NOT a Contained Heresy under BIT_PERFECT (Codex Entry III
        //     / Rite of Clemency). DVC is the SOLE Contained Heresy.
        //   - Convolver is UI-blocked from enablement under BP and is structurally
        //     excluded from dspChain at session-build time.
        //   - Triggering a PCM fallback here would silently override the user's
        //     explicit BIT_PERFECT policy choice.
        //
        // Expected: spec returned unchanged (DoP_24 passes through as-is).
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.BIT_PERFECT,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull("Expected spec returned unchanged, got null", result)
        assertEquals(
            "Convolver under BP must not trigger PCM fallback — payloadFormat must remain DOP_24",
            PayloadFormat.DOP_24,
            result!!.payloadFormat,
        )
        assertEquals(
            "Convolver under BP must not trigger PCM fallback — sampleRateHz must be unchanged",
            176400,
            result.sampleRateHz,
        )
    }

    @Test
    fun `DVC under BP still triggers DSD fallback — Contained Heresy remains active`() {
        // Companion to the convolver-under-BP gate test. Ensures that fixing the
        // convolver regression did NOT inadvertently disable the DVC Contained
        // Heresy path (which IS valid under BIT_PERFECT per Rite of Clemency /
        // Codex Entry III).
        //
        // Scenario: BIT_PERFECT policy, DVC on, convolver off. DSD_RAW spec.
        // Expected: spec rewritten to PCM at 192 kHz (DVC heresy fires normally).
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.BIT_PERFECT,
            convolverEnabled = false,
            convolverIr = null,
        )
        val result = invokeOverride(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull("Expected PCM spec from DVC Contained Heresy, got null", result)
        assertTrue(
            "Expected PCM payloadFormat (DVC heresy under BP), got ${result!!.payloadFormat}",
            result.payloadFormat != PayloadFormat.DOP_24 && result.payloadFormat != PayloadFormat.DSD_RAW,
        )
        assertEquals(
            "Expected fallback rate 192000 Hz for DSD64 on weakling DAC",
            192000,
            result.sampleRateHz,
        )
    }

    // ---- Gate Micro-2: caller-thread ordering fix — regression guard ----
    //
    // These tests verify the PURE FUNCTION CONTRACT of maybeOverrideDsdSpecForDsp
    // after the Gate Micro-2 change made it a pure function (no currentRegimeSelection
    // side effect). They pin the return values that executeCreateSession now uses for:
    //   - effectiveSpec (→ activeSessionSpec publication, provisional SET_CUR target)
    //   - null (→ early rejection before activeSessionSpec is published)
    //
    // The full ordering invariants (Invariants 1–5 in the gate brief) are exercised
    // at the executeCreateSession call-site level. Testing that level requires a live
    // PlaybackEngine with USB device, scope, coroutine infrastructure, and mock
    // coordinator — not constructible with the Unsafe.allocateInstance harness used
    // here. The integration-level ordering tests are therefore OMITTED from this file.
    //
    // Omission escalation (per brief §Invariant 9): The Guardrail 2 revalidation-
    // divergence test is also omitted — constructing a scenario where the caller-thread
    // and in-lock calls disagree requires racing a concurrent DSP toggle against the
    // gap between two maybeOverrideDsdSpecForDsp invocations, which is not expressible
    // through the static single-threaded reflection harness. The abort path is covered
    // by code-review and the structural argument in the Guardrail 2 comment block in
    // executeCreateSession.
    //
    // What IS pinned here:
    //   (a) DSD + DSP engaged → helper returns a PCM spec at the correct fallback rate.
    //       This IS the value that executeCreateSession uses for activeSessionSpec and
    //       lastKnownOutputRateHz. If this were wrong, the [P1] defect would not be fixed.
    //   (b) DSD-only DAC + DSP engaged → helper returns null.
    //       This IS the signal that executeCreateSession uses to fire the early rejection
    //       path on the caller thread (Guardrail 1), before any activeSessionSpec update.
    //   (c) Pure function: calling the helper twice with identical inputs returns identical
    //       results — validating that the Guardrail 2 re-call inside the lock is safe.

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: the fallback helper returns the PCM spec at the fallback rate.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 (a) — DSD + DSP engaged — helper returns PCM spec at fallback rate (pins activeSessionSpec value)`() {
        // Gate Micro-2 ordering regression guard.
        //
        // Rationale: executeCreateSession now uses the return value of this helper
        // on the CALLER THREAD to set activeSessionSpec and lastKnownOutputRateHz.
        // This test pins the exact return value that becomes the engine's published
        // session spec when DVC is on and the classified spec is DOP_24.
        //
        // Prior to Gate Micro-2, activeSessionSpec was set from `spec` (the pre-override
        // DSD spec); after the fix it is set from `effectiveSpec` (this helper's return).
        // If this helper ever regresses to returning null or the original DSD spec in
        // this scenario, the [P1] ordering defect would silently reappear.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = true)
        assertNotNull(
            "Gate Micro-2 (a): helper must return a PCM spec (non-null) for DSD + DVC active. " +
                "A null return would incorrectly trigger early rejection before activeSessionSpec is published.",
            result,
        )
        assertTrue(
            "Gate Micro-2 (a): returned spec must be PCM (not DOP_24 / DSD_RAW). " +
                "executeCreateSession uses this value for activeSessionSpec — must reflect PCM rate.",
            result!!.payloadFormat != PayloadFormat.DOP_24 && result.payloadFormat != PayloadFormat.DSD_RAW,
        )
        assertEquals(
            "Gate Micro-2 (a): PCM fallback rate must be 192000 Hz for DSD64 on weakling DAC. " +
                "lastKnownOutputRateHz = effectiveSpec.sampleRateHz must equal 192000, not the DSD carrier rate 176400.",
            192000,
            result.sampleRateHz,
        )
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: the helper returns null for a DSD-only DAC.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 (b) — DSD-only DAC + DSP engaged — helper returns null (pins early-rejection signal)`() {
        // Gate Micro-2 ordering regression guard.
        //
        // Rationale: executeCreateSession fires the caller-thread early rejection
        // (Guardrail 1) when this helper returns null. The early rejection must fire
        // BEFORE provisional SET_CUR and BEFORE publishing activeSessionSpec.
        //
        // This test pins the null return in the DSD-only DAC scenario. If this helper
        // ever regressed to returning non-null (e.g., returning the original DSD spec
        // unchanged), the early reject path would not fire and the engine would proceed
        // to issue USB SET_CUR at the DSD rate and publish the wrong activeSessionSpec.
        val dsdOnlyProfiles = emptyList<DescriptorProfile>()
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            profiles = dsdOnlyProfiles,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNull(
            "Gate Micro-2 (b): helper must return null for DSD-only DAC + DSP active. " +
                "Non-null return would suppress the Guardrail 1 early rejection, causing activeSessionSpec " +
                "to be published with a DSD spec before USB SET_CUR is issued at the (incorrect) DSD rate.",
            result,
        )
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: two identical calls return equal results.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 (c) — pure function contract — two calls with same inputs return same result`() {
        // Gate Micro-2 Guardrail 2 precondition.
        //
        // Guardrail 2 calls maybeOverrideDsdSpecForDsp twice: once on the caller thread
        // (pre-launch) and once inside synchronized(classificationInputLock) for revalidation.
        // This is safe only if the helper is a pure function — same inputs, same output.
        //
        // After the Gate Micro-2 change, the helper no longer mutates currentRegimeSelection.
        // This test pins the pure-function contract: two calls with identical engine state
        // and identical parameters must produce structurally identical results.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val firstCall = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        val secondCall = invokeOverride(dispatcher, dopSpec, dvEnabled = false)
        assertNotNull("Gate Micro-2 (c): first call must return non-null PCM spec", firstCall)
        assertNotNull("Gate Micro-2 (c): second call must return non-null PCM spec (pure function — no state mutation between calls)", secondCall)
        assertEquals(
            "Gate Micro-2 (c): both calls must return the same payloadFormat (pure function contract)",
            firstCall!!.payloadFormat,
            secondCall!!.payloadFormat,
        )
        assertEquals(
            "Gate Micro-2 (c): both calls must return the same sampleRateHz (pure function contract)",
            firstCall.sampleRateHz,
            secondCall.sampleRateHz,
        )
    }

    // ---- Gate Micro-2 fix pass: buildDsdPcmFallbackRegime isolation tests ----
    //
    // These tests cover Fix 2 (Parallel-occurrence drift remedy) and Fix 3 (Test 3 in the brief).
    //
    // Fix 1 (Guardrail 2 divergence abort + FSM unwind) requires a live PlaybackEngine with
    // scope, coroutine infrastructure, coordinator FSM, and a concurrent DSP toggle — not
    // constructible via the Unsafe.allocateInstance harness. The divergence path is therefore
    // covered by structural review and comment correctness only.
    //
    // Omission escalation (per Gate Micro-2 fix pass brief §"If constructing Test 1 in the
    // reflection harness is infeasible"): Test 1 is OMITTED. The structural argument is:
    //   - clearStructuralConfigStale() is called only inside the `if (matches)` branch, and
    //     only when the two-condition predicate (Rite of the Re-Guarded Seam G1) holds:
    //     fidelityPolicyLive() == BIT_PERFECT  OR  dsdTransportOverrideLive() == overrideAtAssemblyStart.
    //     Verified by grep gate — zero unconditional call sites in Guardrail 2.
    //   - Under BIT_PERFECT the predicate always clears (first clause — BP-inert).
    //   - Under WIDE/SOURCE_MATCHING with no mid-assembly toggle the predicate clears (second
    //     clause — overrides agree).
    //   - Under WIDE/SOURCE_MATCHING with a mid-assembly toggle the predicate leaves the latch
    //     stale so the next cycle rebuilds under the new override.
    //   - SessionTerminated(COMPLETED) is dispatched in the abort path (verified by grep gate
    //     and code review).
    //   - The FSM unwind semantics are the same as other SessionTerminated(COMPLETED) dispatches
    //     in the engine (L3490, L3594), which are exercised by integration tests elsewhere.
    //   - Path-level proof tests (a)/(b)/(c) for the predicate are in the G1 section below.
    //
    // Test 2 (match path sanity): covered partially by Gate Micro-2 (a)/(c) above — the
    // match path is the normal case and is already pinned by the existing pure-function tests.
    // The new test below adds an explicit pass-through sanity check via buildDsdPcmFallbackRegime
    // directly (not maybeOverrideDsdSpecForDsp), verifying that the helper returns Selected
    // when called with the same inputs as the Guardrail 2 in-lock match branch would use.
    //
    // Test 3 (buildDsdPcmFallbackRegime isolation): covered below.

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: the regime builder returns Selected.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 fix pass (2) — buildDsdPcmFallbackRegime returns Selected for valid DSD64 + weakling DAC`() {
        // Sanity check that the Guardrail 2 match branch helper returns a Selected PCM regime
        // for the standard DSD64 + weakling DAC scenario (DVC on, WIDE policy).
        //
        // This pins the single-source-of-truth invariant (Fix Invariant 12): if this helper
        // regresses (returns null or Rejected), the currentRegimeSelection update inside the
        // Guardrail 2 match branch would silently no-op, leaving a stale regime.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
        )
        val result = invokeBuildFallbackRegime(dispatcher, dopSpec, dvEnabled = true)
        assertNotNull(
            "buildDsdPcmFallbackRegime must return non-null RegimeSelection for DSD64 on weakling DAC (10 advertised rates include 192k)",
            result,
        )
        assertTrue(
            "buildDsdPcmFallbackRegime must return RegimeSelection.Selected for valid inputs, got $result",
            result is RegimeSelection.Selected,
        )
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "buildDsdPcmFallbackRegime: fallback rate must be 192000 Hz for DSD64 on weakling DAC",
            192000,
            selected.streamSpec.sampleRateHz,
        )
        assertTrue(
            "buildDsdPcmFallbackRegime: result payloadFormat must be PCM (not DOP_24 / DSD_RAW), got ${selected.streamSpec.payloadFormat}",
            selected.streamSpec.payloadFormat != PayloadFormat.DOP_24 &&
                selected.streamSpec.payloadFormat != PayloadFormat.DSD_RAW,
        )
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: the regime builder answers the TYPED refusal DSD_NO_FALLBACK_RATE (RE-POINTED by the Rite of the Concordant Postures G1, D6: was a bare null) for a DSD-only DAC.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 fix pass (3a) — buildDsdPcmFallbackRegime refuses typed for DSD-only DAC (no PCM profiles)`() {
        // Fix Invariant 12: single source of truth. Verify null return when the DAC advertises
        // no PCM rates — selectPcmFallbackRateHz returns null → helper returns null.
        // The Guardrail 2 match branch would not reach this (only called when revalidated !== spec
        // AND revalidated == effectiveSpec, which requires a non-null PCM spec to have been
        // returned by the caller-thread call). The maybeOverrideDsdSpecForDsp null path is
        // exercised by the DSD-only DAC test above; this test verifies the helper in isolation.
        val dsdOnlyProfiles = emptyList<DescriptorProfile>()
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            profiles = dsdOnlyProfiles,
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeBuildFallbackRegime(dispatcher, dopSpec, dvEnabled = false)
        val rejected = result as? com.voxmachinaaudio.player.engine.regime.RegimeSelection.Rejected
        assertNotNull("buildDsdPcmFallbackRegime must refuse typed when no PCM profiles advertised (DSD-only DAC): $result", rejected)
        assertEquals(com.voxmachinaaudio.player.engine.regime.TrackRejectionReason.DSD_NO_FALLBACK_RATE, rejected!!.reason)
        assertEquals(FidelityPolicy.SOURCE_MATCHING, rejected.policy)
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: the regime builder returns null with no DSD stream info.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 fix pass (3b) — buildDsdPcmFallbackRegime returns null when activeDsdStreamInfo is null`() {
        // Fix Invariant 12: pure function, no mutations. Null guard at top of helper.
        // activeDsdStreamInfo is null → helper returns null immediately.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
            dsdInfo = null,  // no DSD stream info
            convolverEnabled = true,
            convolverIr = fakeIr,
        )
        val result = invokeBuildFallbackRegime(dispatcher, dopSpec, dvEnabled = false)
        assertNull(
            "buildDsdPcmFallbackRegime must return null when activeDsdStreamInfo is null",
            result,
        )
    }

    /**
     * TA1 (what tested): Builds the dispatcher with policy SOURCE_MATCHING (was WIDE; Chosen Measure G1 moved the generic DSP-coercion rows to SM and added the scan-baseline and refused-set arguments) and asserts the stated outcome of the door or helper unchanged: two identical regime-builder calls return equal results.
     * TA2 (user-observable): A listener whose DSD file needs a DSP decimation hears it played as PCM when the DAC can, and gets a clear refusal (not silence) when it cannot.
     * TA3 (semantics): Preserves the DSD Structural Fallback gate (DSP-forced decimation is a session-build door) with Chosen Measure I-1/I-3: the generic fallback rows belong to SOURCE_MATCHING, Wide resolves the Wide pair (see the Wide tests at the foot of this file).
     */
    @Test
    fun `Gate Micro-2 fix pass (3c) — buildDsdPcmFallbackRegime is pure — two calls with same inputs return same result`() {
        // Fix Invariant 12: pure function contract for the new helper.
        // Mirrors Gate Micro-2 (c) for maybeOverrideDsdSpecForDsp, but applied to the helper.
        // Validates that calling the helper twice (as Guardrail 2 would: once on caller thread
        // via maybeOverrideDsdSpecForDsp, once inside the lock for regime update) produces
        // structurally identical RegimeSelection instances.
        val dispatcher = buildDispatcher(
            policy = FidelityPolicy.SOURCE_MATCHING,
        )
        val firstCall = invokeBuildFallbackRegime(dispatcher, dopSpec, dvEnabled = true)
        val secondCall = invokeBuildFallbackRegime(dispatcher, dopSpec, dvEnabled = true)
        assertNotNull("buildDsdPcmFallbackRegime (3c): first call must return non-null", firstCall)
        assertNotNull("buildDsdPcmFallbackRegime (3c): second call must return non-null (pure function — no state mutation)", secondCall)
        assertTrue("First call must be Selected", firstCall is RegimeSelection.Selected)
        assertTrue("Second call must be Selected", secondCall is RegimeSelection.Selected)
        assertEquals(
            "buildDsdPcmFallbackRegime (3c): both calls must produce the same sampleRateHz",
            (firstCall as RegimeSelection.Selected).streamSpec.sampleRateHz,
            (secondCall as RegimeSelection.Selected).streamSpec.sampleRateHz,
        )
        assertEquals(
            "buildDsdPcmFallbackRegime (3c): both calls must produce the same payloadFormat",
            firstCall.streamSpec.payloadFormat,
            (secondCall as RegimeSelection.Selected).streamSpec.payloadFormat,
        )
    }

    // ---- Rite of the Sealed Heresy (2026-05-16) — published-policy stamp-back contract ----
    //
    // These three tests pin the Sealed Heresy invariant on the live production function
    // (not on a hand-copied mirror). The fix at buildDsdPcmFallbackRegime captures
    // `val userPolicy = fidelityPolicyLive()` once and stamps it back onto the returned
    // Selected via `.copy(policy = userPolicy)`. The classifier-input `effectivePcmPolicy`
    // collapses BP -> SOURCE_MATCHING for rate admission, but the published `Selected.policy`
    // must reflect user intent so every downstream consumer (DspChainManager x4 BP-gates,
    // Iron Seal projector, all UI lockout sites) reads the user-policy axis correctly.
    //
    // These integration tests close the Testificator P1 gap: the KDoc contract
    // "selection.policy == fidelityPolicyLive()" is now falsifiable against the real
    // production function — not just the hand-copy mirror in SealedHeresyRegimePolicyTest.

    @Test
    fun `Sealed Heresy — BP + DSD + DVC stamps userPolicy BIT_PERFECT on returned Selected`() {
        // The load-bearing assertion: under BP+DSD+DVC, the returned Selected.policy
        // must be BIT_PERFECT (user intent), NOT SOURCE_MATCHING (classifier-input
        // expediency). Pre-fix the function returned SOURCE_MATCHING; post-fix it
        // returns BIT_PERFECT. This test catches mutations A and B from the
        // Testificator audit (omit stamp-back / stamp effectivePcmPolicy back).
        val dispatcher = buildDispatcher(policy = FidelityPolicy.BIT_PERFECT)
        val result = invokeBuildFallbackRegime(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull(
            "Expected Selected (BP+DSD+DVC on weakling DAC admits PCM fallback at 192k); got null",
            result,
        )
        assertTrue(
            "Expected RegimeSelection.Selected, got $result",
            result is RegimeSelection.Selected,
        )
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "Sealed Heresy: published Selected.policy MUST be BIT_PERFECT (user intent), " +
                "NOT SOURCE_MATCHING (classifier-input expediency). If this fails, the leak is back: " +
                "DspChainManager BP-gates will read currentFidelityPolicy() = SOURCE_MATCHING and " +
                "unlock EQ/Convolver/Crossfeed/AuditoryComp under what the user declared as BP.",
            FidelityPolicy.BIT_PERFECT,
            selected.policy,
        )
        // The streamSpec is still PCM (DVC requires float domain) — wire truth is honest.
        assertTrue(
            "streamSpec.payloadFormat must be PCM (DVC float-domain requirement honored)",
            selected.streamSpec.payloadFormat != PayloadFormat.DOP_24 &&
                selected.streamSpec.payloadFormat != PayloadFormat.DSD_RAW,
        )
    }

    @Test
    fun `Sealed Heresy — WIDE + DSD + DVC preserves WIDE on returned Selected (no-op for non-BP intent)`() {
        // Symmetry / non-interference assertion: the stamp-back is identity for
        // non-BP user policies (effectivePcmPolicy == userPolicy in the else branch,
        // so .copy(policy = userPolicy) is a no-op). This documents that the fix
        // does not perturb WIDE/SOURCE_MATCHING sessions.
        val dispatcher = buildDispatcher(policy = FidelityPolicy.WIDE)
        val result = invokeBuildFallbackRegime(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull("Expected Selected under WIDE + DSD + DVC", result)
        assertTrue("Expected RegimeSelection.Selected", result is RegimeSelection.Selected)
        assertEquals(
            "WIDE intent must round-trip unchanged through the stamp-back.",
            FidelityPolicy.WIDE,
            (result as RegimeSelection.Selected).policy,
        )
    }

    @Test
    fun `Sealed Heresy — SOURCE_MATCHING + DSD + DVC preserves SOURCE_MATCHING on returned Selected`() {
        // Companion to the WIDE non-interference test. SOURCE_MATCHING intent must
        // also round-trip unchanged. With this and the BP test above, all three
        // FidelityPolicy enum values are pinned at the published-policy contract.
        val dispatcher = buildDispatcher(policy = FidelityPolicy.SOURCE_MATCHING)
        val result = invokeBuildFallbackRegime(dispatcher, nativeSpec, dvEnabled = true)
        assertNotNull("Expected Selected under SOURCE_MATCHING + DSD + DVC", result)
        assertTrue("Expected RegimeSelection.Selected", result is RegimeSelection.Selected)
        assertEquals(
            "SOURCE_MATCHING intent must round-trip unchanged through the stamp-back.",
            FidelityPolicy.SOURCE_MATCHING,
            (result as RegimeSelection.Selected).policy,
        )
    }

    // ---- Rite of the Re-Guarded Seam G1 — the clear predicate ----
    // The two-condition clear predicate is the real `structuralLatchClearable(policyClassifiedUnder, ...)`; its pure
    // contract is proven in `ChosenMeasureLatchClearTest`, and its dispatcher-level flip in `ChosenMeasureFlipRaceTest`.
    // This file once held a private mirror of the predicate here; a mirror proves only itself, so it was removed
    // (Chosen Measure G1 fold, T1) rather than re-aimed in duplicate.

    // ---- Second Coda of the Wide Measure: the DSP-coercion Wide row (I6) ----
    // The pure door is called with its four explicit arguments (the snapshot values the dispatcher captured), as
    // `executeCreateSession` and its in-lock revalidation call it.

    private fun invokeWide(
        dispatcher: SessionCreationDispatcher,
        spec: StreamSpec,
        dvEnabled: Boolean,
        override: DsdTransportOverride,
        target: com.voxmachinaaudio.player.common.WideOutputTarget,
        refused: Set<Int> = emptySet(),
    ): StreamSpec? = maybeOverrideMethod.invoke(dispatcher, spec, dvEnabled, target, refused, livePolicyOf(dispatcher), false, roomIntentOf(dispatcher)).let { (it as? com.voxmachinaaudio.player.engine.session.DspOverrideResult.Spec)?.spec }

    /**
     * TA1 (what tested): Calls the real `maybeOverrideDsdSpecForDsp` on a DoP spec that reached live Wide (the flip race), digital
     *   volume on, under WIDE with a scan baseline of 48 kHz: a 96k/16 target, a depth-only 16 target, an Auto target, and a
     *   rate-only 96k target, each with the Auto/ForceDoP/ForcePcm(44.1k)/ForceDoPCeiling(DSD64) override; reads the rewritten PCM
     *   spec's rate and bit depth.
     * TA2 (user-observable): A DSD file that must be decimated for digital volume or a convolver plays at the Wide pair: the
     *   output rate and depth the listener chose, the scan baseline for an axis left Auto; no DSD transport setting moves it.
     * TA3 (semantics): Second Coda I6 (the DSP-coercion Wide row is witnessed) as conformed by Chosen Measure I-1/I-3 ("kept
     *   and conformed to the pair"): the retired `resolveWideDsdPcmRate` matrix (Auto/ForceDoP take the target rate, ForcePcm
     *   and a ceiling land elsewhere, Auto keeps the generic 192k fallback) is superseded; CI-2 / CI-3.
     */
    @Test
    fun `Wide target drives the DSP coercion rate and depth and Auto resolves the scan baseline`() {
        val dispatcher = buildDispatcher(policy = FidelityPolicy.WIDE)
        val overrides = listOf(
            DsdTransportOverride.Auto(false), DsdTransportOverride.ForceDoP, DsdTransportOverride.ForcePcm(44_100),
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD64),
        )
        for (override in overrides) {
            invokeWide(dispatcher, dopSpec, true, override, com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16))!!.let {
                assertEquals("$override rate", 96_000, it.sampleRateHz)
                assertEquals("$override depth", 16, it.bitResolution)
                assertTrue(it.payloadFormat != PayloadFormat.DOP_24 && it.payloadFormat != PayloadFormat.DSD_RAW)
            }
            invokeWide(dispatcher, dopSpec, true, override, com.voxmachinaaudio.player.common.WideOutputTarget(depthBits = 16))!!.let {
                assertEquals("$override depth-only takes the baseline rate", 48_000, it.sampleRateHz)
                assertEquals(16, it.bitResolution)
            }
            invokeWide(dispatcher, dopSpec, true, override, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO)!!.let {
                assertEquals("$override Auto takes the baseline rate", 48_000, it.sampleRateHz)
            }
            invokeWide(dispatcher, dopSpec, true, override, com.voxmachinaaudio.player.common.WideOutputTarget(rateHz = 96_000))!!.let {
                assertEquals("$override rate-only", 96_000, it.sampleRateHz)
            }
        }
    }

    /**
     * TA1 (what tested): the same door under WIDE with a 96k/16 target while 96,000 is in the refused set passed to it; and with
     *   the connection's baseline at 44.1 kHz instead of 48 kHz (Auto target).
     * TA2 (user-observable): a DSD file converted for digital volume never opens a rate the DAC refused on this connection, and
     *   Wide Auto follows the DAC's own scan baseline.
     * TA3 (semantics): CI-9 (a refused rate is never opened, now also on the DSP-coercion fallback site) and CI-2 / F-I-1 (a).
     */
    @Test
    fun `Wide coercion never opens a refused rate and follows the scan baseline`() {
        val d48 = buildDispatcher(policy = FidelityPolicy.WIDE)
        val refused = invokeWide(
            d48, dopSpec, true, DsdTransportOverride.DEFAULT,
            com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16), refused = setOf(96_000),
        )!!
        assertEquals("the refused rate resolves to the baseline", 48_000, refused.sampleRateHz)
        assertEquals("the chosen depth survives", 16, refused.bitResolution)
        val d44 = buildDispatcher(policy = FidelityPolicy.WIDE, baselineRateHz = 44_100)
        assertEquals(44_100, invokeWide(d44, dopSpec, true, DsdTransportOverride.DEFAULT, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO)!!.sampleRateHz)
    }

    /**
     * TA1 (what tested): Calls the same door with a 96k/16 target under BIT_PERFECT and SOURCE_MATCHING (digital volume on, ForceDoP);
     *   compares with the same call under Auto.
     * TA2 (user-observable): Bit Perfect and Source Matching decimate exactly as they always did, ignoring the Wide choice.
     * TA3 (semantics): Wide dormant outside Wide (Wide Measure I1) and CI-8. The Wide rows of the old test (an explicit PCM
     *   override or a ceiling not moved by the Wide target) are superseded by I-2 and covered by the test above.
     */
    @Test
    fun `another policy is not moved by the Wide target`() {
        val target = com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16)
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            val d = buildDispatcher(policy = policy)
            val withTarget = invokeWide(d, dopSpec, true, DsdTransportOverride.ForceDoP, target)!!
            val auto = invokeWide(d, dopSpec, true, DsdTransportOverride.ForceDoP, com.voxmachinaaudio.player.common.WideOutputTarget.AUTO)!!
            assertEquals("$policy ignores the Wide choice", auto, withTarget)
        }
    }
}
