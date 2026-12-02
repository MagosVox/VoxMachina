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

import android.util.Base64
import androidx.room.withTransaction
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/**
 * Archive orchestrator.
 *
 * Connects the three archive layers:
 *   - [SanctumArchiveDao][com.voxmachinaaudio.player.data.db.sanctum.SanctumArchiveDao]
 *     for bulk read/replace over the event-log spine.
 *   - [SanctumRelicArtDao][com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtDao]
 *     and [SanctumSongWitnessDao][com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao]
 *     for the two new Sanctum-surface tables.
 *   - [SanctumArchiveSealer] for AES-GCM seal/open.
 *   - [Json] (kotlinx-serialization) for plaintext encoding.
 *
 * No SAF awareness lives here — the caller (ViewModel) feeds plain `ByteArray`s
 * in and out. SAF reading/writing is the screen layer's responsibility.
 *
 * Restore is atomic over the four Sanctum-surface tables inside a single
 * `db.withTransaction` block — a partial failure cannot leave the Sanctum in a
 * hybrid state. The first three (`sanctum_events`, `sanctum_relic_art`,
 * `sanctum_song_witness`) are wholesale-replaced; `sanctum_loss_ledger` is
 * union-merged (earned, monotonic — never surrenders an on-device loss; §sanctum.SF1).
 * The library cache is untouched (device-bound, rebuilds from MediaStore).
 *
 * **Older-archive handling (N-hop upgrade chain):**
 * [preview] walks any archive from its sealed `schemaVersion` up to
 * [SanctumArchive.CURRENT_SCHEMA_VERSION] through a chain of **named, individually
 * testable** hop steps (`Hop23to24`, `Hop24to25`, …) — one per Sanctum-surface
 * schema bump. Each hop is its own function, NOT a bare `.copy(schemaVersion = it+1)`
 * loop: a bare loop would silently skip a genuine field transform a future hop needs.
 * The floor of the chain (v23) is the oldest archive shape that still deserializes
 * into the current [SanctumArchive] via its field defaults; anything below v23 (the
 * seven-counter-table era) surfaces as [ImportPreview.SchemaTooOld]. Archives at
 * `> CURRENT_SCHEMA_VERSION` surface as [ImportPreview.SchemaTooNew].
 *
 * The hops carry no field transform today — each new Sanctum-surface column
 * (`relicArt`/`songWitness`; `sanctum_events.albumDisplayName`/`albumDisplayArtist`) is nullable/list-defaulted,
 * so the default fills the new shape for free and the hop only advances the version
 * stamp. The chain still exists — and stays testable step-by-step — so a FUTURE hop
 * that DOES need a field transform has a named seam to live in. Whatever the running
 * APK's `CURRENT_SCHEMA_VERSION`, the chain walks the full N-hop distance rather than
 * a single hop: this is why an archive from an OLDER field cohort (e.g. v23-sealed
 * `.vox-annal`) still imports cleanly after any bump, instead of newly regressing to
 * [ImportPreview.SchemaTooOld].
 *
 * **Pre-v23 archive rejection:**
 * archives sealed under schemaVersion 22 (the seven-counter-table era) deserialize
 * into a partially-populated archive via the [SanctumArchive] field defaults, then
 * are rejected by [preview] as [ImportPreview.SchemaTooOld]. The library cache
 * is unaffected; the rejection is deliberate — Sanctum content from that schema is
 * permanently irrecoverable.
 *
 * **Persists (same as before):** in-memory writer drift across restore boundary
 * (the consent-dialog "still the Engine" warning still applies for the four gestures
 * that mutate Sanctum independent of playback). Refrain reverse-lookup degradation
 * on cross-device restore.
 */
object SanctumArchiveIo {

    /**
     * Floor of the N-hop upgrade chain: the oldest sealed `schemaVersion` that still
     * deserializes into the current [SanctumArchive] shape via field defaults and can
     * be walked forward to [SanctumArchive.CURRENT_SCHEMA_VERSION]. v23 is the first
     * schema carrying the current `sanctum_events`
     * shape; v22-and-below held the seven burned counter tables and is rejected as
     * `SchemaTooOld`.
     */
    private const val UPGRADE_FLOOR_VERSION: Int = 23

