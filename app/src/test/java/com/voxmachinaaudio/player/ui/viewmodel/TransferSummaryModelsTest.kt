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

import com.voxmachinaaudio.player.data.m3u.M3uScrollResolver
import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter
import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter.UnavailableKind
import com.voxmachinaaudio.player.data.m3u.M3uTextDecoder.Encoding
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ExportSummaryModel] and [ImportSummaryModel] — the pure row models behind the shared transfer-summary
 * dialog (Rite of the Borne Scroll, §5.4.5, §5.5.4, §7 G2 Tests "the summary models"; S9, S10, S14).
 * JVM-only: the models carry no string, so every assertion is on data. The two flat summaries
 * (picker unavailable, stopped unexpectedly) need no model; the facade suite pins them.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md`.
 */
class TransferSummaryModelsTest {

    private fun counts(tracks: Int = 0, thisDeviceOnly: Int = 0, notCarried: Int = 0, removed: Int = 0, missing: Int = 0) =
        M3uScrollWriter.Counts(tracks, thisDeviceOnly, notCarried, removed, missing)

    private fun written(id: String, tracks: Int, c: M3uScrollWriter.Counts = counts(tracks)) =
        ExportResult.Written(id, "Name $id", "Name $id.m3u8", c)

    private fun export(vararg results: ExportResult, folder: String? = "Mixes", vanished: Int = 0) =
        TransferSummary.Export(ExportOutcome.Completed(folder, results.toList()), vanished)

    // ---- export ----

    /**
     * TA1: Builds the model of a completed export of three playlists — two written (one with every unavailable
     *   kind, one with none) and one failed — and compares the headline counts, folder, and each row.
     * TA2: The summary can say "2 of 3 written" into the named folder, then for each playlist its file name or
     *   why it failed, how many tracks went in, and how many entries could not be carried, by kind — so the
     *   listener learns exactly what the file holds and what it does not.
     * TA3: Preserves §5.4.5 (headline N of M, destination, per-playlist file or failure, tracks, unavailable by
     *   kind), §5.2 (the four kinds) and `charter.md` §VI.4 (nothing reported written that was not).
     */
    @Test
    fun `a completed export reports N of M, the folder and one row per playlist with kind tallies`() {
        val model = ExportSummaryModel.of(
            export(
                written("a", 5, counts(tracks = 5, thisDeviceOnly = 1, notCarried = 2, removed = 3, missing = 4)),
                ExportResult.Failed("b", "Name b", ExportFailure.WRITE_FAILED),
                written("c", 2),
            ),
        ) as ExportSummaryModel.Run

        assertEquals(2, model.written)
        assertEquals(3, model.total)
        assertEquals("Mixes", model.folderName)
        assertEquals(0, model.vanished)
        assertEquals(
            listOf(
                ExportRow.Written(
                    "a", "Name a", "Name a.m3u8", 5,
                    listOf(
                        UnavailableCount(UnavailableKind.THIS_DEVICE_ONLY, 1),
                        UnavailableCount(UnavailableKind.NOT_CARRIED, 2),
                        UnavailableCount(UnavailableKind.REMOVED, 3),
                        UnavailableCount(UnavailableKind.MISSING, 4),
                    ),
                ),
                ExportRow.Failed("b", "Name b", ExportFailure.WRITE_FAILED),
                ExportRow.Written("c", "Name c", "Name c.m3u8", 2, emptyList()),
            ),
            model.rows,
        )
    }

    /**
     * TA1: Builds the model of an export where only some unavailable kinds are non-zero, and of one whose results
     *   are all failures, with an unnamed folder.
     * TA2: A playlist with only removed songs says only that; an export where nothing was written reads "0 of N"
     *   with every playlist's reason, and a folder the provider would not name is reported as unnamed rather
     *   than invented.
     * TA3: Preserves §5.4.5 and §VI.4 (the model never invents a figure or a name the outcome did not carry).
     */
    @Test
    fun `only non-zero unavailable kinds appear and nothing is invented for an unnamed folder`() {
        val partial = ExportSummaryModel.of(
            export(written("a", 1, counts(tracks = 1, removed = 2))),
        ) as ExportSummaryModel.Run
        assertEquals(
            listOf(UnavailableCount(UnavailableKind.REMOVED, 2)),
            (partial.rows.single() as ExportRow.Written).unavailable,
        )

        val none = ExportSummaryModel.of(
            export(
                ExportResult.Failed("a", "A", ExportFailure.FOLDER_LOST),
                ExportResult.Failed("b", "B", ExportFailure.WRITE_FAILED),
                folder = null,
            ),
        ) as ExportSummaryModel.Run
        assertEquals(0, none.written)
        assertEquals(2, none.total)
        assertNull(none.folderName)
        assertEquals(
            listOf(ExportFailure.FOLDER_LOST, ExportFailure.WRITE_FAILED),
            none.rows.map { (it as ExportRow.Failed).reason },
        )
    }

    /**
     * TA1: Builds the model of a completed export carrying `vanished = 2`, and of an empty completed run (every
     *   selected playlist vanished) with `vanished = 3`.
     * TA2: If playlists were deleted between choosing them and the folder being picked, the summary says how many
     *   no longer existed — "N of M" never quietly shrinks M — and an export in which every chosen playlist had
     *   vanished reads "0 of 0" beside that count rather than a bare success.
     * TA3: Preserves S14 (M is the count still present at launch; the summary states the vanished count) and
     *   §VI.4.
     */
    @Test
    fun `the vanished count is carried so M never shrinks silently`() {
        val some = ExportSummaryModel.of(export(written("a", 1), vanished = 2)) as ExportSummaryModel.Run
        assertEquals(2, some.vanished)
        assertEquals(1, some.total)

        val all = ExportSummaryModel.of(export(vanished = 3)) as ExportSummaryModel.Run
        assertEquals(0, all.written)
        assertEquals(0, all.total)
        assertEquals(3, all.vanished)
    }

    /**
     * TA1: Builds the model of an export refused for FOLDER_UNREADABLE with one vanished playlist, and for NOT_READY.
     * TA2: When the chosen folder cannot be read, or the Engine is not ready, the summary says so as a typed reason —
     *   not "0 of 0 written" — and still reports any vanished playlists.
     * TA3: Preserves S6/S17 (typed run-level refusals, never silence) and S14.
     */
    @Test
    fun `a refused export is a typed refusal not a zero-of-zero run`() {
        val unreadable = ExportSummaryModel.of(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE), vanished = 1),
        )
        assertEquals(ExportSummaryModel.Refused(ExportRefusal.FOLDER_UNREADABLE, 1), unreadable)
        val notReady = ExportSummaryModel.of(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0),
        )
        assertEquals(ExportSummaryModel.Refused(ExportRefusal.NOT_READY, 0), notReady)
    }

    // ---- import ----

    private fun created(
        name: String,
        id: String,
        source: String? = "$name.m3u8",
        ghosts: Int = 0,
        healed: Int = 0,
        unmapped: Int = 0,
        encoding: Encoding = Encoding.UTF_8,
    ) = ImportOutcome.Created(source, id, name, M3uScrollResolver.Counts(resolved = 9, ghosts = ghosts, healed = healed, relativeUnmapped = unmapped), encoding)

    /**
     * TA1: Builds the model of an import of four files — a clean one, one with every detail, one failed, one failed
     *   with an unnamed source — and compares the rows and counts.
     * TA2: The summary lists each picked file with its verdict first — the playlist it became under its final name,
     *   or the typed reason it did not — then only the details that are not zero: unmatched tracks, tracks recovered,
     *   a file that was not UTF-8, relative paths that could not be placed. A clean file shows no details at all.
     * TA3: Preserves §5.5.4 ("the verdict first ... then only the non-zero details: Ghosts, heals, a non-UTF-8
     *   encoding, unmappable relative paths") and S9.
     */
    @Test
    fun `an import lists the verdict first and only the non-zero details`() {
        val model = ImportSummaryModel.of(
            TransferSummary.Import(
                listOf(
                    created("Clean", "id1"),
                    created("Busy", "id2", ghosts = 3, healed = 2, unmapped = 4, encoding = Encoding.WINDOWS_1252),
                    ImportOutcome.Failed("big.m3u8", ImportFailure.TOO_LARGE),
                    ImportOutcome.Failed(null, ImportFailure.NO_ENTRIES),
                ),
            ),
        )
        assertEquals(2, model.created)
        assertEquals(4, model.total)
        assertEquals(
            listOf(
                ImportRow.Created("Clean.m3u8", "id1", "Clean", emptyList()),
                ImportRow.Created(
                    "Busy.m3u8", "id2", "Busy",
                    listOf(
                        ImportDetail.Ghosts(3),
                        ImportDetail.Healed(2),
                        ImportDetail.NonUtf8Encoding(Encoding.WINDOWS_1252),
                        ImportDetail.RelativeUnmapped(4),
                    ),
                ),
                ImportRow.Failed("big.m3u8", ImportFailure.TOO_LARGE),
                ImportRow.Failed(null, ImportFailure.NO_ENTRIES),
            ),
            model.rows,
        )
    }

    /**
     * TA1: Builds import models for each single non-UTF-8 encoding (UTF-16 LE and BE, Windows-1252) and for UTF-8 with
     *   only a heal count.
     * TA2: A file read as UTF-16 or Windows-1252 says so — the listener learns the text was re-decoded — while a normal
     *   UTF-8 file never mentions its encoding.
     * TA3: Preserves §5.3 ("the encoding is recorded whenever it is not UTF-8") and §5.5.4.
     */
    @Test
    fun `an encoding detail appears for every non-UTF-8 encoding and never for UTF-8`() {
        for (enc in listOf(Encoding.UTF_16LE, Encoding.UTF_16BE, Encoding.WINDOWS_1252)) {
            val row = ImportSummaryModel.of(TransferSummary.Import(listOf(created("N", "i", encoding = enc)))).rows.single()
            assertEquals(listOf<ImportDetail>(ImportDetail.NonUtf8Encoding(enc)), (row as ImportRow.Created).details)
        }
        val healedOnly = ImportSummaryModel.of(TransferSummary.Import(listOf(created("N", "i", healed = 1)))).rows.single()
        assertEquals(listOf<ImportDetail>(ImportDetail.Healed(1)), (healedOnly as ImportRow.Created).details)
    }

    /**
     * TA1: Builds import models for one created file among failures, for several created files, for none created, and for
     *   an empty outcome list; reads `navigateToPlaylistId`.
     * TA2: After one playlist is imported the Engine opens it when the summary is dismissed — even if other files in the
     *   batch failed — but after several imports, or none, the listener stays on the list.
     * TA3: Preserves §5.5.5 ("when exactly one playlist is created ... navigate to it by its returned id; when several
     *   are created: stay on the list") and S10 / §3 D9 (the id is the one the write returned).
     */
    @Test
    fun `navigation targets the created id only when exactly one playlist was created`() {
        fun nav(vararg o: ImportOutcome) = ImportSummaryModel.of(TransferSummary.Import(o.toList())).navigateToPlaylistId

        assertEquals("only", nav(ImportOutcome.Failed("x", ImportFailure.UNREADABLE), created("A", "only")))
        assertNull(nav(created("A", "i1"), created("B", "i2")))
        assertNull(nav(ImportOutcome.Failed("x", ImportFailure.UNREADABLE)))
        assertNull(nav())
    }

    /**
     * TA1: Builds import models over every [ImportFailure] value.
     * TA2: Each way a file can fail — not ready, unreadable, too large, no entries, write failed — reaches the summary as
     *   its own typed reason, distinct from the export-side write failure.
     * TA3: Preserves §5.5.4 (typed failures first) and S17 (the import and export vocabularies are separate types).
     */
    @Test
    fun `every import failure reaches its row as its own typed reason`() {
        val rows = ImportSummaryModel.of(
            TransferSummary.Import(ImportFailure.entries.map { ImportOutcome.Failed("f", it) }),
        ).rows
        assertEquals(ImportFailure.entries.toList(), rows.map { (it as ImportRow.Failed).reason })
    }
}
