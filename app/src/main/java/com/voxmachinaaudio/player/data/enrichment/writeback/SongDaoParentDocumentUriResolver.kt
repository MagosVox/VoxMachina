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

import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing

/**
 * Production `parentDocumentUriFor: suspend (Long) -> Uri?` resolver.
 *
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept],
 * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator],
 * and `FieldRevertOrchestrator` all take a `parentDocumentUriFor: suspend (Long) -> Uri?`
 * resolver ([com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort.createAndCopy]'s
 * `parentDocumentUri` argument) — SAF has no generic
 * child-docId -> parent-docId API, so the caller must derive it.
 *
 * **How it derives the parent (two legs).**
 *
 * 1. **SAF-shaped `uri` (primary leg).** Looks up
 *    [songId]'s own [com.voxmachinaaudio.player.data.db.SongEntity] via
 *    [SongDao.findSongById], reads its `uri` (the CHILD document's own
 *    content URI — [com.voxmachinaaudio.player.data.db.SongEntity.uri]'s
 *    KDoc), and derives the PARENT tree-document URI via
 *    [SafTreeUriParsing.parentDocumentUriStringOf] — pure string manipulation
 *    (strips the last path segment off the child's own docId), never a
 *    SAF/DocumentsContract round-trip and never a read of the separately-stored
 *    [com.voxmachinaaudio.player.data.db.SongEntity.parentDocId] column
 *    (deriving fresh from the URI being written is self-consistent by
 *    construction). This leg only succeeds when `uri` is document-shaped
 *    (carries a `/document/` path segment, per
 *    [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.isDocumentShaped] —
 *    the SAME single-sourced predicate
 *    [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]'s
 *    own child-leg discrimination consumes) —
 *    true for SAF-origin rows, false for MediaStore-origin rows (`content://media/...`).
 * 2. **Coordinate fallback.** When leg 1
 *    fails (MS-origin `uri`, or a malformed/root-with-no-parent SAF `uri`) AND
 *    the row carries non-blank [com.voxmachinaaudio.player.data.db.SongEntity.treeAuthority]/
 *    [com.voxmachinaaudio.player.data.db.SongEntity.parentDocId] (populated
 *    at scan time by [com.voxmachinaaudio.player.data.LibrarySyncManager] —
 *    `CanonicalLocationSynthesizer.docIdForFilesystemPath` +
 *    `queryMediaStoreSongs`'s seed-row assembly), resolves the covering grant's
 *    tree URI via [resolveTreeUri] — REUSE of
 *    [com.voxmachinaaudio.player.data.LibrarySyncManager.resolveTreeUriFor]
 *    verbatim (do not build a second resolver) —
 *    and builds the parent document URI with
 *    [DocumentsContract.buildDocumentUriUsingTree], never string concatenation.
 *    Because leg 1 is always attempted FIRST and already succeeds for every
 *    SAF-origin row, this leg engages only for the MS cohort (plus the rare
 *    SAF edge case leg 1 could never resolve anyway).
 *
 * **Wiring.** `MainActivity`'s
 * `EnrichmentReviewViewModel` factory supplies
 * `SongDaoParentDocumentUriResolver(songDao, resolveTreeUri)::resolve` as the
 * `parentDocumentUriFor` argument at construction.
 *
 * Returns null when: no [com.voxmachinaaudio.player.data.db.SongEntity]
 * exists for [songId]; leg 1 fails AND (the row has no coordinates, OR
 * [resolveTreeUri] cannot match a covering grant — revoked/transient, OR
 * [DocumentsContract.buildDocumentUriUsingTree] throws on a malformed docId) —
 * fails closed, never a guessed parent. Every null-return path this class can
 * reach logs a diagnostic breadcrumb.
 */
class SongDaoParentDocumentUriResolver(
    private val songDao: SongDao,
    private val resolveTreeUri: suspend (treeAuthority: String, parentDocId: String) -> Uri? = { _, _ -> null },
) {

    suspend fun resolve(songId: Long): Uri? {
        val entity = songDao.findSongById(songId)
        if (entity == null) {
            Log.w(TAG, "resolve: no SongEntity for songId=$songId")
            return null
        }

        val fromUri = SafTreeUriParsing.parentDocumentUriStringOf(entity.uri)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (fromUri != null) return fromUri

        val treeAuthority = entity.treeAuthority
        val parentDocId = entity.parentDocId
        if (treeAuthority.isNullOrBlank() || parentDocId.isNullOrBlank()) {
            Log.w(TAG, "resolve: songId=$songId has no document-shaped uri and no " +
                "(treeAuthority, parentDocId) coordinates — cannot derive a parent (fail-closed)")
            return null
        }

        val treeUri = resolveTreeUri(treeAuthority, parentDocId)
        if (treeUri == null) {
            Log.w(TAG, "resolve: songId=$songId — resolveTreeUri found no covering grant for " +
                "treeAuthority=$treeAuthority parentDocId=$parentDocId (revoked/transient — fail-closed)")
            return null
        }

        val derived = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        }.getOrNull()
        if (derived == null) {
            Log.w(TAG, "resolve: songId=$songId — buildDocumentUriUsingTree failed for " +
                "treeUri=$treeUri parentDocId=$parentDocId")
        }
        return derived
    }

    private companion object {
        private const val TAG = "SongDaoParentDocUriResolver"
    }
}
