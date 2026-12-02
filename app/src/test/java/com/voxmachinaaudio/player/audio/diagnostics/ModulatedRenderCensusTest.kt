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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - the CENSUS of every consumer of the render truth by variant, each
 * with its DECLARED handling of [RenderTruth.ModulatedDsdRender], and the pins on the closed
 * enumerations the modulated tier extends.
 *
 * [RenderTruth.ModulatedDsdRender] is a SIBLING of [RenderTruth.DsdRender] (it contains the wire as a
 * `DsdRender`), so an `as? DsdRender` consumer does not see it: it FAILS CLOSED unless it names the
 * modulated variant. The table below is the whole-tree list of render type-tests and what each does:
 *  - `DiagnosticsTextExporter` (2): projects the wire as the DSD facts, adds the modulated-only keys.
 *  - `EngineDiagnosticsPublisher` (2): copies the live fidelity onto the wire inside the modulated render; and the per-track republish (`updateModulatedTrackMetadata`) reads the live render as a modulated one to replace its source and chain facts.
 *  - `SanctumWriter` (1): the `render_route` value DSD_MODULATED (its own; never native, never PCM).
 *  - `PlaybackService` (PcmRender only): the last-known-rate persistence is PCM-only; a modulated render
 *    is deliberately NOT persisted as a "last known PCM rate" (declared, like DsdRender).
 *  - `RenderPipelineCard` (1): the MODULATION stage, CHANNEL CONFORM, PACK/DAC from the wire, no INTEGRITY.
 *  - `TheConsignment` (DsdRender only): FAIL-CLOSED by declaration - draws no reel for a modulated render.
 *  - `AdvancedDiagnosticsScreen` (2): the wire as DSD rows (SOURCE / RENDER); and the DSD MODULATION
 *    section group assembly (`modulationSectionGroupsFor`, Rite of the Beheld Loop), whose cast to a
 *    modulated render keys the unit rows and the watch and loop-event rows (they read "—" without
 *    one); the rate and admission groups do not depend on it.
 *  - `NowPlayingScreen` (2): the format line (source -> DSD rate) and the format-change key.
 *  - `PlaybackViewModel` (3): the output-rate derivations and the DSD-transport flag.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedRenderCensusTest {

    private val renderTypeTest = Regex(
        """(?:\bis\b|!is\b|\bas\??)\s+(?:com\.voxmachinaaudio\.player\.audio\.diagnostics\.)?(?:RenderTruth\.)?""" +
            """(DsdRender|ModulatedDsdRender|PcmRender)\b""",
    )

    private fun census(): Map<String, Map<String, Int>> =
        ShapedBitSources.allMainKotlin().mapNotNull { file ->
            val counts = renderTypeTest.findAll(ShapedBitSources.code(file.readText()))
                .groupingBy { it.groupValues[1] }.eachCount()
            if (counts.isEmpty()) null else ShapedBitSources.relativeOf(file) to counts
        }.toMap()

    /**
     * TA1 (what tested): Walks every main Kotlin file counting render type-tests (comments blanked) per
     *   file and variant, and asserts the exact table of the consuming files (forty-seven sites; the Concordant Postures G2 added `sessionPolicyOf` (1 PcmRender: the snapshot is read only for a PCM render, a DSD or modulated render fails over to the published stamp) and `annexActive` (2 PcmRender: a decimated or packer-reading branch; a DSD or modulated render falls to the hidden `else`, fail-closed); the Rite of the Beheld Loop added one to AdvancedDiagnosticsScreen, and Chosen Measure G1 fold 2 one PcmRender read to EngineDiagnosticsPublisher: the swap republish of channelTransforms).
     * TA2 (user-observable): A modulated session is described truthfully on every surface that
     *   describes a render - the format line, the Signal Path, the dossier, the Sanctum - or declines
     *   to describe it; none draws it as an untouched native DSD stream.
     * TA3 (semantics): The sibling-variant rule (a consumer that does not name the variant fails
     *   closed) and `charter.I` (never hide truth; never mislabel it).
     */
    @Test
    fun `the render-consumer table is exactly the declared one`() {
        val expected = mapOf(
            "audio/diagnostics/DiagnosticsTextExporter.kt" to mapOf("PcmRender" to 2, "ModulatedDsdRender" to 2, "DsdRender" to 2),
            "audio/diagnostics/EngineDiagnosticsPublisher.kt" to mapOf("PcmRender" to 2, "DsdRender" to 1, "ModulatedDsdRender" to 2),
            "data/sanctum/SanctumWriter.kt" to mapOf("PcmRender" to 2, "DsdRender" to 1, "ModulatedDsdRender" to 1),
            "service/PlaybackService.kt" to mapOf("PcmRender" to 2),
            "ui/components/RenderPipelineCard.kt" to mapOf("PcmRender" to 1, "ModulatedDsdRender" to 1, "DsdRender" to 2),
            "ui/components/TheConsignment.kt" to mapOf("DsdRender" to 1, "PcmRender" to 1),
            "ui/diagnostics/SessionPolicyWitness.kt" to mapOf("PcmRender" to 1),
            "ui/screens/AdvancedDiagnosticsScreen.kt" to mapOf("PcmRender" to 2, "ModulatedDsdRender" to 2, "DsdRender" to 1),
            "ui/screens/annex/WhetstoneEnablePredicate.kt" to mapOf("PcmRender" to 2),
            "ui/screens/ArtificersAnnexScreen.kt" to mapOf("PcmRender" to 1),
            "ui/screens/NowPlayingScreen.kt" to mapOf("DsdRender" to 2, "ModulatedDsdRender" to 2),
            "ui/viewmodel/PlaybackViewModel.kt" to mapOf("PcmRender" to 5, "DsdRender" to 3, "ModulatedDsdRender" to 3),
        )
        val actual = census()
        assertEquals(expected, actual)
        assertEquals(47, actual.values.sumOf { it.values.sum() })
    }

    /**
     * TA1 (what tested): For every file that type-tests [RenderTruth.DsdRender], asserts it also
     *   type-tests [RenderTruth.ModulatedDsdRender], with the single declared exception
     *   `ui/components/TheConsignment.kt` (fail-closed: no reel); asserts exactly one production construction of `RenderTruth.ModulatedDsdRender(`
     *   exists, in `SessionFactory.kt`.
     * TA2 (user-observable): No surface can show a modulated stream as a plain DSD one by omission,
     *   and no code path other than the modulated session's assembly can claim a session is modulated.
     * TA3 (semantics): The sibling-variant rule and `charter.I`; WL-PIN-1's discipline applied to the
     *   render truth.
     */
    @Test
    fun `every DsdRender consumer names the modulated variant or declares it fails closed`() {
        val declaredFailClosed = setOf("ui/components/TheConsignment.kt")
        for ((file, counts) in census()) {
            if ((counts["DsdRender"] ?: 0) > 0 && file !in declaredFailClosed) {
                assertTrue("$file tests DsdRender but never ModulatedDsdRender", (counts["ModulatedDsdRender"] ?: 0) > 0)
            }
        }

        val constructions = ShapedBitSources.census(Regex("""(?<!data class )RenderTruth\.ModulatedDsdRender\("""))
        assertEquals(mapOf("engine/session/SessionFactory.kt" to 1), constructions)
    }

    /**
     * TA1 (what tested): [RenderTruth.ModulatedDsdRender]'s delegated members equal its wire's (fidelity
     *   DSD_MODULATED, pipelineDomain DSD_MODULATED, digital volume off at 0 dB, every gain figure zero),
     *   and the exact name sets of [RenderFidelity] (seven), [StageTier] (four) and the presence of
     *   [DspStage.PCM_TO_DSD_MODULATION] (classified DSD_MODULATED) are as declared.
     * TA2 (user-observable): The modulated session reports no digital volume, no preamp and no
     *   attenuation, because none is applied; the badge tiers a listener can ever see are exactly the
     *   declared set.
     * TA3 (semantics): The creed refuses software volume (`refusesSoftwareVolume`) and ruling F-C (its
     *   own tier); the closed enumerations are extended only by amendment.
     */
    @Test
    fun `the modulated render reports no gain and the enumerations are the declared ones`() {
        val render = ModulatedRenderFixtures.modulated()
        assertEquals(RenderFidelity.DSD_MODULATED, render.fidelity)
        assertEquals(PipelineDomain.DSD_MODULATED, render.pipelineDomain)
        assertFalse(render.digitalVolumeEnabled)
        assertEquals(0f, render.digitalVolumeDb, 0f)
        assertEquals(0f, render.effectivePreGainDb, 0f)
        assertEquals(0f, render.preampDb, 0f)
        assertEquals(0f, render.userHeadroomDb, 0f)
        assertEquals(0f, render.autoAttenuationDb, 0f)

        assertEquals(
            setOf(
                "BIT_PERFECT", "DIGITALLY_ATTENUATED", "LOSSLESS_PROCESSING", "LOSSLESS_PROCESSING_ATT",
                "DSP_ACTIVE", "DSP_ACTIVE_ATT", "DSD_MODULATED",
            ),
            RenderFidelity.entries.map { it.name }.toSet(),
        )
        assertEquals(
            setOf("BIT_PERFECT", "LOSSLESS_PROCESSING", "DSP_ACTIVE", "DSD_MODULATED"),
            StageTier.entries.map { it.name }.toSet(),
        )
        assertEquals(StageTier.DSD_MODULATED, StageClassification.classify(DspStage.PCM_TO_DSD_MODULATION))
    }
}
