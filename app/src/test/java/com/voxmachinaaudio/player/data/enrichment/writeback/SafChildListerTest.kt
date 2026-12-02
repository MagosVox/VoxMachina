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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.CursorWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import org.robolectric.RuntimeEnvironment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SafChildLister] — the read-side single-directory child listing, a pure move of what was
 * `SafDocumentWritePort.listChildren` (Rite of the Inscribed Verse, G2 (e), F7(a)). A plain
 * [ContentProvider] answers the children query with a hand-built cursor (Robolectric does not
 * simulate a real `DocumentsProvider`; the provider's own cost is not measured here).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SafChildListerTest {

    class FakeChildrenProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = behavior(uri)
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
            cancellationSignal: CancellationSignal?,
        ): Cursor? {
            signalSeen = cancellationSignal
            return super.query(uri, projection, selection, selectionArgs, sortOrder, cancellationSignal)
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile
            var behavior: (Uri) -> Cursor? = { null }

            /** The [CancellationSignal] the last query arrived with (`null` when none was passed). */
            @Volatile
            var signalSeen: CancellationSignal? = null
        }
    }

    private val authority = "vm.fake.docs"
    private val resolver get() = RuntimeEnvironment.getApplication().contentResolver
    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(authority, "primary:Music")
    private val parent: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Music")

    @Before
    fun register() {
        Robolectric.setupContentProvider(FakeChildrenProvider::class.java, authority)
    }

    @After
    fun reset() {
        FakeChildrenProvider.behavior = { null }
        FakeChildrenProvider.signalSeen = null
    }

    private val idCol = DocumentsContract.Document.COLUMN_DOCUMENT_ID
    private val nameCol = DocumentsContract.Document.COLUMN_DISPLAY_NAME

    /**
     * TA1 (what tested): the provider answers with three rows (one with a null name, one with a
     * null id); asserts the lister returns exactly the two complete rows as `SafDirEntry`
     * (display name + tree-scoped document URI built from the row's id), and that the query
     * went to the children URI of the parent.
     *
     * TA2 (user-observable): the tag write-back's crash-recovery scan and the lyric reader see
     * the same folder listing they saw before the helper was extracted.
     *
     * TA3 (semantics): preserves INV-11 for a COMPLETE listing (read exactly as the write
     * port's private listing read it before the move) and campaign §4.2 F7(a). The one
     * widening, a mid-iteration throw now `null` (J-F1), is driven through the real write port
     * by `SafDocumentWritePortMidIterationTest`, not here.
     */
    @Test
    fun lists_complete_rows_as_tree_scoped_entries() {
        var queried: Uri? = null
        FakeChildrenProvider.behavior = { uri ->
            queried = uri
            MatrixCursor(arrayOf(idCol, nameCol)).apply {
                addRow(arrayOf("primary:Music/a.flac", "a.flac"))
                addRow(arrayOf("primary:Music/b.lrc", null))
                addRow(arrayOf(null, "ghost.lrc"))
                addRow(arrayOf("primary:Music/a.lrc", "a.lrc"))
            }
        }
        val entries = SafChildLister.list(resolver, parent)!!
        assertEquals(
            listOf(
                SafDirEntry("a.flac", DocumentsContract.buildDocumentUriUsingTree(parent, "primary:Music/a.flac")),
                SafDirEntry("a.lrc", DocumentsContract.buildDocumentUriUsingTree(parent, "primary:Music/a.lrc")),
            ),
            entries,
        )
        assertEquals(DocumentsContract.buildChildDocumentsUriUsingTree(parent, "primary:Music"), queried)
    }

    /**
     * TA1 (what tested): a cursor missing a requested column, a null cursor, a provider that
     * throws, and a parent URI that is not a document URI each return `null` (never an empty
     * list); a genuinely empty folder returns an empty list.
     *
     * TA2 (user-observable): a folder that could not be read is never mistaken for a folder with
     * no lyric sidecar or no leftover swap temp: the lyric leg falls back to the file's own
     * lyrics, and write-back recovery clears nothing on an ambiguous answer.
     *
     * TA3 (semantics): preserves `Undetermined != Absent` (Veritas re-audit P2, 2026-08-03: a
     * malformed cursor maps to `null`). This test drives the lister alone; that `documentNamed`
     * maps the `null` to `Undetermined` and recovery clears nothing is witnessed through the
     * real port by `SafDocumentWritePortMidIterationTest` (INV-11).
     */
    @Test
    fun a_failed_or_malformed_listing_is_null_never_empty() {
        FakeChildrenProvider.behavior = { MatrixCursor(arrayOf(idCol)).apply { addRow(arrayOf("x")) } }
        assertNull("missing display-name column", SafChildLister.list(resolver, parent))

        FakeChildrenProvider.behavior = { null }
        assertNull("null cursor", SafChildLister.list(resolver, parent))

        FakeChildrenProvider.behavior = { error("provider died") }
        assertNull("provider threw", SafChildLister.list(resolver, parent))

        FakeChildrenProvider.behavior = { MatrixCursor(arrayOf(idCol, nameCol)) }
        assertNull("not a document uri", SafChildLister.list(resolver, Uri.parse("content://$authority/")))

        assertEquals(emptyList<SafDirEntry>(), SafChildLister.list(resolver, parent))
    }

    /**
     * TA1 (what tested): J-F1. A cursor that throws part-way through its iteration (on the
     * second `moveToNext`, after one good row was read) makes the listing `null` rather than
     * letting the exception escape or returning the one good row as if it were the folder; a
     * cursor whose `getString` throws does the same. The `null` contract holds at the lister
     * itself, not only at the `query()` call.
     *
     * TA2 (user-observable): a storage provider that dies while its folder is being read never
     * crashes the lyric screen and never shows a half-listed folder as complete: the track's
     * own lyrics show, and write-back recovery clears nothing on the ambiguous answer.
     *
     * TA3 (semantics): preserves `Undetermined != Absent` (a failed listing is `null`, never a
     * short list); the KDoc "`null` when the listing failed" is true at the lister (J-F1,
     * Juris G2 read). The INV-11 fail-safe this feeds (`documentNamed` -> `Undetermined`, no
     * marker cleared, no temp promoted or reaped) is witnessed through the real port by
     * `SafDocumentWritePortMidIterationTest`.
     */
    @Test
    fun a_cursor_that_throws_mid_iteration_is_null_never_a_partial_list() {
        fun rows() = MatrixCursor(arrayOf(idCol, nameCol)).apply {
            addRow(arrayOf("primary:Music/a.flac", "a.flac"))
            addRow(arrayOf("primary:Music/b.flac", "b.flac"))
            addRow(arrayOf("primary:Music/c.flac", "c.flac"))
        }

        FakeChildrenProvider.behavior = {
            object : CursorWrapper(rows()) {
                private var moves = 0
                override fun moveToNext(): Boolean {
                    if (++moves == 2) error("provider died mid-iteration")
                    return super.moveToNext()
                }
            }
        }
        assertNull("moveToNext threw on the second row", SafChildLister.list(resolver, parent))

        FakeChildrenProvider.behavior = {
            object : CursorWrapper(rows()) {
                override fun getString(columnIndex: Int): String? = error("row unreadable")
            }
        }
        assertNull("getString threw", SafChildLister.list(resolver, parent))
    }

    /**
     * TA1 (what tested): the optional [CancellationSignal]. A signal passed to `list` reaches
     * the provider's query (the one the lyric sidecar leg cancels when a different folder
     * supersedes its slot entry); with none passed the provider sees none (the write port's
     * call shape, unchanged); a provider that honours a cancelled signal by throwing
     * `OperationCanceledException` makes the listing `null` (a failed listing, not an
     * exception). This test witnesses the lister's side only: that a given provider actually
     * honours the signal is the provider's affair, and a signal-blind one is not released.
     *
     * TA2 (user-observable): a folder listing on a slow storage provider that DOES honour
     * cancellation is released when the Engine moves on to another folder, instead of holding
     * a thread for as long as the provider takes; the track's own lyrics show meanwhile.
     *
     * TA3 (semantics): preserves campaign §4.8 as amended (the caller is released at its
     * deadline by the facade; the signal is cancelled on supersession, not at the deadline)
     * and reuses the lister rather than adding a second listing mechanism (Juris G2 read,
     * "bound hazard"); the null-signal path is the write port's, so its behaviour is
     * unchanged.
     */
    @Test
    fun a_cancellation_signal_reaches_the_provider_and_a_cancelled_query_is_null() {
        FakeChildrenProvider.behavior = { MatrixCursor(arrayOf(idCol, nameCol)) }

        assertEquals(emptyList<SafDirEntry>(), SafChildLister.list(resolver, parent))
        assertNull("no signal passed -> none seen", FakeChildrenProvider.signalSeen)

        val signal = CancellationSignal()
        assertEquals(emptyList<SafDirEntry>(), SafChildLister.list(resolver, parent, signal))
        assertTrue("the signal reached the provider", FakeChildrenProvider.signalSeen != null)

        val cancelled = CancellationSignal().apply { cancel() }
        FakeChildrenProvider.behavior = { throw OperationCanceledException() }
        assertNull("cancelled query", SafChildLister.list(resolver, parent, cancelled))
    }

    /**
     * TA1 (what tested): a folder of 2000 children is listed completely and in provider order.
     * (Informational: the elapsed time of the helper's own cursor walk is printed; it excludes
     * every real provider's cost and therefore cannot stand in for the G2 (g) measurement.)
     *
     * TA2 (user-observable): a large album folder's `.lrc` is still found among thousands of
     * files.
     *
     * TA3 (semantics): preserves campaign §4.8 / G2 (g) framing: the cache decision rests on
     * real-provider cost, which this fake does not model.
     */
    @Test
    fun a_two_thousand_child_folder_is_listed_completely() {
        FakeChildrenProvider.behavior = {
            MatrixCursor(arrayOf(idCol, nameCol)).apply {
                repeat(2_000) { addRow(arrayOf("primary:Music/t$it.flac", "t$it.flac")) }
            }
        }
        val start = System.nanoTime()
        val entries = SafChildLister.list(resolver, parent)!!
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        println("SafChildLister fake-provider 2000 children: ${"%.1f".format(elapsedMs)} ms (helper walk only)")
        assertEquals(2_000, entries.size)
        assertTrue(entries.first().displayName == "t0.flac" && entries.last().displayName == "t1999.flac")
    }
}
