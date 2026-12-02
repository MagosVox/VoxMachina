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

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract

/**
 * The one SAF single-directory child listing, used by [SafDocumentWritePort] (with its own
 * `resolver`) and the lyric sidecar leg. `documentNamed` is exact-match and tri-state with no
 * listing to filter, so the lyric sidecar leg cannot reuse it.
 *
 * **Total guard:** the lister is TOTAL —
 * the cursor walk is guarded too, so a mid-iteration throw yields `null`.
 * That is the fail-safe direction on all
 * three of the port's callers (`createAndCopy` skips its stale-temp reap, `recoverOrphanedTemps`
 * skips the parent, `documentNamed` answers `Undetermined`): no marker is cleared and no temp
 * is promoted or reaped on an ambiguous answer. Witnessed through the real port by
 * `SafDocumentWritePortMidIterationTest`.
 *
 * Narrow, single-directory, single-level — deliberately NOT
 * [com.voxmachinaaudio.player.data.SafFilesystemScanner]'s recursive tree walker ("do not
 * invent a parallel scanner" — this is a bounded lookup, not a scan).
 *
 * **A malformed cursor (requested columns absent) returns `null`, not `emptyList()`.**
 * That is closer to "the listing failed" than "confirmed empty" —
 * mapping it to `null` keeps `documentNamed`'s tri-state fail-safe (a marker is only ever
 * cleared on a genuine `Absent`, never on an ambiguous provider result).
 */
internal object SafChildLister {

    /**
     * Lists [parentUri]'s direct children as [SafDirEntry]s, or `null` if the listing itself
     * failed (permission revoked, provider gone, a cursor missing its requested columns, a
     * cursor that throws part-way through its iteration — etc; the caller skips that parent
     * for this pass rather than treating it as "zero entries found"). **Total:** the whole
     * body, the cursor walk included, is guarded — a throw anywhere is `null` (the `null`
     * contract holds at the lister itself, not only at the `query()` call).
     *
     * [signal], when given, is passed to `ContentResolver.query`: a provider that honours
     * cancellation makes the blocking call throw `OperationCanceledException` (a failed
     * listing, so `null`) and thereby releases the thread; a signal-blind provider is not
     * released and simply drains. The lyric sidecar leg cancels it when its slot entry is
     * superseded by another folder. The write port passes none.
     */
    fun list(resolver: ContentResolver, parentUri: Uri, signal: CancellationSignal? = null): List<SafDirEntry>? {
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(
                parentUri,
                DocumentsContract.getDocumentId(parentUri),
            )
        }.getOrNull() ?: return null

        val cursor = runCatching {
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null,
                null,
                null,
                signal,
            )
        }.getOrNull() ?: return null

        return runCatching {
            cursor.use { c ->
                val docIdIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (docIdIdx < 0 || nameIdx < 0) return@use null
                val out = mutableListOf<SafDirEntry>()
                while (c.moveToNext()) {
                    val docId = c.getString(docIdIdx) ?: continue
                    val name = c.getString(nameIdx) ?: continue
                    out += SafDirEntry(name, DocumentsContract.buildDocumentUriUsingTree(parentUri, docId))
                }
                out
            }
        }.getOrNull()
    }
}
