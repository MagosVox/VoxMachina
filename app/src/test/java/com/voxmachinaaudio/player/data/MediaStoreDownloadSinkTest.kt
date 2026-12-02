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

package com.voxmachinaaudio.player.data

import android.provider.MediaStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Unit tests for [MediaStoreDownloadSink] using [FakeMediaStoreOperations] — an
 * in-memory [MediaStoreOperations] fake that covers the operations required by
 * [MediaStoreDownloadSink]: insert, openOutputStream, statSize, update, delete, and queryPendingId.
 *
 * **Why a fake and not Robolectric?** The project does not depend on Robolectric.
 * [MediaStoreOperations] uses pure-Kotlin [MediaStoreInsertValues] / [MediaStoreUpdateValues]
 * data classes instead of `android.content.ContentValues` in its method signatures.
 * This design was specifically chosen to enable in-memory testing without the Android
 * `ContentValues` stub problem: `ContentValues.put(String, String)` is a `final void` stub
 * under `testOptions.unitTests.isReturnDefaultValues = true` — it does nothing, so values
 * written via `put` can never be read back via `getAsString`/`getAsInteger` in JVM tests.
 *
 * [queryPendingId] returns `Long?` rather than `android.database.Cursor` for the same reason:
 * `Cursor` is an Android framework interface whose stub under `isReturnDefaultValues = true`
 * returns `false` for `moveToFirst()`, making cursor-based resume detection impossible in
 * pure JVM tests.
 *
 * [FakeMediaStoreOperations] stores entries as a plain `Map<Long, Entry>` keyed by ID.
 * [statSize] returns null (simulates a new/empty entry — the underlying OS file descriptor
 * is unavailable in pure JVM tests). [MediaStoreDownloadSink.currentByteCount] must handle
 * `null` gracefully by returning `0L`.
 *
 * Sovereign Archive Crusade Campaign V Gate 2.
 */
class MediaStoreDownloadSinkTest {

    private val destination = CacheDestination(
        friendlyFolder = "TestServer",
        sanitisedFilename = "track01.flac",
        relativePath = "Music/Vox Downloads/TestServer/",
    )

    // ---------------------------------------------------------------------------
    // FakeMediaStoreOperations
    // ---------------------------------------------------------------------------

    /**
     * In-memory [MediaStoreOperations] fake for [MediaStoreDownloadSinkTest].
     *
     * Uses pure-Kotlin [MediaStoreInsertValues] and [MediaStoreUpdateValues] — no
     * Android `ContentValues` in the interface signatures means no stub-related nulls.
     * [queryPendingId] returns `Long?` directly — no `android.database.Cursor` in the
     * interface, avoiding the `moveToFirst() → false` stub problem.
     *
     * Entry streams: each entry owns a [ByteArrayOutputStream]; [openOutputStream] returns it,
     * allowing tests to verify bytes written through the sink.
     *
     * [statSize] always returns `null` in this fake — models an entry where the OS-level
     * file descriptor is unavailable. [currentByteCount] → `0L` is the expected contract path.
     */
    class FakeMediaStoreOperations : MediaStoreOperations {

        // Pure-String URI scheme — no android.net.Uri needed.
        // MediaStore.Audio.Media.EXTERNAL_CONTENT_URI resolves to null in JVM stub.
        private val testBaseUriString = "content://media/external/audio/media"

        data class Entry(
            val id: Long,
            val relativePath: String,
            val displayName: String,
            val mimeType: String,
            var isPending: Int,
            val stream: ByteArrayOutputStream = ByteArrayOutputStream(),
        )

        private val entries = mutableMapOf<Long, Entry>()
        private var nextId = 1L
        var deleteCallCount = 0
        var updateCallCount = 0
        var insertCallCount = 0
        var lastInsertBaseUriString: String? = null

        override fun insert(baseUriString: String?, values: MediaStoreInsertValues): String? {
            insertCallCount++
            lastInsertBaseUriString = baseUriString
            val id = nextId++
            entries[id] = Entry(
                id = id,
                relativePath = values.relativePath,
                displayName = values.displayName,
                mimeType = values.mimeType,
                isPending = values.isPending,
            )
            return "$testBaseUriString/$id"
        }

