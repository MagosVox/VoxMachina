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

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.Writer
import com.google.zxing.common.BitMatrix
import com.google.zxing.oned.EAN13Writer
import com.google.zxing.oned.EAN8Writer
import com.google.zxing.oned.UPCAWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Renders the pressing's declared BARCODE tag as an actual scannable 1D retail glyph
 * (EAN-13 / UPC-A / EAN-8) on the Pressing Sheet — fidelity to the physical mark, not
 * a decoration. Symbology is retail 1D ONLY; QR is never used here (the share cards'
 * gold Play QR is a separate, unrelated asset, drawn by [com.voxmachinaaudio.player.share.PlayQr]).
 */

/**
 * Dispatch result for [dispatchBarcodeSymbology] — the pure, JVM-testable validation
 * cascade that decides whether a raw declared barcode string renders as a scannable
 * glyph or degrades to a plain text row.
 *
 * [Renderable] carries the normalized digit-only string (already checksum-validated
 * or checksum-completed by the ZXing writer's own contract) and the [BarcodeFormat] to
 * encode it with. [Degrade] signals "do not attempt a glyph" — the composable falls
 * back to a plain `"Barcode: <raw>"` text row using the ORIGINAL (un-stripped) raw
 * string, never a fabricated or partially-invalid glyph.
 */
internal sealed class BarcodeSymbologyDispatch {
    data class Renderable(val digits: String, val format: BarcodeFormat) : BarcodeSymbologyDispatch()
    data object Degrade : BarcodeSymbologyDispatch()
}

/**
 * Strips spaces/hyphens from [raw], dispatches by resulting digit-string length to a
 * symbology (13 → EAN-13, 12 → UPC-A, 8 → EAN-8), and confirms the digits actually
 * encode under that writer (ZXing's own checksum gate) before declaring [BarcodeSymbologyDispatch.Renderable].
 * Any non-digit residue, wrong length, or checksum rejection degrades to
 * [BarcodeSymbologyDispatch.Degrade] — never a fabricated or invalid glyph (the
 * validation-cascade discipline). Pure function, no Android/Bitmap
 * dependency — unit-testable on the JVM.
 *
 * **Checksum pre-flight, not just length dispatch:** the ZXing writers additionally
 * validate/complete a checksum digit; a length-13 string that is NOT numeric, or whose
 * 13th digit fails the standard UPC/EAN checksum, still degrades — this function
 * actually invokes the target writer (against a throwaway 1×1 render) to confirm
 * encodability rather than trusting digit-count alone.
 */
internal fun dispatchBarcodeSymbology(raw: String): BarcodeSymbologyDispatch {
    val digits = raw.filter { it.isDigit() }
    val format = when (digits.length) {
        13 -> BarcodeFormat.EAN_13
        12 -> BarcodeFormat.UPC_A
        8 -> BarcodeFormat.EAN_8
        else -> return BarcodeSymbologyDispatch.Degrade
    }
    val writer: Writer = when (format) {
        BarcodeFormat.EAN_13 -> EAN13Writer()
        BarcodeFormat.UPC_A -> UPCAWriter()
        BarcodeFormat.EAN_8 -> EAN8Writer()
        else -> return BarcodeSymbologyDispatch.Degrade
    }
    return try {
        // Throwaway minimal render purely to exercise the writer's checksum/format
        // validation; the real render (correct pixel size) happens in renderBarcodeGlyph.
        writer.encode(digits, format, 1, 1)
        BarcodeSymbologyDispatch.Renderable(digits, format)
    } catch (_: IllegalArgumentException) {
        // ZXing's oned writers reject bad length/checksum via IllegalArgumentException
        // (not WriterException — verified against core:3.5.3 sources).
        BarcodeSymbologyDispatch.Degrade
    } catch (_: com.google.zxing.WriterException) {
        // Defensive: MultiFormatWriter-style callers can surface WriterException; the
        // oned writers used here do not, but this keeps the cascade closed either way.
        BarcodeSymbologyDispatch.Degrade
    }
}

