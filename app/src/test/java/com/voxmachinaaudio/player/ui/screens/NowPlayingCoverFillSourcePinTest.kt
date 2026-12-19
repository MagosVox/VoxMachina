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


package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Now Playing cover card draws at [COVER_CARD_ALPHA] in every form it takes on the player page, and
 * the two gaps that flank the art read the budget's `artGap`. The Compose rule harness cannot compose
 * this screen, so both claims are pinned in the comment-stripped screen source (and the dissolution's
 * source), the way the sibling source pins do.
 *
 *  - The alpha lives only on the caller layers: the centre card and the peek card (the rack-focus art takes its share inside, from groupFadeAlphas).
 *    [TrackArtworkCard] itself carries none (its placeholder and error branches inherit the caller's
 *    layer; a second alpha inside would compound to 0.81), and the idle box is not a card.
 *  - The three spacers flanking the art (header to pager, centre art to title, peek art to title) read
 *    `resolved.artGap`, so the title does not jump on a swipe.
 *  - The modern Cantor dissolution is passed the same constant as its cover alpha.
 */
class NowPlayingCoverFillSourcePinTest {

    private fun strip(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, path)
            if (f.exists()) {
                return f.readLines()
                    .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        error("$path not found")
    }

    private val screen: String by lazy { strip("app/src/main/java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt") }
    private val dissolution: String by lazy { strip("app/src/main/java/com/voxmachinaaudio/player/ui/components/CantorDissolution.kt") }

    private fun indexOfCall(name: String, from: Int = 0): Int {
        var i = screen.indexOf("$name(", from)
        while (i >= 0) {
            if (!screen.substring(0, i).endsWith("fun ")) return i
            i = screen.indexOf("$name(", i + 1)
        }
        error("call $name( not found after $from")
    }

    private fun functionBody(name: String): String {
        val start = screen.indexOf("fun $name(")
        assertTrue("$name not found", start >= 0)
        val end = screen.indexOf("\n}\n", start)
        assertTrue("$name end not found", end > start)
        return screen.substring(start, end)
    }

    @Test
    fun `the three art-flanking spacers read artGap and nothing reads spacerSm`() {
        assertFalse("resolved.spacerSm survives", screen.contains("resolved.spacerSm"))
        val spacers = Regex("""Spacer\(modifier = Modifier\.height\(resolved\.artGap\)\)""").findAll(screen).toList()
        assertEquals("header to pager, centre art to title, peek art to title", 3, spacers.size)

        val rack = indexOfCall("RackFocusArt")
        val format = screen.indexOf("val formatKey = remember")
        val peekTitle = screen.indexOf("TrackTitleArtistPanel(display = display, titleScrollEnabled = false)")
        assertTrue(format > 0 && peekTitle > 0)
        // 1: header to pager, above the pager (before the art).
        assertTrue("header spacer sits above the art", spacers[0].range.first < rack)
        // 2: centre page, directly before the metadata stack.
        assertTrue("centre spacer sits between art and metadata", spacers[1].range.first in (rack + 1) until format)
        // 3: edge page, followed by the weighted spacer and then the title panel with nothing else between.
        val between = screen.substring(spacers[2].range.last + 1, peekTitle)
        assertEquals(
            "peek gap is followed only by the weighted spacer, then the title panel: [$between]",
            "Spacer(modifier = Modifier.weight(1f))",
            between.trim(),
        )
        assertTrue(spacers[2].range.first > spacers[1].range.first)
    }

    @Test
    fun `the rack-focus caller layer carries no alpha and RackFocusArt reads its alphas from groupFadeAlphas`() {
        val rack = indexOfCall("RackFocusArt")
        val nextCard = indexOfCall("TrackArtworkCard", rack)
        val slice = screen.substring(rack, nextCard)
        assertFalse(slice.contains("COVER_CARD_ALPHA"))
        val body = functionBody("RackFocusArt")
        assertTrue(body.contains("groupFadeAlphas(groupFade(), listOf(0.8f, 1f - p, p))"))
        assertTrue(body.contains("groupFadeAlphas(groupFade(), listOf(p))"))
        assertTrue("the group factor is the caller's cardShare", slice.contains("groupFade = cardShare"))
        // Every alpha a layer takes is a share from the one function.
        val layerAlphas = Regex("""alpha = \{?\s*(\w+(?:\.\w+)?)""").findAll(body).map { it.groupValues[1] }.filter { it != "0" }.toList()
        assertTrue(layerAlphas.toString(), layerAlphas.isNotEmpty() && layerAlphas.all { it == "fadedAlphas" || it == "0.8f" })
        assertTrue(body.contains("drawRect(MatteBlack, alpha = fadedAlphas()[0])"))
    }

