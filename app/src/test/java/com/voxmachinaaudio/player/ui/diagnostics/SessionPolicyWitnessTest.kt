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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Concordant Postures, G2 (C1): the one witness of the PLAYING session's policy, [sessionPolicyOf]. Pure JVM:
 * the function is a value-type table, so every row builds real `RenderTruth` / `DeviceDiagnostics` / `StructuralTruth`
 * values and calls the production function. The snapshot is the build-truthful `StructuralTruth.fidelityPolicy` (built from
 * `assemblyPolicy`); the published `regimeSelection.policy` is only the fallback, mirroring
 * `PlaybackEngine.sessionFidelityPolicy`. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * The Engine side of the seam (that the snapshot really is built from `assemblyPolicy`, and the DSD arms assemble none) is
 * not reachable at plain JVM from here; it is G1's pin and the Senioris's trace. These rows take it as the stated premise.
 */
class SessionPolicyWitnessTest {

    // ---- Fixtures --------------------------------------------------------------------------------------------------

    private fun pcm(bits: Int = 24, rate: Int = 48_000, format: PayloadFormat = PayloadFormat.S24_3LE, domain: PipelineDomain = PipelineDomain.FLOAT32) =
        RenderTruth.PcmRender(
            outputSampleRateHz = rate, outputBitDepth = bits, outputChannelCount = 2, payloadFormat = format,
            resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
            fidelity = RenderFidelity.LOSSLESS_PROCESSING, pipelineDomain = domain,
        )

    private fun structural(
        policy: FidelityPolicy, bits: Int = 24, rate: Int = 48_000,
        format: PayloadFormat = PayloadFormat.S24_3LE, domain: PipelineDomain = PipelineDomain.FLOAT32, channels: Int = 2,
    ) = StructuralTruth(
        outputSampleRateHz = rate, outputBitDepth = bits, outputChannelCount = channels, payloadFormat = format,
        pipelineDomain = domain, sourceSampleRateHz = rate, channelTransforms = emptyList(), resamplerMode = null,
        resampleRatio = null, fidelityPolicy = policy, dsdTransportOverride = DsdTransportOverride.DEFAULT,
        dvcEnabled = false, dspChain = listOf(DspStage.SOURCE_DECODE),
    )

    private fun device(stamp: FidelityPolicy) = DeviceDiagnostics(
        vendorId = 0x1234, productId = 0x5678, deviceName = "Test DAC", audioSpecVersion = 0x0200, altSettingCount = 1,
        chosenAltSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS,
        clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(48_000), scanLog = emptyList(),
        regimeSelection = RegimeSelectionSnapshot(
            policy = stamp, selected = true, chosenAlternateSetting = 1, chosenBitResolution = 24, chosenSubslotSize = 3,
            chosenPayloadFormat = "S24_3LE", descriptorBitDepth = 24, principle = "TEST", rejectionReason = null,
            totalCandidates = 1, admittedCandidates = 1, excludedCandidates = 0, selectionLog = emptyList(),
            realizedCase = AdmissionCase.NATIVE,
        ),
    )

    private fun diag(render: RenderTruth?, stamp: FidelityPolicy?, configured: FidelityPolicy? = null) = PlaybackDiagnostics(
        render = render, device = stamp?.let { device(it) }, configuredFidelityPolicy = configured,
    )

