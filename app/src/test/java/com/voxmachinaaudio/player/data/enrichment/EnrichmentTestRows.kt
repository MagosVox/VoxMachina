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

package com.voxmachinaaudio.player.data.enrichment

import android.database.Cursor
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity

/*
 * Test access to the two payload tables that does not go through the DAOs under test.
 */

/** Writes [row] with every column, replacing any row of the same song. */
fun AppDatabase.seedEnrichment(row: EnrichmentEntity) = runInTransaction {
    openHelper.writableDatabase.execSQL(
        "INSERT OR REPLACE INTO enrichment_records (songId, fingerprint, bitDepth, sampleRate, mimeType, " +
            "fileSize, canonicalLocation, fileName, backupTagBlob, backupCapturedAtMs, appliedFieldsJson, " +
            "appliedProvenanceJson, appliedAtMs, lastRevertedAtMs, batchId, orphanedSinceMs) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        arrayOf<Any?>(
            row.songId, row.fingerprint, row.bitDepth, row.sampleRate, row.mimeType, row.fileSize,
            row.canonicalLocation, row.fileName, row.backupTagBlob, row.backupCapturedAtMs,
            row.appliedFieldsJson, row.appliedProvenanceJson, row.appliedAtMs, row.lastRevertedAtMs,
            row.batchId, row.orphanedSinceMs,
        ),
    )
}

private fun Cursor.columnValues(): Map<String, Any?> = columnNames.indices.associate { i ->
    columnNames[i] to when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(i)
        Cursor.FIELD_TYPE_BLOB -> getBlob(i).toList()
        else -> getString(i)
    }
}

/** The stored row of [songId] as column name to value (a BLOB as a byte list), or null. */
fun AppDatabase.rawEnrichment(songId: Long): Map<String, Any?>? =
    openHelper.readableDatabase.query("SELECT * FROM enrichment_records WHERE songId = ?", arrayOf<Any?>(songId))
        .use { c -> if (c.moveToFirst()) c.columnValues() else null }

/** The stored tag backup of [songId], read straight from the table. */
fun AppDatabase.rawBackup(songId: Long): ByteArray? =
    openHelper.readableDatabase.query("SELECT backupTagBlob FROM enrichment_records WHERE songId = ?", arrayOf<Any?>(songId))
        .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getBlob(0) else null }

/** The stored folder-image backup row, read straight from the table. */
fun AppDatabase.sidecarBackup(treeAuthority: String, parentDocId: String, backupFileName: String): SidecarArtBackupEntity? =
    openHelper.readableDatabase.query(
        "SELECT backupArtBytes, backupCapturedAtMs FROM sidecar_art_backup " +
            "WHERE treeAuthority = ? AND parentDocId = ? AND backupFileName = ?",
        arrayOf<Any?>(treeAuthority, parentDocId, backupFileName),
    ).use { c ->
        if (!c.moveToFirst()) return null
        SidecarArtBackupEntity(treeAuthority, parentDocId, c.getBlob(0), backupFileName, c.getLong(1))
    }

/** The metadata row a read of this stored row must return. */
fun EnrichmentEntity.asRecordRow() = EnrichmentRecordRow(
    songId = songId,
    fingerprint = fingerprint,
    bitDepth = bitDepth,
    sampleRate = sampleRate,
    mimeType = mimeType,
    fileSize = fileSize,
    canonicalLocation = canonicalLocation,
    fileName = fileName,
    backupCapturedAtMs = backupCapturedAtMs,
    appliedFieldsJson = appliedFieldsJson,
    appliedProvenanceJson = appliedProvenanceJson,
    appliedAtMs = appliedAtMs,
    lastRevertedAtMs = lastRevertedAtMs,
    batchId = batchId,
    orphanedSinceMs = orphanedSinceMs,
    hasBackup = backupTagBlob != null,
)

/** A row whose every column holds a distinct non-null value. */
fun fullEnrichmentRow(songId: Long, backup: ByteArray? = "stored-backup".toByteArray()) = EnrichmentEntity(
    songId = songId,
    fingerprint = "stored-fingerprint",
    bitDepth = 24,
    sampleRate = 96_000,
    mimeType = "audio/x-stored",
    fileSize = 111L,
    canonicalLocation = "/stored/location",
    fileName = "stored.flac",
    backupTagBlob = backup,
    backupCapturedAtMs = 222L,
    appliedFieldsJson = """{"genre":"Stored"}""",
    appliedProvenanceJson = """{"genre":"STORED_PROVENANCE"}""",
    appliedAtMs = 333L,
    lastRevertedAtMs = 444L,
    batchId = "stored-batch",
    orphanedSinceMs = 555L,
)

/** [size] bytes with no period that divides the piece size, so a misplaced piece shows. */
fun payloadBytes(size: Int, salt: Int = 0) = ByteArray(size) { ((it * 31) xor (it ushr 11) xor salt).toByte() }
