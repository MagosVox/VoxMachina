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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter.UnavailableKind
import com.voxmachinaaudio.player.data.m3u.M3uTextDecoder
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome

/**
 * Pure, structured row models for the shared transfer-summary dialog. They are built from the transfer layer's outcomes and
 * carry NO user-facing string: every kind, reason and count is data, and the dialog renders the
 * copy from it. A model never invents a figure the outcome did not carry
 * (`charter.md` §VI.4).
 *
 * The summary's other two shapes — [TransferSummary.PickerUnavailable] and
 * [TransferSummary.StoppedUnexpectedly] — are already flat data and are rendered straight from the
 * summary; they need no model.
 */

/** One kind of unavailable record in a written playlist file, and how many. Never zero in a model. */
data class UnavailableCount(val kind: UnavailableKind, val count: Int)

/** One playlist's line in an export summary, in the order the playlists were exported. */
sealed interface ExportRow {
    val playlistId: String
    val playlistName: String

    /**
     * Written as [fileName] (the exact name it landed under) holding [tracks] path lines and the
     * [unavailable] records by kind — in [UnavailableKind] order, non-zero kinds only.
     */
    data class Written(
        override val playlistId: String,
        override val playlistName: String,
        val fileName: String,
        val tracks: Int,
        val unavailable: List<UnavailableCount>,
    ) : ExportRow

    /** Not written; [playlistId] lets the selection retain exactly the failed playlists. */
    data class Failed(
        override val playlistId: String,
        override val playlistName: String,
        val reason: ExportFailure,
    ) : ExportRow
}

/** The export summary. */
sealed interface ExportSummaryModel {
    /** Selected playlists that no longer existed at launch; zero when none vanished. */
    val vanished: Int

    /**
     * "[written] of [total] written" — [total] is the count of playlists that existed at launch
     * (M), not the count selected — into the folder named [folderName] (null when the provider
     * gave no name), one [rows] entry per playlist.
     */
    data class Run(
        val written: Int,
        val total: Int,
        val folderName: String?,
        val rows: List<ExportRow>,
        override val vanished: Int,
    ) : ExportSummaryModel

    /** The run did not start: [reason] says why. */
    data class Refused(val reason: ExportRefusal, override val vanished: Int) : ExportSummaryModel

    companion object {
        /** The model of [summary]'s outcome. */
        fun of(summary: TransferSummary.Export): ExportSummaryModel = when (val outcome = summary.outcome) {
            is ExportOutcome.Refused -> Refused(outcome.reason, summary.vanished)
            is ExportOutcome.Completed -> Run(
                written = outcome.results.count { it is ExportResult.Written },
                total = outcome.results.size,
                folderName = outcome.folderName,
                rows = outcome.results.map(::rowOf),
                vanished = summary.vanished,
            )
        }

        private fun rowOf(result: ExportResult): ExportRow = when (result) {
            is ExportResult.Written -> {
                val c = result.counts
                ExportRow.Written(
                    playlistId = result.playlistId,
                    playlistName = result.playlistName,
                    fileName = result.fileName,
                    tracks = c.tracks,
                    unavailable = UnavailableKind.entries.mapNotNull { kind ->
                        val n = when (kind) {
                            UnavailableKind.THIS_DEVICE_ONLY -> c.thisDeviceOnly
                            UnavailableKind.NOT_CARRIED -> c.notCarried
                            UnavailableKind.REMOVED -> c.removed
                            UnavailableKind.MISSING -> c.missing
                        }
                        if (n > 0) UnavailableCount(kind, n) else null
                    },
                )
            }
            is ExportResult.Failed -> ExportRow.Failed(result.playlistId, result.playlistName, result.reason)
        }
    }
}

/** One non-zero detail under a created playlist in an import summary, in this order. */
sealed interface ImportDetail {
    /** [count] entries came in as Ghosts (tracks this device could not name). */
    data class Ghosts(val count: Int) : ImportDetail

    /** [count] Ghosts recovered as library songs (heals). */
    data class Healed(val count: Int) : ImportDetail

    /** The file was not UTF-8; [encoding] is what it was read as. */
    data class NonUtf8Encoding(val encoding: M3uTextDecoder.Encoding) : ImportDetail

    /**
     * [count] relative-path tracks met while the file's folder maps to no real path; some may still
     * have matched by unique file name.
     */
    data class RelativeUnmapped(val count: Int) : ImportDetail
}

/** One picked file's line in an import summary, in pick order. */
sealed interface ImportRow {
    /** The picked file's display name, when known. */
    val sourceName: String?

    /** Created as [playlistName] (the name it finally carries) under [playlistId]; [details] are the non-zero ones only. */
    data class Created(
        override val sourceName: String?,
        val playlistId: String,
        val playlistName: String,
        val details: List<ImportDetail>,
    ) : ImportRow

    /** Not imported: the typed [reason] is the verdict. */
    data class Failed(override val sourceName: String?, val reason: ImportFailure) : ImportRow
}

/**
 * The import summary: one [rows] entry per picked file — the verdict first (created, or
 * the typed failure), then only the non-zero details. [navigateToPlaylistId] is the created
 * playlist's id **only when exactly one playlist was created**; with none or several the
 * listener stays on the list.
 */
data class ImportSummaryModel(
    val rows: List<ImportRow>,
    val created: Int,
    val total: Int,
    val navigateToPlaylistId: String?,
) {
    companion object {
        /** The model of [summary]'s outcomes. */
        fun of(summary: TransferSummary.Import): ImportSummaryModel {
            val rows = summary.outcomes.map(::rowOf)
            val createdRows = rows.filterIsInstance<ImportRow.Created>()
            return ImportSummaryModel(
                rows = rows,
                created = createdRows.size,
                total = rows.size,
                navigateToPlaylistId = createdRows.singleOrNull()?.playlistId,
            )
        }

        private fun rowOf(outcome: ImportOutcome): ImportRow = when (outcome) {
            is ImportOutcome.Failed -> ImportRow.Failed(outcome.sourceName, outcome.reason)
            is ImportOutcome.Created -> ImportRow.Created(
                sourceName = outcome.sourceName,
                playlistId = outcome.playlistId,
                playlistName = outcome.playlistName,
                details = buildList {
                    val c = outcome.counts
                    if (c.ghosts > 0) add(ImportDetail.Ghosts(c.ghosts))
                    if (c.healed > 0) add(ImportDetail.Healed(c.healed))
                    if (outcome.encoding != M3uTextDecoder.Encoding.UTF_8) add(ImportDetail.NonUtf8Encoding(outcome.encoding))
                    if (c.relativeUnmapped > 0) add(ImportDetail.RelativeUnmapped(c.relativeUnmapped))
                },
            )
        }
    }
}
