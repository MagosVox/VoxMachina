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

import coil3.Uri
import coil3.filePath
import coil3.key.Keyer
import coil3.request.Options
import java.io.File

/**
 * Coil cache-key freshness.
 *
 * Coil3 keys its memory+disk cache purely off the resolved model path/URI string.
 * [LibrarySyncManager.writeArtAtomic] rebakes an enrichment-changed cover to the SAME
 * filename (`cacheDir/art/{songId}.jpg`, atomic temp-then-rename), so a same-path
 * content update is otherwise INVISIBLE to Coil's key: a listener who accepts a new
 * cover keeps seeing the previously-decoded OLD bitmap for the rest of the process
 * lifetime (only a force-stop, which clears Coil's in-memory cache, showed the new
 * cover).
 *
 * **Scoped to [artCacheDir] ONLY — never widen.** Every other model (raw MediaStore
 * `content://` album-art URIs, remote CoverArtArchive fetches, sidecar
 * `folder.<ext>`-class paths that live in the SONG's own folder rather than this cache
 * directory) falls through untouched: this method returns `null` for them, and Coil's
 * own registration order (this Keyer is added FIRST in [VoxMachinaApplication.newImageLoader],
 * ahead of the built-in [coil3.key.FileUriKeyer]/[coil3.key.UriKeyer] Coil appends via
 * its own default component set) means a `null` here simply defers to those defaults —
 * see [coil3.ComponentRegistry.key]'s own first-non-null-wins contract. A global keyer
 * that stats every model regardless of origin is deliberately avoided; this Keyer is the
 * SINGLE global registration, but its own body narrows to one directory.
 *
 * **Mirrors [com.voxmachinaaudio.player.service.ArtBitmapMemo]'s own
 * `freshnessToken` discipline** — same `File.lastModified()` freshness primitive, same
 * `cacheDir/art/` path-prefix scoping gate, same "0L on any missing/non-file" posture —
 * applied to Coil's cache KEY here rather than that class's own in-memory decoded-
 * bitmap memo (a different cache layer, same freshness-token idiom).
 *
 * **Off-main-thread, by construction, not by a new hazard this class introduces.**
 * [coil3.ComponentRegistry.key] (which invokes this) runs on whatever dispatcher the
 * calling [coil3.intercept.EngineInterceptor.intercept] pass is already executing on —
 * Coil's own built-in [coil3.key.FileUriKeyer] performs the IDENTICAL synchronous
 * filesystem stat from that exact code path today (see that class's own source,
 * gated on `options.addLastModifiedToFileCacheKey`) — this Keyer does the same stat,
 * gated on path-prefix instead of a global request flag, from the same call site.
 */
internal class ArtCacheFreshnessKeyer(private val artCacheDir: File) : Keyer<Uri> {
    override fun key(data: Uri, options: Options): String? {
        // Schemeless (a raw absolute path, parsed via coil3's own `String.toUri()` —
        // see `SongItem.kt`'s `AsyncImage(model = song.albumArtUri)` call site, which
        // passes a bare `File.absolutePath` string, never a "file://"-prefixed one) or
        // an explicit "file" scheme are the only shapes this cache directory's own
        // models can ever take; anything else (content://, https://, ...) is out of
        // scope by construction.
        if (data.scheme != null && data.scheme != "file") return null
        val path = data.filePath ?: return null
        val artCacheDirPath = artCacheDir.path + File.separator
        if (!path.startsWith(artCacheDirPath)) return null
        val file = File(path)
        val mtime = if (file.isFile) file.lastModified() else 0L
        return "$path-$mtime"
    }
}
