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
import com.voxmachinaaudio.player.data.m3u.M3uTextDecoder.Encoding
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TransferSummaryTexts] — every sentence of the Playlists tab's transfer summary and working line (Rite of
 * the Borne Scroll, §5.4.5, §5.5.4, §7 G2). The wording was ruled by Magos Linguistica at the G2 Veritas
 * (2026-10-28); these tests pin it so any change is deliberate, and pin the structural promises the wording
 * carries (typed failures, truthful partials, non-zero details only, failures first, the retry note beside the
 * headline). JVM-only: the strings are pure.
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 */
class TransferSummaryTextsTest {

    private fun counts(tracks: Int = 0, thisDeviceOnly: Int = 0, notCarried: Int = 0, removed: Int = 0, missing: Int = 0) =
        M3uScrollWriter.Counts(tracks, thisDeviceOnly, notCarried, removed, missing)

    private fun exportRun(vararg results: ExportResult, folder: String? = "Mixes", vanished: Int = 0) =
        TransferSummary.Export(ExportOutcome.Completed(folder, results.toList()), vanished)

    private fun written(id: String, tracks: Int = 1) = ExportResult.Written(id, "Name $id", "$id.m3u8", counts(tracks = tracks))

    private fun failed(id: String, reason: ExportFailure = ExportFailure.WRITE_FAILED) = ExportResult.Failed(id, "Name $id", reason)

    private fun created(
        source: String? = "a.m3u8",
        name: String = "Mix",
        c: M3uScrollResolver.Counts = M3uScrollResolver.Counts(resolved = 3, ghosts = 0, healed = 0, relativeUnmapped = 0),
        encoding: Encoding = Encoding.UTF_8,
    ) = ImportOutcome.Created(source, "id-$name", name, c, encoding)

    // ---- export ----

    /**
     * TA1: Renders a completed export of three playlists - one written with tracks and every unavailable kind
     *   (singular and plural counts), then one failed `FOLDER_LOST`, one failed `WRITE_FAILED` - into a named
     *   folder, and compares the title, headline, retry note, destination, each row's lead and details (in
     *   display order), and the foot notes.
     * TA2: The listener reads "The Engine wrote 1 of 3 playlists; 2 were not written." and, directly beneath it,
     *   that the failed ones stay selected for a retry; the two failures are listed BEFORE the written playlist,
     *   each with its reason; the written playlist then names its exact file and what it holds - tracks, and each
     *   kind of entry that could not be carried, in the Engine's words.
     * TA3: Preserves §5.4.5 (headline, destination, per-playlist file or failure, tracks, unavailable by kind),
     *   `charter.md` §VI.4 (nothing reported written that was not), `registry.V1` (rows elevated, title plain) and
     *   the G2 Veritas Ergonomicus P1-1 (failures first; the retry note beside the headline).
     */
    @Test
    fun `a completed export reads the headline, the retry note, failures first, then each written file`() {
        val text = TransferSummaryTexts.of(
            exportRun(
                ExportResult.Written("a", "Rock", "Rock.m3u8", counts(tracks = 5, thisDeviceOnly = 1, notCarried = 2, removed = 1, missing = 4)),
                ExportResult.Failed("b", "Jazz", ExportFailure.FOLDER_LOST),
                ExportResult.Failed("c", "Folk", ExportFailure.WRITE_FAILED),
            ),
        )

        assertEquals("Export Summary", text.title)
        assertEquals("The Engine wrote 1 of 3 playlists; 2 were not written.", text.headline)
        assertEquals("Playlists that were not written stay selected, so the export can be retried.", text.headlineNote)
        assertEquals("Destination: the folder \"Mixes\"", text.destination)
        assertEquals(
            listOf(
                SummaryEntry("Jazz", listOf("Not written: the folder could no longer be reached."), failed = true),
                SummaryEntry("Folk", listOf("Not written: the file could not be completed in this folder."), failed = true),
                SummaryEntry(
                    "Rock.m3u8",
                    listOf(
                        "5 tracks written",
                        "1 track recorded so that only this device can find it again",
                        "2 tracks recorded by title and artist alone",
                        "1 track no longer in the library, recorded without title or artist",
                        "4 tracks already unavailable, recorded as they stood",
                    ),
                    failed = false,
                ),
            ),
            text.entries,
        )
        assertEquals("the retry note is no longer a foot note", emptyList<String>(), text.notes)
    }