    @Test
    fun `the centre card carries the card alpha at its layer, from the stack function while the dissolution covers it`() {
        val rack = indexOfCall("RackFocusArt")
        val centre = indexOfCall("TrackArtworkCard", rack)
        val vignette = indexOfCall("AlbumArtVignette", centre)
        val slice = screen.substring(centre, vignette)
        val layer = slice.substringAfterLast("graphicsLayer")
        assertEquals(1, Regex("""\balpha = cardShare\(\)""").findAll(layer).count())
        assertFalse(layer, layer.contains("COVER_CARD_ALPHA"))
        val vignetteCall = screen.substring(vignette, screen.indexOf("\n                                )", vignette))
        assertTrue(vignetteCall, vignetteCall.replace("\n", " ").replace(Regex("\\s+"), " ").contains("targetAlpha = if (cantorDrawing() && dissolutionCoversCard) 0f else vignetteAlpha * cardShare()"))
    }

    @Test
    fun `the peek card carries a card alpha layer and its vignette takes the same factor`() {
        val centre = indexOfCall("TrackArtworkCard", indexOfCall("RackFocusArt"))
        val peek = indexOfCall("TrackArtworkCard", centre + 1)
        val peekVignette = indexOfCall("AlbumArtVignette", peek)
        val slice = screen.substring(peek, peekVignette)
        assertTrue(slice, slice.contains(".graphicsLayer { alpha = COVER_CARD_ALPHA }"))
        val vignetteCall = screen.substring(peekVignette, screen.indexOf(")", screen.indexOf("targetAlpha", peekVignette)))
        assertTrue(vignetteCall, vignetteCall.contains("targetAlpha = COVER_CARD_ALPHA"))
    }

    @Test
    fun `TrackArtworkCard itself has no alpha`() {
        val body = functionBody("TrackArtworkCard").replace("MatteBlack.copy(alpha = 0.8f)", "")
        assertFalse("COVER_CARD_ALPHA inside the card", body.contains("COVER_CARD_ALPHA"))
        assertFalse("graphicsLayer inside the card", body.contains("graphicsLayer"))
        assertFalse("alpha inside the card body: $body", body.contains("alpha", ignoreCase = true))
    }

    @Test
    fun `the idle box is not a card and carries no card alpha`() {
        val idleStart = screen.indexOf("else if (page == PROCESSION_CENTER_PAGE) {")
        val idleEnd = screen.indexOf("VoxAphorism(text = \"the Engine awaits your input\")", idleStart)
        assertTrue(idleStart > 0 && idleEnd > idleStart)
        val idle = screen.substring(idleStart, idleEnd)
        assertFalse(idle.contains("COVER_CARD_ALPHA"))
        assertFalse(idle.contains("graphicsLayer"))
        assertFalse(idle.contains(".alpha("))
    }