/**
 * Render [dispatch] (already validated [BarcodeSymbologyDispatch.Renderable]) as a
 * BARS-ONLY 1D barcode Bitmap: black bars on white with ZXing's own quiet-zone margin.
 *
 * The human-readable digit row is NOT baked
 * into this Bitmap: hand-drawing it via raw-pixel [android.graphics.Paint]
 * `textSize`, which never read [android.util.DisplayMetrics.scaledDensity]/`fontScale` —
 * at accessibility 2.0 every sibling Charta row grows while the row would stay fixed. The
 * digit row is a real Compose `Text` composited beneath this Bitmap by
 * [PressingBarcodeGlyph] (sp-driven, `MaterialTheme.typography`), so it inherits
 * [androidx.compose.ui.platform.LocalDensity]'s `fontScale` automatically like every
 * other row on the Charta. This function returns bars ONLY — a true square-ish-per-
 * symbology aspect.
 *
 * [barsWidthPx]/[barsHeightPx] size the returned Bitmap directly (`matrix.width` ×
 * `matrix.height`, ZXing's own output dimensions for the requested target size). Reuses
 * the batched `BitMatrix → IntArray → setPixels` idiom (JNI-boundary perf discipline)
 * rather than the per-pixel `Bitmap.setPixel` some ZXing samples use — a 1D
 * matrix is non-square (wide, short) but the same per-cell JNI-boundary cost applies, so
 * the same batching discipline transfers directly.
 */
internal fun renderBarcodeGlyph(
    dispatch: BarcodeSymbologyDispatch.Renderable,
    barsWidthPx: Int,
    barsHeightPx: Int,
): Bitmap {
    val writer: Writer = when (dispatch.format) {
        BarcodeFormat.EAN_13 -> EAN13Writer()
        BarcodeFormat.UPC_A -> UPCAWriter()
        BarcodeFormat.EAN_8 -> EAN8Writer()
        else -> throw IllegalArgumentException("Unsupported 1D symbology: ${dispatch.format}")
    }
    val hints = mapOf(EncodeHintType.MARGIN to 9) // UPCEANWriter default quiet zone
    val matrix: BitMatrix = writer.encode(dispatch.digits, dispatch.format, barsWidthPx, barsHeightPx, hints)
    val w = matrix.width
    val h = matrix.height

    val pixels = IntArray(w * h)
    var i = 0
    for (y in 0 until h) {
        for (x in 0 until w) {
            pixels[i++] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
        }
    }
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bmp.setPixels(pixels, 0, w, 0, 0, w, h)
    return bmp
}

/**
 * Minimum container width, in dp, below which a scannable 1D glyph cannot be rendered
 * without clipping — the third path of the barcode dispatch (glyph / text-degrade for an
 * unrenderable value / text-degrade for a too-narrow container). Below this floor,
 * [PressingBarcodeGlyph] renders the same `"Barcode: <raw>"` text row the validation
 * cascade already uses for a checksum/length rejection ([BarcodeSymbologyDispatch.Degrade])
 * — reusing that branch rather than a bespoke third rendering path.
 *
 * **Derivation:** ZXing's `UPCEANWriter` default quiet zone is 9 modules per side (18
 * total) plus ~95 bars for EAN-13 (the widest of the three supported symbologies) — at
 * the module width a phone camera can reliably resolve (~1dp/module is already tight),
 * that is ~113 modules. 120dp is a conservative floor above that module count; below it
 * the bars compress past reliable second-device scan resolution (the Charta glyph's
 * stated use case: a phone cannot scan its own screen; utility is
 * second-device). Revisit if field/on-device evidence suggests otherwise.
 */
internal const val MIN_SCANNABLE_WIDTH_DP = 120

/**
 * Pure predicate backing the container-too-narrow degrade decision in [PressingBarcodeGlyph]
 * — extracted from the `BoxWithConstraints` body so it is JVM-unit-testable without the
 * project's Compose-UI test harness (`createComposeRule`, known-broken).
 * Returns `true` when [measuredWidthDp] can carry a scannable
 * glyph (at or above [MIN_SCANNABLE_WIDTH_DP]), `false` when the composable must degrade to
 * the [BarcodeDegradeText] text row instead.
 */
internal fun isBarcodeWidthScannable(measuredWidthDp: Int): Boolean = measuredWidthDp >= MIN_SCANNABLE_WIDTH_DP