    /**
     * TA1: Renders a completed export whose one written playlist holds exactly ONE already-unavailable track (and,
     *   beside it, a plural count of four), and compares both unavailable lines.
     * TA2: The singular line reads "1 track already unavailable, recorded as it stood" and the plural "4 tracks
     *   already unavailable, recorded as they stood" - the pronoun agrees with the count, as it does for the
     *   neighbouring "find it again / find them again" line.
     * TA3: Preserves `registry.V1` (rows elevated, grammatical) and the G2-B Linguistica P1 (the pronoun of the
     *   MISSING line did not agree for a count of one).
     */
    @Test
    fun `the already-unavailable line agrees its pronoun with the count`() {
        val one = TransferSummaryTexts.of(exportRun(ExportResult.Written("a", "Rock", "Rock.m3u8", counts(missing = 1))))
        assertEquals("1 track already unavailable, recorded as it stood", one.entries.single().details.last())
        val many = TransferSummaryTexts.of(exportRun(ExportResult.Written("a", "Rock", "Rock.m3u8", counts(missing = 4))))
        assertEquals("4 tracks already unavailable, recorded as they stood", many.entries.single().details.last())
    }

    /**
     * TA1: Renders the export headline for a clean run of one and of fourteen playlists, for one failure among
     *   fourteen, for one failure among one, and for every one of three failing.
     * TA2: The headline is a full elevated sentence that counts correctly in the singular and plural ("1 playlist",
     *   "14 playlists") and, when something failed, says how many were not written ("1 was", "3 were") - so the
     *   listener learns the shortfall from the first line.
     * TA3: Preserves `registry.V1` (bare counts are elevated: "The Engine wrote ..."), §5.4.5 (N of M) and the
     *   Linguistica ruling of the G2 Veritas; the failure clause is the G2-A fold's own draft in that register.
     */
    @Test
    fun `the export headline is a sentence, agrees in number, and names the shortfall`() {
        fun headline(vararg results: ExportResult) = TransferSummaryTexts.of(exportRun(*results)).headline

        assertEquals("The Engine wrote 1 of 1 playlist.", headline(written("a")))
        assertEquals(
            "The Engine wrote 14 of 14 playlists.",
            headline(*Array(14) { written("p$it") }),
        )
        assertEquals(
            "The Engine wrote 13 of 14 playlists; 1 was not written.",
            headline(*Array(13) { written("p$it") }, failed("x")),
        )
        assertEquals("The Engine wrote 0 of 1 playlist; 1 was not written.", headline(failed("x")))
        assertEquals(
            "The Engine wrote 0 of 3 playlists; 3 were not written.",
            headline(failed("x"), failed("y"), failed("z")),
        )
    }

    /**
     * TA1: Renders a completed export whose results interleave written and failed playlists
     *   (`[written a, failed b, written c, failed d]`) and a fully written one, and compares the order of the leads
     *   and the presence of the retry note.
     * TA2: Whatever order the playlists were written in, the ones that were not written are shown first (in the
     *   order they were tried) and the written ones follow (in theirs); a run with no failure has no retry note,
     *   so nothing implies a retry is owed.
     * TA3: Preserves the G2 Veritas Ergonomicus P1-1 (the summary must not bury failures) and the model contract
     *   that `ExportSummaryModel` rows keep transfer order (the lift is this layer's alone); `ExportSelection`
     *   reads the outcome, never this order.
     */
    @Test
    fun `failed export rows come first in a stable order and a clean run has no retry note`() {
        val mixed = TransferSummaryTexts.of(exportRun(written("a"), failed("b"), written("c"), failed("d")))
        assertEquals(listOf("Name b", "Name d", "a.m3u8", "c.m3u8"), mixed.entries.map { it.lead })
        assertEquals(listOf(true, true, false, false), mixed.entries.map { it.failed })
        assertEquals(TransferSummaryTexts.RETRY_NOTE, mixed.headlineNote)

        val clean = TransferSummaryTexts.of(exportRun(written("a"), written("b")))
        assertNull(clean.headlineNote)
        assertEquals(listOf("a.m3u8", "b.m3u8"), clean.entries.map { it.lead })
    }

