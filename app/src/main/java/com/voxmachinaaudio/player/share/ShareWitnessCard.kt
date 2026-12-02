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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.assay.AssayRowSection
import com.voxmachinaaudio.player.audio.assay.assayRows
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.ui.components.PipelineCard
import com.voxmachinaaudio.player.ui.screens.CHARTA_BARCODE_LABEL
import com.voxmachinaaudio.player.ui.screens.ChartaTagGroup
import com.voxmachinaaudio.player.ui.screens.ChartaTagRow
import com.voxmachinaaudio.player.ui.screens.TrackDiagnosticsPanel
import com.voxmachinaaudio.player.ui.screens.chartaTagRows
import com.voxmachinaaudio.player.ui.screens.prunedChartaProvenance
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.shareLifted

/**
 * The share card's fixed canvas: 540 dp at density 2 is the 1080 px export;
 * font scale [SHARE_CARD_FONT_SCALE]; screen class Regular. These are render parameters, not the device's: the
 * image is layout-stable across devices for the same snapshot.
 *
 * [SHARE_CARD_FONT_SCALE] is the image's own typographic scale (every sp on the card grows together, the Pipeline
 * Card's included; the canvas stays 540 dp wide and the image grows taller). It is not an OS accessibility lever:
 * the app's UI font scale stays pinned at 1.0.
 */
internal const val SHARE_CARD_WIDTH_PX: Int = 1080
internal const val SHARE_CARD_DENSITY: Float = 2f
internal const val SHARE_CARD_FONT_SCALE: Float = 1.15f
private const val SHARE_CARD_WIDTH_DP = 540

/**
 * The image's ground: the card itself paints none (it is captured on a transparent ground); the backdrop
 * ([ShareWitnessRenderer.paintBackdrop]) starts on it, and [ShareWitnessRenderer.finishPng] ends every export on it.
 */
internal val Ground = Color(0xFF06070A)
/** The theme's dim white, raised by the share step ([shareLifted]). */
private val DimWhite = com.voxmachinaaudio.player.ui.theme.DimWhite.shareLifted()
/** The theme's soft white, raised by the share step ([shareLifted]). */
private val SoftWhite = com.voxmachinaaudio.player.ui.theme.SoftWhite.shareLifted()
internal val Gray2 = Color(0x61F5F5F5).shareLifted()
private val Ivory = Color(0xFFECE6D6)
private val BarcodeInk = Color(0xFF0B0B0D)

/** The 16:9 floor of the image (at least 9:16 portrait): 16/9 x the width. */
private val CARD_MIN_HEIGHT = (SHARE_CARD_WIDTH_DP * 16 / 9).dp

/** The section header's sizes on this 540 dp canvas (the mock's: 12 sp numeral and title, 15 sp marks). */
private val ShareSectionSizes = SectionHeaderSizes(
    numeral = 12.sp,
    numeralSpacing = 2.4.sp,
    plus = 15.sp,
    title = 12.sp,
    gap = 12.dp,
    underlineGapPx = 6f,
    underlineStrokePx = 2f,
)

/** The theme and dimensions of the share canvas, fixed: MaterialTheme, and `VoxDimensions.Default` (Regular). */
@Composable
internal fun ShareWitnessHost(request: ShareRenderRequest) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.Default) {
            ShareWitnessCard(request)
        }
    }
}

/**
 * The card: as tall as its content (never clipped), at least 9:16, on no ground of its own: it is captured
 * on a transparent ground and the Great Wheel backdrop is laid under it after the capture
 * ([ShareWitnessRenderer.finishPng]); the translucent panels keep their own fills.
 *
 * **Fixed-canvas sentinels.** Every dp and sp literal in this file is a sentinel of the 540 dp canvas
 * (the mock's authoring measures, at density 2 and screen class Regular; the card renders at
 * [SHARE_CARD_FONT_SCALE]), exempt from
 * `LocalVoxDimensions`: the image must be the same on every device (I4), so its geometry may not bucket
 * by the device's screen class. `LocalVoxDimensions` is provided at `VoxDimensions.Default` ([ShareWitnessHost]) so
 * the on-screen cards the image embeds read one fixed value. Sections, in order,
 * numbered; only IV is derived (present with its blocks), since I to III are always present: Share is greyed
 * without a device or a session. I Listening Now; II Output DAC (the name and VID/PID) or Output Path (Heretical:
 * the device name Android reports and the route, no VID/PID); III The Pipeline (the screen's Pipeline Card in
 * share mode, every stage); IV Source Details (the Assay's figures, omitted when absent). The Charta's declared tags
 * (empty tags dropped) and the barcode sit in I, under a hairline, and are
 * omitted, the hairline with them, when there are none.
 */
