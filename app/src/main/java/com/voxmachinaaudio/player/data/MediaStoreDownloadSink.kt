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

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import com.voxmachinaaudio.player.audio.source.network.DownloadSink
import java.io.IOException
import java.io.OutputStream

private const val TAG = "MediaStoreDownloadSink"


/**
 * Plain Kotlin holder for the fields passed to a MediaStore insert or update.
 *
 * Using this instead of `android.content.ContentValues` directly in [MediaStoreOperations]
 * allows unit tests to avoid the Android `ContentValues` stub issue:
 * `ContentValues.put(String, String)` is a `final void` method in the JVM stub — it does
 * nothing under `testOptions.unitTests.isReturnDefaultValues = true`, so values written
 * via `put` can never be read back via `getAsString`/`getAsInteger` in pure JVM tests.
 *
 * [ContentResolverOperations] converts this to a real [ContentValues] at the Android edge.
 */
data class MediaStoreInsertValues(
    val relativePath: String,
    val displayName: String,
    val mimeType: String,
    val isPending: Int,
)

/**
 * Plain Kotlin holder for the IS_PENDING field update (only field changed on [commit]).
 */
data class MediaStoreUpdateValues(val isPending: Int)


/**
 * Thin abstraction over the ContentResolver operations used by [MediaStoreDownloadSink].
 *
 * Exists solely to allow in-memory fakes in unit tests, because [ContentResolver]'s
 * relevant methods are `final` on the JVM test stub and cannot be overridden.
 * `ContentValues.put/getAsString/getAsInteger` are also stubbed-to-null under
 * `testOptions.unitTests.isReturnDefaultValues = true`, making ContentValues unusable
 * as a data carrier in pure JVM tests.
 *
 * **URI handles as Strings:** This interface uses `String` as the URI handle type
 * (e.g. `"content://media/external/audio/media/42"`). This allows pure-JVM test fakes
 * to operate without `android.net.Uri` — which is an abstract class with a broken stub
 * under `isReturnDefaultValues = true` (all factory methods return null). The production
 * implementation [ContentResolverOperations] converts between String and [android.net.Uri]
 * at the Android edge.
 *
 * This interface uses pure-Kotlin [MediaStoreInsertValues] and [MediaStoreUpdateValues]
 * data classes instead of [android.content.ContentValues]. The production implementation
 * [ContentResolverOperations] maps them to real [ContentValues] at the Android edge.
 */
interface MediaStoreOperations {

    /**
     * Inserts a new IS_PENDING=1 entry. Returns the entry's URI string, or null on failure.
     * The [baseUriString] is always the string form of
     * [MediaStore.Audio.Media.EXTERNAL_CONTENT_URI] in production.
     */
    fun insert(baseUriString: String?, values: MediaStoreInsertValues): String?

    /**
     * Opens an [OutputStream] for the given URI string with the specified mode
     * (`"wt"` or `"wa"`).
     */
    fun openOutputStream(uriString: String, mode: String): OutputStream?

    /**
     * Returns the on-disk byte count for an existing entry, or null if the
     * file descriptor cannot be opened (new entry, no bytes yet).
     */
    fun statSize(uriString: String): Long?

    /** Flips IS_PENDING on the given URI. Returns the number of rows updated. */
    fun update(uriString: String, values: MediaStoreUpdateValues): Int

    /** Deletes the entry at [uriString]. Returns the number of rows deleted. */
    fun delete(uriString: String): Int

    /**
     * Queries for the MediaStore `_ID` of the first existing IS_PENDING=1 entry matching
     * [relativePath] and [displayName]. Returns the `_ID` as a [Long], or null if no
     * matching entry exists or if the query cannot be performed.
     *
     * **Why Long? rather than Cursor?:** `android.database.Cursor` is an Android framework
     * interface whose stub implementations under `testOptions.unitTests.isReturnDefaultValues`
     * return default values for all methods (e.g. `moveToFirst()` → `false`). Returning the
     * resolved ID directly avoids the stub problem and simplifies callers — they only need
     * the ID to reconstruct the URI string, not the full Cursor API.
     *
     * The [baseUriString] is the string form of [MediaStore.Audio.Media.EXTERNAL_CONTENT_URI].
     * May be null in pure-JVM test environments — implementations that rely on a real
     * `ContentResolver` may return null when [baseUriString] is null.
     */
    fun queryPendingId(
        baseUriString: String?,
        relativePath: String,
        displayName: String,
    ): Long?
}


