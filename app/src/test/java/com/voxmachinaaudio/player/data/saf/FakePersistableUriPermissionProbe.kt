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

/**
 * Test-only [PersistableUriPermissionProbe] backed by a caller-supplied response map.
 *
 * Response map is keyed on `persistedTreeUriString` — the FIRST argument passed to [probe] —
 * as a raw [String]. Using [String] rather than [android.net.Uri] avoids invoking
 * [android.net.Uri.parse], which silently returns null in JVM unit tests (same
 * silent-degradation class as `DocumentsContract.getTreeDocumentId` excised in G3 fixup2).
 *
 * This matches the caller-visible string surface:
 * [com.voxmachinaaudio.player.data.db.LibraryRootEntity.treeUri] is stored as a String;
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.reconcileVolumeUuids] passes
 * `root.treeUri` (String) directly to [probe] — no Uri parsing at the call site.
 *
 * Missing keys return `false` (permission not held). Tests that require a "held" response
 * must supply the exact `persistedTreeUriString` value as the key.
 *
 * Rite of the Ephemeral Census — Gate 4 (2026-06-06).
 * Rite of the Kept Covenant — Gate 1 (2026-07-20): [probeCalls] invocation recorder added
 * (mirrors the `FakeLibraryRootDao.updateTreeUriCalls` idiom) so tests can assert the D1
 * cure — that [probe] receives the FULL tree docId, not the bare volume segment — without
 * this fake being blind to the `rootDocId` argument the way the original response-map-only
 * shape was (campaign "Why the escape was never witnessed").
 */
class FakePersistableUriPermissionProbe(
    private val responseMap: Map<String, Boolean> = emptyMap(),
) : PersistableUriPermissionProbe {

    /** One recorded invocation of [probe]. */
    data class ProbeCall(val persistedTreeUriString: String, val rootDocId: String)

    /** Every [probe] invocation, in call order. Additive — does not affect [probe]'s return. */
    val probeCalls = mutableListOf<ProbeCall>()

    override fun probe(persistedTreeUriString: String, rootDocId: String): Boolean {
        probeCalls += ProbeCall(persistedTreeUriString, rootDocId)
        return responseMap[persistedTreeUriString] ?: false
    }
}
