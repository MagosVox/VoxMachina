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

import com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer

private const val HOME_VOLUME = "home"
private const val STORAGE_PREFIX = "/storage/"

/**
 * The directory of a picked playlist document as a real `/storage/…` filesystem path, or null
 * when it cannot be named as one. Pure — JVM-testable.
 *
 * [documentId] is the picked **file's own** document id (`SafTreeUriParsing.extractDocumentId`
 * of its URI), e.g. `"primary:Music/Lists/Mix.m3u8"`. Its parent document id
 * ([SafTreeUriParsing.parentDocumentIdOf]) is mapped by
 * [CanonicalLocationSynthesizer.fromSaf] — the same funnel that wrote the library's
 * `canonicalLocation` values, so a relative line resolves into the identity space the library
 * already uses.
 *
 * A path is returned only when **all** of these hold, otherwise null (fail closed, never a
 * guess):
 *  - [authority] is [CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY] — every other
 *    provider's document ids are opaque;
 *  - the volume id (the segment before the `:`) is not `home` — the synthesizer maps that root
 *    to `/storage/home/…`, a path that does not exist;
 *  - the parent can be derived (a document at a volume root has parent `"primary:"`, which maps
 *    to the volume root; a bare root id has none);
 *  - `fromSaf` of the parent yields a path under `/storage/`.
 */
fun mappedDirectoryFor(authority: String, documentId: String): String? {
    if (authority != CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY) return null
    val volume = documentId.substringBefore(':', missingDelimiterValue = "")
    if (volume.isEmpty() || volume.equals(HOME_VOLUME, ignoreCase = true)) return null
    val parentDocId = SafTreeUriParsing.parentDocumentIdOf(documentId) ?: return null
    val path = CanonicalLocationSynthesizer.fromSaf(authority, parentDocId)
    return path.takeIf { it.startsWith(STORAGE_PREFIX) }
}