    @Test
    fun `the dissolution reads its alphas from cantorModernLayerAlphas and is passed the card alpha`() {
        val call = indexOfCall("CantorDissolution")
        val args = screen.substring(call, screen.indexOf(") {", call))
        assertTrue(args, args.contains("coverAlpha = if (dissolutionCoversCard) COVER_CARD_ALPHA else 1f"))
        assertFalse(args, args.contains("onProgress"))
        assertTrue(args, args.replace(Regex("\\s+"), " ").contains("albumArtPainter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !dissolutionCoversCard ) null else albumArtPainter"))
        assertTrue(args, args.contains("progress = cantorProgress"))
        assertTrue("route latched at the open edge", screen.replace(Regex("\\s+"), " ").contains("val latchedCovers = remember(drawingNow) {"))
        assertTrue(screen.replace(Regex("\\s+"), " ").contains("val dissolutionCoversCard = latchedCovers && artPainterState is AsyncImagePainter.State.Success"))
        assertFalse(screen.contains("dissolutionProgress") || screen.contains("onProgress"))
        assertFalse(dissolution.contains("startAlpha"))
        assertTrue(dissolution.contains("val alphas = cantorModernLayerAlphas(coverAlpha, progress)"))
        assertFalse("no SideEffect copy of the progress", dissolution.contains("SideEffect") || dissolution.contains("onProgress"))
        assertTrue(dissolution.contains("val bottomAlpha = alphas.bottomArt"))
        assertTrue(dissolution.contains("val topAlpha = alphas.content"))
        assertTrue(dissolution.contains("val bottomTintAlpha = alphas.tint"))
        assertTrue(dissolution.contains("alpha = alphas.scrim"))
        assertFalse("the old ramp is gone", dissolution.contains("* progress"))
    }

    @Test
    fun `no group layer, offscreen or compositing strategy wraps a blurredAlphaLayer in the rack focus art or the dissolution`() {
        val rackBody = functionBody("RackFocusArt")
        val dissolutionStart = dissolution.indexOf("val alphas = cantorModernLayerAlphas")
        assertTrue(dissolutionStart > 0)
        for ((name, text) in listOf("RackFocusArt" to rackBody, "CantorDissolution" to dissolution.substring(dissolutionStart))) {
            assertFalse("$name: CompositingStrategy", text.contains("CompositingStrategy"))
            assertFalse("$name: Offscreen", text.contains("Offscreen"))
            assertFalse("$name: Modifier.blur", text.contains(".blur("))
            assertFalse("$name: alpha modifier", text.contains(".alpha("))
            assertFalse("$name: drawWithLayer", text.contains("drawWithContent") || text.contains("rememberGraphicsLayer"))
            // Every graphicsLayer is alpha-only and sits on a leaf: nothing after it in the same
            // chain is a blurredAlphaLayer, and it never encloses content().
            Regex("""graphicsLayer\s*\{([^}]*)\}""").findAll(text).forEach { m ->
                val body = m.groupValues[1].trim()
                assertTrue("$name: graphicsLayer block is not alpha-only: $body", body.startsWith("alpha ="))
                val after = text.substring(m.range.last + 1, minOf(text.length, m.range.last + 120))
                assertFalse("$name: blurredAlphaLayer follows a graphicsLayer: $after", after.substringBefore(")\n").contains("blurredAlphaLayer"))
            }
            // A blurredAlphaLayer is applied directly on the art or content box, never after a graphicsLayer.
            Regex("""graphicsLayer[^\n]*\n[^\n]*blurredAlphaLayer""").let { assertFalse("$name: stacked layers", it.containsMatchIn(text)) }
        }
        assertTrue(rackBody.contains("blurredAlphaLayer("))
        assertTrue(dissolution.contains("blurredAlphaLayer("))
    }

    @Test
    fun `no alpha but the card alpha is applied to the card's caller layers`() {
        val rack = indexOfCall("RackFocusArt")
        val centre = indexOfCall("TrackArtworkCard", rack)
        val vignette = indexOfCall("AlbumArtVignette", centre)
        val peek = indexOfCall("TrackArtworkCard", centre + 1)
        val peekVignette = indexOfCall("AlbumArtVignette", peek)
        val rackLayers = Regex("""graphicsLayer\s*\{[^}]*?alpha = """).findAll(screen.substring(rack, centre)).count()
        assertEquals("the rack-focus caller layer takes no alpha", 0, rackLayers)
        for (slice in listOf(screen.substring(centre, vignette), screen.substring(peek, peekVignette))) {
            val values = Regex("""graphicsLayer\s*\{[^}]*?alpha = ([^\s;}]+)""").findAll(slice).map { it.groupValues[1] }.toList()
            assertEquals(slice, 1, values.size)
            assertTrue(values.toString(), values.single() == "COVER_CARD_ALPHA" || values.single() == "cardShare()")
        }
    }