    /**
     * TA1: Renders a fully written export with a null folder name and a count of one track, and one with two
     *   vanished playlists and one vanished playlist.
     * TA2: When the provider gave no folder name the dialog does not invent one; when selected playlists were
     *   deleted before the export began, the dialog says so and says they are not in the count - "N of M" never
     *   silently shrinks.
     * TA3: Preserves S14 (vanished playlists are surfaced, never silently dropped from M) and §VI.4 (no invented
     *   figure); with nothing failed, no retry note.
     */
    @Test
    fun `no folder name is invented, vanished playlists are named, and a clean run has no retry note`() {
        val clean = TransferSummaryTexts.of(
            exportRun(ExportResult.Written("a", "Rock", "Rock.m3u8", counts(tracks = 1)), folder = null, vanished = 2),
        )
        assertNull(clean.destination)
        assertNull(clean.headlineNote)
        assertEquals(listOf("1 track written"), clean.entries.single().details)
        assertEquals(
            listOf("2 selected playlists no longer existed when the export began and are not counted above."),
            clean.notes,
        )

        val one = TransferSummaryTexts.of(exportRun(ExportResult.Written("a", "Rock", "Rock.m3u8", counts()), vanished = 1))
        assertEquals(listOf("1 selected playlist no longer existed when the export began and is not counted above."), one.notes)
        assertEquals(emptyList<String>(), TransferSummaryTexts.of(exportRun(ExportResult.Written("a", "R", "R.m3u8", counts()))).notes)
    }

