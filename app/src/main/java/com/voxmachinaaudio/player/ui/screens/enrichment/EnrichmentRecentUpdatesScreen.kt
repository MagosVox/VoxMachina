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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentRecordRow
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.ui.components.LocalRegrantFolder
import com.voxmachinaaudio.player.ui.components.MarkerPill
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import org.json.JSONException
import org.json.JSONObject

/**
 * **Source-agnostic.** This screen (reached from [MetadataArtworkScreen], the hub, not
 * a per-source spoke) renders EVERY applied field regardless of which source
 * wrote it: AcoustID and Discogs both apply through the SAME shared
 * [EnrichmentEntity] row, so ONE history/revert surface is
 * correct.
 *
 * **Zero provenance: no source label anywhere in this
 * screen.** The listener never sees which source touched a field: the
 * row-level pill is the hardcoded "From the web"
 * (never a per-source label), and the expanded per-field list carries no
 * origin badge at all. [EnrichmentEntity.appliedProvenanceJson] is still
 * written by every accept dispatch (AcoustID and
 * Discogs alike); it remains load-bearing for
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]'s
 * own key-pruning bookkeeping (INV-6) even though nothing displays its
 * VALUE; only the DISPLAY of it is omitted here. Revert is
 * source-agnostic: [FieldRevertOrchestrator][com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]
 * operates on [EnrichmentField] sets against
 * the shared row, never asking which source wrote a field, so no revert
 * logic in this screen or its ViewModel depends on the source.
 *
 * Applied-history (list), spec §1.3, A5.
 *
 * `LazyColumn` over [EnrichmentDao.appliedHistory][com.voxmachinaaudio.player.data.enrichment.EnrichmentDao.appliedHistory].
 * Each row: song + what was applied (parsed from
 * [EnrichmentEntity.appliedFieldsJson], same [EnrichmentField.name.lowercase]
 * key convention [com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson]
 * writes) + provenance [MarkerPill] + a Revert affordance.
 *
 * **Per-field revert is a LIGHTWEIGHT CONFIRM**, distinct from the
 * whole-song count-manifest confirm. Both confirms are local `AlertDialog`s
 * (`registry.D1`: bounded body, no `registry.D3` activation criteria met).
 *
 * [rowStates] threads
 * the revert dispatch's [WriteVisibleState] into each row exactly as the
 * accept-side surfaces already do, so a whole-song/per-field
 * revert never dispatches silently, with no visible confirmation or failure
 * signal past the confirm dialog closing. [WriteVisibleState.Applied] on a
 * revert-context row renders as "Reverted" (class KDoc on
 * [WriteVisibleState]: the sealed type is intentionally NOT widened with a
 * revert-specific case; this screen already knows every dispatch it makes
 * is a revert, so the wording is a presentation-layer choice, not a new
 * outcome).
 */
@Composable
fun EnrichmentRecentUpdatesScreen(
    history: List<EnrichmentRecordRow>,
    rowStates: Map<Long, WriteVisibleState>,
    songDisplayFor: (Long) -> Pair<String, String>?,
    onRevertWholeSong: (songId: Long) -> Unit,
    onRevertField: (songId: Long, field: EnrichmentField) -> Unit,
    retryableRevertSongIds: Set<Long>,
    onRetryRevert: (songId: Long) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    var wholeSongConfirmTarget by rememberSaveable { mutableStateOf<Long?>(null) }
    var fieldConfirmTarget by rememberSaveable { mutableStateOf<Pair<Long, EnrichmentField>?>(null) }

    ReadingColumnHost(modifier = modifier) {
        Column(modifier = Modifier.fillMaxSize()) {
            VoxScreenHeader(title = EnrichmentReviewCopy.RECENT_UPDATES_TITLE, onBack = onBack)
            Spacer(modifier = Modifier.height(voxDims.spacerSm))

            if (history.isEmpty()) {
                // Centered in the empty content area (both axes) rather than
                // hugging the top-left — the designed empty-state look.
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        EnrichmentReviewCopy.RECENT_UPDATES_EMPTY_MESSAGE,
                        style = MaterialTheme.typography.bodyMedium,
                        color = DimWhite,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = voxDims.horizontalPadding),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                ) {
                    items(history, key = { it.songId }) { row ->
                        val (title, artist) = songDisplayFor(row.songId) ?: ("(unknown song)" to "")
                        HistoryRow(
                            title = title,
                            artist = artist,
                            fields = parseAppliedFields(row.appliedFieldsJson),
                            writeState = rowStates[row.songId] ?: WriteVisibleState.Idle,
                            onRevertWholeSong = { wholeSongConfirmTarget = row.songId },
                            onRevertField = { field -> fieldConfirmTarget = row.songId to field },
                            retryable = row.songId in retryableRevertSongIds,
                            onRetryRevert = { onRetryRevert(row.songId) },
                        )
                    }
                }
            }
        }
    }

    wholeSongConfirmTarget?.let { songId ->
        val fieldCount = history.find { it.songId == songId }?.let { parseAppliedFields(it.appliedFieldsJson).size } ?: 0
        AlertDialog(
            onDismissRequest = { wholeSongConfirmTarget = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle(EnrichmentReviewCopy.RECENT_UPDATES_WHOLE_SONG_REVERT_DIALOG_TITLE) },
            text = {
                Text(
                    EnrichmentReviewCopy.recentUpdatesWholeSongRevertConfirmBody(fieldCount),
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRevertWholeSong(songId)
                    wholeSongConfirmTarget = null
                }) { Text(EnrichmentReviewCopy.REVERT_CONFIRM_LABEL, color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = { wholeSongConfirmTarget = null }) {
                    Text(EnrichmentReviewCopy.REVERT_CANCEL_LABEL, color = SoftWhite)
                }
            },
        )
    }

    fieldConfirmTarget?.let { (songId, field) ->
        AlertDialog(
            onDismissRequest = { fieldConfirmTarget = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle(EnrichmentReviewCopy.recentUpdatesPerFieldRevertTitle(EnrichmentReviewCopy.fieldLabel(field))) },
            text = {
                Text(
                    EnrichmentReviewCopy.fieldRevertConfirmBody(field),
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRevertField(songId, field)
                    fieldConfirmTarget = null
                }) { Text(EnrichmentReviewCopy.REVERT_CONFIRM_LABEL, color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = { fieldConfirmTarget = null }) {
                    Text(EnrichmentReviewCopy.REVERT_CANCEL_LABEL, color = SoftWhite)
                }
            },
        )
    }
}

