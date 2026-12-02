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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider

/**
 * A failure that says nothing about the file is not charged. A track whose
 * volume is absent (unplugged, unmounted) fails to open for a reason that is the storage's, not the file's, so both
 * scanning arms ask this guard before they open a track and again before they charge one.
 *
 * **How a track's volume is resolved.** From `canonicalLocation`, which has two shapes: a filesystem path
 * `/storage/<UUID>/...`, or the fallback `"<MediaStore volume name>:<relPath>"`
 * ([com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.fromMediaStore]); a SAF `externalstorage` row
 * maps to a real `/storage` path ([com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.fromSaf]).
 * The parse is its own function, compared case-insensitively. It takes the leading-segment logic of
 * `CanonicalLocationSynthesizer.docIdForFilesystemPath`, whose null return cannot tell an absent volume from an
 * unresolvable one. The shape is never guessed (no "looks like a FAT serial" test): for `/storage/<seg>/...` any
 * segment other than `emulated` / `self` names a volume, and for `<id>:...` the id names one except `primary`,
 * `external_primary`, the MediaStore fallback shape's aggregate volume names `external` and `internal`
 * (`MediaStore.VOLUME_EXTERNAL` / `VOLUME_INTERNAL`, which `CanonicalLocationSynthesizer.fromMediaStore` writes as
 * `"$volumeName:$relativePath"`), an opaque SAF provider (`saf`), and the URL / cloud schemes (`http`, `https`, `content`, `file`,
 * `cloud`, ...), which have no volume.
 *
 * **Absent** means the named segment matches NO volume in [StorageVolumeProvider.getStorageVolumes], where a volume
 * matches by [com.voxmachinaaudio.player.data.saf.VolumeSnapshot.uuid] OR by the last segment of its
 * [com.voxmachinaaudio.player.data.saf.VolumeSnapshot.directory] (case-insensitive), or every volume it matches is in a
 * state other than `mounted` / `mounted_ro`.
 *
 * **Fail-open.** The snapshot must be trustworthy, else the track is never "absent" and is charged as before: a provider
 * that throws, an empty list (`NullStorageVolumeProvider`), an unresolvable location, or a mounted removable volume with
 * neither uuid nor directory (it cannot be matched, so it might be the one named). The guard only ever withholds a
 * charge, never invents one.
 */
internal object LoudnessVolumeGuard {

    /** `android.os.Environment.MEDIA_MOUNTED` / `MEDIA_MOUNTED_READ_ONLY`, spelled out so the guard stays JVM-pure. */
    private const val STATE_MOUNTED = "mounted"
    private const val STATE_MOUNTED_RO = "mounted_ro"

    private const val STORAGE_PREFIX = "/storage/"

    /** Prefixes of the `<x>:...` shape that name no volume: the primary, opaque SAF, URL and cloud locations. */
    private val NON_VOLUME_PREFIXES = setOf(
        "primary", "external_primary", "external", "internal", "saf", "http", "https", "content", "file", "ftp", "ftps", "sftp", "smb",
        "dav", "webdav", "cloud",
    )

    /**
     * The volume segment [canonicalLocation] names (as written, not case-folded), or null when it names none. Pure.
     */
    fun volumeIdOf(canonicalLocation: String?): String? {
        val location = canonicalLocation?.trim().orEmpty()
        if (location.isEmpty()) return null
        val candidate = when {
            location.startsWith(STORAGE_PREFIX) -> {
                val segment = location.removePrefix(STORAGE_PREFIX).substringBefore('/')
                if (segment == "emulated" || segment == "self") return null // the primary or another user's: never guess
                segment
            }
            location.startsWith("/") -> return null
            else -> {
                if (!location.contains(':')) return null
                if (location.substringAfter(':').startsWith("//")) return null // a URL, not a volume id
                location.substringBefore(':')
            }
        }
        if (candidate.isBlank() || candidate.contains('/')) return null
        if (candidate.lowercase() in NON_VOLUME_PREFIXES) return null
        return candidate
    }

    private fun isMounted(state: String): Boolean {
        val s = state.lowercase()
        return s == STATE_MOUNTED || s == STATE_MOUNTED_RO
    }

    /**
     * True only when [canonicalLocation] names a volume that [provider] reports absent (matches no volume, or only
     * unmounted ones) from a trustworthy snapshot. Every other case returns false (fail-open: charge as before).
     */
    fun isVolumeAbsent(canonicalLocation: String?, provider: StorageVolumeProvider): Boolean {
        val volumeId = volumeIdOf(canonicalLocation) ?: return false
        val volumes = try {
            provider.getStorageVolumes()
        } catch (e: Exception) {
            return false
        }
        if (volumes.isEmpty()) return false
        // A mounted removable volume that carries neither uuid nor directory cannot be matched: it may be the one named.
        if (volumes.any { it.isRemovable && isMounted(it.state) && it.uuid.isNullOrBlank() && it.directory.isNullOrBlank() }) {
            return false
        }
        val matches = volumes.filter { volume ->
            volume.uuid.equals(volumeId, ignoreCase = true) ||
                volume.directory?.trimEnd('/')?.substringAfterLast('/').equals(volumeId, ignoreCase = true)
        }
        if (matches.isEmpty()) return true
        return matches.none { isMounted(it.state) }
    }
}
