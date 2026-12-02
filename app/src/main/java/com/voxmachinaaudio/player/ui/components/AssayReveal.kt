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

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.assay.AssayDialogCopy
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.assay.AssayRowFormat
import com.voxmachinaaudio.player.audio.assay.AssayRowSection
import com.voxmachinaaudio.player.audio.assay.assayRows
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * The Assay reveal.
 *
 * Renders the forensic source-signal assay ([AssayResult]) as divider-separated
 * sections appended within the Charta's own scrollable list (the assay is NOT a
 * separate affordance; it coexists in [ChartaTagColumn]'s surface).
 *
 * **No interim leak.** While [result] is null or not [AssayResult.sealed],
 * this composable renders ONLY the loading line — no partial datum, ever.
 *
 * **Reuse decision (duplicate, not extract).** `PipelineRow` / `PipelineStage` /
 * the inline-`AlertDialog` (i) idiom in `RenderPipelineCard.kt` are `private` to
 * that file and there is no shared component — reuse there is styling-idiom only.
 * This file **duplicates the Pipeline Card's stage/row styling idiom** ([AssayRow],
 * [AssaySection]) rather than extracting `PipelineRow`/`PipelineStage` into a
 * public component. The Assay reads *like the Pipeline Card*: [AssaySection] is the
 * `PipelineStage` treatment (muted, centered, ALL-CAPS 10sp SemiBold `letterSpacing 1.2`
 * header + the 0.5dp Auramite-gradient under-divider, transcribed verbatim
 * from `PipelineStage`), and [AssayRowStatic] is the `PipelineRow` treatment
 * (fixed [ASSAY_LABEL_COLUMN_DP] label column, value flowing left-aligned
 * after it, tight ~2dp rows). A forced extraction would need to satisfy both
 * call sites' slightly different needs (Pipeline's stage-card wrapper vs. the
 * Assay's flat sections inside the Charta Column), so the idiom is duplicated
 * instead of mutating `RenderPipelineCard.kt`. No new visual primitive is introduced — every
 * token (`auramiteBorder`, `VoxDialogTitle`, `MatteBlack`, `DimWhite`/
 * `SoftWhite`, `OutfitFontFamily`, the `Auramite`/`AuramiteDim` stage divider)
 * is the existing Pipeline-Card one.
 *
 * **Type-level exclusion.** This composable and its row helpers take
 * only [AssayResult] — never [com.voxmachinaaudio.player.data.Song] or
 * any declared-fidelity field. The (i) dialogs below reach declared-value
 * context only through [AssayDialogCopy], which itself takes primitive
 * values, not a whole `Song`/`AssayResult`.
 *
 * @param result the current track's [AssayResult] from
 *   [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.assayResult].
 *   Null or unsealed → loading state only.
 * @param sampleRateHz the source sample rate, when known, used ONLY to convert
 *   the silence-padding row from frames to seconds — not a declared-fidelity
 *   field in the type-level-exclusion sense (it does not originate from `Song`, and no
 *   declared/measured comparison is drawn from it). Null falls back to a raw
 *   frame count on that one row.
 * @param progress The current
 *   decode's live progress fraction from
 *   [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.assayProgress],
 *   or null (indeterminate — cog only, no bar). Only consulted in the
 *   pre-seal branch; irrelevant once [result] is sealed (still no assay
 *   *datum* renders pre-seal, only the sigil/ticker/bar).
 */
