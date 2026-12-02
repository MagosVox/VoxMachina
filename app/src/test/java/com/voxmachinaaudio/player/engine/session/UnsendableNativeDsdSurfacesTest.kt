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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import com.voxmachinaaudio.player.service.consumedCauseOf
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.ui.screens.settings.ModulatedRateInputs
import com.voxmachinaaudio.player.ui.screens.settings.modulatedPickerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, native fixup gate item 8 (the Regent's narrowed C): a DAC that advertises native DSD
 * ONLY in a container other than 32 bits per slot has every advertised native rate withheld with cause
 * CONTAINER and an empty `nativeDsdRates` ([DsdCapabilityScanner.DacDsdProfile.advertisesOnlyUnsendableNativeDsd]).
 * On exactly that condition four surfaces say the Engine cannot send what the DAC advertises, instead of blaming
 * the DAC: the greyed picker row, the Bit Perfect skip, the creed-consumed toast and the defensive terminal
 * message. Every other DAC keeps its existing line, the Regent's own toast sentence included.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class UnsendableNativeDsdSurfacesTest {

    private fun rawAlt(rates: Set<Int>, maxPacketSize: Int, subslotSize: Int) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = subslotSize, bitResolution = subslotSize * 8,
        maxPacketSize = maxPacketSize, sampleRates = rates,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    /** Native DSD advertised only in 16-bit slots: every rate withheld for CONTAINER, nothing credited. */
    private val unsendable = DsdCapabilityScanner.scan(listOf(rawAlt(setOf(705_600), 4096, subslotSize = 2)))

    /** A DAC with no native alternate at all: nothing advertised, nothing withheld. */
    private val dsdLess = DsdCapabilityScanner.DacDsdProfile()

    /** Native advertised in the sendable container but an endpoint too small: withheld for GEOMETRY, not CONTAINER. */
    private val geometryOnly = DsdCapabilityScanner.scan(listOf(rawAlt(setOf(705_600), 711, subslotSize = 4)))

    /** A capable DAC: DSD512 credited. */
    private val capable = DsdCapabilityScanner.scan(listOf(rawAlt(setOf(705_600), 4096, subslotSize = 4)))

    private fun meta() = SourceMetadata(
        codec = "DSF", codecClass = CodecClass.LOSSLESS, sampleRateHz = 22_579_200, bitDepth = 1, channelCount = 2,
        durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /**
     * TA1 (what tested): the four profiles classify as intended: the 16-bit-slot DAC is
     *   `advertisesOnlyUnsendableNativeDsd` (withheld {DSD256: CONTAINER}, nothing credited); the DSD-less DAC, the
     *   geometry-only DAC (withheld {DSD512: GEOMETRY}) and the capable DAC are not.
     * TA2 (user-observable): only a DAC whose native DSD the Engine itself cannot send is described as such.
     * TA3 (semantics): F-AK (the two certain causes) and the Regent's narrowing of C to the container case.
     *   Mutation mf6 (the condition inverted) -> this and every surface test below fail.
     */
    @Test
    fun `the container condition holds for exactly the container-only DAC`() {
        assertTrue(unsendable.nativeDsdRates.isEmpty())
        assertEquals(mapOf(DsdRate.DSD256 to DsdCapabilityScanner.WithheldCause.CONTAINER), unsendable.withheldNativeRates)
        assertTrue(unsendable.advertisesOnlyUnsendableNativeDsd)
        assertFalse(dsdLess.advertisesOnlyUnsendableNativeDsd)
        assertEquals(mapOf(DsdRate.DSD512 to DsdCapabilityScanner.WithheldCause.GEOMETRY), geometryOnly.withheldNativeRates)
        assertFalse(geometryOnly.advertisesOnlyUnsendableNativeDsd)
        assertFalse(capable.advertisesOnlyUnsendableNativeDsd)
    }

    /**
     * TA1 (what tested): the picker row's grey reason is `GREYED_NO_NATIVE_DSD_UNSENDABLE` (the exact sentence
     *   "The Engine cannot send the native DSD the attached DAC advertises.") for the container-only DAC, and
     *   stays `GREYED_NO_NATIVE_DSD` ("The attached DAC has no native DSD.") for the DSD-less DAC and for the
     *   geometry-only DAC; a capable DAC is not greyed.
     * TA2 (user-observable): the row beside the control tells the truth about whose limit it is.
     * TA3 (semantics): Ergonomicus P1 (copy blamed the DAC for a rate it advertises); `registry.V` (a readout
     *   beside a control is plain). Mutation mf6 -> the first assertion fails.
     */
    @Test
    fun `the greyed row names the Engine for the container case and keeps its line otherwise`() {
        assertEquals(
            "The Engine cannot send the native DSD the attached DAC advertises.",
            ModulatedDsdCopy.GREYED_NO_NATIVE_DSD_UNSENDABLE,
        )
        assertEquals(
            ModulatedDsdCopy.GREYED_NO_NATIVE_DSD_UNSENDABLE,
            modulatedPickerModel(ModulatedRateInputs(dsdProfile = unsendable)).greyedReason,
        )
        assertEquals(ModulatedDsdCopy.GREYED_NO_NATIVE_DSD, modulatedPickerModel(ModulatedRateInputs(dsdProfile = dsdLess)).greyedReason)
        assertEquals(ModulatedDsdCopy.GREYED_NO_NATIVE_DSD, modulatedPickerModel(ModulatedRateInputs(dsdProfile = geometryOnly)).greyedReason)
        assertNull(modulatedPickerModel(ModulatedRateInputs(dsdProfile = capable)).greyedReason)
    }

    /**
     * TA1 (what tested): the Bit Perfect skip for `NO_NATIVE_DSD` reads "... - The Engine cannot send this DSD rate
     *   over the native input the DAC advertises" for the container-only DAC; "... - DAC has no native DSD
     *   support" for a null profile, the DSD-less DAC and the geometry-only DAC; "... - Exceeds DAC's supported
     *   native DSD rates" for a DAC with credited rates (unchanged).
     * TA2 (user-observable): the skipped-track line does not say a DAC "has no native DSD" when it advertises it.
     * TA3 (semantics): the existing three-way arm of `humanizeRejection`; Ergonomicus P1. Mutation mf6 -> fails.
     */
    @Test
    fun `the bit perfect skip names the Engine for the container case`() {
        fun skip(profile: DsdCapabilityScanner.DacDsdProfile?) =
            SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.NO_NATIVE_DSD, meta(), "album.dsf", "Artist", profile)
        assertTrue(skip(unsendable), skip(unsendable).endsWith("— The Engine cannot send this DSD rate over the native input the DAC advertises"))
        assertTrue(skip(unsendable).startsWith("Track skipped — album — Artist — "))
        for (other in listOf(null, dsdLess, geometryOnly)) {
            assertTrue(skip(other), skip(other).endsWith("— DAC has no native DSD support"))
        }
        assertTrue(skip(capable), skip(capable).endsWith("— Exceeds DAC's supported native DSD rates"))
    }

    /**
     * TA1 (what tested): the Bit Perfect skip for `NO_NATIVE_DSD` keeps its code E28 ([ErrorCode.SKIP_NO_NATIVE_DSD])
     *   when the humanized text is fed to the coordinator's untyped path (`addError`), for ALL THREE texts: the
     *   container case ("... The Engine cannot send this DSD rate over the native input the DAC advertises"), the
     *   "DAC has no native DSD support" text and the "Exceeds DAC's supported native DSD rates" text; the
     *   container clause is the shared [ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE] and equals the Regent's ruled
     *   sentence verbatim; and the container text is NOT the generic fallback E23.
     * TA2 (user-observable): the skipped-track card for a container-only DAC carries the same error code as every
     *   other native-DSD skip (E28), so the code in the card, the export and the register agree with what changed
     *   nothing but the sentence.
     * TA3 (semantics): `ERROR_CODES.md` E28 (the container variant of the skip maps to E28, bound by the shared
     *   constant `ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE`, the Regent's ruled sentence, and its arm in
     *   `PlaybackCoordinator.inferSkipCode`, not substring luck: the same binding as
     *   `ErrorCode.MODULATED_POLICY_PHRASE` for E36); coda C2. Mutation mc2 (the arm removed)
     *   -> the container assertion fails with E23.
     */
    @Test
    fun `the container case skip keeps code E28 and the two sibling texts still map to it`() {
        fun codeOf(profile: DsdCapabilityScanner.DacDsdProfile?): String {
            val text = SessionCreationDispatcher.humanizeRejection(TrackRejectionReason.NO_NATIVE_DSD, meta(), "album.dsf", "Artist", profile)
            return PlaybackCoordinator().apply { addError(text) }.snapshot().errors.first().code
        }
        assertEquals("The Engine cannot send this DSD rate over the native input the DAC advertises", ErrorCode.UNSENDABLE_NATIVE_DSD_PHRASE)
        assertEquals("container case", ErrorCode.SKIP_NO_NATIVE_DSD, codeOf(unsendable))
        assertEquals("no native DSD support text (DSD-less)", ErrorCode.SKIP_NO_NATIVE_DSD, codeOf(dsdLess))
        assertEquals("no native DSD support text (null profile)", ErrorCode.SKIP_NO_NATIVE_DSD, codeOf(null))
        assertEquals("no native DSD support text (geometry-only)", ErrorCode.SKIP_NO_NATIVE_DSD, codeOf(geometryOnly))
        assertEquals("exceeds-rates text", ErrorCode.SKIP_NO_NATIVE_DSD, codeOf(capable))
        assertEquals("E28", ErrorCode.SKIP_NO_NATIVE_DSD)
    }

    /**
     * TA1 (what tested): [ModulatedDsdCopy.creedConsumedToast] returns "The Engine cannot send the native DSD the
     *   attached DAC advertises. Fidelity policy defaults to Bit Perfect." for the PERSISTED cause
     *   [CreedConsumedCause.UNSENDABLE_CONTAINER] and the Regent's own sentence
     *   ([ModulatedDsdCopy.CREED_CONSUMED_TOAST], verbatim) for [CreedConsumedCause.NO_NATIVE_DSD] and for a
     *   missing cause; the cause the trigger persists for each of the four profiles is the one the profile
     *   shows ([consumedCauseOf]); and `MainActivity` chooses the sentence from the persisted cause its collector
     *   receives and nowhere reads live diagnostics for it (source pin on the show site; the behavioural chain
     *   store -> display is in `PlaybackStateStoreModulatedDsdTest`).
     * TA2 (user-observable): the one-time notice that Bit Perfect replaced the creed says whose limit it was,
     *   and says the same thing whichever DAC is attached when the toast is finally shown.
     * TA3 (semantics): ruling F-N prime (the Regent's sentence kept verbatim where it is true) and the Regent's
     *   narrowing of C; coda C1. Mutation mf6 -> the first assertion fails; mutation mc1 (the Activity picks
     *   from live diagnostics again) -> the pin fails.
     */
    @Test
    fun `the creed consumed toast names the Engine for the container case and keeps the Regent's sentence otherwise`() {
        assertEquals(
            "The Engine cannot send the native DSD the attached DAC advertises. Fidelity policy defaults to Bit Perfect.",
            ModulatedDsdCopy.creedConsumedToast(CreedConsumedCause.UNSENDABLE_CONTAINER),
        )
        assertEquals(
            "The attached DAC has no native DSD capability. Fidelity policy defaults to Bit Perfect.",
            ModulatedDsdCopy.CREED_CONSUMED_TOAST,
        )
        assertEquals(ModulatedDsdCopy.CREED_CONSUMED_TOAST, ModulatedDsdCopy.creedConsumedToast(CreedConsumedCause.NO_NATIVE_DSD))
        assertEquals(ModulatedDsdCopy.CREED_CONSUMED_TOAST, ModulatedDsdCopy.creedConsumedToast(null))
        assertEquals(CreedConsumedCause.UNSENDABLE_CONTAINER, consumedCauseOf(unsendable))
        for (other in listOf(dsdLess, geometryOnly, capable)) {
            assertEquals(CreedConsumedCause.NO_NATIVE_DSD, consumedCauseOf(other))
        }
        val activity = ShapedBitSources.code(ShapedBitSources.source("MainActivity.kt"))
        val at = activity.indexOf("playbackVm.creedConsumedNotice.collect { cause ->")
        assertTrue("the Activity must collect the persisted cause", at >= 0)
        val block = activity.substring(at, activity.indexOf("playbackVm.acknowledgeCreedConsumedNotice(cause)", at))
        assertTrue(block, block.contains("ModulatedDsdCopy.creedConsumedToast(cause)"))
        assertFalse("the sentence must never be chosen from live diagnostics", block.contains("pipelineDiagnosticsFlow") || block.contains("dsdProfile"))
    }

    /**
     * TA1 (what tested): the defensive Bit Perfect terminal message of the cold-start DSD->PCM guard has the
     *   truthful container variant on exactly `currentDsdProfile?.advertisesOnlyUnsendableNativeDsd == true`
     *   ("BIT_PERFECT: the Engine cannot send the native DSD this DAC advertises, and it has no DoP path for ...")
     *   and keeps "BIT_PERFECT: this DAC has no native DSD or DoP path for ..." otherwise (source pin: the guard is
     *   deep in the session build and unreachable from a unit harness; the condition is a property pinned above).
     * TA2 (user-observable): even the last-resort terminal does not blame the DAC for a rate it advertises.
     * TA3 (semantics): the narrowed C (four surfaces); the `NO_NATIVE_DSD` upstream refusal this guard backs up.
     *   Mutation mf6b (the dispatcher's own condition inverted to `!= true`) -> this pin fails; mf6 at the
     *   scanner is caught by the four tests above (the defensive site reads the same property).
     */
    @Test
    fun `the defensive terminal message has the container variant on the same condition`() {
        val src = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))
        val at = src.indexOf("BIT_PERFECT: the Engine cannot send the native DSD this DAC advertises")
        assertTrue(at >= 0)
        val before = src.substring(maxOf(0, at - 220), at)
        assertTrue(before, before.contains("if (currentDsdProfile?.advertisesOnlyUnsendableNativeDsd == true)"))
        assertTrue(src.contains("BIT_PERFECT: this DAC has no native DSD or DoP path for"))
    }
}
