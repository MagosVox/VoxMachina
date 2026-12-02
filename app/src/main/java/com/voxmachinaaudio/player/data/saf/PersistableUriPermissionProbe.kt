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

import android.net.Uri

/**
 * Test-seam abstraction for sync-time permission verification.
 *
 * **Doctrinal scope:** Sync-entry permission probe invoked by
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.reconcileVolumeUuids] for each
 * UUID-anchored [com.voxmachinaaudio.player.data.db.LibraryRootEntity] to determine
 * whether a persisted tree-URI grant is still honoured by the OS and the DocumentsProvider.
 *
 * **Why two probe arms are mandated** (belt-and-suspenders; neither alone is sufficient):
 *
 * 1. **`persistedUriPermissions` cache pre-check** — a cheap, in-process list maintained by
 *    the OS. Fast and non-blocking, but unreliable as an authoritative source: Samsung MyFiles
 *    USB is documented to leave stale entries in `persistedUriPermissions` after a hub
 *    re-enumeration silently revokes the provider-level grant. The cache *lies* for this
 *    cohort — the exact cohort this probe is designed to serve.
 *
 * 2. **Metadata-query authoritative probe** via
 *    `contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId), ...)` —
 *    crosses the DocumentsProvider boundary; the provider must hold and honour the grant to
 *    return a cursor. Works on directory documents (SAF tree roots are `MIME_TYPE_DIR`), unlike
 *    `openAssetFileDescriptor` which throws `FileNotFoundException` on directories.
 *    Exception classes absorbed by `runCatching`:
 *    - `SecurityException` — permission revoked at OS level.
 *    - `FileNotFoundException` — provider mishandles the URI (treat as revoked).
 *    - `RemoteException` — binder transport fault (transient; treat as revoked; recovers next sync).
 *
 * Both probes must pass for permission to be considered held. Failure of either arm fires
 * the re-grant toast (the probe receives the full tree docId, see [probe]'s `@param rootDocId`).
 *
 * **Fake test seam:** [com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe]
 * is keyed on `persistedTreeUri` (the first argument) to match the caller-visible URI surface,
 * not the internally-derived `rootDocUri` used inside the production probe.
 */
interface PersistableUriPermissionProbe {

    /**
     * Returns `true` iff both probe arms confirm the grant is still held:
     * (1) the pre-check finds `persistedTreeUriString` in `persistedUriPermissions` with
     * read permission, AND (2) a metadata-query on the tree root document succeeds —
     * i.e. the DocumentsProvider honours the grant and returns a cursor with at least
     * one row.
     *
     * Returns `false` on any probe failure or exception. Callers treat `false` as
     * "permission not held" and surface a re-grant prompt.
     *
     * The parameter is a [String] rather than [Uri] so that test fakes can key on the
     * caller-visible string surface without invoking [android.net.Uri.parse], which is a
     * framework static that silently returns null in JVM unit tests (same silent-degradation
     * class as `DocumentsContract.getTreeDocumentId`). Production
     * implementations parse the string internally via [android.net.Uri.parse].
     *
     * @param persistedTreeUriString The SAF tree URI as stored in
     *   [com.voxmachinaaudio.player.data.db.LibraryRootEntity.treeUri] — the raw string.
     * @param rootDocId The FULL tree docId — e.g. `"XXXX-XXXX:"` for a root-document
     *   grant or `"XXXX-XXXX:Music"` for a sub-tree grant — extracted via
     *   [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId], NOT
     *   via `DocumentsContract.getTreeDocumentId` (JVM-test silent-degradation bug). Passing
     *   [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractVolumeSegment]'s
     *   bare volume segment (e.g. `"XXXX-XXXX"`, colon-less) here is wrong: it is not a descendant
     *   document of the tree, so the provider rejects it and every sub-tree grant on a
     *   UUID-anchored volume would fail this probe on every sync despite holding a valid grant.
     */
    fun probe(persistedTreeUriString: String, rootDocId: String): Boolean
}

/**
 * `false`-returning fallback used as [LibrarySyncManager]'s constructor default when no
 * production wrapper can be instantiated (null-base [android.content.ContextWrapper]
 * test harnesses). Semantic: "no permission held" — the safe default; callers will
 * surface a re-grant prompt rather than silently admitting an unverified root.
 *
 * Named so it is greppable and not re-allocated per [LibrarySyncManager] construction.
 */
internal object NullPersistableUriPermissionProbe : PersistableUriPermissionProbe {
    override fun probe(persistedTreeUriString: String, rootDocId: String): Boolean = false
}