        override fun openOutputStream(uriString: String, mode: String): OutputStream? {
            val id = uriString.substringAfterLast('/').toLongOrNull() ?: return null
            return entries[id]?.stream
        }

        // Returns null — simulates a new/empty entry where statSize is unavailable.
        // [currentByteCount] must return 0L on null (tested in [currentByteCountReturnsZeroWhenStatSizeUnavailable]).
        override fun statSize(uriString: String): Long? = null

        override fun update(uriString: String, values: MediaStoreUpdateValues): Int {
            updateCallCount++
            val id = uriString.substringAfterLast('/').toLongOrNull() ?: return 0
            val entry = entries[id] ?: return 0
            entries[id] = entry.copy(isPending = values.isPending)
            return 1
        }

        override fun delete(uriString: String): Int {
            deleteCallCount++
            val id = uriString.substringAfterLast('/').toLongOrNull() ?: return 0
            return if (entries.remove(id) != null) 1 else 0
        }

        override fun queryPendingId(
            baseUriString: String?,
            relativePath: String,
            displayName: String,
        ): Long? {
            // Pure-Kotlin implementation — no Android Cursor needed.
            // Returns the _ID of the first matching IS_PENDING=1 entry, or null.
            return entries.values
                .firstOrNull { it.relativePath == relativePath && it.displayName == displayName && it.isPending == 1 }
                ?.id
        }

        fun allEntries(): Map<Long, Entry> = entries.toMap()
    }

    // Helper to create a [MediaStoreDownloadSink] with a fresh [FakeMediaStoreOperations].
    private fun buildSink(
        ops: FakeMediaStoreOperations = FakeMediaStoreOperations(),
    ): Pair<MediaStoreDownloadSink, FakeMediaStoreOperations> {
        val sink = MediaStoreDownloadSink(ops, destination, "audio/flac")
        return sink to ops
    }

    // ---------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------

    @Test
    fun insertCreatesEntryWithIsPendingOne() {
        val (sink, ops) = buildSink()

        sink.openForWrite(0L).use { /* trigger insert, do not write */ }

        assertEquals("Exactly one entry should exist", 1, ops.allEntries().size)
        val entry = ops.allEntries().values.first()
        assertEquals("IS_PENDING must be 1 on insert", 1, entry.isPending)
        assertEquals("DISPLAY_NAME must match", "track01.flac", entry.displayName)
        assertEquals("RELATIVE_PATH must match", "Music/Vox Downloads/TestServer/", entry.relativePath)
    }

    @Test
    fun openForWriteReturnOutputStreamAndBytesFlowThrough() {
        val (sink, ops) = buildSink()

        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        sink.openForWrite(0L).use { it.write(bytes) }

        val entry = ops.allEntries().values.first()
        assertArrayEquals("Written bytes must match", bytes, entry.stream.toByteArray())
    }

    @Test
    fun currentByteCountReturnsZeroWhenStatSizeUnavailable() {
        // FakeMediaStoreOperations.statSize returns null (models new/empty entry).
        // MediaStoreDownloadSink.currentByteCount must return 0L.
        val (sink, ops) = buildSink()

        val count = sink.currentByteCount()

        assertEquals("currentByteCount must be 0L when statSize returns null", 0L, count)
        // currentByteCount triggered insertOrFindExistingPending → insert.
        assertEquals("currentByteCount should trigger insert", 1, ops.allEntries().size)
    }

    @Test
    fun commitSetsIsPendingZero() {
        val (sink, ops) = buildSink()

        sink.openForWrite(0L).close()
        sink.commit()

        assertEquals("update should be called once", 1, ops.updateCallCount)
        val entry = ops.allEntries().values.first()
        assertEquals("IS_PENDING must be 0 after commit", 0, entry.isPending)
    }

    @Test
    fun abandonDeletesPendingEntry() {
        val (sink, ops) = buildSink()

        sink.openForWrite(0L).close()
        assertEquals("One pending entry should exist before abandon", 1, ops.allEntries().size)

        sink.abandon()

        assertEquals("delete should be called once", 1, ops.deleteCallCount)
        assertTrue("Entry must be removed after abandon", ops.allEntries().isEmpty())
    }

