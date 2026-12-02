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

package com.voxmachinaaudio.player.ui.screens.enrichment

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.voxmachinaaudio.player.ui.components.RestartIdentificationDialog
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.voxSwitchColors
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.launch

/**
 * "AcoustID" spoke: the fingerprint compute, network egress and folder scope
 * consent controls, plus the contribution (submission) controls. Reached via
 * [MetadataArtworkScreen] (the hub)'s own "AcoustID" entry row. The "Recent
 * Updates" leaf row lives on the hub (it is source-agnostic), so this screen
 * does not carry `onRecentUpdatesTap`.
 *
 *  1. **The consent controls.** Two independent switches: [egressConsentEnabled]
 *     (network egress) with its INLINE disclosure sentence directly
 *     beneath it (structural requirement: reachable without leaving this
 *     screen), and [enrichmentEnabled] (local fingerprint compute).
 *     Both default OFF (default-DENY); both write through this screen's own
 *     `onXxxChanged` callbacks, never mutated locally.
 *  2. **The review-queue entry ›** is always reachable. The network egress a
 *     review-and-accept can trigger is still gated at its own egress-consent seam
 *     ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]);
 *     reachability of the queue and admission of a fetch are separate
 *     concerns.
 *  3. **Contribution: [submissionConsentEnabled] + the "Contribute to AcoustID"
 *     entry ›.** A THIRD, independent default-DENY toggle. Giving
 *     fingerprints BACK to AcoustID under the listener's OWN account is a
 *     materially different act (a permanent public write) from the read-only
 *     lookup [egressConsentEnabled] gates, so it gets its own consent, its own
 *     inline disclosure, and its own entry row (reachable only while this
 *     toggle is on).
 */
