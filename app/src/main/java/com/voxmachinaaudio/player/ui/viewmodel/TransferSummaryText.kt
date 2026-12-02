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

import com.voxmachinaaudio.player.data.m3u.M3uLimits
import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter.UnavailableKind
import com.voxmachinaaudio.player.data.m3u.M3uTextDecoder
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure

/**
 * One line group of the transfer-summary dialog: a [lead] (the verdict or the file name) and the
 * [details] beneath it. [failed] marks a row the transfer did not carry out, so the dialog can set
 * it apart.
 */
data class SummaryEntry(val lead: String, val details: List<String>, val failed: Boolean)

/**
 * Everything the shared summary dialog says, as plain strings — the user-facing copy, drawn from the structured models
 * ([ExportSummaryModel], [ImportSummaryModel]) and the flat summaries. [title] is the dialog's
 * plain title; [headline] is the headline statement; [headlineNote] is the line that must be read
 * WITH the headline and so sits directly beneath it (the export's retry note), when there is one;
 * [destination] is the export's folder line, when there is one; [entries] are the per-playlist or
 * per-file rows, FAILED ROWS FIRST (a failure is what the listener must act on, so it is never
 * buried beneath the successes); [notes] close the dialog.
 */
data class TransferSummaryText(
    val title: String,
    val headline: String,
    val destination: String?,
    val entries: List<SummaryEntry>,
    val notes: List<String>,
    val headlineNote: String? = null,
)

/**
 * The words of the Playlists tab's transfer: the summary dialog ([of]) and the working line
 * ([working]). Pure, so every sentence is pinned by a JVM test and the Compose layer carries no
 * copy of its own.
 *
 * Register (`registry.V1`): the dialog TITLE is navigation and plain; the headline, the rows, the
 * failures and the notes are explanatory and elevated in the Engine's voice; the working line is a
 * status readout beside a control and plain (`registry.V4`).
 *
 * **Display order is decided here, not in the models.** [ExportSummaryModel] and
 * [ImportSummaryModel] keep their rows in transfer order (their tests pin it); this layer lifts the
 * failed rows to the top, stably. The selection retention (`ExportSelection.afterSummaryDismissed`)
 * reads the transfer outcome, never this order.
 */
object TransferSummaryTexts {

    /** The dialog's one confirm button. */
    const val CONFIRM_LABEL = "Close"

    /**
     * The prompt under the export selection header: choose, then pick a folder of your own.
     * "Below" is the manual playlist cards under the sticky header (BIT-PERFECT and the Augury
     * shelf sit above it); the Android 11 qualifier is the platform fact (`minSdk` 29).
     */
    const val EXPORT_PROMPT =
        "Tap the playlists below to choose those to be exported, then tap Export and pick a folder, " +
            "preferably one of your own: Android 11 and later does not allow the storage root or the " +
            "Download folder to be chosen."

    /** The status readout that replaces the action row while a transfer is Working. */
    fun working(kind: TransferKind, state: TransferState.Working): String = when (kind) {
        TransferKind.EXPORT -> "Exporting ${state.done} of ${state.total}"
        TransferKind.IMPORT -> "Importing ${state.done} of ${state.total}"
    }

    /** The dialog text for [summary]. */
    fun of(summary: TransferSummary): TransferSummaryText = when (summary) {
        is TransferSummary.Export -> exportText(summary)
        is TransferSummary.Import -> importText(summary)
        is TransferSummary.PickerUnavailable -> flat(
            summary.kind,
            when (summary.kind) {
                TransferKind.EXPORT -> "The system folder picker could not be opened, so nothing was written."
                TransferKind.IMPORT -> "The system file picker could not be opened, so nothing was imported."
            },
        )
        is TransferSummary.StoppedUnexpectedly -> flat(summary.kind, stoppedHeadline(summary))
    }