    // ── The bottom-anchored, measured layout ─────────────────────────────────────

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    @Test
    fun `the weighted spacer sits under the art gap on the centre page and the edge page, and no cover is a bounded weight box`() {
        val rack = indexOfCall("RackFocusArt")
        val format = screen.indexOf("val formatKey = remember")
        val peekTitle = screen.indexOf("TrackTitleArtistPanel(display = display, titleScrollEnabled = false)")
        val weighted = Regex("""Spacer\(modifier = Modifier\.weight\(1f\)\)""").findAll(screen).toList()
        // The page spacers: one on each page, in the page region (the outer Column's own weight is a modifier, not a Spacer).
        val pageSpacers = weighted.filter { it.range.first > rack }
        assertEquals("one weighted spacer on the centre page, one on the edge page", 2, pageSpacers.size)
        val centreArtGap = Regex("""Spacer\(modifier = Modifier\.height\(resolved\.artGap\)\)""").findAll(screen).toList()[1]
        assertTrue(
            "centre: the art gap, then directly the weighted spacer",
            screen.substring(centreArtGap.range.last + 1, pageSpacers[0].range.first).isBlank(),
        )
        assertTrue("centre weighted spacer is before the readout stack", pageSpacers[0].range.first in rack until format)
        assertTrue("edge weighted spacer is before the edge title", pageSpacers[1].range.first < peekTitle)
        // The cover is never placed in a bounded weight Box with an aspect ratio: no `weight(1f)` chain carries aspectRatio.
        for (m in Regex("""weight\(1f\)[^\n]*""").findAll(screen)) {
            assertFalse("a weighted box carries an aspect ratio: ${m.value}", m.value.contains("aspectRatio"))
        }
    }

    @Test
    fun `the artist line's room is always reserved, an empty artist draws a transparent same-style line`() {
        val panel = functionBody("TrackTitleArtistPanel")
        assertTrue("one title-artist gap spacer outside the artist branch", panel.contains("Spacer(modifier = Modifier.height(TITLE_ARTIST_GAP_DP.dp))"))
        assertEquals("the gap spacer is declared once", 1, Regex(Regex.escape("Spacer(modifier = Modifier.height(TITLE_ARTIST_GAP_DP.dp))")).findAll(panel).count())
        val gapAt = panel.indexOf("Spacer(modifier = Modifier.height(TITLE_ARTIST_GAP_DP.dp))")
        val artistAt = panel.indexOf("if (artist.isNotEmpty()) {")
        assertTrue("the gap precedes the artist branch (it is not inside it)", gapAt in 0 until artistAt)
        val elseBranch = panel.substring(panel.indexOf("} else {", artistAt))
        val sq = squash(elseBranch)
        assertTrue("the empty branch is a space line", sq.contains("text = \" \","))
        assertTrue("in the artist's own style", sq.contains("style = nowPlayingArtistStyle(MaterialTheme.typography, voxDims),"))
        assertTrue("transparent", sq.contains("color = Color.Transparent,"))
        assertTrue("and out of the accessibility tree", sq.contains("clearAndSetSemantics { }"))
        // The budget's measured line and the drawn line read the one style function.
        assertEquals("the artist style has one definition", 1, Regex("""internal fun nowPlayingArtistStyle\(""").findAll(screen).count())
        assertTrue(screen.contains("artistDp = lineDp(nowPlayingArtistStyle(typography, voxDims))"))
        assertTrue(screen.contains("titleDp = lineDp(nowPlayingTitleStyle(typography, voxDims))"))
    }

    @Test
    fun `the edge page reserves the readout's height with a transparent spacer under its title`() {
        val peekTitle = screen.indexOf("TrackTitleArtistPanel(display = display, titleScrollEnabled = false)")
        val after = screen.substring(peekTitle)
        val next = squash(after.substring(0, after.indexOf("\n", after.indexOf("Spacer(modifier = Modifier.height(measuredText.readoutDp.dp))") + 1)))
        assertTrue(next, next.contains("Spacer(modifier = Modifier.height(measuredText.readoutDp.dp))"))
        val between = after.substringAfter("titleScrollEnabled = false)").substringBefore("Spacer(modifier = Modifier.height(measuredText.readoutDp.dp))")
        assertTrue("nothing drawn between the title and the spacer: [$between]", between.isBlank())
        assertEquals("the one reservation", 1, Regex(Regex.escape("measuredText.readoutDp.dp")).findAll(screen).count())
        // The centre page's readout floor is the budget's constant, so the edge reservation equals the centre's minimum.
        assertTrue(screen.contains("heightIn(min = READOUT_MIN_DP.dp)"))
    }

