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

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing

/**
 * The thin Android-touching edge of the playlist transfer — the only code of the transfer that
 * touches a `ContentResolver` (the ViewModel facade only hands it the resolver). Each function
 * is a one-step conversion or query; the logic they feed is pure and lives elsewhere
 * ([PlaylistTransfer], [mappedDirectoryFor], [M3uLimits]).
 *
 * **Threading.** [queryDisplayName], [readBounded] and the [ContentResolverImportSource]
 * members that call them perform blocking provider or file I/O (a `ContentResolver` query, a
 * stream read) and must be called off the main thread; the ViewModel dispatches the transfer on
 * `Dispatchers.IO`. [parentDocumentUriFor] and [m3u8Mime] are pure conversions (a URI parse, an
 * in-memory MIME lookup) and perform no I/O.
 *
 * What a JVM test cannot reach here — the MIME's effect on the landed name, the system
 * picker's authorities, the `DISPLAY_NAME` and folder-name queries on a real provider, the
 * transient grant's lifetime — is checked on a device.
 */
object M3uEdges {

    /** Used when the platform has no MIME for `m3u8` — passed through so no extension is coerced. */
    const val FALLBACK_MIME = "application/octet-stream"

    /**
     * The picked tree's parent document URI — `buildDocumentUriUsingTree(tree, treeDocId)`,
     * the tree id taken through the house parser ([SafTreeUriParsing.extractTreeDocId]). Null
     * when the tree id cannot be read (typed `FOLDER_UNREADABLE` upstream). Precedent:
     * `SongDaoParentDocumentUriResolver`. A tree URI is not itself a document URI, so handing
     * it to `createDocument` would fail on device while every JVM test stayed green.
     */
    fun parentDocumentUriFor(treeUri: Uri): Uri? {
        val treeDocId = SafTreeUriParsing.extractTreeDocId(treeUri.toString()) ?: return null
        return runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId) }.getOrNull()
    }

    /**
     * The MIME for a written `.m3u8`, resolved here and passed into the transfer as a string:
     * `MimeTypeMap`'s own answer for the extension, or [FALLBACK_MIME] when it has none — so
     * AOSP's `splitFileName` never coerces the extension to match a foreign MIME.
     */
    fun m3u8Mime(): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension("m3u8") ?: FALLBACK_MIME

    /**
     * The display name of [uri] — a picked file's, or the chosen folder's document (for the
     * summary) — or null when the query fails or yields nothing. `OpenableColumns.DISPLAY_NAME`
     * and `DocumentsContract.Document.COLUMN_DISPLAY_NAME` are the same column (`_display_name`),
     * so one query serves both.
     */
    fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    /**
     * Reads at most [limit] + 1 bytes of [uri]: [BoundedRead.Bytes] when it fits,
     * [BoundedRead.TooLarge] past the cap, [BoundedRead.Unreadable] when no stream opens or the
     * read fails.
     */
    fun readBounded(resolver: ContentResolver, uri: Uri, limit: Int = M3uLimits.MAX_BYTES): BoundedRead =
        try {
            resolver.openInputStream(uri)?.use { M3uLimits.readBounded(it, limit) } ?: BoundedRead.Unreadable
        } catch (_: Exception) {
            BoundedRead.Unreadable
        }

    /**
     * A picked document as a [PlaylistTransfer.ImportSource] over a real [ContentResolver]. Its
     * [displayName] and [readBounded] members perform blocking provider and file I/O (a name
     * query, a bounded stream read) and must be called off the main thread; the ViewModel dispatches them on
     * `Dispatchers.IO`. [mappedDirectory] is a pure conversion (a URI parse) and performs no I/O.
     */
    class ContentResolverImportSource(
        private val resolver: ContentResolver,
        private val uri: Uri,
    ) : PlaylistTransfer.ImportSource {

        override fun displayName(): String? = queryDisplayName(resolver, uri)

        override fun mappedDirectory(): String? {
            val authority = uri.authority ?: return null
            val documentId = SafTreeUriParsing.extractDocumentId(uri.toString()) ?: return null
            return mappedDirectoryFor(authority, documentId)
        }

        override fun readBounded(limit: Int): BoundedRead = readBounded(resolver, uri, limit)
    }
}