@Composable
internal fun AssayReveal(
    result: AssayResult?,
    sampleRateHz: Int?,
    modifier: Modifier = Modifier,
    progress: Float? = null,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth()) {
        if (result == null || !result.sealed) {
            // No interim leak: only the sigil/ticker/bar render pre-seal
            // — no partial assay datum, ever. Shows the Library scan's CogitatingSigil
            // (cog + dots ticker), parameterized with an explicit smaller inline size
            // and the live decode [progress] fraction.
            //
            // Recomposition scope: [progress] is a plain
            // parameter of THIS function, collected upstream in
            // [com.voxmachinaaudio.player.ui.screens.NowPlayingScreen]'s
            // private `AssayLoadingProgress` wrapper — so every one of
            // progress's ~180-235 emissions DOES re-invoke this whole
            // `AssayReveal` call (this function's own top-level `Column`
            // included), not just this `Box`. The sealed-row siblings below
            // are still spared (they are behind the `return` and never
            // composed at all while this branch is live, so no emission can
            // trigger their recomposition), but that is a "never composed"
            // guarantee, not a "recomposition scope excludes this Column" one.
            // The actual bounded blast radius is: `AssayLoadingProgress` +
            // this `AssayReveal` call — NOT `ChartaReveal`'s blur/scrim/
            // `ChartaTagColumn` siblings, which live in a different
            // composable scope `AssayLoadingProgress` never re-invokes.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = voxDims.spacerSm),
                contentAlignment = Alignment.Center,
            ) {
                CogitatingSigil(
                    label = "Cogitating",
                    progress = progress,
                    size = ASSAY_LOADING_COG_SIZE_DP,
                )
            }
            return
        }

        if (result.isDsd) {
            AssayDsdSection(result)
        }

        // The rows are ONE pure list (assayRows), read by this reveal and by the share-witness card;
        // a DSD source yields the same labels, each withheld (no dialog) rather than a PCM
        // reading forced onto a 1-bit source.
        val rows = assayRows(result, sampleRateHz)
        AssayRowSection.entries.forEach { section ->
            AssaySection(title = section.title) {
                rows.filter { it.section == section }.forEach { row ->
                    if (row.dialogTitle != null && row.dialogBody != null) {
                        AssayRow(
                            label = row.label,
                            value = row.value,
                            dialogTitle = row.dialogTitle,
                            dialogBody = row.dialogBody,
                        )
                    } else {
                        AssayRowStatic(label = row.label, value = row.value ?: "—")
                    }
                }
            }
        }
    }
}

/** DSD source — shows [AssayResult.dsdFormatLabel]; withholds PCM-idiom rows
 *  honestly rather than forcing a PCM reading onto a 1-bit source. */
@Composable
private fun AssayDsdSection(result: AssayResult) {
    AssaySection(title = "Format") {
        AssayRowStatic(
            label = "DSD",
            value = result.dsdFormatLabel ?: "DSD",
        )
    }
}

@Composable
private fun AssaySection(title: String, content: @Composable () -> Unit) {
    val voxDims = LocalVoxDimensions.current
    // Pipeline-Card stage language: a muted, centered,
    // ALL-CAPS header, an Auramite hairline divider directly beneath it, then
    // the fields — the exact treatment of RenderPipelineCard.kt's PipelineStage
    // (10sp SemiBold, letterSpacing 1.2, centered; the 0.5dp Auramite-gradient
    // under-divider transcribed verbatim). spacerSm above each section
    // separates it from the one before — and the first from the bibliographic
    // column above.
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title.uppercase(),
            fontFamily = OutfitFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            color = DimWhite,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp)
                .height(0.5.dp)
                .background(
                    Brush.horizontalGradient(
                        0.00f to Color.Transparent,
                        0.15f to AuramiteDim.copy(alpha = 0.25f),
                        0.50f to Auramite.copy(alpha = 0.40f),
                        0.85f to AuramiteDim.copy(alpha = 0.25f),
                        1.00f to Color.Transparent,
                    ),
                ),
        )
        content()
    }
}

/**
 * Row form: label + measured-only value + (i)
 * info-dialog button. [value] is null when the underlying datum could not be
 * measured (pre-seal defensive path — should not normally reach here since
 * the caller already gates on [AssayResult.sealed], but a null still renders
 * an honest "—" rather than a crash or a blank).
 *
 * Type-level note: this function's parameters are `label: String`,
 * `value: String?`, `dialogTitle: String`, `dialogBody: String` — plain
 * strings only. It cannot receive an [AssayResult] or a `Song`; the caller
 * is responsible for having already reduced both down to display strings via
 * [AssayRowFormat] / [AssayDialogCopy].
 */