/**
 * Production [MediaStoreOperations] backed by a real [ContentResolver].
 * Converts pure-Kotlin [MediaStoreInsertValues] / [MediaStoreUpdateValues] to
 * [ContentValues] at the Android edge. Converts between String URI handles and
 * [android.net.Uri] at the Android boundary.
 */
class ContentResolverOperations(private val cr: ContentResolver) : MediaStoreOperations {

    override fun insert(baseUriString: String?, values: MediaStoreInsertValues): String? {
        val baseUri = baseUriString?.let { Uri.parse(it) } ?: return null
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, values.relativePath)
            put(MediaStore.MediaColumns.DISPLAY_NAME, values.displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, values.mimeType)
            put(MediaStore.MediaColumns.IS_PENDING, values.isPending)
        }
        return cr.insert(baseUri, cv)?.toString()
    }

    override fun openOutputStream(uriString: String, mode: String): OutputStream? =
        cr.openOutputStream(Uri.parse(uriString), mode)

    override fun statSize(uriString: String): Long? =
        cr.openFileDescriptor(Uri.parse(uriString), "r")?.use { it.statSize }

    override fun update(uriString: String, values: MediaStoreUpdateValues): Int {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, values.isPending)
        }
        return cr.update(Uri.parse(uriString), cv, null, null)
    }

    override fun delete(uriString: String): Int =
        cr.delete(Uri.parse(uriString), null, null)

    override fun queryPendingId(
        baseUriString: String?,
        relativePath: String,
        displayName: String,
    ): Long? {
        val baseUri = baseUriString?.let { Uri.parse(it) } ?: return null
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection =
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
            "${MediaStore.MediaColumns.IS_PENDING} = 1"
        val args = arrayOf(relativePath, displayName)
        return cr.query(baseUri, projection, selection, args, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
            } else {
                null
            }
        }
    }
}


/**
 * Production [DownloadSink] backed by a MediaStore Uri in shared external storage.
 *
 * **Layout:**
 * Files land at `Music/Vox Downloads/<friendlyFolder>/<sanitisedFilename>` — visible
 * to standard file managers, survive Vox uninstall. MediaStore insert IS the registration:
 * insert returns the destination Uri before any bytes are written; no `MediaScannerConnection`
 * call is needed.
 *
 * **IS_PENDING workflow:**
 * 1. [openForWrite] inserts with `IS_PENDING=1` (or finds an existing pending entry for resume).
 * 2. [commit] flips `IS_PENDING=0`. The file is now visible to file managers and MediaStore.
 * 3. [abandon] deletes the pending entry via [MediaStoreOperations.delete].
 *
 * **Append semantics (resume):**
 * - `rangeStart == 0`: truncate-on-open via mode `"wt"`.
 * - `rangeStart > 0`: append mode via `"wa"`.
 *
 * **currentByteCount:** Returns the on-disk byte count via [MediaStoreOperations.statSize].
 * Returns `0L` if stat is unavailable (new entry, no bytes yet).
 *
 * **API floor:** `RELATIVE_PATH`, `IS_PENDING`, and `EXTERNAL_CONTENT_URI` are API 29 native.
 * minSdk is 29. No `Build.VERSION.SDK_INT` branches.
 *
 * **Not thread-safe.** The [DownloadCoordinator] serialises downloads.
 *
 * **Testability:** Accepts [MediaStoreOperations] so unit tests substitute
 * [FakeMediaStoreOperations] (in `MediaStoreDownloadSinkTest`) without Robolectric.
 * The interface uses `String` URI handles rather than `android.net.Uri` so that
 * pure-JVM fakes can avoid the broken `Uri` stub in `testOptions.unitTests.isReturnDefaultValues`.
 *
 * Convenience constructor: [MediaStoreDownloadSink(ContentResolver, CacheDestination, String?)]
 * wraps ContentResolver in [ContentResolverOperations] automatically.
 */
