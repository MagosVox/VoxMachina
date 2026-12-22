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

/**
 * One `enrichment_records` row without its tag backup: every [EnrichmentEntity] column except
 * [EnrichmentEntity.backupTagBlob], plus [hasBackup]. Every row read of [EnrichmentDao] returns this,
 * because a row carrying the backup can be larger than one CursorWindow. The backup bytes are read
 * on their own by [EnrichmentDao.readBackupTagBlob]. Column meanings are on [EnrichmentEntity].
 */
data class EnrichmentRecordRow(
    val songId: Long,
    val fingerprint: String,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val mimeType: String?,
    val fileSize: Long?,
    val canonicalLocation: String? = null,
    val fileName: String? = null,
    val backupCapturedAtMs: Long?,
    val appliedFieldsJson: String? = null,
    val appliedProvenanceJson: String? = null,
    val appliedAtMs: Long? = null,
    val lastRevertedAtMs: Long? = null,
    val batchId: String? = null,
    val orphanedSinceMs: Long? = null,
    /** True when the row holds a tag backup. */
    val hasBackup: Boolean,
)
