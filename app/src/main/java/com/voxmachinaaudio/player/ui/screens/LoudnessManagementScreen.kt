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

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.voxmachinaaudio.player.ui.components.VoxSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.ui.components.MEASURING_SIGIL_COG_SIZE
import com.voxmachinaaudio.player.ui.components.CogitatingSigil
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.formatThousands

/**
 * "Loudness Measurement" page shell — the dedicated home for the library-wide
 * loudness machinery, split out of [LibraryManagementScreen] so that
 * Library Management stays a lean nav page.
 *
 * Reached via Settings → LIBRARY → Library Management → "Loudness
 * Measurement" ›, mirroring the sibling [com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]
 * subpage shape: a dumb parameter-driven composable, with all SAF ceremony and
 * dialog state living at the Route layer (`LoudnessManagementRoute` in
 * `MainActivity.kt`), and — like that sibling — wrapped in [ReadingColumnHost]
 * so a settings prose+toggle page caps its line measure on wide/landscape
 * canvases instead of stretching edge-to-edge (reading-column treatment).
 *
 * Hosts, in the original surviving order (relocated verbatim from Library
 * Management — no visual change, only a new home):
 *  - **§9.1 acquisition enable** — the visible state + kill-switch, gated on
 *    the FIRST-ever enable behind the SAME consent dialog
 *    [com.voxmachinaaudio.player.ui.screens.SettingsScreen]'s
 *    `LoudnessNormalizationSection` uses (one consent flag, two
 *    enable surfaces).
 *  - **§9.2 library-wide coverage** progress + status witness.
 *  - **§9.3 full-speed scanning** toggle.
 *  - **Back Up / Restore / Export** for
 *    Tagging measurement tap-outs (gated on their OWN callbacks being
 *    non-null: a listener may have measurements to back up even with
 *    acquisition currently disabled).
 */