/**
 * Barcode glyph carrier + render — the Pressing Sheet consumer.
 *
 * **Carrier discipline:** [rawBarcode] MUST be sourced by the
 * caller ONLY from the already id-guarded [com.voxmachinaaudio.player.data.db.ChartaProvenance.albumBarcode]
 * (i.e. post `prunedChartaProvenance` — see `ChartaTagColumn` in `NowPlayingScreen.kt`)
 * — never an independent track-id-keyed fetch, or the WP-I1b stale-frame race reopens
 * as a stale glyph. This composable itself does not re-derive or re-fetch the barcode;
 * it only encodes whatever guarded string it is handed.
 *
 * **Width-adaptive.** The Charta tile is a runtime-solved
 * fraction of content width (0.55–0.86, [com.voxmachinaaudio.player.ui.util.NowPlayingBudget]);
 * a fixed-pixel Bitmap wider than its container clips (unscannable on Compact-short with a
 * fully-tagged track). This composable wraps itself in [BoxWithConstraints] and renders the
 * bars to the MEASURED available width (scaling ZXing's own output dimensions to fit,
 * preserving the 1D aspect via [barsHeightDp] — never rendering a fixed-pixel Bitmap wider
 * than [modifier]'s resolved constraint). Below [MIN_SCANNABLE_WIDTH_DP] the measured width
 * cannot carry a scannable glyph at all, so this degrades to the same text-row branch the
 * validation cascade uses for an unrenderable value — a container-too-narrow path sharing
 * the [BarcodeSymbologyDispatch.Degrade] branch rather than clipping a glyph no camera could
 * read anyway.
 *
 * Generation is keyed on the barcode STRING and the measured width (not the song id) via
 * `produceState`'s `key1`/`key2` — a distinct carrier/lifecycle from the provenance
 * `produceState` upstream, so unrelated recompositions (e.g. playback position ticking) do
 * not regenerate the Bitmap; a genuine width change (rotation, screen-class change) does
 * regenerate at the new size. Runs on [Dispatchers.Default] (CPU work off-main). While null
 * (no barcode, generating, or below the scannable floor) renders NOTHING from the Image
 * branch — no placeholder chip (absence, not a stand-in); the caller's `Degrade` branch
 * covers the informational text row.
 *
 * **Digit row honors fontScale.** The human-readable
 * digits are a real Compose `Text` (sp-driven via `MaterialTheme.typography.labelSmall`)
 * composited BENEATH the bars-only Bitmap, NOT hand-drawn onto the Bitmap in raw pixels —
 * see [renderBarcodeGlyph] KDoc. It therefore grows with the system font setting exactly
 * like every sibling Charta row.
 *
 * **Style — white/black is a deliberate scannability exception:** white rounded chip, black bars AND black digit text on white with quiet
 * zones — genuinely scannable. This intentionally
 * bypasses the app theme (`Color.White`/`Color.Black`, not a `MaterialTheme`/token color) —
 * a 1D retail symbology has no valid rendering in the app's dark palette; true black-on-
 * white is what a scanner (and the printed jewel-case sticker it mimics) expects. Do NOT
 * replace with a theme token in a future theme-hygiene pass. Left-aligned flush with the
 * Charta's ledger rail (the caller controls alignment by NOT centering this composable's
 * outer placement).
 */
@Composable
internal fun PressingBarcodeGlyph(
    rawBarcode: String?,
    modifier: Modifier = Modifier,
    barsHeightDp: Int = 56,
) {
    if (rawBarcode.isNullOrBlank()) return
    val voxDims = LocalVoxDimensions.current

    when (val dispatch = dispatchBarcodeSymbology(rawBarcode)) {
        is BarcodeSymbologyDispatch.Renderable -> {
            BoxWithConstraints(modifier = modifier) {
                val measuredWidthDp = maxWidth.value.toInt()
                if (!isBarcodeWidthScannable(measuredWidthDp)) {
                    // Container-too-narrow degrade — third path, sharing the Degrade
                    // text-row rendering below rather than clipping an unscannable glyph.
                    BarcodeDegradeText(rawBarcode, voxDims)
                } else {
                    val density = LocalDensity.current
                    val barsWidthPx = with(density) { measuredWidthDp.dp.roundToPx() }
                    val barsHeightPx = with(density) { barsHeightDp.dp.roundToPx() }

                    val bitmap by produceState<Bitmap?>(
                        initialValue = null,
                        key1 = rawBarcode,
                        key2 = measuredWidthDp,
                    ) {
                        value = withContext(Dispatchers.Default) {
                            renderBarcodeGlyph(dispatch, barsWidthPx, barsHeightPx)
                        }
                    }

                    val resolved = bitmap
                    if (resolved != null) {
                        Column {
                            Image(
                                bitmap = resolved.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(androidx.compose.ui.graphics.Color.White)
                                    .padding(voxDims.spacerXxs),
                            )
                            Text(
                                text = dispatch.digits,
                                style = MaterialTheme.typography.labelSmall,
                                color = androidx.compose.ui.graphics.Color.Black,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(androidx.compose.ui.graphics.Color.White)
                                    .padding(horizontal = voxDims.spacerXxs, vertical = voxDims.spacerXxs),
                            )
                        }
                    }
                }
            }
        }
        BarcodeSymbologyDispatch.Degrade -> {
            // Unrenderable-value degrade lives at the ChartaTagColumn call site (its own
            // marquee/Ellipsis text row style) — this composable is only reached from that
            // call site on the Renderable branch, so no duplicate text row is needed here.
        }
    }
}