@Composable
fun AcoustIdSettingsScreen(
    egressConsentEnabled: Boolean,
    onEgressConsentChanged: (Boolean) -> Unit,
    enrichmentEnabled: Boolean,
    onEnrichmentEnabledChanged: (Boolean) -> Unit,
    // Fingerprint folder-scope entry.
    fingerprintScopeInFolders: Int,
    fingerprintScopeTotalFolders: Int,
    onFingerprintScopeTap: () -> Unit,
    onReviewQueueTap: () -> Unit,
    // The THIRD, default-DENY consent tier, distinct from egressConsentEnabled above.
    submissionConsentEnabled: Boolean,
    onSubmissionConsentChanged: (Boolean) -> Unit,
    onContributeTap: () -> Unit,
    // Fires ONLY once the confirm dialog below is accepted (destructive of
    // in-flight review progress; never dispatched directly from the pill
    // tap). The caller (AcoustIdSettingsRoute) owns the DB + WorkManager
    // reset itself ([com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestart]);
    // this screen stays a dumb, parameter-driven composable, per its own
    // class KDoc.
    onRestartIdentification: () -> Unit,
    // The scope-count read the confirm dialog shows, dispatched at pill-tap
    // time (never eagerly on screen composition; see
    // [RestartIdentificationFooter]'s own KDoc).
    onRequestRestartScopeCount: suspend () -> Int,
    // The per-source progress indicator's own live status; `null` when this
    // leg's acquisition is not running ([EnrichmentSourceProgressSection] renders
    // nothing in that case).
    progressStatus: com.voxmachinaaudio.player.data.enrichment.EnrichmentProgressStatus?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    ReadingColumnHost(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = voxDims.spacerMd),
        ) {
        VoxScreenHeader(
            title = EnrichmentReviewCopy.ACOUSTID_SETTINGS_PAGE_TITLE,
            onBack = onBack,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerLg))

        Text(
            EnrichmentReviewCopy.FEATURE_SUMMARY_HEADER,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.8f),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        Text(
            EnrichmentReviewCopy.FENCED_FORMAT_DISCLOSURE,
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Consent controls, in pipeline order: fingerprint (local compute)
        // FIRST, then look-up (network egress).
        ConsentToggleRow(
            title = EnrichmentReviewCopy.ENRICHMENT_ENABLED_TOGGLE_TITLE,
            checked = enrichmentEnabled,
            onCheckedChange = onEnrichmentEnabledChanged,
        )
        Text(
            EnrichmentReviewCopy.ENRICHMENT_ENABLED_TOGGLE_SUBTITLE,
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        LeafRow(
            title = EnrichmentReviewCopy.FINGERPRINT_SCOPE_ENTRY_ROW_TITLE,
            subtext = EnrichmentReviewCopy.fingerprintScopeEntrySubtext(
                fingerprintScopeInFolders,
                fingerprintScopeTotalFolders,
            ),
            onClick = onFingerprintScopeTap,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        ConsentToggleRow(
            title = EnrichmentReviewCopy.EGRESS_CONSENT_TOGGLE_TITLE,
            checked = egressConsentEnabled,
            onCheckedChange = onEgressConsentChanged,
        )
        Text(
            EnrichmentReviewCopy.EGRESS_CONSENT_DISCLOSURE,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        ConsentToggleRow(
            title = AcoustIdSubmissionCopy.SUBMISSION_CONSENT_TOGGLE_TITLE,
            checked = submissionConsentEnabled,
            onCheckedChange = onSubmissionConsentChanged,
        )
        Text(
            AcoustIdSubmissionCopy.SUBMISSION_CONSENT_DISCLOSURE,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth().padding(bottom = voxDims.spacerXs),
        )
        if (submissionConsentEnabled) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            LeafRow(
                title = AcoustIdSubmissionCopy.CONTRIBUTE_ENTRY_ROW_TITLE,
                subtext = AcoustIdSubmissionCopy.CONTRIBUTE_ENTRY_ROW_SUBTITLE,
                onClick = onContributeTap,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Placed ABOVE the review-queue entry, bounded by its OWN dividers on both
        // sides so it never reads as glued to the review row below or (further down)
        // the "Restart Identification" footer (must not read as prompt-and-remedy).
        EnrichmentSourceProgressSection(status = progressStatus)

        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        LeafRow(
            title = EnrichmentReviewCopy.ENTRY_ROW_TITLE,
            subtext = EnrichmentReviewCopy.ENTRY_ROW_SUBTITLE,
            onClick = onReviewQueueTap,
        )

        // Restart Identification: set apart from the toggles above (a "start over"
        // footer), with its own divider, centered pill, and explanatory line.
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        RestartIdentificationFooter(
            explanation = EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION,
            // The pill is dead while fingerprint compute is off: nothing in
            // this leg's pipeline would ever re-run, since FINGERPRINT is the entry
            // stage and no candidate is ever admitted with the toggle off.
            enabled = enrichmentEnabled,
            disabledCaption = EnrichmentReviewCopy.RESTART_IDENTIFICATION_DISABLED_CAPTION,
            onRequestScopeCount = onRequestRestartScopeCount,
            onRestartIdentification = onRestartIdentification,
        )
        }
    }
}

/**
 * Shared bottom-of-spoke "Restart Identification" footer: a centered pill
 * + explanatory line + confirm-gated dispatch. Its own composable (rather
 * than inlined twice) since [AcoustIdSettingsScreen] and
 * [DiscogsSettingsScreen] share every pixel of this footer except the
 * [explanation]/[disabledCaption] strings.
 *
 * **Mirrors `ManageDuplicatesScreen`'s "Run Deduplication" affordance.**
 * WarningAmber is a **Status** token (`ui_canonical_registry.md`), so using it
 * on an **action trigger** violates `registry.C1`. The pill therefore mirrors
 * `ManageDuplicatesScreen`'s own "Run Deduplication" `FilledTonalButton`
 * exactly: the same `WarmWhiteAccent`-tonal `filledTonalButtonColors`
 * (0.22f container alpha, matching disabled tokens) and the same
 * rectangular `RoundedCornerShape(voxDims.spacerXs)` shape that sibling
 * defines locally as `rectShape`. No caution-weight color treatment is
 * applied: this is an ordinary confirm-gated action button, not a status
 * signal.
 *
 * **Feedback-ful confirm flow.**
 *  1. **[enabled]/[disabledCaption]**: the pill is disabled (never a silent
 *     no-op) when the leg's own consent toggle is off, with a one-line
 *     caption explaining why.
 *  2. **Scope count queried at tap time.** [onRequestScopeCount] fires only
 *     when the (enabled) pill is tapped, never eagerly on composition, so a
 *     listener who never opens this screen never pays the query cost. The
 *     confirm dialog is shown only once the count resolves, so
 *     [RestartIdentificationDialog] never needs a loading/placeholder branch
 *     of its own.
 *  3. **Post-confirm Toast**: [EnrichmentReviewCopy.RESTART_IDENTIFICATION_CONFIRMED_TOAST],
 *     fired the instant [onRestartIdentification] dispatches, so the
 *     listener sees SOMETHING happen immediately even though the actual
 *     re-admission is an async worker with no other immediate visible
 *     effect (Vox canon has no `SnackbarHost`; Toast is the established
 *     call-site feedback primitive, see
 *     [com.voxmachinaaudio.player.ui.components.StoragePermissionGateDialog]'s
 *     own class KDoc).
 */
@Composable
internal fun RestartIdentificationFooter(
    explanation: String,
    enabled: Boolean,
    disabledCaption: String,
    onRequestScopeCount: suspend () -> Int,
    onRestartIdentification: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingScopeCount by remember { mutableStateOf<Int?>(null) }
    // Same rectangular treatment as ManageDuplicatesScreen's local
    // `rectShape` — Material3 default is a ~20dp-radius pill; Vox screens
    // use rectangular surfaces with light rounding, softened proportionally
    // to the screen class via `spacerXs`.
    val rectShape = RoundedCornerShape(voxDims.spacerXs)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FilledTonalButton(
            onClick = {
                scope.launch {
                    pendingScopeCount = onRequestScopeCount()
                }
            },
            enabled = enabled,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = WarmWhiteAccent.copy(alpha = 0.22f),
                contentColor = WarmWhiteAccent,
                disabledContainerColor = Color(0xFF1A1A1A),
                disabledContentColor = DimWhite.copy(alpha = 0.3f),
            ),
            shape = rectShape,
        ) {
            Text(
                EnrichmentReviewCopy.RESTART_IDENTIFICATION_PILL_LABEL,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Text(
            if (enabled) explanation else disabledCaption,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    pendingScopeCount?.let { count ->
        RestartIdentificationDialog(
            scopeCount = count,
            onConfirm = {
                pendingScopeCount = null
                onRestartIdentification()
                Toast.makeText(
                    context,
                    EnrichmentReviewCopy.RESTART_IDENTIFICATION_CONFIRMED_TOAST,
                    Toast.LENGTH_LONG,
                ).show()
            },
            onCancel = { pendingScopeCount = null },
        )
    }
}

@Composable
private fun ConsentToggleRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val voxDims = LocalVoxDimensions.current
    Row(
        modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
            modifier = Modifier.weight(1f).padding(end = voxDims.spacerSm),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = voxSwitchColors(),
        )
    }
}

@Composable
private fun LeafRow(title: String, subtext: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .minimumInteractiveComponentSize(),
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = WarmWhiteAccent)
        Text(subtext, style = MaterialTheme.typography.bodySmall, color = DimWhite)
    }
}
