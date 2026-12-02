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

package com.voxmachinaaudio.player.data.scan

import java.text.Normalizer

/**
 * Single canonical-location funnel.
 *
 * Two entry points — one for MediaStore-seeded rows, one for SAF-seeded
 * rows — that produce the same string shape so the `(canonicalLocation,
 * fileName)` unique index on `songs` is a true row-identity discriminator
 * across discovery surfaces.
 *
 * **Output discipline:**
 *  - Strip trailing `/`.
 *  - Collapse repeated `/` runs to single `/`.
 *  - Preserve case (filesystems on Android /storage are case-sensitive).
 *  - Apply [Normalizer.Form.NFC] so combining-mark variants of the same
 *    visual string collapse into one row identity.
 *  - Return `""` on total failure. The empty string fails the unique
 *    index check and surfaces as a row drop — honest disclosure of
 *    opaque-authority edge cases.
 */
object CanonicalLocationSynthesizer {

    private const val PRIMARY_PREFIX = "primary:"
    const val EXTERNAL_STORAGE_AUTHORITY =
        "com.android.externalstorage.documents"

    /**
     * Canonical filesystem prefix for a tree-URI's root document, suitable as the
     * scope-binding string compared via `startsWith("$prefix/")` against per-row
     * `canonicalLocation` values.
     *
     * Single source of truth for "what
     * MS-leg filesystem prefix does this granted tree imply." This function's
     * sole job is MS-leg filesystem-prefix computation for the scope-binding
     * predicate (via [LibrarySyncManager.isWithinGrantedScope]).
     *
     * SAF-leg admission is governed separately by
     * [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy.isAdmissibleAuthority].
     * This function is NOT the SAF-leg admission gate; vendor authorities that are
     * admitted by [SafAdmissionPolicy] correctly contribute zero MS-leg prefix
     * here (they have no filesystem-shaped scope).
     *
     * Contract:
     *  - Returns a [normalize]-d filesystem prefix (NFC, repeated-slash collapsed,
     *    trailing slash stripped) for tree-URIs under [EXTERNAL_STORAGE_AUTHORITY]
     *    whose `rootDocId` follows the `"volumeId:Sub/Path"` or `"volumeId"`
     *    convention.
     *  - Returns `null` for any non-[EXTERNAL_STORAGE_AUTHORITY] authority. The
     *    SAF leg's opaque `"saf:$authority:$parentDocId"` shape from [fromSaf]
     *    has no filesystem-scope semantics under the MS predicate.
     *  - Returns `null` on any unparseable or empty input (defensive).
     */
    fun canonicalPrefixForTreeUri(authority: String, rootDocId: String): String? {
        if (authority.isBlank() || rootDocId.isBlank()) return null
        if (authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return try {
            normalize(volumeMappedPath(rootDocId)).takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Map a `"volumeId:Sub/Path"` or `"volumeId"` SAF docId fragment to its real
     * filesystem path. Extracted from [fromSaf] so both [fromSaf] and
     * [canonicalPrefixForTreeUri] share one mapping rule.
     */
    private fun volumeMappedPath(docIdFragment: String): String {
        val colon = docIdFragment.indexOf(':')
        val volumeId = if (colon >= 0) docIdFragment.substring(0, colon) else docIdFragment
        val subPath = if (colon >= 0) docIdFragment.substring(colon + 1) else ""
        val base = if (volumeId.equals("primary", ignoreCase = true)) {
            "/storage/emulated/0"
        } else {
            "/storage/$volumeId"
        }
        return if (subPath.isBlank()) base else "$base/$subPath"
    }

    private const val PRIMARY_STORAGE_PATH = "/storage/emulated/0"
    private const val STORAGE_PREFIX = "/storage/"

    /**
     * The exact inverse of [volumeMappedPath]: map a real filesystem path under
     * `/storage/…` to its externalstorage docId fragment (`"primary:Sub/Path"` for
     * the primary emulated volume; `"XXXX-XXXX:Sub/Path"` for a secondary volume).
     *
     * Lets a MediaStore-seeded row (whose `canonicalLocation` is a
     * filesystem path, never a SAF docId) be assigned the SAME `parentDocId` shape
     * a SAF-seeded row already carries — see [LibrarySyncManager.resolveTreeUriFor],
     * which both origins share once a row carries `(treeAuthority, parentDocId)`.
     *
     * **Fail-closed contract — never mis-synthesize a docId:**
     *  - Returns `null` for blank input.
     *  - Returns `null` for any path that does not begin with `/storage/` — this
     *    is the guard against the already-docId-shaped `"volume:relPath"`
     *    canonicalLocation fallback shape ([fromMediaStore]'s second branch),
     *    which is NOT a filesystem path and must never be treated as one.
     *  - Returns `null` for a bare `/storage/emulated/<N>` path where `N != 0`
     *    — Android's per-user emulated-storage convention; this codebase only
     *    ever mounts as user 0, and guessing a docId for another user's tree
     *    would be fabrication.
     *  - Returns `null` for a secondary-volume path whose leading `/storage/`
     *    segment does not match any [VolumeSnapshot.uuid] in [volumes]
     *    (case-insensitive) — an unmounted, revoked, or unknown volume. This is
     *    the "path outside a known volume" fail-closed edge; [volumes] is sourced from
     *    [com.voxmachinaaudio.player.data.saf.StorageVolumeProvider],
     *    never a fresh enumeration built for this function alone.
     *
     * **Round-trip invariant** (covered by `CanonicalLocationSynthesizerG1Test`):
     * for any path this function accepts, `volumeMappedPath` applied to this
     * function's result — reachable indirectly via [fromSaf] — reproduces the
     * original (normalized) path.
     */
    fun docIdForFilesystemPath(
        path: String,
        volumes: List<com.voxmachinaaudio.player.data.saf.VolumeSnapshot>,
    ): String? {
        if (path.isBlank()) return null
        val normalized = path.trimEnd('/')
        if (normalized == PRIMARY_STORAGE_PATH) return "primary"
        if (normalized.startsWith("$PRIMARY_STORAGE_PATH/")) {
            val subPath = normalized.removePrefix("$PRIMARY_STORAGE_PATH/")
            return if (subPath.isBlank()) "primary" else "primary:$subPath"
        }
        if (!normalized.startsWith(STORAGE_PREFIX)) return null
        val remainder = normalized.removePrefix(STORAGE_PREFIX)
        if (remainder.startsWith("emulated")) return null // non-zero emulated user; never guess
        val slashIdx = remainder.indexOf('/')
        val volumeId = if (slashIdx >= 0) remainder.substring(0, slashIdx) else remainder
        val subPath = if (slashIdx >= 0) remainder.substring(slashIdx + 1) else ""
        if (volumeId.isBlank()) return null
        val knownVolume = volumes.any { it.uuid != null && it.uuid.equals(volumeId, ignoreCase = true) }
        if (!knownVolume) return null
        return if (subPath.isBlank()) volumeId else "$volumeId:$subPath"
    }

    /**
     * Synthesize a canonical location from MediaStore cursor columns.
     *
     * Preference order:
     *  1. `data` (DATA column): if non-blank, take its parent directory
     *     (strip filename if present; tolerate either a file path or a
     *     directory path on input).
     *  2. `relativePath` + `volumeName`: build `"$volumeName:$relativePath"`.
     *  3. Total failure → empty string.
     */
    fun fromMediaStore(
        data: String?,
        relativePath: String?,
        volumeName: String?,
    ): String {
        if (!data.isNullOrBlank()) {
            val raw = data
            val parent = if (raw.endsWith("/")) raw.trimEnd('/')
            else raw.substringBeforeLast('/', missingDelimiterValue = "")
            if (parent.isNotEmpty()) return normalize(parent)
        }
        val rel = relativePath?.takeIf { it.isNotBlank() }
        val vol = volumeName?.takeIf { it.isNotBlank() }
        if (rel != null && vol != null) {
            return normalize("$vol:$rel")
        }
        return ""
    }

    /**
     * Synthesize a canonical location from a SAF (treeAuthority, parentDocId)
     * coordinate pair.
     *
     * For [EXTERNAL_STORAGE_AUTHORITY] the parentDocId follows the
     * `"primary:Sub/Path"` or `"XXXX-XXXX:Sub"` convention and is mapped
     * to a real filesystem path so it collates with MediaStore-side rows
     * for the same directory. For every other (opaque) authority we
     * return `"saf:$treeAuthority:$parentDocId"` — stable across syncs
     * but not equal to any MediaStore output, which is the honest answer.
     */
    fun fromSaf(treeAuthority: String, parentDocId: String): String {
        if (treeAuthority.isBlank() || parentDocId.isBlank()) return ""
        return try {
            if (treeAuthority == EXTERNAL_STORAGE_AUTHORITY) {
                normalize(volumeMappedPath(parentDocId))
            } else {
                normalize("saf:$treeAuthority:$parentDocId")
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun normalize(input: String): String {
        if (input.isBlank()) return ""
        return try {
            val collapsed = input.replace(Regex("/+"), "/").trimEnd('/')
            if (collapsed.isEmpty()) "" else Normalizer.normalize(collapsed, Normalizer.Form.NFC)
        } catch (_: Throwable) {
            ""
        }
    }
}
