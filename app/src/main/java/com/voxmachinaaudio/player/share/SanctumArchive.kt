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

package com.voxmachinaaudio.player.share

import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import kotlinx.serialization.Serializable

/**
 * Archive payload.
 *
 * Full restorable snapshot of the Sanctum event-log spine plus the
 * Tier-1 relic-art BLOB and song-witness tables, distinct from the
 * Listener's Card distillation ([SanctumShareSnapshot]). The plaintext
 * serializes to JSON via kotlinx-serialization and is then AES-GCM sealed
 * by [SanctumArchiveSealer] with the embedded `SANCTUM_SHARE_KEY_V*` —
 * the file is opaque outside this Engine, but the encryption is
 * theatre-tier (apktool recovers the key).
 *
 * **Schema version semantics:** [schemaVersion] is the Sanctum-surface
 * schema version at export time (tracked independently of
 * [com.voxmachinaaudio.player.data.db.AppDatabase] `version` — see
 * [CURRENT_SCHEMA_VERSION] KDoc for the governing rule). On import, the
 * running APK refuses archives whose [schemaVersion] exceeds its own
 * (SchemaTooNew); archives from any supported older version (down to the
 * upgrade-chain floor, v23) are walked forward through the named per-hop
 * mapper chain in [com.voxmachinaaudio.player.share.SanctumArchiveIo.preview]
 * and surface as [com.voxmachinaaudio.player.share.SanctumArchiveIo.ImportPreview.Ok]
 * with new sections/columns default-filled; archives below the floor surface
 * as SchemaTooOld. Archives at v22 and below carry rows from seven counter tables
 * that no longer exist in the v23 schema.
 *
 * Defaults on every field except [schemaVersion] so that older archives
 * deserialize cleanly into a partially-populated object that the preview
 * layer can then reject as SchemaTooOld (rather than throwing
 * MissingFieldException during JSON decode).
 */
