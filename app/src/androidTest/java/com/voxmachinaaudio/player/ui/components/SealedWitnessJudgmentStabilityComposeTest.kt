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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for the **Rite of the Settled Judgment** (2026-07-29).
 *
 * ## TA1 (what is tested)
 * The `remember` key contract governing the Sealed Witness info dialog's judgment prose
 * (`RenderPipelineCard.kt`, the `witnessText` binding). `sealedWitnessJudgment` terminates
 * in `.random()` over a copy pool, so the key-set decides how often a fresh sentence is
 * drawn. Two properties are pinned:
 *  - **Negative arm (the defect):** while `status` and `channelDupeMatch` are held, a
 *    ticking `reconciledCrc32` must NOT re-key. Pre-Rite the raw `Long` sat in the key-set
 *    while the lambda read only `!= null`, so every diagnostics snapshot redrew the prose.
 *  - **Positive arms (Gate 2 survival):** a `status` or `channelDupeMatch` transition MUST
 *    still re-key, per the Rite of the True Mirror Gate 2 / Logis-P1-δ closure. **Excepting a
 *    transition INTO `MISMATCH`**, which does not re-key because the `!= MISMATCH` guard in
 *    `RenderPipelineCard` unmounts the (i) affordance and any open dialog outright. That arm is
 *    deliberately unpinned here: there is no re-keyed prose to assert on. The pre-existing
 *    teardown behavior it depends on is a Scrutator finding of this gate, not a claim of it.
 *
 * ## TA2 (user-observable behavior protected)
 * The Regent taps (i) on the INTEGRITY row during bit-perfect DSD playback and reads the
 * Sealed Witness judgment. The sentence stays put while it is being read, instead of being
 * replaced roughly ten times a second (the pacing loop's 100 ms snapshot floor) — while a
 * genuine change in the verdict itself still reaches the open dialog.
 *
 * ## TA3 (semantics preserved)
 * - `ee5a911ab` contract restored: *"picked once per dialog open ... stable within that."*
 * - Rite of the True Mirror Gate 2 (Logis-P1-δ) preserved: axis transitions re-key live.
 * - No fidelity surface touched — `IntegrityStatus` derivation, CRC measurement and native
 *   taps are all out of scope; this pin observes rendered prose only.
 * - `Doctrine/test_attestation_charter.md` TA1/TA2/TA3 declared.
 *
 * **Venue note.** This cannot live in `app/src/test`: the defect is in the composable's
 * `remember` key-list, not in a pure function, and `createComposeRule` exists only under
 * `androidTest` in this module (see `RenderPipelineCardNormalizationStageTitleTest.kt:37-50`).
 * `TrueMirrorGate2Test` G2-T6 already pins `sealedWitnessJudgment`'s pool ROUTING
 * exhaustively and is structurally blind to this bug — routing is not re-tested here.
 *
 * **Statistical note on the negative arm.** A broken build could in principle draw the same
 * sentence on every tick. `witnessVerifiedReconciledPool` holds 14 entries, so across the
 * [TICK_COUNT] ticks asserted here a false pass runs at (1/14)^12 ≈ 1e-14. The arm fails
 * deterministically in the direction that matters and never flakes when the code is correct.
 *
 * Test plan IDs SJ-T1 … SJ-T4 per `memory/proposed/campaign_rite_of_the_settled_judgment.md`.
 */
@RunWith(AndroidJUnit4::class)
class SealedWitnessJudgmentStabilityComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private companion object {
        const val TICK_COUNT = 12

        /** DSF at bps=1 — LSB-first, so `reverseBits` is true and the assembler allocates a
         *  reconciled CRC (`DsdNativePayloadAssembler.kt:92`). This is the churning cohort.
         *  Note it is NOT all DSF: bps=8 DSF parses MSB-first (`DsfContainerParser.kt:261`),
         *  so `reverseBits` is false and such a file never showed the defect. */
        val DSD_SOURCE = SourceMetadata(
            codec = "DSD64",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = 2_822_400,
            bitDepth = 1,
            channelCount = 2,
            durationMs = 300_000L,
            decoderPath = DecoderPath.DSD_DSF_PARSER,
            bitrateKbps = null,
        )

        val DSD_RENDER = RenderTruth.DsdRender(
            dsdRateHz = 2_822_400L,
            transportMode = DsdTransportMode.NATIVE,
            channelCount = 2,
            outputSampleRateHz = 2_822_400,
            fidelity = RenderFidelity.BIT_PERFECT,
            pipelineDomain = PipelineDomain.DSD_NATIVE,
        )

        val PCM_SOURCE = SourceMetadata(
            codec = "FLAC",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = 96_000,
            bitDepth = 24,
            channelCount = 2,
            durationMs = 300_000L,
            decoderPath = DecoderPath.SOFTWARE_FLAC,
            bitrateKbps = null,
        )

        val PCM_RENDER = RenderTruth.PcmRender(
            outputSampleRateHz = 96_000,
            outputBitDepth = 24,
            outputChannelCount = 2,
            payloadFormat = PayloadFormat.S24_3LE,
            resamplerMode = null,
            resampleRatio = null,
            channelTransforms = emptyList(),
            headroomDb = null,
            fidelity = RenderFidelity.BIT_PERFECT,
            pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
        )
    }

    /**
     * A DSD digest at a given checkpoint. On the reconciled path the Engine compares
     * `entry.reconciledCrc` against the native checkpoint CRC (`PacedStreamingSession.kt:2031`),
     * so a VERIFIED session carries reconciled == transport — the fixture ticks them together,
     * as production does.
     */
    private fun dsdDigest(
        tick: Long,
        status: IntegrityStatus = IntegrityStatus.VERIFIED,
        channelDupeMatch: Boolean? = null,
    ) = IntegrityDigest(
        transportCrc32 = 0x1000_0000L + tick,
        transportBytesHashed = 4096L * (tick + 1),
        chunksHashed = tick + 1,
        sourceCrc32 = 0x2000_0000L + tick,
        reconciledCrc32 = 0x1000_0000L + tick,
        status = status,
        channelDupeMatch = channelDupeMatch,
    )

    /** A PCM digest — no PCM path ever carries a reconciled CRC. The INTEGER_PASSTHROUGH arm
     *  (`PacedStreamingSession.kt:2002`) omits the parameter entirely and inherits the null
     *  default (`IntegrityDigest.kt:121`). */
    private fun pcmDigest(tick: Long) = IntegrityDigest(
        transportCrc32 = 0x3000_0000L + tick,
        transportBytesHashed = 4096L * (tick + 1),
        chunksHashed = tick + 1,
        sourceCrc32 = 0x3000_0000L + tick,
        reconciledCrc32 = null,
        status = IntegrityStatus.VERIFIED,
        channelDupeMatch = null,
    )

    /**
     * Renders the real production dispatcher [PipelineCard] (the composable NowPlayingScreen
     * calls) over mutable digest state, then opens the Sealed Witness dialog. Returns a
     * setter the caller uses to drive ticks and axis transitions.
     */
    private fun openWitnessDialog(
        source: SourceMetadata,
        render: RenderTruth,
        initial: IntegrityDigest,
    ): (IntegrityDigest) -> Unit {
        var digest by mutableStateOf(initial)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(390, 844),
                ) {
                    PipelineCard(
                        diag = PlaybackDiagnostics(),
                        source = source,
                        render = render,
                        integrity = digest,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // contentDescription "Info" is unique on this card — the heretical-path affordances
        // are "Sharing info" / "Transport info" / "Mixer info" / "Disclosure info".
        composeRule.onNodeWithContentDescription("Info").performScrollTo().performClick()
        composeRule.waitForIdle()
        return { next -> digest = next }
    }

    /**
     * The judgment prose currently rendered in the open dialog.
     *
     * Read from the dialog subtree rather than matched by literal, because the sentence is
     * drawn at random from a pool and is not knowable in advance. The prose is selected as
     * the longest text node in the dialog: every pool entry runs 70–200 characters, while the
     * only other text the dialog carries is its title ("Sealed Witness", 14) and its confirm
     * label ("I understand", 12). Robust to title casing and to future button relabelling.
     */
    private fun witnessText(): String {
        val texts = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { texts += it.text }
            node.children.forEach(::walk)
        }
        walk(composeRule.onNode(isDialog()).fetchSemanticsNode())
        val longest = texts.maxByOrNull { it.length }
        assertTrue(
            "Sealed Witness dialog must render judgment prose; found text nodes: $texts",
            longest != null && longest.length > 30,
        )
        return longest!!
    }

    /**
     * SJ-T1 — **the defect pin.** `reconciledCrc32` ticks while `status` and
     * `channelDupeMatch` are held; the judgment prose must not change.
     */
    @Test
    fun witnessProse_stableWhileReconciledCrcTicks() {
        val setDigest = openWitnessDialog(DSD_SOURCE, DSD_RENDER, dsdDigest(tick = 0))
        val atOpen = witnessText()

        repeat(TICK_COUNT) { i ->
            setDigest(dsdDigest(tick = (i + 1).toLong()))
            composeRule.waitForIdle()
            assertEquals(
                "Judgment prose must not re-roll on a reconciledCrc32 tick " +
                    "(tick ${i + 1} of $TICK_COUNT) — the body consumes only its nullity",
                atOpen,
                witnessText(),
            )
        }
    }

    /**
     * SJ-T2 — Gate 2 survival. A `status` transition must still re-key the prose while the
     * dialog is open. VERIFIED and ALTERED draw from disjoint pools, so this is deterministic.
     */
    @Test
    fun witnessProse_reKeysOnStatusTransition() {
        val setDigest = openWitnessDialog(DSD_SOURCE, DSD_RENDER, dsdDigest(tick = 0))
        val verifiedProse = witnessText()

        setDigest(dsdDigest(tick = 1, status = IntegrityStatus.ALTERED))
        composeRule.waitForIdle()

        assertNotEquals(
            "A status transition must still re-key the judgment prose " +
                "(Rite of the True Mirror Gate 2 / Logis-P1-δ closure)",
            verifiedProse,
            witnessText(),
        )
    }

    /**
     * SJ-T3 — Gate 2 survival, second axis. A `channelDupeMatch` transition must still re-key.
     * `channelDupeMatch == true` takes precedence over `hasReconciled` in
     * `sealedWitnessJudgment`, routing to a disjoint pool — deterministic.
     */
    @Test
    fun witnessProse_reKeysOnChannelDupeMatchTransition() {
        val setDigest = openWitnessDialog(DSD_SOURCE, DSD_RENDER, dsdDigest(tick = 0))
        val beforeProse = witnessText()

        setDigest(dsdDigest(tick = 1, channelDupeMatch = true))
        composeRule.waitForIdle()

        assertNotEquals(
            "A channelDupeMatch transition must still re-key the judgment prose",
            beforeProse,
            witnessText(),
        )
    }

    /**
     * SJ-T4 — control. The PCM path (`reconciledCrc32 == null`) was never affected; this pins
     * that the Rite did not disturb the healthy path. Passes both pre- and post-Rite by
     * construction — it is a control, not a defect pin.
     */
    @Test
    fun witnessProse_stableOnPcmPathAcrossTicks() {
        val setDigest = openWitnessDialog(PCM_SOURCE, PCM_RENDER, pcmDigest(tick = 0))
        val atOpen = witnessText()

        repeat(TICK_COUNT) { i ->
            setDigest(pcmDigest(tick = (i + 1).toLong()))
            composeRule.waitForIdle()
            assertEquals(
                "PCM judgment prose must remain stable across CRC ticks (tick ${i + 1})",
                atOpen,
                witnessText(),
            )
        }
    }
}