@Composable
private fun HistoryRow(
    title: String,
    artist: String,
    fields: Set<EnrichmentField>,
    writeState: WriteVisibleState,
    onRevertWholeSong: () -> Unit,
    onRevertField: (EnrichmentField) -> Unit,
    retryable: Boolean,
    onRetryRevert: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val revertInFlight = writeState == WriteVisibleState.InFlight
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = { expanded = !expanded }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = SoftWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(artist, style = MaterialTheme.typography.bodySmall, color = LocalTextContrastColors.current.lead, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row {
                    // The hardcoded label;
                    // never a per-source badge.
                    MarkerPill(label = EnrichmentReviewCopy.RECENT_UPDATES_FROM_WEB_LABEL, color = WarmWhiteAccent)
                    Spacer(modifier = Modifier.width(voxDims.spacerXs))
                    Text(
                        EnrichmentReviewCopy.recentUpdatesFieldCountLabel(fields.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalTextContrastColors.current.lead,
                    )
                }
                // The revert dispatch's own visible
                // outcome (never silent past the confirm dialog closing).
                RevertStatusLine(writeState, retryable, onRetryRevert)
            }
            TextButton(onClick = onRevertWholeSong, enabled = !revertInFlight) {
                Text(EnrichmentReviewCopy.RECENT_UPDATES_REVERT_ROW_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (expanded) {
            Column(modifier = Modifier.fillMaxWidth().padding(start = voxDims.spacerMd)) {
                for (field in fields) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = voxDims.spacerXxs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                EnrichmentReviewCopy.fieldLabel(field),
                                style = MaterialTheme.typography.bodySmall,
                                color = DimWhite,
                            )
                        }
                        TextButton(onClick = { onRevertField(field) }, enabled = !revertInFlight) {
                            Text(EnrichmentReviewCopy.RECENT_UPDATES_REVERT_ROW_LABEL, color = WarmWhiteAccent, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

/** "Reverted" / "checking…" / failure line — see [EnrichmentRecentUpdatesScreen]
 *  class KDoc for why [WriteVisibleState.Applied] renders as "Reverted" here
 *  rather than [EnrichmentReviewCopy.APPLIED_LABEL] (this screen's own
 *  context: every dispatch it makes IS a revert). */
@Composable
private fun RevertStatusLine(writeState: WriteVisibleState, retryable: Boolean, onRetryRevert: () -> Unit) {
    when (writeState) {
        WriteVisibleState.InFlight -> Text(
            EnrichmentReviewCopy.REVERTING_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = LocalTextContrastColors.current.secondary,
        )
        WriteVisibleState.Applied -> Text(
            EnrichmentReviewCopy.RECENT_UPDATES_REVERTED_LABEL,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.AppliedWithNote -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = WarmWhiteAccent,
        )
        is WriteVisibleState.RetryableFailure -> if (retryable) {
            StatusMessageWithAction(writeState.message, EnrichmentReviewCopy.RETRY_ACTION_LABEL, onRetryRevert)
        } else {
            Text(writeState.message, style = MaterialTheme.typography.labelSmall, color = SoftWhite)
        }
        is WriteVisibleState.DoNotRetryFailure -> Text(
            writeState.message,
            style = MaterialTheme.typography.labelSmall,
            color = DimWhite,
        )
        is WriteVisibleState.GrantReadOnly ->
            StatusMessageWithAction(writeState.message, GrantedTreeStrings.CTA_ALLOW_WRITING, LocalRegrantFolder.current)
        WriteVisibleState.Idle -> Unit
    }
}

/** Parses [EnrichmentEntity.appliedFieldsJson]'s keys back to
 *  [EnrichmentField], the same [EnrichmentField.name.lowercase] convention
 *  [com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson]
 *  writes. Unrecognized/unparseable content is silently
 *  skipped (fail-open on unknown keys, same posture as
 *  [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator.pruneJsonKeys]);
 *  `internal` for test visibility. */
internal fun parseAppliedFields(json: String?): Set<EnrichmentField> {
    if (json.isNullOrBlank()) return emptySet()
    val obj = try {
        JSONObject(json)
    } catch (e: JSONException) {
        return emptySet()
    }
    val result = mutableSetOf<EnrichmentField>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val field = EnrichmentField.entries.find { it.name.lowercase() == key }
        if (field != null) result += field
    }
    return result
}