class MediaStoreDownloadSink(
    private val ops: MediaStoreOperations,
    private val destination: CacheDestination,
    private val mimeType: String?,
) : DownloadSink {

    /**
     * Convenience constructor for production use. Wraps [contentResolver] in
     * [ContentResolverOperations] automatically.
     */
    constructor(
        contentResolver: ContentResolver,
        destination: CacheDestination,
        mimeType: String?,
    ) : this(
        ops = ContentResolverOperations(contentResolver),
        destination = destination,
        mimeType = mimeType,
    )

    /**
     * The MediaStore URI string for this sink. Null until first use. Stable once resolved.
     * Stored as String rather than android.net.Uri so the in-memory test fake can operate
     * without the broken Uri stub.
     */
    private var uriString: String? = null

    /**
     * Opens a write stream for the MediaStore entry.
     *
     * Mode is `"wt"` for `rangeStart == 0` (fresh download, truncate-on-open) or
     * `"wa"` for `rangeStart > 0` (resume, append mode).
     *
     * @throws IOException if [MediaStoreOperations.openOutputStream] returns null.
     */
    override fun openForWrite(rangeStart: Long): OutputStream {
        if (uriString == null) {
            uriString = insertOrFindExistingPending()
        }
        val mode = if (rangeStart > 0L) "wa" else "wt"
        return ops.openOutputStream(uriString!!, mode)
            ?: throw IOException(
                "openOutputStream returned null for uriString=$uriString mode=$mode",
            )
    }

    /**
     * Returns the number of bytes already written. `0L` if unavailable.
     * Triggers [insertOrFindExistingPending] if no Uri has been resolved yet.
     */
    override fun currentByteCount(): Long {
        val resolvedUri = uriString ?: insertOrFindExistingPending().also { uriString = it }
        return ops.statSize(resolvedUri) ?: 0L
    }

    /** Flips `IS_PENDING=0`. No-op if no Uri resolved yet. */
    override fun commit() {
        val resolvedUri = uriString ?: return
        val updated = ops.update(resolvedUri, MediaStoreUpdateValues(isPending = 0))
        if (updated == 0) {
            Log.w(TAG, "commit: update returned 0 for uriString=$resolvedUri")
        } else {
            Log.d(TAG, "commit: IS_PENDING=0 set for uriString=$resolvedUri")
        }
    }

    /** Deletes the pending entry. No-op if no Uri resolved yet. */
    override fun abandon() {
        val resolvedUri = uriString ?: return
        val deleted = ops.delete(resolvedUri)
        if (deleted == 0) {
            Log.w(TAG, "abandon: delete returned 0 for uriString=$resolvedUri — may already be gone")
        } else {
            Log.d(TAG, "abandon: deleted pending entry uriString=$resolvedUri")
        }
        uriString = null
    }


    private fun insertOrFindExistingPending(): String {
        val existingUri = findExistingPendingUriString()
        if (existingUri != null) {
            Log.d(TAG, "insertOrFindExistingPending: resuming existing pending at $existingUri")
            return existingUri
        }

        val baseUriString = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI?.toString()
        val insertedUri = ops.insert(
            baseUriString,
            MediaStoreInsertValues(
                relativePath = destination.relativePath,
                displayName = destination.sanitisedFilename,
                mimeType = mimeType ?: "application/octet-stream",
                isPending = 1,
            ),
        ) ?: throw IOException(
            "MediaStoreOperations.insert returned null — storage unavailable or permission denied. " +
                "RELATIVE_PATH=${destination.relativePath} DISPLAY_NAME=${destination.sanitisedFilename}",
        )
        Log.d(TAG, "insertOrFindExistingPending: inserted new pending at $insertedUri")
        return insertedUri
    }

    private fun findExistingPendingUriString(): String? {
        val baseUriString = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI?.toString()
        // Fallback base URI for JVM test environments where EXTERNAL_CONTENT_URI resolves to
        // null (Android stub). In production (API 29+) EXTERNAL_CONTENT_URI is never null and
        // always equals this constant; the fallback branch is unreachable on device.
        val effectiveBase = baseUriString ?: EXTERNAL_AUDIO_BASE_URI
        val id = ops.queryPendingId(
            baseUriString = baseUriString,
            relativePath = destination.relativePath,
            displayName = destination.sanitisedFilename,
        ) ?: return null
        // Construct the URI string directly rather than via Uri.withAppendedPath —
        // the latter is an Android API that returns null in JVM test stubs.
        return "$effectiveBase/$id"
    }

    companion object {
        /**
         * Stable base URI for `MediaStore.Audio.Media.EXTERNAL_CONTENT_URI`.
         * Used as a fallback in JVM unit-test environments where the Android stub returns
         * null for `EXTERNAL_CONTENT_URI`. Never reached on real Android devices (API 29+).
         */
        private const val EXTERNAL_AUDIO_BASE_URI = "content://media/external/audio/media"
    }
}