@Composable
internal fun ShareWitnessCard(request: ShareRenderRequest) {
    val snap = request.snapshot
    val detailBlocks = remember(request) {
        request.assay?.takeIf { it.sealed }?.let(::sourceDetailBlocks).orEmpty()
    }
    val tagRows = remember(request) {
        chartaTagRows(prunedChartaProvenance(snap.provenance, snap.song?.id ?: 0L))
    }
    val detailsNumeral = if (detailBlocks.isNotEmpty()) "IV" else null
    val heretical = (snap.diag as? HereticalDiagnostics)?.snapshot

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = CARD_MIN_HEIGHT),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = CARD_MIN_HEIGHT)
                .padding(start = 42.dp, end = 42.dp, top = 34.dp, bottom = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Masthead()

            ShareSection(numeral = "I", title = "LISTENING NOW") { ListeningNow(snap, tagRows) }

            if (heretical != null) {
                ShareSection(numeral = "II", title = "OUTPUT PATH") {
                    OutputBlock(
                        name = heretical.deviceProductName.ifBlank { "System default" },
                    ) { RouteLine(heretical.outputRoute) }
                }
            } else {
                snap.device?.let { device ->
                    ShareSection(numeral = "II", title = "OUTPUT DAC") {
                        OutputBlock(name = device.deviceName) {
                            IdLine(vid = device.vendorId, pid = device.productId)
                        }
                    }
                }
            }

            ShareSection(numeral = "III", title = "THE PIPELINE") {
                PipelineCard(
                    diag = snap.diag,
                    source = snap.source,
                    render = snap.render,
                    device = snap.device,
                    resamplerConfig = snap.resamplerConfig,
                    convolverRowUiState = snap.convolverRowUiState,
                    pipelineCardRowsState = snap.pipelineCardRowsState,
                    eq = snap.eq,
                    integrity = snap.integrity,
                    song = snap.song,
                    networkTranscodingVerdict = snap.networkTranscodingVerdict,
                    clipCounts = snap.clipCounts,
                    // A finite bound, far under the constraint ceiling and over any chain, so the card's own
                    // vertical scroll measures and wraps to its content.
                    modifier = Modifier.heightIn(max = 20_000.dp),
                    shareMode = true,
                )
            }

            if (detailsNumeral != null) {
                ShareSection(numeral = detailsNumeral, title = "SOURCE DETAILS") { SourceDetails(detailBlocks) }
            }

            Spacer(Modifier.weight(1f))
            Footer(snap, request.struckAtMillis)
        }

        // The frame and the four corner marks, over the whole card, in one layer of their own: each mark's box
        // (and 3 dp either side) is cleared from that layer before its glyph is drawn, so the frame's hairline
        // breaks at every mark and no patch of any colour stands there; the backdrop shows through the gap. The
        // layer bounds the clear to the frame and the marks, never the card beneath.
        Box(
            Modifier
                .matchParentSize()
                .drawWithContent {
                    drawContext.canvas.saveLayer(size.toRect(), Paint())
                    drawContent()
                    drawContext.canvas.restore()
                },
        ) {
            Box(
                Modifier
                    .matchParentSize()
                    .padding(22.dp)
                    .border(1.dp, Auramite.copy(alpha = 0.22f)),
            )
            // The mock's corners: 15 dp in from the sides, 10 dp from the top and bottom.
            FiligreeCorners(
                margin = 0.dp,
                modifier = Modifier.matchParentSize().padding(horizontal = 15.dp, vertical = 10.dp),
                glyphSize = 20.sp,
                markModifier = Modifier
                    .drawBehind { drawRect(Color.Black, blendMode = BlendMode.Clear) }
                    .padding(horizontal = 3.dp),
                weightLifted = true,
            )
        }
    }
}

/**
 * A text weight raised one step ([shareLifted]): [declared], or the weight the text inherits from the theme when it
 * declares none.
 */
@Composable
internal fun shareWeight(declared: FontWeight? = null): FontWeight =
    (declared ?: LocalTextStyle.current.fontWeight ?: FontWeight.Normal).shareLifted()


@Composable
private fun ShareSection(numeral: String, title: String, body: @Composable () -> Unit) {
    Spacer(Modifier.height(9.dp))
    SanctumShareSectionHeader(title = title, numeral = numeral, sizes = ShareSectionSizes, weightLifted = true)
    Spacer(Modifier.height(6.dp))
    body()
}