    // ---- Rows ------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): `sessionPolicyOf` with `render == null` and a published stamp of every policy (a scan-time probe's
     *   WIDE; a stale BP/SM/MOD left by a previous session), with and without a snapshot held beside it.
     * TA2 (user-observable): with nothing sounding, the Annex's reel and the lockout hosts name no session; a probe's stamp or
     *   a leftover from the last track never speaks as a playing session's posture.
     * TA3 (semantics): Concordant Postures I4 and C1 ("null with no render"); the session lock base (`architecture.md` ~:801,
     *   `render != null` guard); Iron Seal Test B (stale-BP must not gate controls).
     */
    @Test
    fun `no render gives null whatever stamp or snapshot is held`() {
        for (p in FidelityPolicy.values()) {
            assertNull("scan-time stamp $p, no snapshot", sessionPolicyOf(diag(render = null, stamp = p), structural = null))
            assertNull("stamp $p with a leftover snapshot", sessionPolicyOf(diag(render = null, stamp = p), structural(p)))
        }
        assertNull("no device, no render, no snapshot", sessionPolicyOf(diag(render = null, stamp = null), structural = null))
        assertNull("snapshot alone, no render", sessionPolicyOf(diag(render = null, stamp = null), structural(FidelityPolicy.SOURCE_MATCHING)))
    }

    /**
     * TA1 (what tested): `sessionPolicyOf` over a Transform session (SOURCE_MATCHING / WIDE build) and a Bypass session
     *   (BIT_PERFECT build) with the CONFIGURED policy set to the opposite value, the render and snapshot unchanged; and the
     *   same with no snapshot (the stamp stands).
     * TA2 (user-observable): flipping the policy with the Annex open mid-track leaves the reel and the lockouts naming the
     *   session that is sounding, in both directions (BP configured over a Transform render; WIDE configured over a Bypass).
     * TA3 (semantics): Concordant Postures I4 (the witness is the session's policy, never the configured one); G2 pin
     *   "configured BP over a Transform render gives Transform; configured WIDE over a BP Bypass render gives Bypass".
     */
    @Test
    fun `the configured policy never decides the witness - both directions`() {
        // Configured BP over a Transform (SM-built) session.
        val sm = diag(pcm(), stamp = FidelityPolicy.SOURCE_MATCHING, configured = FidelityPolicy.BIT_PERFECT)
        assertEquals(FidelityPolicy.SOURCE_MATCHING, sessionPolicyOf(sm, structural(FidelityPolicy.SOURCE_MATCHING)))
        assertEquals("stamp-only: still the session's", FidelityPolicy.SOURCE_MATCHING, sessionPolicyOf(sm, structural = null))
        // Configured BP over a WIDE-built Transform session.
        val wide = diag(pcm(), stamp = FidelityPolicy.WIDE, configured = FidelityPolicy.BIT_PERFECT)
        assertEquals(FidelityPolicy.WIDE, sessionPolicyOf(wide, structural(FidelityPolicy.WIDE)))
        // Configured WIDE over a BP Bypass session (the reverse direction).
        val bp = diag(
            pcm(domain = PipelineDomain.INTEGER_PASSTHROUGH), stamp = FidelityPolicy.BIT_PERFECT, configured = FidelityPolicy.WIDE,
        )
        assertEquals(
            FidelityPolicy.BIT_PERFECT,
            sessionPolicyOf(bp, structural(FidelityPolicy.BIT_PERFECT, domain = PipelineDomain.INTEGER_PASSTHROUGH)),
        )
        assertEquals("stamp-only", FidelityPolicy.BIT_PERFECT, sessionPolicyOf(bp, structural = null))
    }

    /**
     * TA1 (what tested): the NAMED SEAM. A scan-probe session (the published stamp keeps the PROBE's WIDE while the build ran
     *   under the captured `assemblyPolicy`) with the snapshot's `structural.fidelityPolicy` BIT_PERFECT, then SOURCE_MATCHING;
     *   and the control: stamp and snapshot agreeing.
     * TA2 (user-observable): the first track after attach, when source metadata is unavailable: a Bit Perfect build is
     *   witnessed as Bit Perfect (the Bypass reel, the lockouts held), never as the probe's Wide.
     * TA3 (semantics): Concordant Postures G2 named seam (Logis P0-2, 2026-11-08) and the Regent's ruling "Witness-only in G2";
     *   `StructuralTruth.fidelityPolicy` is built from `assemblyPolicy` (`SessionFactory`); mirrors
     *   `PlaybackEngine.sessionFidelityPolicy`.
     */
    @Test
    fun `the seam - a probe stamp of WIDE yields to the snapshot's build policy`() {
        val probe = diag(pcm(), stamp = FidelityPolicy.WIDE)
        assertEquals(FidelityPolicy.BIT_PERFECT, sessionPolicyOf(probe, structural(FidelityPolicy.BIT_PERFECT)))
        assertEquals(FidelityPolicy.SOURCE_MATCHING, sessionPolicyOf(probe, structural(FidelityPolicy.SOURCE_MATCHING)))
        assertEquals("control: they agree", FidelityPolicy.WIDE, sessionPolicyOf(probe, structural(FidelityPolicy.WIDE)))
        assertEquals(
            "the same through the raw-parts overload",
            FidelityPolicy.BIT_PERFECT,
            sessionPolicyOf(probe.render, probe.device, structural(FidelityPolicy.BIT_PERFECT)),
        )
        assertEquals(
            "no snapshot at all: the stamp is the only witness left",
            FidelityPolicy.WIDE, sessionPolicyOf(probe, structural = null),
        )
    }

    /**
     * TA1 (what tested): STALENESS. A snapshot left by a previous PCM session (SOURCE_MATCHING, 48 kHz/24-bit FLOAT32) held
     *   beside the render of a later DSD session (native, and modulated) whose stamp is BIT_PERFECT / MODULATED_DSD; the DSD
     *   case with no stamp; and a later PCM session of a DIFFERENT output format.
     * TA2 (user-observable): after a PCM track under Source Matching, a native-DSD or Modulated session never inherits "Source
     *   Matching": the Annex and the lockouts speak the DSD session's own policy, and a different later PCM session is not named by
     *   the earlier one.
     * TA3 (semantics): Concordant Postures G2 "a DSD or modulated render never reads the snapshot"; DSD is classified per track
     *   (never a probe) so the stamp is the build's own policy there; `belongsTo` format key; session lock base
     *   (`architecture.md` ~:801).
     */
    @Test
    fun `a stale snapshot never names a later DSD or modulated session`() {
        val stale = structural(FidelityPolicy.SOURCE_MATCHING)

        val native = diag(ModulatedRenderFixtures.nativeDsd(DsdRate.DSD64), stamp = FidelityPolicy.BIT_PERFECT)
        assertEquals("native DSD falls back to the stamp", FidelityPolicy.BIT_PERFECT, sessionPolicyOf(native, stale))

        val modulated = diag(ModulatedRenderFixtures.modulated(), stamp = FidelityPolicy.MODULATED_DSD)
        assertEquals("modulated falls back to the stamp", FidelityPolicy.MODULATED_DSD, sessionPolicyOf(modulated, stale))

        val unstamped = diag(ModulatedRenderFixtures.nativeDsd(), stamp = null)
        assertNull("a DSD render with no stamp names nothing, never the stale snapshot", sessionPolicyOf(unstamped, stale))

        // A later PCM session of a different format is not the snapshot's session: the stamp stands.
        val later = diag(pcm(bits = 16, rate = 44_100, format = PayloadFormat.S16_LE), stamp = FidelityPolicy.BIT_PERFECT)
        assertEquals("different format: snapshot rejected", FidelityPolicy.BIT_PERFECT, sessionPolicyOf(later, stale))
        // A later PCM session in a different pipeline domain, same format, is likewise not its snapshot.
        val laterDomain = diag(pcm(domain = PipelineDomain.INTEGER_PASSTHROUGH), stamp = FidelityPolicy.BIT_PERFECT)
        assertEquals("different domain: snapshot rejected", FidelityPolicy.BIT_PERFECT, sessionPolicyOf(laterDomain, stale))
        // The matching pair is read (control: the guard does not simply discard every snapshot).
        assertEquals(
            "matching session: the snapshot speaks",
            FidelityPolicy.SOURCE_MATCHING, sessionPolicyOf(diag(pcm(), stamp = FidelityPolicy.WIDE), stale),
        )
    }

    /**
     * TA1 (what tested): the ViewModel's `StaticDiagnostics.sessionPolicy`, `sessionLockedByCreed` and the lockouts' predicate
     *   (`sessionPolicy?.refusesProcessorChain()`) over: a MODULATED session, a BP session, a probe-stamped WIDE stamp with a BP
     *   snapshot, and no render with a stale creed stamp.
     * TA2 (user-observable): the lockout hosts (EQ, Convolver, Crossfeed, Resampler, Studio) lock under the creed and Bit Perfect
     *   by the session that is sounding, speak the creed's words only under the creed, and never lock on a stale stamp with nothing playing.
     * TA3 (semantics): Concordant Postures C1 (one function replaces the six inline copies); Shaped Bit Gate 3 (`sessionLockedByCreed`);
     *   Iron Seal (render-null guard).
     */
    @Test
    fun `the lock-base properties follow the one witness`() {
        val creed = PlaybackViewModel.StaticDiagnostics(
            render = ModulatedRenderFixtures.modulated(), device = device(FidelityPolicy.MODULATED_DSD),
        )
        assertEquals(FidelityPolicy.MODULATED_DSD, creed.sessionPolicy)
        assertTrue(creed.sessionLockedByCreed)
        assertTrue("the lockouts' predicate", creed.sessionPolicy?.refusesProcessorChain() == true)

        val bpOverProbeStamp = PlaybackViewModel.StaticDiagnostics(
            render = pcm(domain = PipelineDomain.INTEGER_PASSTHROUGH), device = device(FidelityPolicy.WIDE),
            structural = structural(FidelityPolicy.BIT_PERFECT, domain = PipelineDomain.INTEGER_PASSTHROUGH),
        )
        assertEquals("seam, through the ViewModel's property", FidelityPolicy.BIT_PERFECT, bpOverProbeStamp.sessionPolicy)
        assertFalse(bpOverProbeStamp.sessionLockedByCreed)
        assertTrue("BP holds the lockouts, not the creed's words", bpOverProbeStamp.sessionPolicy?.refusesProcessorChain() == true)

        val stale = PlaybackViewModel.StaticDiagnostics(render = null, device = device(FidelityPolicy.MODULATED_DSD), structural = structural(FidelityPolicy.BIT_PERFECT))
        assertNull(stale.sessionPolicy)
        assertFalse(stale.sessionPolicy?.refusesProcessorChain() == true)
        assertFalse("a stale creed stamp with nothing playing is not the creed", stale.sessionLockedByCreed)
    }

    /**
     * TA1 (what tested): the snapshot-to-render key of `sessionPolicyOf`: a SOURCE_MATCHING snapshot beside a BIT_PERFECT-stamped
     *   PCM render, where the snapshot differs from the render in EXACTLY ONE of output bit depth, output rate, channel count,
     *   payload format, pipeline domain (five fixtures); and the all-equal control.
     * TA2 (user-observable): a snapshot left by an earlier track is rejected if ANY single facet of the output differs from the
     *   sounding render, so the Annex and lockouts do not name the previous session's posture across, say, a rate-only change.
     * TA3 (semantics): Concordant Postures G2 (the snapshot is read only when it BELONGS to this render; a stale one names
     *   nothing); session lock base (`architecture.md` ~:801). Single-field fixtures kill any mutant that drops one field from the key.
     */
    @Test
    fun `a snapshot that differs from the render in any single field is rejected`() {
        val render = pcm()
        val d = diag(render, stamp = FidelityPolicy.BIT_PERFECT)
        val sm = FidelityPolicy.SOURCE_MATCHING
        assertEquals("control: all five equal", sm, sessionPolicyOf(d, structural(sm)))
        val mutants = mapOf(
            "bit depth" to structural(sm, bits = 16),
            "rate" to structural(sm, rate = 44_100),
            "channels" to structural(sm, channels = 1),
            "payload format" to structural(sm, format = PayloadFormat.S32_LE),
            "pipeline domain" to structural(sm, domain = PipelineDomain.INTEGER_PASSTHROUGH),
        )
        for ((field, snap) in mutants) {
            assertEquals("differs only in $field: the stamp stands", FidelityPolicy.BIT_PERFECT, sessionPolicyOf(d, snap))
        }
    }
}
