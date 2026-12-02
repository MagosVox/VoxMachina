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

/**
 * APEv2 `Cover Art (Front)` binary-item locator.
 *
 * Mirrors the [Id3v2Picture] discipline: image bytes are not copied; the slice is described
 * by [offsetWithinChunk] + [size] within the original tail-buffer the decoder consumed.
 *
 * **[offsetWithinChunk] points at the raw image bytes** — the first byte after the
 * description's null terminator.
 * APIC consumers (`LibrarySyncManager.readApicBytesViaPfd`)
 * expect raw image bytes at the recorded offset, not the item-header start.
 *
 * @param mime              MIME inferred from leading bytes when present (best effort;
 *                          APEv2 `Cover Art (Front)` carries no MIME field — image-magic
 *                          sniffing). `null` when format is unrecognized (
 *                          downstream consumer
 *                          [LibrarySyncManager.readApicBytesViaPfdBitmap] does not gate
 *                          on MIME, so nullability is hygiene rather than load-bearing).
 * @param description       Null-terminated description string (often `"cover.jpg"` or empty).
 * @param offsetWithinChunk Already-absolute file offset of the first raw image byte; the
 *                          decoder folds in `tailFileOffset` internally. Unlike
 *                          [Id3v2Picture.offsetWithinChunk] which is chunk-relative and
 *                          requires caller addition, this value threads directly onto
 *                          [SongEntity.apicOffset] without further adjustment.
 * @param size              Number of raw image bytes (item value length minus description prelude).
 */
data class ApeV2Picture(
    val mime: String?,
    val description: String?,
    val offsetWithinChunk: Long,
    val size: Int,
)