@Composable
private fun AssayRow(
    label: String,
    value: String?,
    dialogTitle: String,
    dialogBody: String,
) {
    AssayRowStatic(label = label, value = value ?: "—", dialogTitle = dialogTitle, dialogBody = dialogBody)
}

/**
 * Row variant used both by the standard (i)-bearing rows and the DSD
 * format/withheld rows (no dialog when [dialogTitle]/[dialogBody] are null).
 *
 * **Dense Pipeline-Card posture.** Adopts the Pipeline
 * Card's field language: a fixed [ASSAY_LABEL_COLUMN_DP] label column with the
 * value flowing left-aligned immediately after (so values align vertically
 * down the table), tight ~2dp vertical padding. An `IconButton` +
 * `minimumInteractiveComponentSize()` (i) affordance would balloon every row to
 * 48dp, so instead the
 * **whole row is the tap target** ([Modifier.clickable]) and the (i) is a
 * compact non-interactive glyph indicator — so the row height is text-driven,
 * not touch-target-driven, while the full-width clickable area stays generous.
 * DSD/withheld rows pass null dialog args → no click, no glyph.
 */
@Composable
private fun AssayRowStatic(
    label: String,
    value: String,
    dialogTitle: String? = null,
    dialogBody: String? = null,
) {
    var showDialog by remember { mutableStateOf(false) }
    val hasDialog = dialogTitle != null && dialogBody != null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (hasDialog) Modifier.clickable { showDialog = true } else Modifier)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontFamily = OutfitFontFamily,
            fontSize = 10.sp,
            color = DimWhite,
            modifier = Modifier.width(ASSAY_LABEL_COLUMN_DP),
        )
        Text(
            text = value,
            fontFamily = OutfitFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = SoftWhite,
            modifier = Modifier.weight(1f),
        )
        if (hasDialog) {
            Icon(
                Icons.Outlined.Info,
                contentDescription = "$label info",
                tint = SoftWhite.copy(alpha = 0.4f),
                modifier = Modifier
                    .padding(start = 6.dp)
                    .size(13.dp),
            )
        }
    }
    if (hasDialog && showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle(dialogTitle!!) },
            text = {
                Text(
                    text = dialogBody!!,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text("I understand", color = WarmWhiteAccent)
                }
            },
        )
    }
}

/** Fixed label-column width for the dense assay table — the Pipeline Card's own
 *  idiom (its `PipelineRow` uses a fixed 76dp column). The Assay's labels run
 *  longer ("Channel Content", "Silence Padding" — 15 chars at 10sp ≈ 88dp), so
 *  the column is a touch wider so values still align without wrapping the label
 *  at font scale ≤1.5 (a sub-bucket sentinel, bucket-flat by intent so the
 *  value column aligns identically across screen classes — same rationale as
 *  PipelineRow's 76dp). */
private val ASSAY_LABEL_COLUMN_DP = 92.dp

/** Explicit inline-slot size for the
 *  pre-seal [CogitatingSigil], deliberately smaller than the Library's
 *  full-screen `cogOrnamentSize` (86-104dp, Tier-2-budget-scaled) — this cog
 *  sits inline within the Charta's scrollable tag column, not centered on an
 *  empty screen. References the shared
 *  [com.voxmachinaaudio.player.ui.components.COGITATING_SIGIL_INLINE_SLOT_SIZE]
 *  token rather than its own private literal —
 *  it is shared by every inline-slot call site (Library Management's own
 *  coverage-status sigil uses it too). */
private val ASSAY_LOADING_COG_SIZE_DP = com.voxmachinaaudio.player.ui.components.COGITATING_SIGIL_INLINE_SLOT_SIZE
