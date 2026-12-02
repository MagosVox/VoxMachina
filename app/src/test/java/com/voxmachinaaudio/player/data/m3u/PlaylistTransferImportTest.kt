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

package com.voxmachinaaudio.player.data.m3u

import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.ui.viewmodel.ImportDetail
import com.voxmachinaaudio.player.ui.viewmodel.ImportRow
import com.voxmachinaaudio.player.ui.viewmodel.ImportSummaryModel
import com.voxmachinaaudio.player.ui.viewmodel.TransferSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * [PlaylistTransfer.import] — the import side of the transfer layer, over an injected source and an
 * `appendImported`-backed writer (G1). `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.3,
 * §5.5, §7 G1 Tests "Import-side PlaylistTransfer". The export side and the full round trip are in
 * the Robolectric package `data.m3u.edge` (they need a framework `Uri`).
 */
class PlaylistTransferImportTest {

    private val rock = "/storage/emulated/0/Music/Rock"
    private val library: List<LoudnessAnchorScanRow> = listOf(
        anchorRow(1, dir = rock, name = "a.flac"),
        anchorRow(2, dir = rock, name = "b.flac"),
    )

    private class FakeSource(
        private val name: String?,
        private val read: () -> BoundedRead,
        private val mapped: String? = null,
    ) : PlaylistTransfer.ImportSource {
        constructor(name: String?, text: String, mapped: String? = null) :
            this(name, { BoundedRead.Bytes(text.toByteArray(Charsets.UTF_8)) }, mapped)

        override fun displayName(): String? = name
        override fun mappedDirectory(): String? = mapped
        override fun readBounded(limit: Int): BoundedRead = read()
    }

    /** An `appendImported`-backed store, the shape the production writer will have. */
    private class FakeStore(initial: List<Playlist> = emptyList()) {
        var playlists: List<Playlist> = initial
        val calls = mutableListOf<Pair<String, List<PlaylistEntry>>>()
        val writer: suspend (String, List<PlaylistEntry>) -> Playlist = { name, entries ->
            calls += name to entries
            val (updated, created) = PlaylistRepository.appendImported(playlists, name, entries)
            playlists = updated
            created
        }
    }

    private fun transfer(rows: List<LoudnessAnchorScanRow>? = library) = PlaylistTransfer { rows }

    private fun importOne(source: PlaylistTransfer.ImportSource, store: FakeStore = FakeStore()): ImportOutcome =
        runBlocking { transfer().import(listOf(source), store.writer) }.single()

    /**
     * TA1: Imports files with a `#PLAYLIST:` line, with only a display name "Road Trip.m3u8", with a
     *   null display name, and with a `#PLAYLIST:` plus a display name.
     * TA2: An imported playlist is named by its own name line first, then by its file's name without
     *   the extension, and only then "Imported Playlist".
     * TA3: Preserves §5.3 "Naming" (`#PLAYLIST:`; `DISPLAY_NAME` without extension; "Imported Playlist").
     */
    @Test
    fun `name precedence is PLAYLIST, then display name, then the default`() {
        fun nameFor(display: String?, vararg lines: String): String =
            (importOne(FakeSource(display, lines.joinToString("\n"))) as ImportOutcome.Created).playlistName
        assertEquals("Own Name", nameFor("File.m3u8", "#PLAYLIST:Own Name", "/x.flac"))
        assertEquals("Road Trip", nameFor("Road Trip.m3u8", "#EXTM3U", "/x.flac"))
        assertEquals("Imported Playlist", nameFor(null, "/x.flac"))
        assertEquals("Imported Playlist", nameFor("   ", "/x.flac"))
    }

    /**
     * TA1: Imports sources whose reads answer Unreadable, throw, report TooLarge, hold a header only, and
     *   whose library rows / writer are not bound.
     * TA2: Every way an import can fail says which way it failed — an unreadable file, a file too large,
     *   a file with nothing to import, an app not ready — and none is silent.
     * TA3: Preserves §5.3/§5.6 typed failures `UNREADABLE`, `TOO_LARGE`, `NO_ENTRIES`, `NOT_READY` and
     *   `charter.md` §VI.4 (no result lying).
     */
    @Test
    fun `every typed failure is reported`() {
        val store = FakeStore()
        fun failure(o: ImportOutcome) = (o as ImportOutcome.Failed).reason
        assertEquals(ImportFailure.UNREADABLE, failure(importOne(FakeSource("a.m3u8", { BoundedRead.Unreadable }), store)))
        assertEquals(ImportFailure.UNREADABLE, failure(importOne(FakeSource("a.m3u8", { throw IOException("x") }), store)))
        assertEquals(ImportFailure.TOO_LARGE, failure(importOne(FakeSource("a.m3u8", { BoundedRead.TooLarge }), store)))
        assertEquals(ImportFailure.NO_ENTRIES, failure(importOne(FakeSource("a.m3u8", "#EXTM3U\n"), store)))
        assertEquals(ImportFailure.NO_ENTRIES, failure(importOne(FakeSource("a.m3u8", ""), store)))

        val noRows = runBlocking { transfer(null).import(listOf(FakeSource("n.m3u8", "/x.flac")), store.writer) }.single()
        assertEquals(ImportFailure.NOT_READY, failure(noRows))
        val noWriter = runBlocking { transfer().import(listOf(FakeSource("n.m3u8", "/x.flac")), null) }.single()
        assertEquals(ImportFailure.NOT_READY, failure(noWriter))
        assertEquals("n.m3u8", noWriter.sourceName)
        assertTrue("no failure created a playlist", store.calls.isEmpty())
    }

    /**
     * TA1: Imports three sources — good, unreadable, good — in one run.
     * TA2: One bad file in a multi-file import never costs the listener the others; each gets its own
     *   verdict, in the order picked.
     * TA3: Preserves §5.5.2 "one failure never aborts the others".
     */
    @Test
    fun `one bad file does not stop the rest`() {
        val store = FakeStore()
        val out = runBlocking {
            transfer().import(
                listOf(
                    FakeSource("one.m3u8", "#PLAYLIST:One\n$rock/a.flac"),
                    FakeSource("bad.m3u8", { BoundedRead.Unreadable }),
                    FakeSource("two.m3u8", "#PLAYLIST:Two\n$rock/b.flac"),
                ),
                store.writer,
            )
        }
        assertEquals(listOf("one.m3u8", "bad.m3u8", "two.m3u8"), out.map { it.sourceName })
        assertTrue(out[0] is ImportOutcome.Created)
        assertEquals(ImportFailure.UNREADABLE, (out[1] as ImportOutcome.Failed).reason)
        assertTrue(out[2] is ImportOutcome.Created)
        assertEquals(listOf("One", "Two"), store.playlists.map { it.name })
    }

    /**
     * TA1: Imports three sources through a writer that throws on its second call, and compares the
     *   outcomes and what the store actually holds.
     * TA2: When saving one imported playlist fails, the listener is told that one failed (and which),
     *   and the playlists before and after it are still created — one bad write never costs the others.
     * TA3: Preserves §5.5.2 "one failure never aborts the others" at the write seam, and `charter.md`
     *   §VI.4 (a failed write is reported as failed, never as created).
     */
    @Test
    fun `a throwing write fails that file only, the others are really written`() {
        val store = FakeStore()
        var calls = 0
        val flaky: suspend (String, List<PlaylistEntry>) -> Playlist = { name, entries ->
            calls++
            if (calls == 2) throw IllegalStateException("simulated DataStore failure")
            store.writer(name, entries)
        }
        val out = runBlocking {
            transfer().import(
                listOf(
                    FakeSource("one.m3u8", "#PLAYLIST:One\n$rock/a.flac"),
                    FakeSource("two.m3u8", "#PLAYLIST:Two\n$rock/b.flac"),
                    FakeSource("three.m3u8", "#PLAYLIST:Three\n$rock/a.flac"),
                ),
                flaky,
            )
        }
        assertTrue(out[0] is ImportOutcome.Created)
        val failed = out[1] as ImportOutcome.Failed
        assertEquals(ImportFailure.WRITE_FAILED, failed.reason)
        assertEquals("two.m3u8", failed.sourceName)
        assertTrue(out[2] is ImportOutcome.Created)
        assertEquals(listOf("One", "Three"), store.playlists.map { it.name })
        assertEquals(listOf("One", "Three"), out.filterIsInstance<ImportOutcome.Created>().map { it.playlistName })
    }

    /**
     * TA1: Imports one source through a writer that throws [CancellationException], and one whose
     *   library-row loader throws it.
     * TA2: Cancelling an import (leaving the screen, the app being closed) stops it; it is never
     *   swallowed into a "failed file" report that would let the run carry on.
     * TA3: Preserves structured-concurrency cancellation through the transfer layer (the ViewModel
     *   scope's cancellation reaches the loop) and §5.6 (the work is in the ViewModel scope).
     */
    @Test
    fun `cancellation from the write or the row loader propagates out of import`() {
        val store = FakeStore()
        val cancelling: suspend (String, List<PlaylistEntry>) -> Playlist = { _, _ -> throw CancellationException("stop") }
        val fromWriter = runBlocking {
            try {
                transfer().import(listOf(FakeSource("a.m3u8", "$rock/a.flac")), cancelling)
                null
            } catch (e: CancellationException) {
                e
            }
        }
        assertNotNull("a cancelled write must propagate", fromWriter)

        val fromLoader = runBlocking {
            try {
                PlaylistTransfer { throw CancellationException("stop") }
                    .import(listOf(FakeSource("a.m3u8", "$rock/a.flac")), store.writer)
                null
            } catch (e: CancellationException) {
                e
            }
        }
        assertNotNull("a cancelled row load must propagate", fromLoader)
        assertTrue("nothing was created", store.calls.isEmpty())
    }

    /** A source whose three members are each a lambda, so a test can make exactly one of them throw. */
    private class LambdaSource(
        private val name: () -> String? = { "a.m3u8" },
        private val mapped: () -> String? = { null },
        private val read: () -> BoundedRead = { BoundedRead.Bytes("/storage/emulated/0/Music/Rock/a.flac".toByteArray()) },
    ) : PlaylistTransfer.ImportSource {
        override fun displayName(): String? = name()
        override fun mappedDirectory(): String? = mapped()
        override fun readBounded(limit: Int): BoundedRead = read()
    }

    /** The [CancellationException] an import of [source] lets out, or null when the run swallowed it. */
    private fun cancellationFrom(source: PlaylistTransfer.ImportSource, store: FakeStore): CancellationException? =
        runBlocking {
            try {
                transfer().import(listOf(source), store.writer)
                null
            } catch (e: CancellationException) {
                e
            }
        }

    /**
     * TA1: Imports one source whose bounded read throws [CancellationException].
     * TA2: Cancelling an import while a picked file is being read stops it; the cancellation is never
     *   turned into an "unreadable file" report that lets the run carry on and create playlists.
     * TA3: Preserves structured-concurrency cancellation through the transfer layer (§5.6, the work is
     *   in the ViewModel scope) at the read seam, beside `UNREADABLE` for an ordinary throw.
     */
    @Test
    fun `a cancellation thrown by the bounded read propagates out of import`() {
        val store = FakeStore()
        val e = cancellationFrom(LambdaSource(read = { throw CancellationException("stop") }), store)
        assertNotNull("a cancelled read must propagate", e)
        assertTrue("nothing was created", store.calls.isEmpty())
    }

    /**
     * TA1: Imports one source whose directory mapping throws [CancellationException].
     * TA2: Cancelling an import while a file's folder is being looked up stops it; it is not read as
     *   "folder unknown" with the import carrying on and creating a playlist.
     * TA3: Preserves structured-concurrency cancellation through the transfer layer (§5.6) at the
     *   directory seam, beside the ordinary throw that only costs the relative-path step (§5.3).
     */
    @Test
    fun `a cancellation thrown by the directory mapping propagates out of import`() {
        val store = FakeStore()
        val e = cancellationFrom(LambdaSource(mapped = { throw CancellationException("stop") }), store)
        assertNotNull("a cancelled directory mapping must propagate", e)
        assertTrue("nothing was created", store.calls.isEmpty())
    }

    /**
     * TA1: Imports one source whose display-name query throws [CancellationException].
     * TA2: Cancelling an import while a file's name is being read stops it; it is not read as "no name"
     *   with the import carrying on under the default playlist name.
     * TA3: Preserves structured-concurrency cancellation through the transfer layer (§5.6) at the
     *   display-name seam.
     */
    @Test
    fun `a cancellation thrown by the display-name query propagates out of import`() {
        val store = FakeStore()
        val e = cancellationFrom(LambdaSource(name = { throw CancellationException("stop") }), store)
        assertNotNull("a cancelled name query must propagate", e)
        assertTrue("nothing was created", store.calls.isEmpty())
    }

    /**
     * TA1: Imports two sources through a transfer whose library-row loader throws.
     * TA2: If the library cannot be read, every file is reported as "the app is not ready" — the import
     *   does not crash the app and no file is silently skipped.
     * TA3: Preserves §5.6 `NOT_READY` ("never silence") and §5.5.2.
     */
    @Test
    fun `a throwing row loader is NOT_READY for every file`() {
        val store = FakeStore()
        val out = runBlocking {
            PlaylistTransfer { throw IllegalStateException("library not bound") }.import(
                listOf(FakeSource("a.m3u8", "$rock/a.flac"), FakeSource("b.m3u8", "$rock/b.flac")),
                store.writer,
            )
        }
        assertEquals(listOf("a.m3u8", "b.m3u8"), out.map { it.sourceName })
        assertEquals(
            listOf(ImportFailure.NOT_READY, ImportFailure.NOT_READY),
            out.map { (it as ImportOutcome.Failed).reason },
        )
        assertTrue(store.calls.isEmpty())
    }

    /**
     * TA1: Imports three sources — good, unreadable, good — and records every `onProgress` call together
     *   with the number of playlists the store held at that moment; also an empty run.
     * TA2: The progress the listener sees during an import starts at none of the files done, moves after
     *   each file whether it was created or failed, and ends with all of them done — and it moves as the
     *   files are processed, not all at the end.
     * TA3: Preserves §5.6 `Working(done, total)` (reported from inside the one `import` call, so the
     *   run's state stays in one place).
     */
    @Test
    fun `progress is reported before the first file and after each, failed or not`() {
        val store = FakeStore()
        val seen = mutableListOf<Triple<Int, Int, Int>>()
        runBlocking {
            transfer().import(
                listOf(
                    FakeSource("one.m3u8", "#PLAYLIST:One\n$rock/a.flac"),
                    FakeSource("bad.m3u8", { BoundedRead.Unreadable }),
                    FakeSource("two.m3u8", "#PLAYLIST:Two\n$rock/b.flac"),
                ),
                store.writer,
            ) { done, total -> seen += Triple(done, total, store.playlists.size) }
        }
        // (done, total, playlists held when the call was made)
        assertEquals(listOf(Triple(0, 3, 0), Triple(1, 3, 1), Triple(2, 3, 1), Triple(3, 3, 2)), seen)

        val none = mutableListOf<Pair<Int, Int>>()
        runBlocking { transfer().import(emptyList(), store.writer) { d, t -> none += d to t } }
        assertEquals(listOf(0 to 0), none)
    }

    /**
     * TA1: Imports a file named "Mix" into a store that already holds a "Mix" playlist.
     * TA2: Importing a playlist whose name is taken opens the NEW playlist ("Mix (2)") and leaves the
     *   existing "Mix" exactly as it was — the old defect navigated to the wrong one.
     * TA3: Preserves I6 (import never modifies an existing playlist; the created id is the write's own)
     *   and §3 D9 (nothing is looked up by name).
     */
    @Test
    fun `the created id and final name reach the outcome after a name clash`() {
        val existing = Playlist(id = "old-id", name = "Mix", entries = listOf(PlaylistEntry.Resolved(1)))
        val store = FakeStore(listOf(existing))
        val outcome = importOne(FakeSource("f.m3u8", "#PLAYLIST:Mix\n$rock/a.flac"), store) as ImportOutcome.Created
        assertEquals("Mix (2)", outcome.playlistName)
        assertNotEquals("old-id", outcome.playlistId)
        assertEquals(store.playlists.last().id, outcome.playlistId)
        assertEquals(existing, store.playlists.first())
    }

    /**
     * TA1: Imports a UTF-16 little-endian file holding a legacy `# UNAVAILABLE:` line that names a track
     *   now in the library by its `/sdcard/` spelling, and a track that is not.
     * TA2: The import summary can truthfully say the file was read as UTF-16, that one missing track
     *   came back (a heal) and one stays missing.
     * TA3: Preserves §5.3 (encoding recorded when not UTF-8; heals counted) and D7 (non-UTF-8 imports).
     */
    @Test
    fun `heal and encoding counts reach the outcome`() {
        val text = "#EXTM3U\n#PLAYLIST:Old\n" +
            "# UNAVAILABLE: /sdcard/Music/Rock/a.flac (Alpha)\n" +
            "# UNAVAILABLE: /gone/z.flac (Zed)\n"
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        val o = importOne(FakeSource("old.m3u", { BoundedRead.Bytes(bytes) })) as ImportOutcome.Created
        assertEquals(M3uTextDecoder.Encoding.UTF_16LE, o.encoding)
        assertEquals(1, o.counts.healed)
        assertEquals(1, o.counts.ghosts)
        assertEquals(2, o.counts.resolved + o.counts.ghosts)
    }

    /**
     * TA1: Imports an exported-empty file (`#EXTM3U` and `#PLAYLIST:Empty` only).
     * TA2: An empty playlist the listener exported comes back as an empty playlist of that name — not
     *   as a "nothing to import" error.
     * TA3: Preserves §5.3 "Empty files … imports as an empty playlist of that name. NO_ENTRIES is
     *   reported only when parse returns null."
     */
    @Test
    fun `an empty-playlist file imports as an empty playlist`() {
        val store = FakeStore()
        val o = importOne(FakeSource("e.m3u8", "#EXTM3U\n#PLAYLIST:Empty\n"), store) as ImportOutcome.Created
        assertEquals("Empty", o.playlistName)
        assertEquals(emptyList<PlaylistEntry>(), store.calls.single().second)
        assertEquals(0, o.counts.resolved + o.counts.ghosts)
    }

    /**
     * TA1: Imports a file with a relative path line from a source whose folder cannot be mapped, and the
     *   same file from a source that maps it.
     * TA2: The summary can say relative paths could not be followed only when that is true of the file.
     * TA3: Preserves §5.3 "When not mappable, the step is skipped. The outcome says so only when the
     *   file had relative lines" (cures D6 on the mappable side).
     */
    @Test
    fun `relative lines are followed when the folder maps and counted when it does not`() {
        val text = "../Rock/a.flac"
        val unmapped = importOne(FakeSource("p.m3u8", text)) as ImportOutcome.Created
        // a.flac is a unique file name, so step 5 still finds it — but the skipped step is reported.
        assertEquals(1, unmapped.counts.relativeUnmapped)
        assertEquals(1, unmapped.counts.resolved)
        val mapped = importOne(FakeSource("p.m3u8", text, mapped = "/storage/emulated/0/Music/Lists")) as ImportOutcome.Created
        assertEquals(0, mapped.counts.relativeUnmapped)
        assertEquals(1, mapped.counts.resolved)
    }

    /**
     * TA1: Imports, from a source whose folder cannot be mapped, a file holding one URL line
     *   (`http://nas/Music/Rock/a.flac`) and one relative line (`../Rock/b.flac`), then builds the import summary
     *   model of the outcome; and a file holding only the URL line.
     * TA2: When a playlist holds a link from another player and one relative path, the summary names exactly one
     *   relative path that could not be followed — the link is not miscounted — and a file with only the link
     *   makes no such statement.
     * TA3: Preserves charter §VI.4 (no result lying) and §5.3 "The outcome says so only when the file had relative
     *   lines": the count and the summary detail `RelativeUnmapped` are 1, then absent.
     */
    @Test
    fun `a URL line and a relative line report exactly one relative path unmapped`() {
        val both = importOne(FakeSource("p.m3u8", "http://nas/Music/Rock/a.flac\n../Rock/b.flac")) as ImportOutcome.Created
        assertEquals(1, both.counts.relativeUnmapped)
        assertEquals(2, both.counts.resolved)
        val bothRow = ImportSummaryModel.of(TransferSummary.Import(listOf(both))).rows.single() as ImportRow.Created
        assertEquals(listOf<ImportDetail>(ImportDetail.RelativeUnmapped(1)), bothRow.details)

        val urlOnly = importOne(FakeSource("u.m3u8", "http://nas/Music/Rock/a.flac")) as ImportOutcome.Created
        assertEquals(0, urlOnly.counts.relativeUnmapped)
        val urlRow = ImportSummaryModel.of(TransferSummary.Import(listOf(urlOnly))).rows.single() as ImportRow.Created
        assertEquals(emptyList<ImportDetail>(), urlRow.details)
    }

    /**
     * TA1: Imports a file whose path lines are all unresolvable.
     * TA2: Tracks the library cannot find still become a playlist of missing entries the listener can
     *   see and clear, with the failure visible in the counts — not a silent success.
     * TA3: Preserves §5.3 step 6 and §VI.4 (the summary's Ghost count is the truth).
     */
    @Test
    fun `unresolvable lines become Ghosts and are counted`() {
        val store = FakeStore()
        val o = importOne(FakeSource("g.m3u8", "/n/1.flac\n/n/2.flac"), store) as ImportOutcome.Created
        assertEquals(2, o.counts.ghosts)
        assertTrue(store.calls.single().second.all { it is PlaylistEntry.Ghost })
    }
}
