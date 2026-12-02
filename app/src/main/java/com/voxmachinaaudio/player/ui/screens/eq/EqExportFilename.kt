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

package com.voxmachinaaudio.player.ui.screens.eq

import com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex
import com.voxmachinaaudio.player.engine.dsp.EqMode

/**
 * Filename derivation helpers for EQ file export.
 *
 * Pure Kotlin, no Android dependencies — JVM-testable. The chosen name is what
 * gets passed to `CreateDocument.launch(...)` as the SAF default; the system
 * picker handles uniqueness collisions natively by appending `(1)`, `(2)`, …
 *
 * **Sanitization posture.** Vox's job is to produce a valid *default* — once
 * SAF takes over, the OS is the authority on legality. The user can rename
 * inside the picker; we do not prevent that.
 */

private const val ILLEGAL = "/\\:*?\"<>|"
private const val MAX_STEM = 100

/**
 * Sanitize a candidate filename stem:
 * - Strip filesystem-illegal chars (`/ \ : * ? " < > |`) and control chars.
 * - Replace each strip with a single space; collapse whitespace runs; trim.
 * - Strip any trailing `.txt` (case-insensitive) so the suffix is normalized.
 * - Cap the stem at [MAX_STEM] chars; re-trim post-cap.
 * - Empty result yields `""` (caller falls back to mode-locked default).
 * - Non-empty result appends `.txt`.
 */
fun sanitizeFilename(raw: String): String {
    val stripped = buildString(raw.length) {
        raw.forEach { c ->
            append(if (c.isISOControl() || c in ILLEGAL) ' ' else c)
        }
    }
    val collapsed = stripped.replace(Regex("\\s+"), " ").trim()
    if (collapsed.isEmpty()) return ""
    val withoutExt = if (collapsed.endsWith(".txt", ignoreCase = true)) {
        collapsed.dropLast(4).trim()
    } else collapsed
    val capped = if (withoutExt.length > MAX_STEM) {
        withoutExt.substring(0, MAX_STEM).trim()
    } else withoutExt
    return if (capped.isEmpty()) "" else "$capped.txt"
}

/**
 * Derive an export-default filename per this precedence:
 * 1. Active preset name (if non-null)
 * 2. AutoEQ profile name (if non-null)
 * 3. Mode-locked default (`ParametricEQ.txt` / `GraphicEQ.txt`)
 */
fun deriveExportFilename(
    activePresetName: String?,
    autoEqProfile: AutoEqIndex.Entry?,
    mode: EqMode,
): String {
    val source = activePresetName ?: autoEqProfile?.name
    val sanitized = source?.let { sanitizeFilename(it) }.orEmpty()
    if (sanitized.isNotEmpty()) return sanitized
    return if (mode == EqMode.PARAMETRIC) "ParametricEQ.txt" else "GraphicEQ.txt"
}