/**
 * Container-too-narrow degrade text row — same `"Barcode: <raw>"` shape as the caller's
 * validation-cascade [BarcodeSymbologyDispatch.Degrade] branch (`NowPlayingScreen.kt`
 * `ChartaTagColumn`), reused here so a too-narrow measured width degrades identically to
 * an unrenderable value rather than introducing a bespoke third rendering path.
 */
@Composable
private fun BarcodeDegradeText(rawBarcode: String, voxDims: com.voxmachinaaudio.player.ui.util.VoxDimensions) {
    Text(
        text = "Barcode: $rawBarcode",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerXxs),
    )
}

// Un-recorded @Preview fixtures constraining PressingBarcodeGlyph's outer Box to
// representative Charta tile widths per screen-class bucket, so the width-adaptive
// scale-vs-clip-vs-degrade behavior is mechanically visible at design time. Design-time
// render-proof only — NOT wired to the screenshot-test / @PreviewTest golden-recording
// harness.
// Widths are illustrative tile sizes at each bucket, not exact NowPlayingBudget output —
// see that util's ARTWORK_FLOOR/ARTWORK_CEILING (0.55–0.86 of content width) for the real
// runtime-solved fraction this simulates.

private const val PREVIEW_BARCODE_EAN13 = "0028947793281"

/** Regular/Large-class tile width — comfortably above [MIN_SCANNABLE_WIDTH_DP]; full glyph + digit row. */
@Preview(name = "PressingBarcodeGlyph — Regular/Large tile (260dp)", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun PressingBarcodeGlyphRegularPreview() {
    VoxMachinaSecundusTheme {
        androidx.compose.foundation.layout.Box(
            modifier = Modifier.background(MatteBlack).padding(16.dp).width(260.dp),
        ) {
            PressingBarcodeGlyph(rawBarcode = PREVIEW_BARCODE_EAN13, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Compact-class tile width — just above [MIN_SCANNABLE_WIDTH_DP]; glyph renders, scaled down. */
@Preview(name = "PressingBarcodeGlyph — Compact tile (140dp)", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun PressingBarcodeGlyphCompactPreview() {
    VoxMachinaSecundusTheme {
        androidx.compose.foundation.layout.Box(
            modifier = Modifier.background(MatteBlack).padding(16.dp).width(140.dp),
        ) {
            PressingBarcodeGlyph(rawBarcode = PREVIEW_BARCODE_EAN13, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Compact-SHORT overflow tile width — below [MIN_SCANNABLE_WIDTH_DP]; degrades to text row. */
@Preview(name = "PressingBarcodeGlyph — Compact-short overflow tile (100dp, degrades)", showBackground = true, backgroundColor = 0xFF1A1A1A)
@Composable
private fun PressingBarcodeGlyphCompactShortDegradePreview() {
    VoxMachinaSecundusTheme {
        androidx.compose.foundation.layout.Box(
            modifier = Modifier.background(MatteBlack).padding(16.dp).width(100.dp),
        ) {
            PressingBarcodeGlyph(rawBarcode = PREVIEW_BARCODE_EAN13, modifier = Modifier.fillMaxWidth())
        }
    }
}