    /** Lenient JSON — accepts archives produced by future versions whose
     *  schemaVersion still matches but that may carry extra fields. */
    private val json: Json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    /** Outcome of an import-decode attempt prior to mutation. */
    sealed interface ImportPreview {
        /** Archive opened and parsed; safe to commit. */
        data class Ok(val archive: SanctumArchive) : ImportPreview
        /** Archive sealed under unknown kid OR tampered (GCM tag mismatch). */
        data class SealFailed(val message: String) : ImportPreview
        /** Archive structurally invalid (bad magic, short, JSON parse error). */
        data class Malformed(val message: String) : ImportPreview
        /** Archive's schemaVersion exceeds the running APK's. */
        data class SchemaTooNew(val archiveVersion: Int, val appVersion: Int) : ImportPreview
        /** Archive's schemaVersion falls below the running APK's (older schema). */
        data class SchemaTooOld(val archiveVersion: Int, val appVersion: Int) : ImportPreview
    }

    /**
     * Collect the four Sanctum-surface tables (`sanctum_events`, `sanctum_relic_art`,
     * `sanctum_song_witness`, `sanctum_loss_ledger`) plus the listener-supplied
     * [listenerName] into a sealed archive byte array suitable for write to a SAF
     * document.
     *
     * Select all events, relic-art, song-witness, and loss-ledger rows, then encode
     * and seal.
     */
    suspend fun collectAndSeal(
        db: AppDatabase,
        listenerName: String,
        issuedSec: Long,
    ): ByteArray {
        val dao = db.sanctumArchiveDao()
        val relicArtDao = db.sanctumRelicArtDao()
        val songWitnessDao = db.sanctumSongWitnessDao()
        val lossLedgerDao = db.sanctumLossLedgerDao()
        val archive = SanctumArchive(
            schemaVersion = SanctumArchive.CURRENT_SCHEMA_VERSION,
            kid = "v1",
            issuedSec = issuedSec,
            listenerName = listenerName,
            events = dao.selectAllEvents(),
            relicArt = relicArtDao.selectAll().map { it.toArchiveRow() },
            songWitness = songWitnessDao.selectAll().map { it.toArchiveRow() },
            lossLedger = lossLedgerDao.selectAll().map { it.toArchiveRow() },
        )
        val plaintext = json.encodeToString(archive).toByteArray(Charsets.UTF_8)
        return SanctumArchiveSealer.seal(plaintext)
    }

    /**
     * Open + parse [sealedBytes] WITHOUT committing to the database. Caller
     * presents [ImportPreview.Ok.archive] in the consent dialog before
     * [commitRestore] is invoked.
     *
     * **Schema compatibility (N-hop upgrade chain):**
     * Archives at or above the chain floor ([UPGRADE_FLOOR_VERSION] = v23) and below
     * [SanctumArchive.CURRENT_SCHEMA_VERSION] are walked up to current through the
     * named per-hop steps ([Hop23to24], [Hop24to25], …), surfacing as `Ok` with any
     * new sections/columns default-filled. Archives below the floor surface as
     * `SchemaTooOld`; archives above current surface as `SchemaTooNew`; archives
     * exactly at current pass through untouched.
     */
    fun preview(sealedBytes: ByteArray): ImportPreview {
        val plaintext: ByteArray = try {
            SanctumArchiveSealer.open(sealedBytes)
        } catch (e: SanctumArchiveSealer.ArchiveSealException) {
            return ImportPreview.SealFailed(e.message ?: "seal failure")
        } catch (e: Exception) {
            return ImportPreview.Malformed(e.message ?: "structurally invalid")
        }
        val archive: SanctumArchive = try {
            json.decodeFromString(SanctumArchive.serializer(), plaintext.decodeToString())
        } catch (e: Exception) {
            return ImportPreview.Malformed(e.message ?: "invalid archive JSON")
        }
        if (archive.schemaVersion > SanctumArchive.CURRENT_SCHEMA_VERSION) {
            return ImportPreview.SchemaTooNew(archive.schemaVersion, SanctumArchive.CURRENT_SCHEMA_VERSION)
        }
        if (archive.schemaVersion < UPGRADE_FLOOR_VERSION) {
            return ImportPreview.SchemaTooOld(archive.schemaVersion, SanctumArchive.CURRENT_SCHEMA_VERSION)
        }
        // N-hop upgrade chain: walk from the sealed version up to CURRENT through named
        // per-hop steps. Backward compatibility is non-negotiable: field-cohort users still
        // carry v23 and v24 exports, and each schema bump must NOT newly reject an older
        // archive that imports cleanly today.
        // Each hop is a named, individually-testable step — NOT a bare
        // `.copy(schemaVersion = it + 1)` loop — so a future hop that needs a genuine
        // field transform has an explicit seam rather than being silently skipped.
        var upgraded = archive
        while (upgraded.schemaVersion < SanctumArchive.CURRENT_SCHEMA_VERSION) {
            upgraded = when (upgraded.schemaVersion) {
                23 -> Hop23to24(upgraded)
                24 -> Hop24to25(upgraded)
                25 -> Hop25to26(upgraded)
                26 -> Hop26to27(upgraded)
                else -> return ImportPreview.SchemaTooOld(
                    archive.schemaVersion,
                    SanctumArchive.CURRENT_SCHEMA_VERSION,
                )
            }
        }
        return ImportPreview.Ok(upgraded)
    }