@Composable
private fun Masthead() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("+", color = Gray2, fontFamily = OutfitFontFamily, fontWeight = shareWeight(), fontSize = 22.sp)
        Text(
            text = "VOX MACHINA",
            color = SoftWhite,
            fontFamily = OutfitFontFamily,
            fontWeight = shareWeight(FontWeight.Medium),
            fontSize = 21.sp,
            letterSpacing = 6.72.sp,
        )
        Text("+", color = Gray2, fontFamily = OutfitFontFamily, fontWeight = shareWeight(), fontSize = 22.sp)
    }
    Spacer(Modifier.height(5.dp))
    Text(
        text = SHARE_CATECHISM.uppercase(),
        color = Auramite,
        fontFamily = OutfitFontFamily,
        fontWeight = shareWeight(),
        fontSize = 8.5.sp,
        letterSpacing = 2.2.sp,
        textAlign = TextAlign.Center,
    )
}

/** The catechism line under the masthead (a fixed string). */
internal const val SHARE_CATECHISM = "Numbers can be claimed; truth must be witnessed"

/** The oath line at the foot (a fixed string). */
internal const val SHARE_OATH = "Neither adornment nor boast: the chain as the Engine witnessed it."

@Composable
private fun ListeningNow(snap: ShareWitnessSnapshot, tagRows: List<ChartaTagRow>) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val coverShape = RoundedCornerShape(3.dp)
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(coverShape)
                .border(1.dp, Auramite.copy(alpha = 0.35f), coverShape),
        ) {
            snap.cover?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            if (snap.title.isNotBlank()) {
                Text(
                    text = snap.title,
                    color = SoftWhite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 21.sp,
                    lineHeight = 23.5.sp,
                )
            }
            if (snap.artist.isNotBlank()) {
                Text(
                    text = snap.artist,
                    color = SoftWhite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = shareWeight(FontWeight.Medium),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (snap.album.isNotBlank()) {
                Text(
                    text = snap.album,
                    color = DimWhite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = shareWeight(),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
    // The player's own format line and fidelity badge, settled and static.
    TrackDiagnosticsPanel(
        source = snap.source,
        render = snap.render,
        pipelineDiag = snap.diag,
        shareMode = true,
    )
    if (tagRows.isNotEmpty()) Provenance(snap, tagRows)
}

@Composable
private fun OutputBlock(name: String, line: @Composable () -> Unit) {
    val edge = Auramite.copy(alpha = 0.22f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Brush.horizontalGradient(0f to Color.Transparent, 0.2f to Color(0x8C000000), 0.8f to Color(0x8C000000), 1f to Color.Transparent))
            .drawEdges(edge)
            .padding(top = 5.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = name,
            color = SoftWhite,
            fontFamily = OutfitFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 19.sp,
            letterSpacing = 1.14.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(3.dp))
        line()
    }
}

/** The block's top and bottom hairlines. */
private fun Modifier.drawEdges(color: Color): Modifier = drawBehind {
    drawLine(color, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 2f)
    drawLine(color, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2f)
}

@Composable
private fun IdLine(vid: Int, pid: Int) {
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = Auramite, fontFamily = OutfitFontFamily, fontSize = 9.sp, letterSpacing = 1.8.sp)) { append("VID") }
            append(" 0x%04X".format(vid))
            withStyle(SpanStyle(color = Gray2)) { append("  ·  ") }
            withStyle(SpanStyle(color = Auramite, fontFamily = OutfitFontFamily, fontSize = 9.sp, letterSpacing = 1.8.sp)) { append("PID") }
            append(" 0x%04X".format(pid))
        },
        color = SoftWhite,
        fontFamily = FontFamily.Monospace,
        fontWeight = shareWeight(),
        fontSize = 11.sp,
        letterSpacing = 0.66.sp,
    )
}

/** "Route USB · Through Android": the route as Android reports it, and no VID/PID (the Heretical path reads no descriptors). */
@Composable
private fun RouteLine(route: HereticalRoute) {
    val routeName = when (route) {
        is HereticalRoute.Speaker -> "SPEAKER"
        is HereticalRoute.Wired -> "WIRED"
        is HereticalRoute.UsbShared -> "USB"
        is HereticalRoute.Bluetooth -> "BLUETOOTH"
    }
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = Auramite, fontFamily = OutfitFontFamily, fontSize = 9.sp, letterSpacing = 1.8.sp)) { append("ROUTE") }
            append(" $routeName")
            withStyle(SpanStyle(color = Gray2)) { append("  ·  ") }
            withStyle(SpanStyle(color = Auramite, fontFamily = OutfitFontFamily, fontSize = 9.sp, letterSpacing = 1.8.sp)) { append("THROUGH") }
            append(" ANDROID")
        },
        color = SoftWhite,
        fontFamily = FontFamily.Monospace,
        fontWeight = shareWeight(),
        fontSize = 11.sp,
        letterSpacing = 0.66.sp,
    )
}