    /**
     * What a run that died on an unexpected throw can truthfully say. Three cases, by how far it got:
     * - **nothing to process** (`total <= 0`): it died before any item, so nothing was written;
     * - **every item finished** (`finished >= total`): nothing was in progress and nothing is left
     *   unattempted — the individual outcomes are what is lost, not any item;
     * - **partway**: those finished stand, the one in progress may be incomplete, the rest were not
     *   attempted.
     */
    private fun stoppedHeadline(summary: TransferSummary.StoppedUnexpectedly): String {
        val finished = summary.finished
        val total = summary.total
        return when (summary.kind) {
            TransferKind.EXPORT -> when {
                total <= 0 ->
                    "The export stopped unexpectedly before any playlist was attempted, so nothing was written."
                finished >= total ->
                    "The export stopped unexpectedly after ${if (total == 1) "its one playlist" else "all $total playlists"} " +
                        "had been attempted, before the outcome could be recorded. Whatever was written stands as it was left."
                else ->
                    "The export stopped unexpectedly after $finished of " +
                        "${noun(total, "playlist", "playlists")}. Those already finished stand as they " +
                        "were left; the one in progress may be incomplete, and the rest were not attempted."
            }
            TransferKind.IMPORT -> when {
                total <= 0 ->
                    "The import stopped unexpectedly before any file was attempted, so nothing was imported."
                finished >= total ->
                    "The import stopped unexpectedly after ${if (total == 1) "its one file" else "all $total files"} " +
                        "had been attempted, before the outcome could be recorded. " +
                        "Whatever playlists were created stand as they were left."
                else ->
                    "The import stopped unexpectedly after $finished of " +
                        "${noun(total, "file", "files")}. Playlists already created stand as they " +
                        "were left; the one in progress may or may not have been created, and the rest were " +
                        "not attempted."
            }
        }
    }

    private fun title(kind: TransferKind): String = when (kind) {
        TransferKind.EXPORT -> "Export Summary"
        TransferKind.IMPORT -> "Import Summary"
    }

    private fun flat(kind: TransferKind, headline: String) =
        TransferSummaryText(title(kind), headline, destination = null, entries = emptyList(), notes = emptyList())


    private fun exportText(summary: TransferSummary.Export): TransferSummaryText {
        val notes = ArrayList<String>()
        when (val model = ExportSummaryModel.of(summary)) {
            is ExportSummaryModel.Refused -> {
                vanishedNote(model.vanished)?.let(notes::add)
                return TransferSummaryText(
                    title(TransferKind.EXPORT),
                    headline = when (model.reason) {
                        ExportRefusal.FOLDER_UNREADABLE ->
                            "The chosen folder could not be read, so nothing was written. Choose it again, or another folder."
                        ExportRefusal.NOT_READY ->
                            "The Engine has not yet gathered its library and playlists, so nothing was written. Export again once the Engine has finished."
                    },
                    destination = null,
                    entries = emptyList(),
                    notes = notes,
                )
            }
            is ExportSummaryModel.Run -> {
                vanishedNote(model.vanished)?.let(notes::add)
                val failed = model.rows.count { it is ExportRow.Failed }
                return TransferSummaryText(
                    title(TransferKind.EXPORT),
                    headline = exportHeadline(model.written, model.total, failed),
                    destination = model.folderName?.let { "Destination: the folder \"$it\"" },
                    // Failures first (stable): what the listener must act on is never buried.
                    entries = model.rows.sortedBy { it !is ExportRow.Failed }.map(::exportEntry),
                    notes = notes,
                    headlineNote = if (failed > 0) RETRY_NOTE else null,
                )
            }
        }
    }

    /** The export's retry note: it sits directly beneath the headline when any playlist failed. */
    internal const val RETRY_NOTE = "Playlists that were not written stay selected, so the export can be retried."

    private fun exportHeadline(written: Int, total: Int, failed: Int): String {
        val base = "The Engine wrote $written of ${noun(total, "playlist", "playlists")}"
        return if (failed > 0) "$base; ${if (failed == 1) "1 was" else "$failed were"} not written." else "$base."
    }

    private fun exportEntry(row: ExportRow): SummaryEntry = when (row) {
        is ExportRow.Written -> SummaryEntry(
            lead = row.fileName,
            details = buildList {
                add("${noun(row.tracks, "track", "tracks")} written")
                row.unavailable.forEach { add(unavailableLine(it)) }
            },
            failed = false,
        )
        is ExportRow.Failed -> SummaryEntry(
            lead = row.playlistName,
            details = listOf(
                when (row.reason) {
                    ExportFailure.FOLDER_LOST -> "Not written: the folder could no longer be reached."
                    ExportFailure.WRITE_FAILED -> "Not written: the file could not be completed in this folder."
                },
            ),
            failed = true,
        )
    }

