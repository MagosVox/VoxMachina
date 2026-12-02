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

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.voxmachinaaudio.player.data.FolderArtFinder
import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An existing sidecar art file detected in a song's parent directory —
 *  [SidecarArtLocator.find]'s result, feeding
 *  [SidecarArtWritePort.writeConflict]'s own DETECTED-filename requirement
 *  (replaces at the DETECTED filename always). */
data class ExistingSidecar(val uri: Uri, val displayName: String, val mimeType: String)

/**
 * Detects whether [parentDocumentUri] already holds a conventional sidecar
 * art file.
 *
 * The accept-path's own FILL-vs-CONFLICT decision for the SIDECAR carrier
 * (per [ArtCarrierDetector.ArtCarrier.Sidecar]): `null` -> no existing
 * sidecar -> [SidecarArtWritePort.writeFill]; non-null -> an existing
 * sidecar's [ExistingSidecar.uri]/[ExistingSidecar.displayName] MUST be
 * passed to [SidecarArtWritePort.writeConflict] verbatim (never a
 * library-default `"folder.jpg"` guess).
 */
fun interface SidecarArtLocator {
    suspend fun find(parentDocumentUri: Uri): ExistingSidecar?
}

/**
 * Production implementation — wraps [FolderArtFinder]'s existing SAF-native
 * sidecar-filename scan (the SAME mechanism [com.voxmachinaaudio.player.data.LibrarySyncManager]
 * already uses for the library's own read-side sidecar art) and re-queries
 * the matched document's `DISPLAY_NAME`/`MIME_TYPE` — a single cheap
 * metadata cursor query, never a byte read. **Why the re-query (not derived
 * from the matched docId string):** for an OPAQUE-token SAF authority (e.g.
 * Samsung MyFiles), a document's own docId is an internal token, NOT its
 * display name — deriving the filename from the docId string would be
 * silently WRONG on exactly those providers. [FolderArtFinder] itself
 * already resolves docId -> display-name internally for its own family/
 * extension matching, but does not expose that mapping back to its caller —
 * this class closes that gap with one extra query rather than duplicating
 * [FolderArtFinder]'s own directory walk.
 */
class SidecarArtLocatorImpl(
    private val context: Context,
    private val folderArtFinder: FolderArtFinder,
) : SidecarArtLocator {

    override suspend fun find(parentDocumentUri: Uri): ExistingSidecar? = withContext(Dispatchers.IO) {
        val treeAuthority = parentDocumentUri.authority ?: return@withContext null
        val parentDocId = SafTreeUriParsing.extractDocumentId(parentDocumentUri.toString()) ?: return@withContext null
        // FolderArtFinder.findSidecar only reads the `/tree/<rootDocId>` segment
        // off its `treeUri` argument (DocumentsContract.buildChildDocumentsUriUsingTree
        // extracts that segment and discards the rest) — passing the already-derived
        // parentDocumentUri itself is exactly what TagWriteBackOrchestrator's own
        // production write path already trusts for the SAME tree (SongDaoParentDocumentUriResolver's
        // own derivation), so this is not a new trust boundary.
        val sidecarUriString = folderArtFinder.findSidecar(treeAuthority, parentDocId, parentDocumentUri)
            ?: return@withContext null
        val sidecarUri = Uri.parse(sidecarUriString)
        queryMeta(sidecarUri)?.let { (name, mime) -> ExistingSidecar(sidecarUri, name, mime) }
    }

    private fun queryMeta(uri: Uri): Pair<String, String>? = try {
        context.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (nameIdx < 0) return null
            val name = cursor.getString(nameIdx) ?: return null
            // A missing/unreported MIME is rare for an image file a
            // FolderArtFinder-matched extension already implies — default to
            // the most common cover-art MIME rather than refuse the whole
            // conflict-replace over a provider that omits this column.
            val mime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null) ?: "image/jpeg"
            name to mime
        }
    } catch (e: Exception) {
        null
    }
}
