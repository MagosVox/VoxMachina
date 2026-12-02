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

/**
 * Joins a `songs` row's two path columns into the one string that names the file —
 * `canonicalLocation` (the directory) and `fileName` — with exactly one `/` between them.
 *
 * The `(canonicalLocation, fileName)` unique index on `songs` already treats this pair as a
 * file's path identity; this is the single place that spells the pair as text, so the
 * loudness CSV, the playlist writer and the playlist resolver join identically.
 *
 * Pure string work: no normalization, no trimming, no validation — `canonicalLocation` is
 * already NFC and slash-collapsed by [CanonicalLocationSynthesizer], and `fileName` is raw.
 */
fun joinPath(canonicalLocation: String, fileName: String): String =
    if (canonicalLocation.endsWith("/")) "$canonicalLocation$fileName" else "$canonicalLocation/$fileName"