/** One titled block of the Source Details: (label, value) rows. */
internal data class SourceDetailBlock(val title: String, val rows: List<Pair<String, String>>)

/**
 * The Assay's Resolution & Bandwidth and Dynamics & Levels rows, from the SAME pure list the Charta's reveal
 * reads ([assayRows]: the same text in the same order); a row whose figure the measurement could not produce
 * is dropped, a block with no row is dropped. A DSD source is withheld as on the screen (the time-domain
 * formatters are caller-guarded: they would print a class default as a measurement): one Format block
 * carrying its label. Empty when nothing is left, so the card then has no section IV.
 */
internal fun sourceDetailBlocks(result: AssayResult): List<SourceDetailBlock> {
    if (!result.sealed) return emptyList()
    if (result.isDsd) {
        return listOf(SourceDetailBlock("Format", listOf("DSD" to (result.dsdFormatLabel ?: "DSD"))))
    }
    val rows = assayRows(result, sampleRateHz = null)
    return listOf(AssayRowSection.RESOLUTION, AssayRowSection.DYNAMICS).map { section ->
        SourceDetailBlock(
            section.title,
            rows.filter { it.section == section }.mapNotNull { row -> row.value?.let { row.label to it } },
        )
    }.filter { it.rows.isNotEmpty() }
}

@Composable
private fun SourceDetails(blocks: List<SourceDetailBlock>) {
    // The blocks take equal height (the mock's grid): the row is as tall as its tallest block, each fills it.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // A lone block keeps its half of the mock's two-column grid, centred.
        if (blocks.size == 1) Spacer(Modifier.weight(0.5f))
        blocks.forEach { block ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(Color(0xB8000000), RoundedCornerShape(6.dp))
                    .border(1.dp, Auramite.copy(alpha = 0.22f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = block.title.uppercase(),
                    color = Auramite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = shareWeight(),
                    fontSize = 9.sp,
                    letterSpacing = 1.62.sp,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
                block.rows.forEach { (label, value) ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label, color = DimWhite, fontFamily = OutfitFontFamily, fontWeight = shareWeight(), fontSize = 10.5.sp, lineHeight = 15.sp, modifier = Modifier.padding(end = 6.dp))
                        Text(
                            value,
                            color = SoftWhite,
                            fontFamily = OutfitFontFamily,
                            fontWeight = shareWeight(FontWeight.Medium),
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
        }
        if (blocks.size == 1) Spacer(Modifier.weight(0.5f))
    }
}


/**
 * What the file declares, closing section I: a hairline, the Charta's tags in their three groups
 * (empty tags dropped), and the barcode as a scannable chip, centred beneath the columns. The barcode is drawn
 * as the chip when its bars exist; otherwise it stays a plain row of its group.
 */
@Composable
private fun Provenance(snap: ShareWitnessSnapshot, rows: List<ChartaTagRow>) {
    val chipDigits = snap.barcodeDigits?.takeIf { snap.barcodeBitmap != null && rows.any { it.label == CHARTA_BARCODE_LABEL } }
    val columnRows = if (chipDigits != null) rows.filter { it.label != CHARTA_BARCODE_LABEL } else rows
    // The hairline, the DAC band's own (Auramite at 0.22, 1 dp), between the listening block and what follows.
    Spacer(Modifier.height(9.dp))
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(Auramite.copy(alpha = 0.22f)),
    )
    Spacer(Modifier.height(6.dp))
    if (columnRows.isNotEmpty()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            ChartaTagGroup.entries.forEach { group ->
                val groupRows = columnRows.filter { it.group == group }
                if (groupRows.isEmpty()) return@forEach
                // The mock's columns: 1.15 / 1 / 1 (Release, Recording, Credits).
                Column(modifier = Modifier.weight(if (group == ChartaTagGroup.RELEASE) 1.15f else 1f)) {
                    Text(
                        text = group.title.uppercase(),
                        color = Auramite,
                        fontFamily = OutfitFontFamily,
                        fontWeight = shareWeight(),
                        fontSize = 9.sp,
                        letterSpacing = 1.62.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            // A hairline under the label, Auramite at 0.22 (the mock's border-bottom), 2 dp below the text.
                            .drawBehind {
                                val y = size.height + 2.dp.toPx()
                                drawLine(Auramite.copy(alpha = 0.22f), Offset(0f, y), Offset(size.width, y), strokeWidth = 2f)
                            }
                            .padding(bottom = 5.dp),
                    )
                    groupRows.forEach { row ->
                        Text(
                            text = buildAnnotatedString {
                                withStyle(SpanStyle(color = DimWhite)) { append(row.label) }
                                append("  ")
                                append(row.value)
                            },
                            color = SoftWhite,
                            fontFamily = OutfitFontFamily,
                            fontWeight = shareWeight(),
                            fontSize = 10.sp,
                            lineHeight = 14.8.sp,
                        )
                    }
                }
            }
        }
    }
    if (chipDigits != null && snap.barcodeBitmap != null) {
        BarcodeChip(snap.barcodeBitmap.asImageBitmap(), chipDigits)
    }
}