    // ── Named per-hop upgrade steps ─────────────────────────────────────────
    //
    // One function per Sanctum-surface schema bump. Each advances the version stamp
    // by exactly one and applies whatever field transform that hop requires. Today
    // every new column/section is nullable/list-defaulted, so the hops only re-stamp
    // the version — but the named-step structure is deliberate: a future hop that
    // needs a real field transform (a rename, a value migration) lives here as its
    // own testable function instead of a bare `.copy(+1)` loop that would silently
    // skip it. Keep these in lockstep with the class + preview() KDoc.

    /**
     * v23 → v24: introduced `relicArt` + `songWitness`.
     * A v23 archive lacks both keys; they deserialize to [emptyList] via
     * [SanctumArchive] field defaults, so this hop only advances the version stamp.
     * The two new tables accumulate from the first qualified play post-restore
     * (Open-Hand-honest: no synthesis).
     */
    internal fun Hop23to24(archive: SanctumArchive): SanctumArchive =
        archive.copy(schemaVersion = 24)

    /**
     * v24 → v25: introduced the forward-denormalized
     * `sanctum_events.albumDisplayName` / `albumDisplayArtist` columns. A v24 archive's
     * `events` rows lack both fields; they deserialize to `null` via the nullable
     * `= null` defaults on [SanctumEventEntity], so this hop only advances the version
     * stamp. A restored v24 event with null display columns degrades to the Refrain
     * live-join fallback (or null-drop), never misattribution.
     */
    internal fun Hop24to25(archive: SanctumArchive): SanctumArchive =
        archive.copy(schemaVersion = 25)

    /**
     * v25 → v26: introduced the forward-
     * denormalized `sanctum_events.songFingerprint` stable-anchor stamp. A v25
     * archive's `events` rows lack the field; it deserializes to `null` via the
     * nullable `= null` default on [SanctumEventEntity], so this hop only advances
     * the version stamp. On import, a restored v25 event with a null
     * `songFingerprint` cannot be resolved by the song-axis Refrain resolver — it
     * drops (never misattributes), same posture as a v24 event's null display
     * columns.
     *
     * **Restore-side resolution is sound.** [songFingerprint] is a deterministic function of
     * stamped text (title/artist/duration) — [com.voxmachinaaudio.player.data.dedup.fingerprintOf] —
     * so a restored event's fingerprint resolves against the NEW device's re-scanned
     * `logical_song` table exactly as it would on the original device. This is the
     * archive-restore scenario this stamp exists to recover: every `songId` reassigns on
     * a new device, but the fingerprint-keyed resolution chain is device-independent.
     */
    internal fun Hop25to26(archive: SanctumArchive): SanctumArchive =
        archive.copy(schemaVersion = 26)

    /**
     * v26 → v27: introduced the `lossLedger` section
     * (the append-only `sanctum_loss_ledger` record). A v26 archive lacks the key;
     * it deserializes to [emptyList] via the [SanctumArchive.lossLedger] default, so
     * this hop only advances the version stamp. On restore, an empty `lossLedger`
     * union-merges nothing — the on-device ledger is left untouched (an older
     * archive never erases a since-graduated loss; §sanctum.SF1).
     */
    internal fun Hop26to27(archive: SanctumArchive): SanctumArchive =
        archive.copy(schemaVersion = 27)

