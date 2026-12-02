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

import androidx.room.Entity

/**
 * Room entity for `sidecar_art_backup` — the pre-write backup of a
 * conflict-replaced folder-art sidecar file (`folder.jpg`/`cover.png`/etc.).
 * It covers the one write surface the tag backup does not:
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.backupTagBlob]
 * is "the format-specific COMPLETE tag block... NOT a whole-file backup" — a
 * SIDECAR is its own separate file, outside that scope entirely.
 *
 * **CONFLICT-only — a FILL needs no row here.** A FILL's revert is just
 * deleting the file we created — no backup needed. A row in this table exists
 * ONLY for a song whose sidecar write REPLACED a pre-existing sidecar the
 * listener explicitly consented to overwrite (conflict path) — never for the
 * fill-a-gap case.
 *
 * **Backup is IMMUTABLE once captured — the SAME discipline as
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.backupTagBlob].**
 * [SidecarArtWritePort]'s conflict-write motion captures [backupArtBytes]
 * ONLY on the FIRST-EVER conflict-replace for a given folder+filename (no
 * existing row) — a SECOND conflict-replace against an already-backed-up
 * folder finds the existing row and leaves its [backupArtBytes]/
 * [backupCapturedAtMs] untouched. Without this, a sequence of
 * replace→replace would decay the "original" one step at a time, exactly
 * the fidelity-truth violation the immutable-backup rule closes for tag
 * writes.
 *
 * **Keyed by the sidecar's STABLE folder location, NOT `songId`.** A
 * `songs.id` key is a VOLATILE identity: an ordinary library re-key
 * (no intervening tag write) would orphan the backup forever, since this table
 * carries no fingerprint/anchor-stamp column and [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]
 * (a fingerprint cascade) cannot heal it. A sidecar art file is a
 * FOLDER-level artifact; its stable identity is its own path (folder
 * location + filename), never a song's mutable id. [treeAuthority] +
 * [parentDocId] + [backupFileName] together form the composite primary key —
 * the SAME `(treeAuthority, parentDocId)` coordinate pair
 * [SidecarArtWritePort] already locks writes on
 * (`writeBackLock.withLock("$parentDocumentUri/$displayName")`), promoted
 * here from a lock key to the table's own identity. A `songId` re-key can
 * never orphan this row — there is no `songId` column to
 * strand. **Free consequence:** a second song sharing the SAME folder
 * resolves to the SAME row on lookup, so the first-capture-wins
 * immutability guard naturally prevents a same-folder double-capture — no
 * extra unique index needed.
 *
 * @param treeAuthority The SAF tree's authority for the folder this sidecar
 *   lives in (`Uri.authority` of the folder's own parent-document URI) —
 *   half of the stable folder-location key.
 * @param parentDocId The folder's own SAF document id (`Uri`-decoded via
 *   [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractDocumentId]) —
 *   the other half of the stable folder-location key.
 * @param backupArtBytes The FULL, unmodified bytes of the sidecar file that
 *   existed BEFORE this folder's first-ever conflict-replace at
 *   [backupFileName]. Opaque storage (the file's own container format, e.g.
 *   JPEG/PNG/WebP, is not interpreted by this schema).
 * @param backupFileName The DETECTED sidecar's own display name at capture
 *   time (e.g. `"cover.png"`) — [SidecarArtWritePort.revert] MUST write
 *   [backupArtBytes] back to a document at THIS name, never a
 *   library-default like `"folder.jpg"` (replacing existing
 *   art always targets what's actually there). The FINAL third of the
 *   composite primary key, alongside [treeAuthority]/[parentDocId] — a
 *   folder could in principle hold backups captured under different
 *   sidecar filenames over its lifetime, each its own row.
 * @param backupCapturedAtMs Wall-clock instant [backupArtBytes] was durably
 *   committed (epoch ms) — BEFORE the conflict-replace write dispatches
 *   (durably persisted before the write).
 */
@Entity(
    tableName = "sidecar_art_backup",
    primaryKeys = ["treeAuthority", "parentDocId", "backupFileName"],
)
data class SidecarArtBackupEntity(
    val treeAuthority: String,
    val parentDocId: String,
    val backupArtBytes: ByteArray,
    val backupFileName: String,
    val backupCapturedAtMs: Long,
) {
    // ByteArray equality/hashCode must be structural, not referential —
    // same precedent as EnrichmentEntity.backupTagBlob / SanctumRelicArtEntity.thumbnailBlob.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SidecarArtBackupEntity) return false
        if (treeAuthority != other.treeAuthority) return false
        if (parentDocId != other.parentDocId) return false
        if (!backupArtBytes.contentEquals(other.backupArtBytes)) return false
        if (backupFileName != other.backupFileName) return false
        if (backupCapturedAtMs != other.backupCapturedAtMs) return false
        return true
    }

    override fun hashCode(): Int {
        var result = treeAuthority.hashCode()
        result = 31 * result + parentDocId.hashCode()
        result = 31 * result + backupArtBytes.contentHashCode()
        result = 31 * result + backupFileName.hashCode()
        result = 31 * result + backupCapturedAtMs.hashCode()
        return result
    }
}