    @Test
    fun `one carrier sizes every cover site - resolved artworkFraction, eight sites, no other fraction`() {
        assertEquals("eight cover sites read the one carrier", 8, Regex(Regex.escape(".fillMaxWidth(resolved.artworkFraction)")).findAll(screen).count())
        // Every mention of the token is `resolved.artworkFraction` (comments are stripped).
        for (m in Regex("""\bartworkFraction\b""").findAll(screen)) {
            assertTrue("a bare artworkFraction at ${m.range.first}: ${screen.substring(maxOf(0, m.range.first - 20), m.range.first + 20)}",
                screen.substring(maxOf(0, m.range.first - 9), m.range.first) == "resolved.")
        }
        // No cover is sized by another fraction: every aspectRatio(1f) line's width call is the carrier or a non-cover (fixed dp) one.
        for (line in screen.lines().filter { it.contains(".aspectRatio(1f)") && it.contains("fillMaxWidth(") }) {
            assertTrue("a width fraction that is not the carrier: $line", line.contains("fillMaxWidth(resolved.artworkFraction)"))
        }
        assertEquals("the cover's dp size is the carrier times the content width, once", 1, Regex(Regex.escape("val honestArtDp = resolved.artworkFraction * contentWidthDp")).findAll(screen).count())
        // The budget is called once, in the composition, with the measured text.
        assertEquals(1, Regex("""\bresolveNowPlayingBudget\(""").findAll(screen).count())
        assertTrue(squash(screen).contains("dims = voxDims, text = measuredText, headerHeightDp = if (embedded) 0f else INLINE_HEADER_DP,"))
    }

    @Test
    fun `no layout-phase state feeds the cover - the text is measured in composition by the one text measurer`() {
        assertFalse("no onSizeChanged anywhere in the screen", screen.contains("onSizeChanged"))
        assertEquals("one text measurer", 1, Regex("""\brememberTextMeasurer\(""").findAll(screen).count())
        val measurerAt = screen.indexOf("val textMeasurer = rememberTextMeasurer()")
        val budgetAt = screen.indexOf("val resolved = resolveNowPlayingBudget(")
        assertTrue(measurerAt in 1 until budgetAt)
        val region = screen.substring(measurerAt, budgetAt)
        for (banned in listOf("onGloballyPositioned", "onPlaced", "onSizeChanged", "mutableStateOf", "mutableIntStateOf", "mutableFloatStateOf", "LaunchedEffect", "SideEffect")) {
            assertFalse("the measurement region contains $banned", region.contains(banned))
        }
        // The measured text is remembered on its inputs only (no track data).
        val key = squash(region.substringAfter("val measuredText = remember(").substringBefore(") {"))
        assertEquals("textMeasurer, density, typography, voxDims.trackTitleDeltaSp, voxDims.artistNameDeltaSp, contentWidthDp,", key.trim())
        // The sample is a constant, never the track's text.
        assertTrue(screen.contains("text = \"Ag\","))
        // The solve is still the plain canvas height; no layout-written State is read into the budget call.
        val call = screen.substring(budgetAt, screen.indexOf(")", screen.indexOf("embedded = embedded,", budgetAt)))
        assertFalse(call.contains("seekbarRestTopPx") || call.contains("chevronContainerHeightPx"))
    }

