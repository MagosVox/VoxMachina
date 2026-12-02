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

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-directory folder-art sidecar finder for the SAF era.
 *
 * Scans a SAF directory (granted tree-URI + parent docId) for one of twenty
 * conventional cover-art filenames in priority order. Two-axis precedence —
 * **family** outranks **extension**:
 *   - family: cover > folder > album > front > albumart
 *   - extension (within family): .jpg > .jpeg > .png > .webp
 * Concretely: `cover.png` beats `folder.jpg` (cover-family wins despite
 * lesser extension); `cover.jpg` beats `cover.png` (within-family extension
 * order); `front.png` beats `albumart.jpeg` (front-family beats
 * albumart-family despite lesser extension).
 *
 * First match wins. Comparison on `COLUMN_DISPLAY_NAME` is case-insensitive —
 * the cursor display name is lowercased at insertion ([walkForSidecar] :117)
 * and [SIDECAR_NAMES] entries are all-lowercase, so storage that exposes
 * `COVER.JPG` matches the same as `cover.jpg`.
 *
 * **Cache:** [ConcurrentHashMap] keyed on `"saf:authority:parentDocId"`.
 * Read-then-write pattern (no `computeIfAbsent`) — at most two concurrent
 * directory walks per uncached directory under parallel-2 fan-out, with
 * identical outcomes.
 *
 * **Cache lifetime:** reset at scan completion via [clearCache].
 */
class FolderArtFinder(private val context: Context) {

    /**
     * Cache: `"saf:authority:parentDocId"` → absolute child document URI string
     * (or empty string sentinel for "no sidecar found").
     */
    private val cache = ConcurrentHashMap<String, String>()

    /**
     * Returns the document-URI string of the first matching sidecar art file in
     * the SAF directory addressed by ([treeAuthority], [parentDocId], [treeUri]),
     * or null when none is found.
     *
     * Priority order: family (cover > folder > album > front > albumart)
     * outranks extension (.jpg > .jpeg > .png > .webp). See class KDoc for examples.
     * Case-insensitive `COLUMN_DISPLAY_NAME` match.
     */
    fun findSidecar(treeAuthority: String, parentDocId: String, treeUri: Uri): String? {
        if (treeAuthority.isBlank() || parentDocId.isBlank()) return null
        val key = "saf:$treeAuthority:$parentDocId"
        val cached = cache[key]
        if (cached != null) {
            return cached.ifEmpty { null }
        }

        val found = walkForSidecar(treeUri, parentDocId)
        cache[key] = found ?: ""
        return found
    }

    private fun walkForSidecar(treeUri: Uri, parentDocId: String): String? {
        val childUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "buildChild failed: $parentDocId", e)
            return null
        }
        // Collect display-name -> doc-id for every direct child, then pick the
        // highest-priority sidecar that exists. Single-cursor pass per directory.
        val byName = HashMap<String, String>(8)
        try {
            context.contentResolver.query(
                childUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null, null, null,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "query SecurityException at $parentDocId", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "query IllegalArgumentException at $parentDocId", e)
            null
        }?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIdx < 0 || nameIdx < 0) return@use
            while (cursor.moveToNext()) {
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = cursor.getString(nameIdx) ?: continue
                val docId = cursor.getString(idIdx) ?: continue
                byName[name.lowercase()] = docId
            }
        }
        for (sidecar in SIDECAR_NAMES) {
            val match = byName[sidecar] ?: continue
            return try {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, match).toString()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "buildDocUri failed: $match", e)
                null
            }
        }
        return null
    }

    /**
     * Clear the sidecar cache. Must be called at the end of each scan so that
     * folder-contents changes on the next scan are reflected.
     */
    fun clearCache() {
        cache.clear()
    }

    companion object {
        private const val TAG = "FolderArtFinder"

        /**
         * Candidate sidecar filenames in priority order. Two-axis precedence:
         * **family** (cover > folder > album > front > albumart) outranks
         * **extension** (.jpg > .jpeg > .png > .webp). The list is the linear
         * product: each family's four extensions appear contiguously before the
         * next family's first extension, so a single forward scan
         * ([walkForSidecar] :120) yields the correct winner.
         *
         * `.webp` ranks last within each family:
         * it sits at a strictly LATER position (higher index) than every
         * pre-existing entry in its family, so the forward scan reaches those
         * entries first and no folder that already resolved a cover re-picks.
         * A `.webp` wins only when it is the sole art in its family-or-higher.
         *
         * All entries are lowercase — the comparator at [walkForSidecar] :117
         * lowercases the cursor display name before insertion, so any entry
         * containing uppercase characters would never match and is a defect.
         */
        val SIDECAR_NAMES = listOf(
            "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
            "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
            "album.jpg", "album.jpeg", "album.png", "album.webp",
            "front.jpg", "front.jpeg", "front.png", "front.webp",
            "albumart.jpg", "albumart.jpeg", "albumart.png", "albumart.webp",
        )
    }
}