@Composable
fun LoudnessManagementScreen(
    onBack: () -> Unit,
    acquisitionEnabled: Boolean,
    onAcquisitionEnabledChanged: (Boolean) -> Unit,
    /**
     * The consent flag — mirrors `SettingsScreen`'s own
     * `lnConsentAcknowledged` (same DataStore-backed flag,
     * `LoudnessAcquisitionPreferenceStore.consentAcknowledged`). The
     * FIRST-ever enable while this is `false` shows the consent dialog rather
     * than writing straight through.
     */
    consentAcknowledged: Boolean,
    /**
     * Accept action for the consent dialog — mirrors
     * `LoudnessNormalizationSection`'s own `onConsentAccept` (persists consent;
     * `onAcquisitionEnabledChanged(true)` fires additionally, same gesture).
     */
    onConsentAccept: () -> Unit,
    /** §9.2 library-wide coverage snapshot — null before the first poll
     *  completes (indeterminate state, never a bare "0%"). */
    coverageSnapshot: LoudnessCoverageWitness.Snapshot?,
    /** Read-only thermal/state witness in listener
     *  vocabulary. Null hides the status line (disabled, or first poll not
     *  yet run). */
    acquisitionStatus: LoudnessAcquisitionStatus?,
    /** §9.3 full-speed toggle state. */
    fullSpeedEnabled: Boolean,
    /** §9.3 full-speed toggle callback — null renders the row visible but
     *  non-interactive (RG-under-DVC-off precedent). */
    onFullSpeedEnabledChanged: ((Boolean) -> Unit)?,
    /**
     * Back Up / Restore / Export tap-outs. All SAF ceremony and dialog
     * state live at the Route layer (mirrors the sibling nav-page pattern).
     * Null hides the whole tap-out cluster (gates on its OWN callbacks, not on
     * acquisition being enabled — measurements can outlive an
     * acquisition-enabled period).
     */
    onBackupTap: (() -> Unit)?,
    onRestoreTap: (() -> Unit)?,
    onExportMeasurementsTap: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    // Same showConsentDialog local-state shape as
    // SettingsScreen's LoudnessNormalizationSection.
    var showAcquisitionConsentDialog by remember { mutableStateOf(false) }

    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.spacerMd),
        ) {
        VoxScreenHeader(
            title = "LOUDNESS MEASUREMENT",
            onBack = onBack,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        // Feature summary — what this page does, how, the fidelity reassurance,
        // and portability. Mirrors the sibling MetadataArtworkScreen's own
        // top-of-page summary. Holds the
        // fidelity line: measurement never alters the file; leveling stays an
        // opt-in playback adjustment off the bit-perfect path.
        Text(
            "The Engine measures the true loudness of every track — a quiet " +
                "reckoning that runs in the background while the device charges " +
                "and sits idle. Your files are never touched: the measured " +
                "values live in the Engine's own ledger and inform playback " +
                "leveling only where you ask for it. Back up the ledger to " +
                "carry your measurements between devices, or export them for " +
                "your own tagging.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.8f),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // (1) §9.1 Acquisition enable — the visible state + kill-switch.
        // The FIRST-ever enable gesture (![consentAcknowledged])
        // shows the consent dialog instead of writing straight through,
        // mirroring LoudnessNormalizationSection's own onCheckedChange gate
        // exactly. Disabling never needs consent (consent concerns acquisition
        // STARTING unbidden, never stopping it) — routes straight to
        // onAcquisitionEnabledChanged as before.
        AcquisitionEnableToggle(
            checked = acquisitionEnabled,
            onCheckedChange = { newValue ->
                if (newValue && !consentAcknowledged) {
                    showAcquisitionConsentDialog = true
                } else {
                    onAcquisitionEnabledChanged(newValue)
                }
            },
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // (2) §9.2 Library-wide progress + status witness.
        LibraryCoverageProgress(
            snapshot = coverageSnapshot,
            acquisitionStatus = acquisitionStatus,
            acquisitionEnabled = acquisitionEnabled,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // (3) §9.3 Full-speed scanning toggle — only meaningful while
        // acquisition is enabled (disabled/greyed otherwise; remains VISIBLE
        // but non-interactive so the listener understands why, matching the
        // RG-under-DVC-off precedent — ReplayGainSection's own
        // displayedEnabled/interactable split).
        FullSpeedToggle(
            checked = fullSpeedEnabled,
            enabled = acquisitionEnabled && onFullSpeedEnabledChanged != null,
            onCheckedChange = onFullSpeedEnabledChanged ?: {},
        )

        // Backup / Restore / Export — the visible home for a visible
        // investment. Independent of acquisitionEnabled — a listener may have
        // measurements on the store (from an earlier acquisition-enabled
        // period) even after disabling acquisition, so this cluster gates on
        // its OWN callbacks being non-null.
        if (onBackupTap != null || onRestoreTap != null || onExportMeasurementsTap != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            if (onBackupTap != null) {
                CarriedMeasureRow(
                    title = "Back Up Measurements",
                    subtext = "Save your measured loudness values to a file you keep.",
                    onClick = onBackupTap,
                )
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
            }
            if (onRestoreTap != null) {
                CarriedMeasureRow(
                    title = "Restore Measurements",
                    subtext = "Load previously saved values — fills in only what is not already measured.",
                    onClick = onRestoreTap,
                )
                Spacer(modifier = Modifier.height(voxDims.spacerXs))
            }
            if (onExportMeasurementsTap != null) {
                CarriedMeasureRow(
                    title = "Export for Tagging",
                    subtext = "Write a file of measured values for use with your own tagging tool.",
                    onClick = onExportMeasurementsTap,
                )
            }
        }
        }
    }

    // The SAME consent dialog copy LoudnessNormalizationSection
    // (SettingsScreen) already shows, reused verbatim rather than a parallel
    // dialog with drifted wording (a second consent surface must not risk
    // saying something subtly different about the SAME acquisition mechanism).
    if (showAcquisitionConsentDialog) {
        AlertDialog(
            onDismissRequest = { showAcquisitionConsentDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Measure Your Library") },
            text = {
                Text(
                    text = com.voxmachinaaudio.player.data.loudness.LoudnessConsentCopy.DIALOG_BODY,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showAcquisitionConsentDialog = false
                    onConsentAccept()
                    onAcquisitionEnabledChanged(true)
                }) {
                    Text("Measure my library", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAcquisitionConsentDialog = false }) {
                    Text("Not now", color = DimWhite)
                }
            },
        )
    }
}

/**
 * Tap-out row — same shape as the nav-page leaf rows (Column-wraps-MICS).
 */
@Composable
private fun CarriedMeasureRow(
    title: String,
    subtext: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize(),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
        )
        Text(
            subtext,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }
}

/**
 * §9.1 acquisition enable toggle — the acquisition kill-switch. Same
 * title + subtext + trailing Switch Row shape used throughout the
 * loudness surface.
 */
@Composable
private fun AcquisitionEnableToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Measure Library Loudness",
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
            )
            Text(
                "Measures your library in the background while the device is " +
                    "charging and idle. Leveling continues on whatever is " +
                    "already measured.",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
                modifier = Modifier.padding(top = 2.dp, end = 8.dp),
            )
        }
        VoxSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

/**
 * Builds the "x of y tracks measured [· N unreadable] [· N excluded]" coverage
 * line. `y` is the MEASURABLE
 * denominator ([LoudnessCoverageWitness.Snapshot.measurableDenominator]), never
 * the raw total — so the ratio reconciles with the bar's
 * [LoudnessCoverageWitness.Snapshot.coveragePercent] exactly (INV-7). Thousands
 * via [formatThousands] (Locale.US). Singular "track"
 * at a denominator of exactly 1 (the noun agrees with `y`,
 * matching the sibling idiom at AlbumDetailScreen).
 *
 * `internal` (not `private`) for test visibility — this is the proof artifact
 * for the coverage-line format; see LibraryCoverageLineFormatTest.
 */
internal fun buildLoudnessCoverageLine(snapshot: LoudnessCoverageWitness.Snapshot): String =
    buildString {
        val noun = if (snapshot.measurableDenominator == 1L) "track" else "tracks"
        append("${formatThousands(snapshot.measuredTracks.toLong())} of ")
        append("${formatThousands(snapshot.measurableDenominator)} $noun measured")
        if (snapshot.unreadableTracks > 0) append(" · ${snapshot.unreadableTracks} unreadable")
        if (snapshot.unsupportedFormatTracks > 0) append(" · ${snapshot.unsupportedFormatTracks} excluded")
    }