/** The barcode as a scannable code with its digits, on an ivory chip. */
@Composable
private fun BarcodeChip(bars: ImageBitmap, digits: String) {
    // The bars are one pixel per module; two pixels per module (one dp) keeps every module edge hard.
    val barsWidth = (bars.width * BARCODE_PX_PER_MODULE / SHARE_CARD_DENSITY).dp
    Column(
        modifier = Modifier
            .padding(top = 5.dp)
            // As wide as the bars, or as its digits when they are wider: the digits never wrap or clip.
            .width(IntrinsicSize.Max)
            .background(Ivory, RoundedCornerShape(2.dp))
            .padding(start = 5.dp, end = 5.dp, top = 3.dp, bottom = 1.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            bitmap = bars,
            contentDescription = "Barcode $digits",
            contentScale = ContentScale.FillBounds,
            filterQuality = FilterQuality.None,
            modifier = Modifier
                .width(barsWidth)
                .height(26.dp),
        )
        Text(
            text = groupedBarcodeDigits(digits),
            color = BarcodeInk,
            fontFamily = OutfitFontFamily,
            fontWeight = shareWeight(),
            fontSize = 8.5.sp,
            letterSpacing = 1.02.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Pixels per barcode module on the 2x canvas (a whole multiple of the bars' one pixel per module). */
private const val BARCODE_PX_PER_MODULE = 2

/** EAN-13 digits read in their retail groups ("0 289477 748367"); any other length as given. */
internal fun groupedBarcodeDigits(digits: String): String =
    if (digits.length == 13) "${digits[0]} ${digits.substring(1, 7)} ${digits.substring(7)}" else digits


@Composable
private fun Footer(snap: ShareWitnessSnapshot, struckAtMillis: Long) {
    Column(
        modifier = Modifier.padding(top = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = SHARE_OATH,
            color = DimWhite,
            fontFamily = OutfitFontFamily,
            fontWeight = shareWeight(),
            fontStyle = FontStyle.Italic,
            fontSize = 10.5.sp,
            lineHeight = 15.2.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 400.dp),
        )
        // The QR and its label read as one unit; the stamp closes the card, on one line across the full 456 dp
        // content width (the widest stamp needs about 290 dp).
        Column(
            modifier = Modifier.padding(top = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            PlayQr()
            Text(
                text = "GOOGLE PLAY",
                color = Gray2,
                fontFamily = OutfitFontFamily,
                fontWeight = shareWeight(),
                fontSize = 7.sp,
                letterSpacing = 1.26.sp,
            )
        }
        Text(
            text = CardStamp.struckStamp(struckAtMillis).uppercase() + "\nvoxmachina.audio".uppercase(),
            color = Gray2,
            fontFamily = OutfitFontFamily,
            fontWeight = shareWeight(),
            fontSize = 9.sp,
            letterSpacing = 2.16.sp,
            lineHeight = 15.3.sp,
            textAlign = TextAlign.Center,
            // 10 dp plus the column's 2 dp spacing: 12 dp above the stamp.
            modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/**
 * The Play listing's QR, the public site's gold QR (`share_qr_play`, 720 px; three times the 240 px drawn at the
 * default [side] of 120 dp at this card's density 2; the drawn size follows [side]): gold modules on its own black field, so it takes no tile and no
 * frame, and the maker's emblem at its centre. It always leads to the main listing, whatever build struck the card.
 * The Sanctum card draws it at
 * 240 dp under its own density 3, the same 720 px.
 */
@Composable
internal fun PlayQr(side: Dp = 120.dp) {
    val qr = ImageBitmap.imageResource(R.drawable.share_qr_play)
    Canvas(modifier = Modifier.size(side)) {
        val sidePx = side.roundToPx()
        drawImage(
            image = qr,
            dstSize = IntSize(sidePx, sidePx),
            filterQuality = FilterQuality.High,
        )
    }
}