    /**
     * TA1: Renders a refused export for each refusal, with and without vanished playlists.
     * TA2: A folder that could not be read, or an Engine that has not yet gathered its library and playlists, says so
     *   in the first clause and that nothing was written - "export again once the Engine has finished", never a blame
     *   of the phone or the storage.
     * TA3: Preserves §5.4.3 (`FOLDER_UNREADABLE` typed), §5.6 (`NOT_READY` typed, never silence) and `registry.V2`
     *   (the fact lands first).
     */
    @Test
    fun `a refused export names its typed reason and that nothing was written`() {
        val unreadable = TransferSummaryTexts.of(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE), 0))
        assertEquals("The chosen folder could not be read, so nothing was written. Choose it again, or another folder.", unreadable.headline)
        assertEquals(emptyList<SummaryEntry>(), unreadable.entries)
        assertEquals(emptyList<String>(), unreadable.notes)
        assertNull(unreadable.headlineNote)

        val notReady = TransferSummaryTexts.of(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), 1))
        assertEquals(
            "The Engine has not yet gathered its library and playlists, so nothing was written. Export again once the Engine has finished.",
            notReady.headline,
        )
        assertEquals(1, notReady.notes.size)
    }

    // ---- import ----

    /**
     * TA1: Renders an import of four files - a clean Created, a Created with every detail (ghosts, a heal, a
     *   UTF-16 encoding, relative-unmapped), a Created with an unnamed source, and a failed one listed LAST in pick
     *   order - and compares the headline and each row in display order.
     * TA2: The headline says "The Engine imported 3 of 4 files."; the file that failed is listed first; then per
     *   file the verdict leads ("Created ...") and only the details that are non-zero follow, so a clean import is
     *   one quiet line and a messy one says exactly what could not be matched, in words that are also true of a
     *   track that still exists on this device.
     * TA3: Preserves §5.5.4 ("the verdict first ... then only the non-zero details"), §VI.4, `registry.V1` and the
     *   G2 Veritas Ergonomicus P1-1 (failures first) and Linguistica's Ghosts-detail ruling (true for NOT_CARRIED).
     */
    @Test
    fun `an import reads failures first, then each verdict with only its non-zero details`() {
        val summary = TransferSummary.Import(
            listOf(
                created("clean.m3u8", "Clean"),
                created(
                    "messy.m3u8", "Messy",
                    M3uScrollResolver.Counts(resolved = 4, ghosts = 2, healed = 1, relativeUnmapped = 3),
                    Encoding.UTF_16LE,
                ),
                created(null, "Anon", M3uScrollResolver.Counts(1, 1, 2, 0), Encoding.WINDOWS_1252),
                ImportOutcome.Failed("bad.m3u8", ImportFailure.UNREADABLE),
            ),
        )
        val text = TransferSummaryTexts.of(summary)

        assertEquals("Import Summary", text.title)
        assertEquals("The Engine imported 3 of 4 files.", text.headline)
        assertNull(text.destination)
        assertNull(text.headlineNote)
        assertEquals(
            listOf(
                SummaryEntry("Not imported: bad.m3u8", listOf("The file could not be read."), failed = true),
                SummaryEntry("Created \"Clean\"", listOf("From clean.m3u8"), failed = false),
                SummaryEntry(
                    "Created \"Messy\"",
                    listOf(
                        "From messy.m3u8",
                        "2 tracks could not be matched to this library and are kept as unavailable",
                        "1 unavailable track in the file matched a library song",
                        "The file was not UTF-8; it was read as UTF-16 (little-endian).",
                        "3 tracks given as relative paths could not be followed, because the folder holding the playlist file " +
                            "cannot be matched to a place on this device; a track whose file name is unique in the " +
                            "library is still matched by name",
                    ),
                    failed = false,
                ),
                SummaryEntry(
                    "Created \"Anon\"",
                    listOf(
                        "1 track could not be matched to this library and is kept as unavailable",
                        "2 unavailable tracks in the file matched library songs",
                        "The file was not UTF-8; it was read as Windows-1252.",
                    ),
                    failed = false,
                ),
            ),
            text.entries,
        )
    }

    /**
     * TA1: Renders the import headline for one file and for none created of two, and an import whose failed and
     *   created files interleave (`[created a, failed b, created c, failed d]`); plus a Created file with exactly
     *   one relative-unmapped track.
     * TA2: The headline counts "file" and "files" correctly; failed files lead in pick order and created ones
     *   follow in theirs; a single relative path reads in the singular.
     * TA3: Preserves `registry.V1`, the G2 Veritas Ergonomicus P1-1 (the import summary also puts failures first),
     *   and the model contract that `ImportSummaryModel` rows keep pick order.
     */
    @Test
    fun `the import headline agrees in number and failed files lead in a stable order`() {
        fun headline(vararg o: ImportOutcome) = TransferSummaryTexts.of(TransferSummary.Import(o.toList())).headline

        assertEquals("The Engine imported 1 of 1 file.", headline(created()))
        assertEquals(
            "The Engine imported 0 of 2 files.",
            headline(ImportOutcome.Failed("x", ImportFailure.NO_ENTRIES), ImportOutcome.Failed("y", ImportFailure.NO_ENTRIES)),
        )

        val mixed = TransferSummaryTexts.of(
            TransferSummary.Import(
                listOf(
                    created("a.m3u8", "A"),
                    ImportOutcome.Failed("b.m3u8", ImportFailure.UNREADABLE),
                    created("c.m3u8", "C"),
                    ImportOutcome.Failed("d.m3u8", ImportFailure.UNREADABLE),
                ),
            ),
        )
        assertEquals(
            listOf("Not imported: b.m3u8", "Not imported: d.m3u8", "Created \"A\"", "Created \"C\""),
            mixed.entries.map { it.lead },
        )

        val single = TransferSummaryTexts.of(
            TransferSummary.Import(listOf(created(c = M3uScrollResolver.Counts(0, 1, 0, 1)))),
        )
        assertEquals(
            "1 track given as a relative path could not be followed, because the folder holding the playlist file cannot be " +
                "matched to a place on this device; a track whose file name is unique in the library is still matched by name",
            single.entries.single().details.last(),
        )
    }

    /**
     * TA1: Renders one Failed row per `ImportFailure`, including an unnamed source.
     * TA2: Each way a file can fail to come in has its own plain sentence - not read, too large (with the limit),
     *   holds nothing, library not yet gathered (import again), could not be saved - so the listener knows whether to
     *   retry or to look at the file; a file with no known name is called "a chosen file".
     * TA3: Preserves §5.5.4 (typed failures UNREADABLE, TOO_LARGE, NO_ENTRIES, NOT_READY, WRITE_FAILED) and S17
     *   (the import `WRITE_FAILED` is its own sentence, never the export's).
     */
    @Test
    fun `every import failure has its own typed sentence`() {
        val byReason = ImportFailure.entries.associateWith { reason ->
            TransferSummaryTexts.of(TransferSummary.Import(listOf(ImportOutcome.Failed(null, reason)))).entries.single()
        }
        assertEquals(ImportFailure.entries.size, byReason.values.map { it.details }.distinct().size)
        byReason.values.forEach { assertEquals("Not imported: a chosen file", it.lead); assertTrue(it.failed) }
        assertEquals(
            listOf("The Engine has not yet gathered its library. Import this file again once the Engine has finished."),
            byReason.getValue(ImportFailure.NOT_READY).details,
        )
        assertEquals(listOf("The file could not be read."), byReason.getValue(ImportFailure.UNREADABLE).details)
        assertEquals(
            listOf("The file is larger than 16 MiB, more than a playlist file may hold."),
            byReason.getValue(ImportFailure.TOO_LARGE).details,
        )
        assertEquals(listOf("The file holds no tracks."), byReason.getValue(ImportFailure.NO_ENTRIES).details)
        assertEquals(listOf("The playlist could not be saved."), byReason.getValue(ImportFailure.WRITE_FAILED).details)
        assertEquals(
            "The Engine imported 0 of 1 file.",
            TransferSummaryTexts.of(TransferSummary.Import(listOf(ImportOutcome.Failed(null, ImportFailure.NO_ENTRIES)))).headline,
        )
    }

    // ---- the flat summaries ----

    /**
     * TA1: Renders the picker-unavailable summary for each kind, and the stopped-unexpectedly summary for each kind
     *   partway through (2 of 5 playlists; 0 of 1 file).
     * TA2: A system picker that cannot open says nothing was written or imported; a run that died partway says how
     *   many items had finished, that those stand as left, that the one in progress may be incomplete and the rest
     *   were not attempted - the truth of a partial, not a reassurance.
     * TA3: Preserves S16 (picker unavailable typed), S3/S13 (a throwing run lands as a truthful partial) and
     *   `charter.md` §VI.4.
     */
    @Test
    fun `the picker and a run stopped partway each say exactly what is known`() {
        assertEquals(
            "The system folder picker could not be opened, so nothing was written.",
            TransferSummaryTexts.of(TransferSummary.PickerUnavailable(TransferKind.EXPORT)).headline,
        )
        assertEquals(
            "The system file picker could not be opened, so nothing was imported.",
            TransferSummaryTexts.of(TransferSummary.PickerUnavailable(TransferKind.IMPORT)).headline,
        )
        assertEquals(
            "The export stopped unexpectedly after 2 of 5 playlists. Those already finished stand as they were left; " +
                "the one in progress may be incomplete, and the rest were not attempted.",
            TransferSummaryTexts.of(TransferSummary.StoppedUnexpectedly(TransferKind.EXPORT, 2, 5)).headline,
        )
        assertEquals(
            "The import stopped unexpectedly after 0 of 1 file. Playlists already created stand as they were left; " +
                "the one in progress may or may not have been created, and the rest were not attempted.",
            TransferSummaryTexts.of(TransferSummary.StoppedUnexpectedly(TransferKind.IMPORT, 0, 1)).headline,
        )
        assertEquals("Export Summary", TransferSummaryTexts.of(TransferSummary.PickerUnavailable(TransferKind.EXPORT)).title)
        assertEquals("Import Summary", TransferSummaryTexts.of(TransferSummary.StoppedUnexpectedly(TransferKind.IMPORT, 0, 1)).title)
    }

    /**
     * TA1: Renders the stopped-unexpectedly summary where every item had finished (`finished == total`: 5 of 5, 1 of
     *   1; and 3 of 3 imported files), and where there was nothing to process (`total == 0`), for each kind; and
     *   asserts none of them claims an item "in progress" or "not attempted".
     * TA2: A run that died after its last item was done does not tell the listener that "the one in progress may be
     *   incomplete" or that "the rest were not attempted" - there was none in progress and none left. It says every
     *   item had been attempted, that the outcome could not be recorded, and that what was written stands; a run
     *   that died before its first item says nothing was written.
     * TA3: Preserves S3/S13 (a truthful partial) and `charter.md` §VI.4 (no claim the facts do not carry). The
     *   wording is the G2-A fold's own draft in the Linguistica register.
     */
    @Test
    fun `a run stopped after its last item does not claim one in progress or any unattempted`() {
        fun headline(kind: TransferKind, done: Int, total: Int) =
            TransferSummaryTexts.of(TransferSummary.StoppedUnexpectedly(kind, done, total)).headline

        assertEquals(
            "The export stopped unexpectedly after all 5 playlists had been attempted, before the outcome could be recorded. " +
                "Whatever was written stands as it was left.",
            headline(TransferKind.EXPORT, 5, 5),
        )
        assertEquals(
            "The export stopped unexpectedly after its one playlist had been attempted, before the outcome could be recorded. " +
                "Whatever was written stands as it was left.",
            headline(TransferKind.EXPORT, 1, 1),
        )
        assertEquals(
            "The import stopped unexpectedly after all 3 files had been attempted, before the outcome could be recorded. " +
                "Whatever playlists were created stand as they were left.",
            headline(TransferKind.IMPORT, 3, 3),
        )
        assertEquals(
            "The import stopped unexpectedly after its one file had been attempted, before the outcome could be recorded. " +
                "Whatever playlists were created stand as they were left.",
            headline(TransferKind.IMPORT, 1, 1),
        )
        assertEquals(
            "The export stopped unexpectedly before any playlist was attempted, so nothing was written.",
            headline(TransferKind.EXPORT, 0, 0),
        )
        assertEquals(
            "The import stopped unexpectedly before any file was attempted, so nothing was imported.",
            headline(TransferKind.IMPORT, 0, 0),
        )
        listOf(headline(TransferKind.EXPORT, 5, 5), headline(TransferKind.IMPORT, 3, 3), headline(TransferKind.EXPORT, 0, 0)).forEach {
            assertFalse(it, it.contains("in progress"))
            assertFalse(it, it.contains("not attempted"))
        }
    }

    // ---- the working line and the prompt ----

    /**
     * TA1: Renders the working line for each kind at (0, 3) and (2, 3), and reads the export prompt and the
     *   confirm label.
     * TA2: While bytes are written the listener sees "Exporting 2 of 3" (or "Importing 2 of 3") in place of the
     *   buttons; before choosing a folder the prompt tells them to tap the playlists below, tap Export, and pick a
     *   folder of their own because Android 11 and later refuses the storage root and Download.
     * TA3: Preserves §5.4.2 (the plain prompt line) and §5.4.4 (the working state); `registry.V4` (a status readout
     *   beside a control stays plain); the Linguistica ruling of the G2 Veritas (the Android 11 qualifier, and
     *   "below" - the manual cards sit under the sticky header).
     */
    @Test
    fun `the working line and the export prompt read as ruled`() {
        assertEquals("Exporting 0 of 3", TransferSummaryTexts.working(TransferKind.EXPORT, TransferState.Working(0, 3)))
        assertEquals("Exporting 2 of 3", TransferSummaryTexts.working(TransferKind.EXPORT, TransferState.Working(2, 3)))
        assertEquals("Importing 2 of 3", TransferSummaryTexts.working(TransferKind.IMPORT, TransferState.Working(2, 3)))
        assertEquals("Close", TransferSummaryTexts.CONFIRM_LABEL)
        assertEquals(
            "Tap the playlists below to choose those to be exported, then tap Export and pick a folder, preferably one of " +
                "your own: Android 11 and later does not allow the storage root or the Download folder to be chosen.",
            TransferSummaryTexts.EXPORT_PROMPT,
        )
    }

    // ---- standing copy rules ----

    /**
     * TA1: Renders every summary shape the dialog can show - every export refusal and failure, every import
     *   failure, every unavailable kind and import detail, both flat summaries partway, after the last item and
     *   before the first, and the singular and plural forms - and scans every string.
     * TA2: No line the listener reads uses the banned word "honest", a Warhammer or Mechanicus term, a casual
     *   contraction, or blames the phone, the device hardware or the storage; every line is non-blank.
     * TA3: Preserves `registry.V3` (no Mechanicus lexicon in user-visible text), the standing "never the word
     *   honest" and "never blame the hardware or the phone" rules, and `feedback_no_casual_register_in_copy_and_voice`.
     */
    @Test
    fun `no drafted line uses a banned word, a contraction, or blames the hardware`() {
        val summaries = buildList {
            ExportRefusal.entries.forEach { add(TransferSummary.Export(ExportOutcome.Refused(it), 1)) }
            add(
                exportRun(
                    ExportResult.Written("a", "A", "A.m3u8", counts(tracks = 1, thisDeviceOnly = 1, notCarried = 1, removed = 1, missing = 1)),
                    ExportResult.Written("a2", "A2", "A2.m3u8", counts(tracks = 2, thisDeviceOnly = 2, notCarried = 2, removed = 2, missing = 2)),
                    *ExportFailure.entries.map { ExportResult.Failed("f-$it", "F", it) }.toTypedArray(),
                    vanished = 3,
                ),
            )
            add(exportRun(ExportResult.Failed("only", "Only", ExportFailure.WRITE_FAILED), vanished = 1))
            add(
                TransferSummary.Import(
                    ImportFailure.entries.map { ImportOutcome.Failed("x", it) } +
                        ImportOutcome.Failed(null, ImportFailure.TOO_LARGE) +
                        Encoding.entries.map { created("e", "E", M3uScrollResolver.Counts(1, 1, 1, 1), it) } +
                        created("many", "Many", M3uScrollResolver.Counts(5, 5, 5, 5), Encoding.UTF_8),
                ),
            )
            TransferKind.entries.forEach {
                add(TransferSummary.PickerUnavailable(it))
                add(TransferSummary.StoppedUnexpectedly(it, 1, 2))
                add(TransferSummary.StoppedUnexpectedly(it, 2, 2))
                add(TransferSummary.StoppedUnexpectedly(it, 1, 1))
                add(TransferSummary.StoppedUnexpectedly(it, 0, 0))
            }
        }
        val lines = summaries.flatMap { s ->
            val t = TransferSummaryTexts.of(s)
            listOf(t.title, t.headline) + listOfNotNull(t.headlineNote, t.destination) +
                t.entries.flatMap { listOf(it.lead) + it.details } + t.notes
        } + TransferSummaryTexts.EXPORT_PROMPT +
            TransferKind.entries.map { TransferSummaryTexts.working(it, TransferState.Working(1, 2)) }

        val banned = listOf(
            "honest", "omnissiah", "mechanicus", "archmagos", "machine god", "machine-god", "heretic", "emperor", "forge",
            "n't", "gonna", "wanna", "oops", "sorry", "your phone", "your device", "hardware", "your storage",
        )
        lines.forEach { line ->
            assertFalse("blank line", line.isBlank())
            banned.forEach { word -> assertFalse("'$line' contains '$word'", line.contains(word, ignoreCase = true)) }
        }
    }
}