/**
 * The beat scan's line under the coverage line, on the same denominator; null with no track still to be checked.
 */
internal fun buildBeatMatchingLine(snapshot: LoudnessCoverageWitness.Snapshot): String? {
    if (snapshot.staleTempoTracks <= 0) return null
    val checked = (snapshot.measuredTracks - snapshot.staleTempoTracks).coerceAtLeast(0)
    val noun = if (snapshot.measurableDenominator == 1L) "track" else "tracks"
    return "Beats measured in ${formatThousands(checked.toLong())} of " +
        "${formatThousands(snapshot.measurableDenominator)} $noun"
}

/**
 * §9.2 library-wide progress bar + number — INV-7's "the bar can reach a
 * true 100%" is enforced upstream by [LoudnessCoverageWitness]; this
 * composable only renders whatever percentage it is handed, plus the
 * excluded/unreadable disclosure (never "pending") —
 * including the excluded-cohort branch (parity with
 * [com.voxmachinaaudio.player.ui.screens.AdvancedDiagnosticsScreen]'s
 * own "Unsupported format" disclosure line).
 *
 * **Plus the thermal/state witness ([acquisitionStatus]).**
 * One line, listener vocabulary only, derived live, null-hidden when
 * acquisition is disabled, when the status has not yet been computed, OR when
 * there is no measurable work remaining — a true 100% coverage or an empty/
 * all-excluded library (the producer gate
 * lives at [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
 * coverage poll).
 */
@Composable
private fun LibraryCoverageProgress(
    snapshot: LoudnessCoverageWitness.Snapshot?,
    acquisitionStatus: LoudnessAcquisitionStatus?,
    acquisitionEnabled: Boolean,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "Measured Coverage",
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        if (snapshot == null) {
            Text(
                "Measuring coverage…",
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
            )
        } else {
            LinearProgressIndicator(
                progress = { snapshot.coveragePercent / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = WarmWhiteAccent,
                trackColor = DimWhite.copy(alpha = 0.15f),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            // Solid counts, not a bare percent (the
            // percent lives in the cog hub). See buildLoudnessCoverageLine.
            val coverageLine = buildLoudnessCoverageLine(snapshot)
            Text(
                coverageLine,
                style = MaterialTheme.typography.bodySmall,
                color = LocalTextContrastColors.current.secondary,
            )
            buildBeatMatchingLine(snapshot)?.let { beatLine ->
                Text(
                    beatLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                )
            }
            if (!acquisitionEnabled) {
                Text(
                    "Measurement is paused. Leveling still applies wherever a track has already been measured.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                )
            }
        }
        if (acquisitionStatus != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            // Reflow-continuity smoothing:
            // this slot swaps between a single text line and the taller sigil
            // (cog + dots + optional bar), a ~60-80dp height jump. Scoped to
            // this Column alone (not the whole LibraryCoverageProgress) so the
            // progress bar's own recompositions above are never caught in the
            // same animated bounds.
            Column(modifier = Modifier.fillMaxWidth().animateContentSize()) {
                if (acquisitionStatus == LoudnessAcquisitionStatus.MEASURING) {
                    // Sigil reuse via its parameterization
                    // (label/size params exist precisely for inline reuse) —
                    // the sigil's own dots ticker already reads
                    // "Measuring . . ."; a duplicate plain-text status line
                    // here would stutter against it.
                    CogitatingSigil(
                        label = "Measuring",
                        // The coverage % lives
                        // in the cog hub. Same floor-rounded value the bar uses
                        // (single source). snapshot is nullable in THIS
                        // block (it gates on acquisitionStatus, not snapshot), so a
                        // momentary null tick simply shows cog + dots with no %.
                        // No figure when only rescans remain: coverage already reads full.
                        centerPercent = snapshot?.takeUnless { it.onlyStaleWorkRemains }?.coveragePercent,
                        // Measuring-slot base cog size,
                        // sized so "100%" fits at the fontScale-1.0 anchor (L8); no
                        // fontScale-driven resize is applied on top (Canon II.3).
                        size = MEASURING_SIGIL_COG_SIZE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        acquisitionStatus.listenerLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalTextContrastColors.current.secondary,
                    )
                }
            }
        }
    }
}

/**
 * §9.3 full-speed scanning toggle. Copy disclosure:
 * "Yields to playback." — the load-shed hierarchy (backfill sheds first →
 * queue-scan second → audio never sheds) makes this literally true.
 */
@Composable
private fun FullSpeedToggle(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "High-Speed Measurement",
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f),
            )
            Text(
                "Measures continuously — on battery and while you use the phone — " +
                    "instead of waiting for the device to be charging and idle. " +
                    "Spends battery to finish a large library sooner. Yields to playback.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite.copy(alpha = if (enabled) 0.6f else 0.3f),
                modifier = Modifier.padding(top = 2.dp, end = 8.dp),
            )
        }
        VoxSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}