    /**
     * Restore the Sanctum-surface tables from [archive].
     *
     * The three original tables (`sanctum_events`, `sanctum_relic_art`,
     * `sanctum_song_witness`) are **wholesale-replaced** (`deleteAll();insertAll()`).
     * The `sanctum_loss_ledger` is **union-merged**, NOT replaced — it is earned,
     * monotonic content that must never surrender an on-device loss to an older
     * archive (§sanctum.SF1): [SanctumLossLedgerDao.insertAll]'s
     * IGNORE-on-conflict inserts archived losses absent on-device, no-ops
     * fingerprints already present (the device keeps its own witnessed row), and —
     * because there is no delete — preserves every on-device loss the archive lacks.
     *
     * All operations run inside a single `db.withTransaction` block — a partial
     * failure cannot leave the Sanctum in a hybrid state.
     *
     * Idempotent on re-import for the three replaced tables. The loss-ledger merge
     * is monotonic (insert-only, IGNORE-on-conflict), so re-importing the same
     * archive is likewise a no-op. Library cache untouched.
     */
    suspend fun commitRestore(db: AppDatabase, archive: SanctumArchive) {
        val dao = db.sanctumArchiveDao()
        val relicArtDao = db.sanctumRelicArtDao()
        val songWitnessDao = db.sanctumSongWitnessDao()
        val lossLedgerDao = db.sanctumLossLedgerDao()
        db.withTransaction {
            dao.deleteAllEvents()
            dao.insertAllEvents(archive.events)
            relicArtDao.deleteAll()
            relicArtDao.insertAll(archive.relicArt.map { it.toEntity() })
            songWitnessDao.deleteAll()
            songWitnessDao.insertAll(archive.songWitness.map { it.toEntity() })
            // Loss ledger is UNION-MERGE, never wholesale-replace: no deleteAll().
            // insertAll's IGNORE-on-conflict adds archived losses absent on-device
            // and no-ops those already present, so a restore from an older archive
            // can never erase a since-graduated on-device loss (§sanctum.SF1).
            lossLedgerDao.insertAll(archive.lossLedger.map { it.toEntity() })
        }
    }


    private fun SanctumRelicArtEntity.toArchiveRow(): SanctumArchive.RelicArtRow =
        SanctumArchive.RelicArtRow(
            relicKey = relicKey,
            songId = songId,
            thumbnailBlobBase64 = thumbnailBlob?.let { Base64.encodeToString(it, Base64.NO_WRAP) },
            capturedTs = capturedTs,
        )

    private fun SanctumArchive.RelicArtRow.toEntity(): SanctumRelicArtEntity =
        SanctumRelicArtEntity(
            relicKey = relicKey,
            songId = songId,
            thumbnailBlob = thumbnailBlobBase64?.let { Base64.decode(it, Base64.NO_WRAP) },
            capturedTs = capturedTs,
        )

    private fun SanctumSongWitnessEntity.toArchiveRow(): SanctumArchive.SongWitnessRow =
        SanctumArchive.SongWitnessRow(
            fingerprint = fingerprint,
            title = title,
            artist = artist,
            lastWitnessTs = lastWitnessTs,
            lastWitnessedSongId = lastWitnessedSongId,
        )

    private fun SanctumArchive.SongWitnessRow.toEntity(): SanctumSongWitnessEntity =
        SanctumSongWitnessEntity(
            fingerprint = fingerprint,
            title = title,
            artist = artist,
            lastWitnessTs = lastWitnessTs,
            lastWitnessedSongId = lastWitnessedSongId,
        )

    private fun SanctumLossLedgerEntity.toArchiveRow(): SanctumArchive.LossLedgerRow =
        SanctumArchive.LossLedgerRow(
            fingerprint = fingerprint,
            title = title,
            artist = artist,
            firstHeldTs = firstHeldTs,
            detectedTs = detectedTs,
        )

    private fun SanctumArchive.LossLedgerRow.toEntity(): SanctumLossLedgerEntity =
        SanctumLossLedgerEntity(
            fingerprint = fingerprint,
            title = title,
            artist = artist,
            firstHeldTs = firstHeldTs,
            detectedTs = detectedTs,
        )
}