    private fun unavailableLine(entry: UnavailableCount): String {
        val tracks = noun(entry.count, "track", "tracks")
        return when (entry.kind) {
            UnavailableKind.THIS_DEVICE_ONLY ->
                "$tracks recorded so that only this device can find ${if (entry.count == 1) "it" else "them"} again"
            UnavailableKind.NOT_CARRIED -> "$tracks recorded by title and artist alone"
            UnavailableKind.REMOVED -> "$tracks no longer in the library, recorded without title or artist"
            UnavailableKind.MISSING -> "$tracks already unavailable, recorded as ${if (entry.count == 1) "it" else "they"} stood"
        }
    }

    private fun vanishedNote(vanished: Int): String? = when {
        vanished <= 0 -> null
        vanished == 1 -> "1 selected playlist no longer existed when the export began and is not counted above."
        else -> "$vanished selected playlists no longer existed when the export began and are not counted above."
    }


    private fun importText(summary: TransferSummary.Import): TransferSummaryText {
        val model = ImportSummaryModel.of(summary)
        return TransferSummaryText(
            title(TransferKind.IMPORT),
            headline = "The Engine imported ${model.created} of ${noun(model.total, "file", "files")}.",
            destination = null,
            // Failures first (stable), as in the export summary.
            entries = model.rows.sortedBy { it !is ImportRow.Failed }.map(::importEntry),
            notes = emptyList(),
        )
    }

    private fun importEntry(row: ImportRow): SummaryEntry = when (row) {
        is ImportRow.Created -> SummaryEntry(
            lead = "Created \"${row.playlistName}\"",
            details = buildList {
                row.sourceName?.let { add("From $it") }
                row.details.forEach { add(importDetailLine(it)) }
            },
            failed = false,
        )
        is ImportRow.Failed -> SummaryEntry(
            lead = "Not imported: ${row.sourceName ?: "a chosen file"}",
            details = listOf(
                when (row.reason) {
                    ImportFailure.NOT_READY ->
                        "The Engine has not yet gathered its library. Import this file again once the Engine has finished."
                    ImportFailure.UNREADABLE -> "The file could not be read."
                    ImportFailure.TOO_LARGE ->
                        "The file is larger than ${M3uLimits.MAX_BYTES / (1024 * 1024)} MiB, more than a playlist file may hold."
                    ImportFailure.NO_ENTRIES -> "The file holds no tracks."
                    ImportFailure.WRITE_FAILED -> "The playlist could not be saved."
                },
            ),
            failed = true,
        )
    }

    private fun importDetailLine(detail: ImportDetail): String = when (detail) {
        is ImportDetail.Ghosts ->
            "${noun(detail.count, "track", "tracks")} could not be matched to this library and " +
                "${if (detail.count == 1) "is" else "are"} kept as unavailable"
        is ImportDetail.Healed ->
            "${noun(detail.count, "unavailable track", "unavailable tracks")} in the file " +
                if (detail.count == 1) "matched a library song" else "matched library songs"
        is ImportDetail.NonUtf8Encoding -> "The file was not UTF-8; it was read as ${encodingName(detail.encoding)}."
        // `relativeUnmapped` counts every relative-path track met while the file's folder mapped to no
        // place — including one that step 5 of the resolver then matched by a unique file name
        // (M3uScrollResolver.resolveTrack). So the line says the path could not be FOLLOWED (true of
        // all of them), never that the track could not be located, and names the by-name match.
        is ImportDetail.RelativeUnmapped ->
            "${noun(detail.count, "track", "tracks")} given as ${if (detail.count == 1) "a relative path" else "relative paths"} " +
                "could not be followed, because the folder holding the playlist file cannot be matched to a place on " +
                "this device; a track whose file name is unique in the library is still matched by name"
    }

    private fun encodingName(encoding: M3uTextDecoder.Encoding): String = when (encoding) {
        M3uTextDecoder.Encoding.UTF_8 -> "UTF-8"
        M3uTextDecoder.Encoding.UTF_16LE -> "UTF-16 (little-endian)"
        M3uTextDecoder.Encoding.UTF_16BE -> "UTF-16 (big-endian)"
        M3uTextDecoder.Encoding.WINDOWS_1252 -> "Windows-1252"
    }

    private fun noun(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"
}
