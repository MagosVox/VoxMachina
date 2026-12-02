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
import android.os.Bundle
import android.provider.DocumentsContract
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * The INV-11 executing witness for the shared lister's total guard (Rite of the Inscribed
 * Verse, G2 ruling pass, J-P1-1): [SafChildLister.list] now answers `null` for a cursor that
 * throws part-way through its walk, where the write port's private listing used to let the
 * exception escape. This drives the REAL [SafDocumentWritePort] against a provider whose
 * children cursor throws on its second `moveToNext`, after one row that — had it been taken
 * for the whole folder — would be PROMOTED (a lone `.vmstmp` with no original).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SafDocumentWritePortMidIterationTest {

    class FakeChildrenProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = behavior(uri)

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            calls += method
            return if (method.contains("createDocument", ignoreCase = true)) {
                Bundle().apply {
                    putParcelable(
                        "uri",
                        DocumentsContract.buildDocumentUri(AUTHORITY, "primary:Music/Track.flac.vmstmp.new"),
                    )
                }
            } else {
                null
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

        companion object {
            @Volatile
            var behavior: (Uri) -> Cursor? = { null }

            /** Every `call` method the provider received (the SAF create/rename/delete verbs). */
            val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        }
    }

    private val resolver get() = RuntimeEnvironment.getApplication().contentResolver
    private val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "primary:Music")
    private val parent: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Music")

    @Before
    fun register() {
        FakeChildrenProvider.calls.clear()
        Robolectric.setupContentProvider(FakeChildrenProvider::class.java, AUTHORITY)
        // One row (a lone temp: original absent, so a complete listing would PROMOTE it), then
        // the second moveToNext throws.
        FakeChildrenProvider.behavior = {
            object : CursorWrapper(
                MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)).apply {
                    addRow(arrayOf("primary:Music/Track.flac.vmstmp", "Track.flac.vmstmp"))
                    addRow(arrayOf("primary:Music/other.flac", "other.flac"))
                },
            ) {
                private var moves = 0
                override fun moveToNext(): Boolean {
                    if (++moves == 2) error("provider died mid-iteration")
                    return super.moveToNext()
                }
            }
        }
    }

    @After
    fun reset() {
        FakeChildrenProvider.behavior = { null }
        FakeChildrenProvider.calls.clear()
    }

    private fun verbs(): List<String> = FakeChildrenProvider.calls.toList()

    /**
     * TA1 (what tested): through the real [SafDocumentWritePort], with a children cursor that
     * throws on its second `moveToNext` after yielding a lone `Track.flac.vmstmp` row:
     * `documentNamed` answers `Undetermined` (not `Absent`, not `Present`);
     * `recoverOrphanedTemps` completes without throwing, promotes nothing, reaps nothing, and
     * the provider receives no rename and no delete verb; `createAndCopy` still reaches
     * `createDocument` — as its very first provider verb, so the stale-temp reap that a
     * partial list naming `Track.flac.vmstmp` would have triggered did not happen.
     *
     * TA2 (user-observable): a storage provider that dies while its folder is read never makes
     * the Engine clear a swap marker, rename a leftover temp over a file, or delete one on an
     * ambiguous answer; a tag write still proceeds to its own safe create step.
     *
     * TA3 (semantics): witnesses INV-11 (a marker is cleared or a temp promoted/reaped only
     * on a genuine, complete listing) across the lister's J-F1 widening: before the change a
     * mid-iteration throw PROPAGATED out of the port, now it is `null` = `Undetermined`;
     * the fail-safe direction is unchanged for all three of the port's callers.
     */
    @Test
    fun a_mid_iteration_cursor_throw_is_undetermined_and_moves_nothing() {
        val port = SafDocumentWritePort(resolver)

        val lookup = runBlocking { port.documentNamed(parent, "Track.flac") }
        assertEquals(DocumentWritePort.DocumentLookupResult.Undetermined, lookup)

        val report = runBlocking { port.recoverOrphanedTemps(listOf(parent)) }
        assertTrue("nothing promoted", report.promoted.isEmpty())
        assertTrue("nothing reaped", report.reaped.isEmpty())
        assertFalse("no rename verb", verbs().any { it.contains("rename", ignoreCase = true) })
        assertFalse("no delete verb", verbs().any { it.contains("delete", ignoreCase = true) })

        FakeChildrenProvider.calls.clear()
        runBlocking {
            port.createAndCopy(
                parentDocumentUri = parent,
                originalUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Music/Track.flac"),
                originalDisplayName = "Track.flac",
                mimeType = "audio/flac",
            )
        }
        assertTrue(
            "createAndCopy reached createDocument first: ${verbs()}",
            verbs().firstOrNull()?.contains("createDocument", ignoreCase = true) == true,
        )
    }

    private companion object {
        const val AUTHORITY = "vm.fake.miditer"
    }
}