    @Test
    fun `the outer column has no side padding, its top is the header inset and the header row takes 8dp sides`() {
        val sq = squash(screen)
        assertTrue(
            "the column pads only top and bottom, from the budget's constants",
            sq.contains("modifier = Modifier.fillMaxSize().padding( top = if (resolved.tabletLandscape) LANDSCAPE_TOP_BREATH_DP.dp else HEADER_TOP_INSET_DP.dp, bottom = OUTER_BOTTOM_PAD_DP.dp, ),"),
        )
        assertFalse("no side padding left on the column", sq.contains("fillMaxSize().padding( start = voxDims.horizontalPadding"))
        assertTrue("the header row takes the 8dp inset the column takes on top", sq.contains("Box(modifier = Modifier.fillMaxWidth().padding(horizontal = HEADER_TOP_INSET_DP.dp)) {"))
        // The children that sat at the content margin take it themselves, first in their chain; the container is never padded.
        assertTrue(sq.contains("val contentMargin = Modifier.padding(horizontal = voxDims.horizontalPadding)"))
        assertTrue("lux underline", sq.contains("modifier = contentMargin .fillMaxWidth(0.3f) .height(1.dp)"))
        assertTrue("pager container, unpadded", sq.contains("Modifier.fillMaxWidth().weight(1f).onPlaced {"))
        assertTrue("seek bar", sq.contains("modifier = contentMargin.then(descendInLuminous).onGloballyPositioned {"))
        assertTrue("transport wrapper", sq.contains("Box( modifier = contentMargin .fillMaxWidth() .then(transportDescend)"))
        assertTrue("the pager takes the margin itself", sq.contains("modifier = Modifier .fillMaxSize() .then(contentMargin) .luminousFadeOut(luminousFading)"))
        assertTrue("the stage host takes the margin itself", sq.contains("Box(modifier = Modifier.fillMaxSize().then(contentMargin).then(stageGestures))"))
        // The tablet-landscape floating pair and the header row sit the inset from their sides, the picker and the chevron alike.
        assertEquals("the header row, and the tablet-landscape chevron and picker", 3, Regex(Regex.escape(".padding(horizontal = HEADER_TOP_INSET_DP.dp)")).findAll(screen).count())
        // The one name: the screen no longer declares or imports the old bottom pad.
        assertFalse(screen.contains("NOW_PLAYING_BOTTOM_PAD"))
    }

