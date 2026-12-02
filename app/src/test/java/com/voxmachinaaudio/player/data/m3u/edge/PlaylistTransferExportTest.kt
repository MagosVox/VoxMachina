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

package com.voxmachinaaudio.player.data.m3u.edge

import android.net.Uri
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.anchorRow
import com.voxmachinaaudio.player.data.m3u.ghostEntry
import com.voxmachinaaudio.player.data.m3u.playlistOf
import com.voxmachinaaudio.player.data.m3u.resolvedEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [PlaylistTransfer.export] over a fake [com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort]
 * (G1). Robolectric only because the port speaks framework `Uri`s; nothing here touches a provider.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.4.3–5.4.5, §7 G1 Tests "PlaylistTransfer
 * with a fake DocumentWritePort".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistTransferExportTest {

    private val mime = "application/x-test-mime"
    private val parent = Uri.parse("content://fake/document/folder")

    private val rows: List<LoudnessAnchorScanRow> = listOf(anchorRow(1))

    private fun export(
        port: FakeScrollDocumentPort,
        vararg names: String,
        libraryRows: List<LoudnessAnchorScanRow>? = rows,
        parentUri: Uri? = parent,
    ): ExportOutcome = runBlocking {
        PlaylistTransfer { libraryRows }.export(
            documents = port,
            listChildren = port::listChildren,
            parentDocumentUri = parentUri,
            folderName = "Playlists",
            playlists = names.mapIndexed { i, n -> playlistOf(n, resolvedEntry(1), id = "id-$i") },
            mime = mime,
        )
    }

    private fun results(o: ExportOutcome) = (o as ExportOutcome.Completed).results

    private fun landed(o: ExportOutcome): List<String?> =
        results(o).map { (it as? ExportResult.Written)?.fileName }

    /**
     * TA1: Exports two playlists into an empty folder and compares the created names, the MIME handed
     *   to the port, the parent URI, and the bytes with the hand-written file text.
     * TA2: Each exported playlist lands as `<name>.m3u8` in the chosen folder, holding exactly its
     *   tracks, and the summary can name the folder and each file.
     * TA3: Preserves I3 (a playlist is reported written after `createAndWrite` returned non-null),
     *   §5.4.4 (filename, injected MIME passed verbatim) and §5.4.5 (destination named).
     */
    @Test
    fun `playlists land as m3u8 files with the injected MIME and the exact text`() {
        val port = FakeScrollDocumentPort()
        val out = export(port, "Rock", "Jazz")
        assertEquals(listOf<String?>("Rock.m3u8", "Jazz.m3u8"), landed(out))
        assertEquals("Playlists", (out as ExportOutcome.Completed).folderName)
        assertEquals(listOf("Rock.m3u8", "Jazz.m3u8"), port.written.map { it.name })
        assertTrue(port.written.all { it.mime == mime && it.parent == parent })
        assertEquals(
            "#EXTM3U\n#PLAYLIST:Rock\n#EXTINF:180,Artist - Title\n/storage/emulated/0/Music/a.flac\n",
            String(port.written[0].bytes, Charsets.UTF_8),
        )
        val w = results(out)[0] as ExportResult.Written
        assertEquals(1, w.counts.tracks)
        assertEquals("id-0", w.playlistId)
    }

    /**
     * TA1: Exports into a folder whose port returns null for one name (a write or fsync failure — the
     *   real port reaps the document first) and checks no Written result is reported. ("No document
     *   remains" is asserted on the FAKE, which mirrors the real port's reap-on-failure contract by
     *   construction: that is a property of the fake. The reap itself is witnessed against the real
     *   port elsewhere and on the device.)
     * TA2: A playlist whose file could not be saved is reported as failed, never as exported — the
     *   listener is not told a file exists that does not.
     * TA3: Preserves I3 and `charter.md` §VI.4 (cures D3's false success).
     */
    @Test
    fun `a failed write or fsync is reported as failed and leaves no document`() {
        val port = FakeScrollDocumentPort().apply { failFor += "Rock.m3u8" }
        val out = export(port, "Rock")
        val r = results(out).single() as ExportResult.Failed
        assertEquals(ExportFailure.WRITE_FAILED, r.reason)
        assertEquals("Rock", r.playlistName)
        assertTrue(port.written.isEmpty())
        assertTrue(port.existing.isEmpty())
    }

    /**
     * TA1: Exports a playlist named "Rock" into a folder that already holds "Rock.m3u8", then "Rock"
     *   twice more.
     * TA2: Exporting never overwrites a file the listener already has; the new one is "Rock (2).m3u8".
     * TA3: Preserves I8 (no existing file is overwritten; the free name is chosen by the Engine from the
     *   folder's listing and the run's own files).
     */
    @Test
    fun `a taken name gets a numbered suffix and the existing file is untouched`() {
        val port = FakeScrollDocumentPort().apply { existing += "Rock.m3u8" }
        val out = export(port, "Rock", "Rock")
        assertEquals(listOf<String?>("Rock (2).m3u8", "Rock (3).m3u8"), landed(out))
        assertEquals(listOf("Rock (2).m3u8", "Rock (3).m3u8"), port.written.map { it.name })
    }

    /**
     * TA1: Exports three playlists into a folder whose one listing FAILS (the injected listing function
     *   answers null), and counts the listings, the documents created and the lookups the transfer made.
     * TA2: When the Engine cannot tell what the folder already holds (the folder access lapsed, the
     *   provider went away), it does not write blind: every playlist is reported as folder-lost and
     *   nothing is created — never one file written on a guess — and the folder was asked once for the
     *   whole run, not once per playlist.
     * TA3: Preserves §5.4.4 "a failed listing fails the playlist" (now at the run's one listing: every
     *   playlist of the run), `FOLDER_LOST` as today's vocabulary with no new refusal or copy (the
     *   Regent's D-LEG-4 ruling "Per-playlist FOLDER_LOST"), I8 and I3 (nothing reported written that was not).
     */
    @Test
    fun `a failed folder listing fails every playlist as folder-lost, creates nothing and lists once`() {
        val port = FakeScrollDocumentPort().apply { listingFails = true }
        val out = export(port, "One", "Two", "Three")
        assertEquals(
            listOf(ExportFailure.FOLDER_LOST, ExportFailure.FOLDER_LOST, ExportFailure.FOLDER_LOST),
            results(out).map { (it as ExportResult.Failed).reason },
        )
        assertEquals(listOf("id-0", "id-1", "id-2"), results(out).map { it.playlistId })
        assertTrue(port.written.isEmpty() && port.existing.isEmpty())
        assertEquals(1, port.listings)
        assertTrue(port.lookups.isEmpty())
    }

    /**
     * TA1: Exports two playlists through a listing function that THROWS [java.io.IOException] (a lister
     *   that is not total), and one that throws [CancellationException].
     * TA2: A provider error while the Engine reads the folder is reported as folder-lost, never a crash
     *   and never a blind write; and cancelling the export during that read stops it rather than
     *   reading as a lost folder.
     * TA3: Preserves §5.4.4 `FOLDER_LOST`, "one failure never stops the rest" for non-cancellation
     *   throws, and structured-concurrency cancellation through the transfer layer (§5.6).
     */
    @Test
    fun `a throwing listing reads as folder-lost, a cancelled listing propagates`() {
        val throwing = FakeScrollDocumentPort().apply { listingThrows = true }
        assertEquals(
            listOf(ExportFailure.FOLDER_LOST, ExportFailure.FOLDER_LOST),
            results(export(throwing, "A", "B")).map { (it as ExportResult.Failed).reason },
        )
        assertTrue(throwing.written.isEmpty())
        assertEquals(1, throwing.listings)

        val cancelling = FakeScrollDocumentPort().apply { listingCancels = true }
        val cancelled = runBlocking {
            try {
                export(cancelling, "A", "B")
                null
            } catch (e: CancellationException) {
                e
            }
        }
        assertNotNull("a cancelled listing must propagate", cancelled)
        assertTrue(cancelling.written.isEmpty())
    }

    /**
     * TA1: Exports three playlists into a folder that holds an unrelated file, and reads how many times
     *   the folder was listed, and what the transfer asked `documentNamed`.
     * TA2: However many playlists the listener exports in one go, the Engine reads the folder once, so a
     *   long selection into a slow cloud folder does not pay one folder read per playlist; and each
     *   playlist still lands under its own name.
     * TA3: Preserves D-LEG-4's "seed once per run" shape and I8 (the run's own files are tracked in the
     *   run's set, not re-read from the folder).
     */
    @Test
    fun `the folder is listed once per run, not once per playlist`() {
        val port = FakeScrollDocumentPort().apply { existing += "Unrelated.m3u8" }
        val out = export(port, "One", "Two", "Three")
        assertEquals(listOf<String?>("One.m3u8", "Two.m3u8", "Three.m3u8"), landed(out))
        assertEquals(1, port.listings)
        assertTrue("the transfer no longer asks documentNamed", port.lookups.isEmpty())
    }

    /**
     * TA1: Exports "Leg Other" into a folder holding `leg other.m3u8`, on a provider whose volume is
     *   case-insensitive (it renames a create that matches an existing name in any case, which the
     *   port then refuses); documentNamed stays exact-case, as the real port's is.
     * TA2: Exporting a playlist whose name differs only in case from a file already in the folder
     *   (for example after renaming a playlist's capitals) lands as "Leg Other (2).m3u8" and keeps the
     *   listener's file — instead of failing "not written" on every retry, forever, with only another
     *   folder as an escape (the emulator row 6 failure).
     * TA3: Preserves I8 ("no existing file is overwritten; the free name is chosen by the Engine") on
     *   case-insensitive volumes (D-LEG-4), and the SidecarStem fold (NFC, then lower case) as the
     *   transfer's one comparison key.
     */
    @Test
    fun `a name differing only in case from a file in the folder takes the next number`() {
        val port = FakeScrollDocumentPort().apply {
            caseInsensitiveProvider = true
            existing += "leg other.m3u8"
        }
        val out = export(port, "Leg Other")
        assertEquals(listOf<String?>("Leg Other (2).m3u8"), landed(out))
        assertEquals(listOf("Leg Other (2).m3u8"), port.written.map { it.name })
        assertEquals(setOf("leg other.m3u8", "Leg Other (2).m3u8"), port.existing)
        assertTrue("the name walk is seeded from the listing, not asked of documentNamed", port.lookups.isEmpty())
    }

    /**
     * TA1: Exports "Café" (precomposed é) into a folder holding the decomposed spelling "Cafe" plus a
     *   combining acute, on a provider that treats the two spellings as one file (a volume that
     *   might fold normalization; that such a volume exists is not sourced, and the NFC fold is
     *   deliberately the wider test).
     * TA2: A playlist whose name differs from an existing file only in how its accented letters are
     *   encoded still never collides: it lands as "Café (2).m3u8" beside the listener's file, not as
     *   a "not written" failure.
     * TA3: Preserves I8 on a volume that may fold normalization (D-LEG-4) and the SidecarStem NFC fold as the transfer's
     *   comparison key.
     */
    @Test
    fun `a name differing only in unicode normalization from a file in the folder takes the next number`() {
        val decomposed = "Cafe\u0301.m3u8"
        val port = FakeScrollDocumentPort().apply {
            nfcInsensitiveProvider = true
            existing += decomposed
        }
        val out = export(port, "Caf\u00e9")
        assertEquals(listOf<String?>("Caf\u00e9 (2).m3u8"), landed(out))
        assertEquals(setOf(decomposed, "Caf\u00e9 (2).m3u8"), port.existing)
    }

    /**
     * TA1: Exports with one playlist whose port call throws and a failing one before it.
     * TA2: An unexpected provider error on one playlist never costs the listener the others.
     * TA3: Preserves §5.4.4 "one failure never stops the rest" and I3 (a throw is a failure, not a success).
     */
    @Test
    fun `a throwing port fails that playlist and the run continues`() {
        val port = FakeScrollDocumentPort().apply {
            failFor += "A.m3u8"
            throwFor += "B.m3u8"
        }
        val out = export(port, "A", "B", "C")
        assertEquals(
            listOf(ExportFailure.WRITE_FAILED, ExportFailure.WRITE_FAILED, null),
            results(out).map { (it as? ExportResult.Failed)?.reason },
        )
        assertEquals(listOf("C.m3u8"), port.written.map { it.name })
    }

    /**
     * TA1: Exports names holding `/ : ?`, two names that sanitize to the same stem, and an all-dots name.
     * TA2: Playlist names the folder provider would reject still export, under a readable name, and two
     *   playlists that would collide on one file name both survive.
     * TA3: Preserves §5.4.4 (sanitizer; "Two names that sanitize alike take successive suffixes") and I8.
     */
    @Test
    fun `sanitized names and names that sanitize alike take successive suffixes`() {
        val port = FakeScrollDocumentPort()
        val out = export(port, "A/B", "A?B", "...")
        assertEquals(listOf<String?>("A_B.m3u8", "A_B (2).m3u8", "Playlist.m3u8"), landed(out))
        assertTrue(String(port.written[0].bytes).contains("#PLAYLIST:A/B\n"))
    }

    /**
     * TA1: Exports "Rock" and "rock" in one run into a case-insensitive provider, then "rock" into a
     *   case-insensitive provider that already holds "ROCK.m3u8".
     * TA2: On a volume that ignores case, two playlists differing only by case never produce one
     *   clobbered file, and a playlist that differs only by case from a file already in the folder is
     *   written beside it under the next number — the listener's file is never overwritten and the
     *   export does not fail.
     * TA3: Preserves §5.4.4 "Within one run, a name is also compared case-insensitively", and I3 and I8
     *   on a case-insensitive volume (D-LEG-4: the existing-file half no longer fails).
     */
    @Test
    fun `a case-only pair in one run never collides, a case-only clash with an existing file is numbered`() {
        val port = FakeScrollDocumentPort().apply { caseInsensitiveProvider = true }
        val out = export(port, "Rock", "rock")
        assertEquals(listOf<String?>("Rock.m3u8", "rock (2).m3u8"), landed(out))

        val port2 = FakeScrollDocumentPort().apply {
            caseInsensitiveProvider = true
            existing += "ROCK.m3u8"
        }
        assertEquals(listOf<String?>("rock (2).m3u8"), landed(export(port2, "rock")))
        assertEquals(setOf("ROCK.m3u8", "rock (2).m3u8"), port2.existing)
    }

    /**
     * TA1: Exports two playlists named with 100 CJK characters each.
     * TA2: Long Japanese or Chinese names still save, as distinct files within the provider's 255-byte
     *   name limit.
     * TA3: Preserves §5.4.4 (200-byte cap on a code-point boundary leaves room under 255 for a suffix
     *   and `.m3u8`).
     */
    @Test
    fun `CJK names are capped so the suffixed file name stays under 255 bytes`() {
        val port = FakeScrollDocumentPort()
        val name = "曲".repeat(100)
        val out = export(port, name, name)
        val names = landed(out).map { it!! }
        assertEquals(2, names.toSet().size)
        assertTrue(names.all { it.toByteArray(Charsets.UTF_8).size <= 255 })
        assertTrue(names[0].startsWith("曲".repeat(66)) && names[0].endsWith(".m3u8"))
        assertTrue(names[1].endsWith(" (2).m3u8"))
    }

    /**
     * TA1: Exports with a null parent document URI (the tree id could not be read) and with library
     *   rows that are not bound, then checks nothing was written, looked up or listed.
     * TA2: When the chosen folder cannot be used, or the app is not ready, the export says so — it
     *   does not pretend, it writes nothing, and it does not read the folder.
     * TA3: Preserves §5.4.3 `FOLDER_UNREADABLE`, §5.6 `NOT_READY`, and `charter.md` §VI.4.
     */
    @Test
    fun `an unreadable folder and an unbound library refuse the whole run`() {
        val port = FakeScrollDocumentPort()
        assertEquals(
            ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE),
            export(port, "Rock", parentUri = null),
        )
        assertEquals(
            ExportOutcome.Refused(ExportRefusal.NOT_READY),
            export(port, "Rock", libraryRows = null),
        )
        assertTrue(port.written.isEmpty() && port.lookups.isEmpty() && port.listings == 0)
    }

    /**
     * TA1: Exports with a library-row loader that throws, and with one that throws [CancellationException];
     *   checks nothing was written, looked up or listed.
     * TA2: If the library cannot be read, the export says the app is not ready and writes nothing —
     *   it does not crash and does not read the folder; and cancelling the export stops it rather than
     *   reading as a failure.
     * TA3: Preserves §5.6 `NOT_READY` ("never silence") and structured-concurrency cancellation.
     */
    @Test
    fun `a throwing row loader refuses the run, cancellation propagates`() {
        val port = FakeScrollDocumentPort()
        val refused = runBlocking {
            PlaylistTransfer { throw IllegalStateException("library not bound") }
                .export(port, port::listChildren, parent, "Playlists", listOf(playlistOf("Rock", resolvedEntry(1))), mime)
        }
        assertEquals(ExportOutcome.Refused(ExportRefusal.NOT_READY), refused)
        assertTrue(port.written.isEmpty() && port.lookups.isEmpty() && port.listings == 0)

        val cancelled = runBlocking {
            try {
                PlaylistTransfer { throw CancellationException("stop") }
                    .export(port, port::listChildren, parent, "Playlists", listOf(playlistOf("Rock", resolvedEntry(1))), mime)
                null
            } catch (e: CancellationException) {
                e
            }
        }
        assertNotNull("a cancelled row load must propagate", cancelled)
    }

    /**
     * TA1: Exports three playlists through a port whose `createAndWrite` throws [CancellationException]
     *   for the middle one.
     * TA2: Cancelling an export (leaving the screen, the app being closed) stops it where it is: the
     *   playlists after the cancelled one are never written, and the cancelled one is never reported as
     *   a failed file that would let the run carry on.
     * TA3: Preserves structured-concurrency cancellation through the transfer layer (the ViewModel
     *   scope's cancellation reaches the export loop, §5.6) and I3 (nothing reported written that was not).
     */
    @Test
    fun `a cancellation thrown by the port's write propagates out of export`() {
        val port = FakeScrollDocumentPort().apply { cancelFor += "B.m3u8" }
        val cancelled = runBlocking {
            try {
                PlaylistTransfer { rows }.export(
                    port,
                    port::listChildren,
                    parent,
                    "Playlists",
                    listOf("A", "B", "C").map { playlistOf(it, resolvedEntry(1), id = "id-$it") },
                    mime,
                )
                null
            } catch (e: CancellationException) {
                e
            }
        }
        assertNotNull("a cancelled write must propagate", cancelled)
        assertEquals(listOf("A.m3u8"), port.written.map { it.name })
    }

    /**
     * TA1: Exports three playlists where the middle one's write fails, recording every `onProgress`
     *   call with the number of documents written at that moment; also a refused run and an empty run.
     * TA2: The progress the listener sees during an export starts at none of the playlists done, moves
     *   after each playlist whether it was written or failed, and ends with all of them done — moving as
     *   the files are written, not all at the end; a run that never starts shows no progress.
     * TA3: Preserves §5.6 `Working(done, total)` — reported from inside the one `export` call, so the
     *   in-run case-insensitive name set (I8) stays in one place.
     */
    @Test
    fun `progress is reported before the first playlist and after each, failed or not`() {
        val port = FakeScrollDocumentPort().apply { failFor += "B.m3u8" }
        val seen = mutableListOf<Triple<Int, Int, Int>>()
        runBlocking {
            PlaylistTransfer { rows }.export(
                port,
                port::listChildren,
                parent,
                "Playlists",
                listOf("A", "B", "C").map { playlistOf(it, resolvedEntry(1), id = "id-$it") },
                mime,
            ) { done, total -> seen += Triple(done, total, port.written.size) }
        }
        // (done, total, documents written when the call was made)
        assertEquals(listOf(Triple(0, 3, 0), Triple(1, 3, 1), Triple(2, 3, 1), Triple(3, 3, 2)), seen)

        val refused = mutableListOf<Pair<Int, Int>>()
        runBlocking {
            PlaylistTransfer { rows }.export(port, port::listChildren, null, null, listOf(playlistOf("A")), mime) { d, t -> refused += d to t }
            PlaylistTransfer { null }.export(port, port::listChildren, parent, null, listOf(playlistOf("A")), mime) { d, t -> refused += d to t }
        }
        assertEquals(emptyList<Pair<Int, Int>>(), refused)

        val none = mutableListOf<Pair<Int, Int>>()
        runBlocking { PlaylistTransfer { rows }.export(port, port::listChildren, parent, null, emptyList(), mime) { d, t -> none += d to t } }
        assertEquals(listOf(0 to 0), none)
    }

    /**
     * TA1: Exports one playlist of every entry kind and reads the counts off the Written result.
     * TA2: The summary can tell the listener how many tracks were written and how many were carried as
     *   unavailable, by kind.
     * TA3: Preserves §5.4.5 (per playlist: tracks written and unavailable records by kind) and §5.2.
     */
    @Test
    fun `written results carry the per-kind counts`() {
        val port = FakeScrollDocumentPort()
        val libraryRows = listOf(anchorRow(1), anchorRow(2, name = "x\\y.flac"), anchorRow(3, name = ""))
        val pl = playlistOf(
            "Kinds",
            resolvedEntry(1), resolvedEntry(2), resolvedEntry(3), resolvedEntry(99), ghostEntry("/g.flac"),
            id = "k",
        )
        val out = runBlocking {
            PlaylistTransfer { libraryRows }.export(port, port::listChildren, parent, null, listOf(pl), mime)
        }
        val c = (results(out).single() as ExportResult.Written).counts
        assertEquals(listOf(1, 1, 1, 1, 1), listOf(c.tracks, c.thisDeviceOnly, c.notCarried, c.removed, c.missing))
    }

    /**
     * TA1: Exports an empty list of playlists and counts the folder listings.
     * TA2: Exporting nothing reports nothing written, not an error, and does not read the folder (no
     *   playlist, no listing — a run that writes nothing costs the provider nothing).
     * TA3: Preserves §5.4 (the Export control is disabled with no playlists; the layer is total) and
     *   D-LEG-4's "seed lazily at the first playlist exported".
     */
    @Test
    fun `no playlists complete with no results and never list the folder`() {
        val port = FakeScrollDocumentPort()
        val out = export(port)
        assertEquals(emptyList<ExportResult>(), results(out))
        assertEquals(0, port.listings)
    }
}