@Serializable
data class SanctumArchive(
    /** Bumped on every Sanctum-surface schema change; see KDoc on [CURRENT_SCHEMA_VERSION]. */
    val schemaVersion: Int,
    /** Selects which `SANCTUM_SHARE_KEY_V*` decrypts/decrypted this archive. */
    val kid: String = "",
    /** Unix epoch seconds at export time. */
    val issuedSec: Long = 0L,
    /** Listener-supplied display name (R9-normalized at the share-card sibling). */
    val listenerName: String = "",
    val events: List<SanctumEventEntity> = emptyList(),
    /**
     * Full serialization of `sanctum_relic_art` at export time.
     *
     * [RelicArtRow.thumbnailBlobBase64] carries the 256×256 WebP bytes
     * base64-encoded inline (50 KB cost acceptable; avoids filesystem-orthogonality
     * issues with binary fields in JSON). Null when art was unavailable at
     * first-witness time (Open-Hand-honest absence; no synthesis).
     *
     * **Defaults to [emptyList]** — v23 archives (which lack this key) deserialize
     * without throwing MissingFieldException. On a v23 → v24 restore the relic-art
     * table starts empty and accumulates from the first qualified play post-restore.
     */
    val relicArt: List<RelicArtRow> = emptyList(),
    /**
     * Full serialization of `sanctum_song_witness` at export time.
     *
     * Small footprint — one row per distinct fingerprint ever witnessed.
     *
     * **Defaults to [emptyList]** — v23 archives (which lack this key) deserialize
     * without throwing MissingFieldException. On a v23 → v24 restore the song-witness
     * table starts empty and accumulates from the first qualified play post-restore.
     */
    val songWitness: List<SongWitnessRow> = emptyList(),
    /**
     * Full serialization of `sanctum_loss_ledger` at export time — the
     * append-only, monotonic record of confirmed losses.
     *
     * Small footprint — one row per graduated loss. Earned Sanctum-surface
     * content: a recorded loss MUST survive a `.vox-annal` restore (§sanctum.SF1).
     *
     * **Defaults to [emptyList]** — v26-and-earlier archives (which lack this key)
     * deserialize without throwing MissingFieldException; restoring one merges
     * nothing, leaving the on-device ledger untouched.
     *
     * **Restore is UNION-MERGE, not wholesale-replace** — unlike the three
     * sibling tables above, this table's rows are merged into the on-device table
     * by fingerprint via insert-IGNORE; no on-device loss is ever deleted by a
     * restore (see [com.voxmachinaaudio.player.share.SanctumArchiveIo.commitRestore]).
     */
    val lossLedger: List<LossLedgerRow> = emptyList(),
) {
    /**
     * Serialized row from `sanctum_relic_art` — one relic slot per row.
     *
     * @param relicKey Short string identifying the relic slot (e.g. `"first_song_whole"`).
     * @param songId The `songs.id` attributed to this relic at snapshot time. Nullable.
     * @param thumbnailBlobBase64 256×256 WebP bytes, base64-encoded. Null when art
     *   was unavailable at first-witness time.
     * @param capturedTs Wall-clock milliseconds of the snapshot instant.
     */
    @Serializable
    data class RelicArtRow(
        val relicKey: String,
        val songId: Long?,
        val thumbnailBlobBase64: String?,
        val capturedTs: Long,
    )

    /**
     * Serialized row from `sanctum_song_witness` — one row per fingerprint.
     *
     * @param fingerprint Stable logical identity — `title | artist | durationBucket30ms`
     *   per `Fingerprinter.kt:55`.
     * @param title Captured from `SongEntity.title` at last witness.
     * @param artist Captured from `SongEntity.artist` at last witness; null if
     *   unavailable at witness time.
     * @param lastWitnessTs Wall-clock milliseconds of the most recent qualified
     *   `whole_track` event.
     * @param lastWitnessedSongId Denorm for debug — the `songs.id` observed at
     *   last witness.
     */
    @Serializable
    data class SongWitnessRow(
        val fingerprint: String,
        val title: String,
        val artist: String?,
        val lastWitnessTs: Long,
        val lastWitnessedSongId: Long,
    )

    /**
     * Serialized row from `sanctum_loss_ledger` — one row per graduated loss.
     *
     * @param fingerprint Stable logical identity — `title | artist | durationBucket30ms`
     *   per `Fingerprinter.kt:55`. The union-merge key on restore.
     * @param title Captured from the witness row at graduation time.
     * @param artist Captured from the witness row at graduation time; null if
     *   unavailable.
     * @param firstHeldTs Earliest `whole_track` witness stamp for this fingerprint;
     *   null if unretrievable (the "Held since" sub-clause drops).
     * @param detectedTs Wall-clock milliseconds at which the loss graduated
     *   (confirmation-window closure).
     */
    @Serializable
    data class LossLedgerRow(
        val fingerprint: String,
        val title: String,
        val artist: String?,
        val firstHeldTs: Long?,
        val detectedTs: Long,
    )

    companion object {
        /**
         * Current Sanctum schema version. **Hand-mirrored** from the Sanctum-surface
         * schema; see governing rule below.
         *
         * **Governing rule:**
         * `CURRENT_SCHEMA_VERSION` tracks the schema of tables this archive consumes
         * (`sanctum_events`, `sanctum_relic_art`, `sanctum_song_witness`,
         * `sanctum_loss_ledger`).
         * `AppDatabase.version` bumps that do not touch these tables do NOT require
         * `CURRENT_SCHEMA_VERSION` bumps. Any addition of, or structural modification to
         * (type change, rename, removal, NOT NULL constraint change), a Sanctum-surface
         * column or table DOES require co-bump. Tables managed by `SanctumReconciler`
         * but not archived (e.g., `sanctum_reconciler_memo`) are not Sanctum-surface for
         * this purpose — their schema may evolve independently.
         *
         * **Compile-time derivation** would require importing AppDatabase into this layer,
         * inverting the dependency direction — hand-mirroring is intentional.
         *
         * **Mapper discipline:** any bump MUST also add a named per-hop step
         * (`HopNtoN+1`) to the N-hop upgrade chain in
         * [com.voxmachinaaudio.player.share.SanctumArchiveIo.preview], wire it into
         * the chain's `when`, AND update the paired KDoc on `AppDatabase` pointing back
         * here. The step is a named, individually-testable function — NOT a bare
         * `.copy(schemaVersion + 1)` loop — so a hop that needs a real field transform
         * has an explicit seam. Keep the class + `preview()` KDoc in lockstep.
         *
         * **History:** v24 added `relicArt` + `songWitness`; v25 added
         * `sanctum_events.albumDisplayName` / `albumDisplayArtist`; v26 added
         * `sanctum_events.songFingerprint`; v27 added `lossLedger` (the
         * append-only loss record; restore is union-merge, not wholesale-replace).
         */
        const val CURRENT_SCHEMA_VERSION: Int = 27
    }
}