    @Test
    fun `NOW_PLAYING_BOTTOM_PAD and OUTER_VPAD_DP are gone from the production source`() {
        val root = findDir("app/src/main/java")
        val hits = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("NOW_PLAYING_BOTTOM_PAD") || it.contains("OUTER_VPAD_DP") } }
            .map { it.name }.toList()
        assertEquals("no production file names the retired constants: $hits", emptyList<String>(), hits)
        val chrome = strip("app/src/main/java/com/voxmachinaaudio/player/ui/components/LuminousChrome.kt")
        assertTrue("the transport drop reads the budget's bottom constant", chrome.contains("LANDSCAPE_TRANSPORT_DROP: Dp get() = OUTER_BOTTOM_PAD_DP.dp"))
    }

    private fun findDir(path: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile
        }
        error("$path not found")
    }

    @Test
    fun `the chevron is anchored under the seek bar on every layout and not drawn until all three are measured`() {
        val sq = squash(screen)
        assertEquals("one anchor construction", 1, Regex("""\bChevronBelowSeekbar\(""").findAll(screen).count())
        val anchor = sq.substringAfter("val belowSeekbar = remember(scrubberPx) {").substringBefore("LuminousChevron(")
        assertTrue(anchor, anchor.contains("topPx = { seekbarRestTopPx + descentNowPx() + scrubberPx - chevronHostRootTopPx },"))
        assertTrue(anchor, anchor.contains("limitPx = { transportRowRestTopPx + transportDescentNowPx() - chevronHostRootTopPx },"))
        assertTrue(anchor, anchor.contains("glyphSpanPx = { transportRowRestTopPx - seekbarRestTopPx - scrubberPx },"))
        assertFalse("no touch extension", anchor.contains("touchExtended"))
        assertTrue(anchor, anchor.contains("measured = { seekbarRestTopPx > 0 && transportRowRestTopPx > 0 && chevronContainerHeightPx > 0 },"))
        assertFalse("no layout gate on the anchor", anchor.contains("landscapeShaped") || anchor.contains("if (") || anchor.contains("null"))
        assertTrue("the host is handed the anchor alone", sq.contains(".floatBelowContentInHost(belowSeekbar)"))
        // The host does not place it before the anchor is measured, and the anchor has no default for `measured`.
        val chrome = strip("app/src/main/java/com/voxmachinaaudio/player/ui/components/LuminousChrome.kt")
        assertTrue(squash(chrome).contains("if (below.measured()) {"))
        assertTrue(
            squash(chrome).contains(
                "internal class ChevronBelowSeekbar( val topPx: () -> Int, val limitPx: () -> Int, val glyphSpanPx: () -> Int, " +
                    "val measured: () -> Boolean, )",
            ),
        )
    }

    @Test
    fun `the scope label yields to the chevron - its colour alpha takes the one minus chevronAlpha factor, with no layer`() {
        val sq = squash(screen)
        assertTrue(sq.contains("scopeLabelAlphaFactor = { if (!embedded && isCollapsed) 1f - chevronAlpha() else 1f })"))
        assertTrue(sq.contains("scopeLabelAlphaFactor: () -> Float = { 1f }) {"))
        val slider = functionBody("ElegantSlider")
        assertFalse("the slider takes no layer for the label", squash(slider).contains("scopeLabelAlphaFactor().coerceIn(0f, 1f) },"))
        val label = squash(functionBody("QueueScopeLabel"))
        assertTrue(label, label.contains("color = DimWhite.copy(alpha = animatedAlpha * alphaFactor().coerceIn(0f, 1f)),"))
        assertFalse("no graphicsLayer on the label", label.contains("graphicsLayer"))
        assertEquals("the factor is read once, in the label", 1, Regex("""alphaFactor\(\)""").findAll(label).count())
    }

    // ── Names that no longer exist: each is pinned absent. ─────────────────────────────────────────────────

    @Test
    fun `the retired chevron clearance and touch-height names are gone from production`() {
        val chrome = strip("app/src/main/java/com/voxmachinaaudio/player/ui/components/LuminousChrome.kt")
        assertFalse("CHEVRON_SEEKBAR_CLEARANCE", screen.contains("CHEVRON_SEEKBAR_CLEARANCE") || chrome.contains("CHEVRON_SEEKBAR_CLEARANCE"))
        assertFalse("ChevronTouchHeight", screen.contains("ChevronTouchHeight") || chrome.contains("ChevronTouchHeight"))
    }

    @Test
    fun `the retired page-content anchor and container and pager margins are gone from the screen`() {
        assertFalse("pageContentBottomPx", screen.contains("pageContentBottomPx"))
        assertFalse("containerMargin", screen.contains("containerMargin"))
        assertFalse("pagerMargin", screen.contains("pagerMargin"))
    }

    @Test
    fun `the retired header side inset is gone from the screen`() {
        assertFalse("HEADER_SIDE_INSET", screen.contains("HEADER_SIDE_INSET"))
    }

    @Test
    fun `the anchor's measured figure has no default and the host has no null-anchor branch`() {
        val chrome = squash(strip("app/src/main/java/com/voxmachinaaudio/player/ui/components/LuminousChrome.kt"))
        assertFalse("a default for measured", chrome.contains("val measured: () -> Boolean ="))
        assertFalse("a nullable anchor", chrome.contains("below: ChevronBelowSeekbar?") || chrome.contains("below?."))
        assertFalse("a null-anchor test", chrome.contains("below == null") || chrome.contains("below != null"))
        assertFalse("the old four-lambda host signature", chrome.contains("containerTopPx: () -> Int, containerHeightPx: () -> Int, contentBottomPx"))
        assertFalse("a descent parameter", chrome.contains("descentPx: () -> Int"))
    }

    @Test
    fun `the sleep timer row is counted by the budget from the same state that shows it`() {
        val sq = squash(screen)
        assertTrue(sq.contains("sleepTimerActive = sleepTimerState is SleepTimerState.Active,"))
        assertTrue("the embedded pane passes no header row", sq.contains("headerHeightDp = if (embedded) 0f else INLINE_HEADER_DP,"))
        assertEquals("one budget call", 1, Regex("""\bresolveNowPlayingBudget\(""").findAll(screen).count())
    }
}
