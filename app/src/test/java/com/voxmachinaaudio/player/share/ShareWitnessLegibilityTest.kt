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

package com.voxmachinaaudio.player.share

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.PipelineCard
import com.voxmachinaaudio.player.ui.components.TextTruncationProbe
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Rite of the Shared Witness, G1, Amendment A (legibility): "all the text looks thin, dim, hard to read. Up it a bit, keep the
 * proportions". Text weights go up ONE step, translucent text alphas are lifted by `a + (1 - a) * 0.35`, in the share card itself and
 * inside the Pipeline Card when (and only when) `shareMode` is true.
 *
 * Expected values are hand-built from the amendment's formula and the font weight ladder, never read from `shareLifted`:
 * Light 300 to 400, Normal 400 to 500, Medium 500 to 600, any other weight unchanged (SemiBold stays: Outfit has no Bold face). Colours: translucent alpha a + (1 - a) * 0.35; an opaque neutral grey (r == g == b, below white) moves 35% of the way to white per channel; any other opaque colour unchanged.
 *
 * NAMED MUTANTS: G1 the share card text keeps its weights; G2 the Gray2 alphas are not lifted; G3 the Pipeline Card's lift is applied
 * on screen too (caught by `PipelineCardScreenModeUnchangedTest`); G4 the Pipeline Card's share mode takes no lift.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h8000dp-xhdpi")
class ShareWitnessLegibilityTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun styleOf(node: SemanticsNode): TextStyle? {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        return layouts.firstOrNull()?.layoutInput?.style
    }

    private fun weightOf(node: SemanticsNode): Int = styleOf(node)!!.fontWeight?.weight ?: 400

    private fun expectedWeight(w: Int): Int = when (w) { 300 -> 400; 400 -> 500; 500 -> 600; else -> w }

    private fun expectedAlpha(a: Float): Float = if (a >= 1f) a else a + (1f - a) * 0.35f

    /** The expected lifted colour, by the refined rule, from the screen colour [c]. */
    private fun expectedColor(c: Color): Color = when {
        c.alpha < 1f -> c.copy(alpha = expectedAlpha(c.alpha))
        c.red == c.green && c.green == c.blue && c.red < 1f -> {
            val v = c.red + (1f - c.red) * 0.35f
            Color(v, v, v, 1f)
        }
        else -> c
    }

    private fun reduceMotion() {
        rule.activityRule.scenario.onActivity { a ->
            Settings.Global.putFloat(a.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        }
    }

    private fun cardNodes(request: ShareRenderRequest): List<SemanticsNode> {
        reduceMotion()
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(SHARE_CARD_DENSITY, SHARE_CARD_FONT_SCALE)) {
                Box(Modifier.width((SHARE_CARD_WIDTH_PX / SHARE_CARD_DENSITY).dp).wrapContentHeight(Alignment.Top, unbounded = true)) {
                    ShareWitnessHost(request)
                }
            }
        }
        rule.waitForIdle()
        return TextTruncationProbe.textNodes(rule)
    }

    private fun List<SemanticsNode>.exact(text: String) = first { TextTruncationProbe.textOf(it) == text }

    /**
     * TA1 (what tested): the finished all-DSP card; asserts, node by node, that the album line (inherited Medium) is SemiBold, the artist
     *   (Medium) is SemiBold, the section title "LISTENING NOW" (Medium) is SemiBold; the track title (ExtraBold) is no lighter than ExtraBold.
     * TA2 (user-observable): the share picture's text is a step heavier than before, the hierarchy unchanged.
     * TA3: Amendment A ("text weights go up one step"). Literals are the pre-amendment weights of each row in the card source
     *   (album: no declared weight, so the theme's bodyLarge Medium; artist: Medium; header: Medium). BITE: G1 leaves every weight at its base and fails each assertion.
     */
    @Test
    fun theShareCardTextIsOneWeightStepHeavier() {
        val nodes = cardNodes(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        assertEquals("album line: inherited Medium 500 (theme bodyLarge) to SemiBold 600", 600, weightOf(nodes.exact("Gymnopedies")))
        assertEquals("artist: Medium 500 to SemiBold 600", 600, weightOf(nodes.exact("Satie")))
        assertEquals("section title: Medium 500 to SemiBold 600", 600, weightOf(nodes.exact("LISTENING NOW")))
        assertTrue("the title is not lightened", weightOf(nodes.exact("Gymnopedie No. 1")) >= 800)
    }

    /**
     * TA1: the album line (colour DimWhite 0xFFC0C0C0, opaque grey); asserts its colour is 0xD6D6D6 (192 + 63 * 0.35 = 214, to one
     *   level) and opaque.
     * TA2: the dim secondary text is visibly brighter.
     * TA3: Amendment A, refined ("opaque neutral greys move 35% of the way toward white"). BITE: a lift that touches only translucent
     *   colours leaves 0xC0 and fails.
     */
    @Test
    fun anOpaqueNeutralGreyMovesAThirdOfTheWayToWhite() {
        val nodes = cardNodes(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        val c = styleOf(nodes.exact("Gymnopedies"))!!.color
        assertEquals(1f, c.alpha, 0f)
        for (ch in listOf(c.red, c.green, c.blue)) assertEquals(0xD6 / 255f, ch, 1.5f / 255f)
    }

    /**
     * TA1: the card's own SoftWhite text, the track title and the artist (opaque grey 0xF5); asserts each is lifted to about 0xF9
     *   (245 + 10 * 0.35 = 248.5, to 1.5 levels), opaque, all three channels equal.
     * TA2: the brightest text is a touch brighter too, so the hierarchy keeps its proportions.
     * TA3: Amendment A, refined (opaque neutral greys move 35% toward white; the card's SoftWhite sites pass through the lift). BITE: a
     *   card whose SoftWhite text is not lifted stays at 0xF5 and fails.
     */
    @Test
    fun theCardsSoftWhiteTextIsLifted() {
        val nodes = cardNodes(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        for (text in listOf("Gymnopedie No. 1", "Satie")) {
            val c = styleOf(nodes.exact(text))!!.color
            assertEquals("$text opaque", 1f, c.alpha, 0f)
            for (ch in listOf(c.red, c.green, c.blue)) assertEquals("$text channel", 0xF9 / 255f, ch, 1.5f / 255f)
        }
    }

    /**
     * TA1: the footer stamp text (colour Gray2, alpha 0x61 / 255, no declared weight); asserts its alpha equals `a + (1 - a) * 0.35`
     *   (to 0.004) and its colour channels are unchanged, and its weight is SemiBold (inherited Medium raised a step).
     * TA2: the faint stamp and masthead marks are brighter.
     * TA3: Amendment A ("dim text alphas are lifted by a + (1 - a) * 0.35"). The literal 0x61 / 255 is the pre-amendment alpha of
     *   `Gray2` in the card source. BITE: G2 (alpha unchanged, 0.38) fails.
     */
    @Test
    fun theDimStampAlphaIsLiftedByTheFormula() {
        val nodes = cardNodes(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
        val stamp = nodes.first { TextTruncationProbe.textOf(it).contains("VOXMACHINA.AUDIO") }
        val color = styleOf(stamp)!!.color
        val base = 0x61 / 255f
        assertEquals("alpha", expectedAlpha(base), color.alpha, 0.004f)
        assertTrue("it really is brighter than the base", color.alpha > base + 0.15f)
        assertEquals("red unchanged", Color(0xFFF5F5F5).red, color.red, 0.004f)
        assertEquals("weight: inherited Medium 500 to SemiBold 600", 600, weightOf(stamp))
    }

    // ---- the Pipeline Card, screen mode against share mode, in one composition ----

    @Composable
    private fun PipelineBoth(kind: ShareFixtures.Kind) {
        val s = ShareFixtures.request(kind).snapshot
        CompositionLocalProvider(
            LocalDensity provides Density(density = 2f, fontScale = 1f),
            LocalVoxDimensions provides VoxDimensions.Default,
        ) {
            MaterialTheme {
                Column {
                    for (share in listOf(false, true)) {
                        Box(Modifier.width(540.dp).testTag(if (share) "share" else "screen")) {
                            PipelineCard(
                                diag = s.diag, source = s.source, render = s.render, device = s.device,
                                resamplerConfig = s.resamplerConfig, convolverRowUiState = s.convolverRowUiState,
                                pipelineCardRowsState = s.pipelineCardRowsState, eq = s.eq, integrity = s.integrity, song = s.song,
                                networkTranscodingVerdict = s.networkTranscodingVerdict, clipCounts = s.clipCounts,
                                shareMode = share,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun taggedRows(tag: String): List<SemanticsNode> = rule.onAllNodes(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag(tag)),
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    private fun checkPipelineLift(kind: ShareFixtures.Kind) {
        reduceMotion()
        rule.setContent { PipelineBoth(kind) }
        rule.waitForIdle()
        val screen = taggedRows("screen").groupBy { TextTruncationProbe.textOf(it) }
        val share = taggedRows("share").groupBy { TextTruncationProbe.textOf(it) }
        var paired = 0
        var lifted = 0
        val wrong = mutableListOf<String>()
        for ((text, screenNodes) in screen) {
            val shareNodes = share[text] ?: continue
            for (i in 0 until minOf(screenNodes.size, shareNodes.size)) {
                val a = styleOf(screenNodes[i]) ?: continue
                val b = styleOf(shareNodes[i]) ?: continue
                paired++
                val want = expectedColor(a.color)
                val wantAlpha = want.alpha
                val wantWeight = expectedWeight(a.fontWeight?.weight ?: 400)
                val gotWeight = b.fontWeight?.weight ?: 400
                if (abs(b.color.alpha - wantAlpha) > 0.004f || gotWeight != wantWeight ||
                    abs(b.color.red - want.red) > 0.004f || abs(b.color.green - want.green) > 0.004f ||
                    abs(b.color.blue - want.blue) > 0.004f || b.fontSize != a.fontSize
                ) {
                    wrong += "\"$text\": screen alpha=${a.color.alpha} w=${a.fontWeight?.weight} size=${a.fontSize}; share alpha=${b.color.alpha} w=${b.fontWeight?.weight} size=${b.fontSize}; want alpha=$wantAlpha w=$wantWeight"
                }
                if (gotWeight != (a.fontWeight?.weight ?: 400) || b.color != a.color) lifted++
            }
        }
        assertTrue("$kind: enough rows paired between screen and share mode ($paired)", paired >= 10)
        assertTrue("$kind: share mode really lifts rows ($lifted of $paired)", lifted >= 8)
        assertEquals("$kind: rows whose share-mode style is not the screen style lifted by one step", emptyList<String>(), wrong)
    }

    /**
     * TA1 (what tested): the real Pipeline Card, screen mode and share mode in ONE composition, per fixture; pairs the rows by
     *   text and asserts every share-mode row has the screen row's colour channels and font size, its translucent alpha lifted by the formula (an opaque neutral grey 35% toward white, other opaque
     *   colours unchanged) and its weight one step up where one exists (Light, Normal, Medium; an unset weight counting as Normal 400); at least 10 rows paired and 8 of them really changed.
     * TA2 (user-observable): the Pipeline section of the share picture reads brighter and heavier, in the same sizes.
     * TA3: Amendment A ("the same brightness and weight lift applies inside the Pipeline Card only when shareMode is true"). BITE: G4
     *   (no lift in share mode) fails the lifted count and the equality.
     */
    @Test fun usbAllDspPipelineCardIsLiftedInShareMode() = checkPipelineLift(ShareFixtures.Kind.USB_ALL_DSP)

    @Test fun usbBitPerfectPipelineCardIsLiftedInShareMode() = checkPipelineLift(ShareFixtures.Kind.BIT_PERFECT_MINIMAL)

    @Test fun hereticalPipelineCardIsLiftedInShareMode() = checkPipelineLift(ShareFixtures.Kind.HERETICAL)
}
