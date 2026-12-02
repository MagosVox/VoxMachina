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

package com.voxmachinaaudio.player.data.saf

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract

/**
 * Production [PersistableUriPermissionProbe] backed by a [ContentResolver].
 *
 * Implements the belt-and-suspenders two-arm probe documented in
 * [PersistableUriPermissionProbe]:
 *
 * **Arm 1 — pre-check (cheap, in-process):**
 * Reads `contentResolver.persistedUriPermissions` and asserts `persistedTreeUriString`
 * appears with `isReadPermission = true`. Non-blocking; no IPC. Returns `false`
 * immediately if absent — if the OS-tracked list doesn't have the grant, the
 * provider certainly won't honour it.
 *
 * **Arm 2 — authoritative probe (binder round-trip):**
 * Queries `DocumentsContract.buildDocumentUriUsingTree(parsedUri, rootDocId)` for
 * `COLUMN_DOCUMENT_ID`. `rootDocId` must be the FULL tree docId (see
 * [PersistableUriPermissionProbe.probe]'s `@param rootDocId` — e.g. `"XXXX-XXXX:Music"`
 * for a sub-tree grant, not the bare volume segment `"XXXX-XXXX"`); `buildDocumentUriUsingTree`
 * requires a document ID that is a genuine descendant of the tree, and a colon-less
 * segment is not. A non-null cursor with
 * `count > 0` confirms the provider holds and honours the grant. Wrapped in `runCatching`
 * to absorb:
 * - `SecurityException` — permission revoked at OS level.
 * - `FileNotFoundException` — provider mishandles the URI; treat as revoked.
 * - `RemoteException` — binder transport fault; transient; treat as revoked.
 *
 * `openAssetFileDescriptor` is explicitly NOT used here — SAF tree roots are
 * `MIME_TYPE_DIR`; that call throws `FileNotFoundException` on directory URIs on most
 * providers including Samsung MyFiles. The metadata-query
 * is semantically equivalent to "would the SAF walker succeed" because the walker opens
 * directory cursors identically.
 *
 * The [probe] parameter is a String (not [Uri]) so that the JVM-testable
 * [FakePersistableUriPermissionProbe] can key on the raw string without invoking
 * [Uri.parse], which silently returns null in JVM unit tests. [Uri.parse] is called
 * internally here, inside the production implementation that only runs on Android.
 *
 * Threading: safe on `Dispatchers.IO`; `persistedUriPermissions` is non-blocking,
 * `contentResolver.query` does a binder round-trip that is IO-safe.
 */
internal class AndroidPersistableUriPermissionProbe(
    contentResolver: ContentResolver,
) : PersistableUriPermissionProbe {

    private val contentResolver: ContentResolver = contentResolver

    override fun probe(persistedTreeUriString: String, rootDocId: String): Boolean {
        val persistedTreeUri = Uri.parse(persistedTreeUriString) ?: return false

        // Arm 1: cheap in-process cache pre-check.
        val cached = contentResolver.persistedUriPermissions.any {
            it.uri == persistedTreeUri && it.isReadPermission
        }
        if (!cached) return false

        // Arm 2: authoritative metadata-query — crosses provider boundary.
        return runCatching {
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(
                persistedTreeUri,
                rootDocId,
            )
            contentResolver.query(
                rootDocUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )?.use { cursor -> cursor.count > 0 } ?: false
        }.getOrElse {
            // SecurityException (permission revoked), FileNotFoundException (provider
            // mishandles the URI), RemoteException (binder transport fault — transient).
            // All three resolve to false: probe failed → permission considered not held.
            false
        }
    }
}