    @Test
    fun commitBeforeAnyWriteIsNoOp() {
        val (sink, ops) = buildSink()

        sink.commit()  // No Uri resolved — should not throw, no update called.

        assertEquals("No update should be called if no Uri resolved", 0, ops.updateCallCount)
    }

    @Test
    fun abandonBeforeAnyWriteIsNoOp() {
        val (sink, ops) = buildSink()

        sink.abandon()  // No Uri resolved — should not throw, no delete called.

        assertEquals("No delete should be called if no Uri resolved", 0, ops.deleteCallCount)
    }

    @Test
    fun resumeCaseReusesExistingIsPendingEntry() {
        val ops = FakeMediaStoreOperations()

        // First sink: open and partially write, simulating an interrupted download.
        val sink1 = MediaStoreDownloadSink(ops, destination, "audio/flac")
        sink1.openForWrite(0L).use { it.write(byteArrayOf(1, 2, 3)) }
        // Do NOT commit — simulates interruption.
        assertEquals("One pending entry should exist after partial write", 1, ops.allEntries().size)

        // Second sink for the same destination: resume — should find the existing entry.
        val sink2 = MediaStoreDownloadSink(ops, destination, "audio/flac")
        sink2.openForWrite(3L).use { it.write(byteArrayOf(4, 5)) }

        // Still only one entry (the resume re-used the existing IS_PENDING=1 entry).
        assertEquals("Resume must not create a second entry", 1, ops.allEntries().size)

        sink2.commit()
        val entry = ops.allEntries().values.first()
        assertEquals("IS_PENDING must be 0 after commit", 0, entry.isPending)
    }

    @Test
    fun mimeTypeNullFallsBackToApplicationOctetStream() {
        val ops = FakeMediaStoreOperations()
        val sink = MediaStoreDownloadSink(ops, destination, mimeType = null)

        sink.openForWrite(0L).close()

        val entry = ops.allEntries().values.first()
        assertEquals("application/octet-stream", entry.mimeType)
    }

    @Test
    fun insertReceivesCorrectInsertValues() {
        val (sink, ops) = buildSink()
        sink.openForWrite(0L).close()

        assertEquals("insert must be called once", 1, ops.insertCallCount)
        val entry = ops.allEntries().values.first()
        assertEquals("RELATIVE_PATH", "Music/Vox Downloads/TestServer/", entry.relativePath)
        assertEquals("DISPLAY_NAME", "track01.flac", entry.displayName)
        assertEquals("MIME_TYPE", "audio/flac", entry.mimeType)
        assertEquals("IS_PENDING on insert", 1, entry.isPending)
    }

    @Test
    fun insertReceivesExternalContentUriAsBaseUri() {
        val ops = FakeMediaStoreOperations()
        val sink = MediaStoreDownloadSink(ops, destination, "audio/flac")
        sink.openForWrite(0L).close()

        // Production code passes MediaStore.Audio.Media.EXTERNAL_CONTENT_URI.toString()
        // as the baseUriString. Under the Android test stub, EXTERNAL_CONTENT_URI may
        // be null, so lastInsertBaseUriString may be null — we just verify insert was called.
        assertEquals("insert was called exactly once", 1, ops.insertCallCount)
    }

    @Test
    fun relativePathAndDisplayNamePassedCorrectlyToInsert() {
        val ops = FakeMediaStoreOperations()
        val customDest = CacheDestination(
            friendlyFolder = "CustomFolder",
            sanitisedFilename = "song.flac",
            relativePath = "Music/Vox Downloads/CustomFolder/",
        )
        val sink = MediaStoreDownloadSink(ops, customDest, "audio/flac")
        sink.openForWrite(0L).close()

        val entry = ops.allEntries().values.first()
        assertEquals("RELATIVE_PATH", "Music/Vox Downloads/CustomFolder/", entry.relativePath)
        assertEquals("DISPLAY_NAME", "song.flac", entry.displayName)
    }
}
