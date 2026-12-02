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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics

/**
 * Per-sample input to [SanctumWriter.onSample].
 *
 * Thin DTO that bundles the three already-published surfaces the writer's
 * per-sample handler consumes: the live [PlaybackDiagnostics] snapshot,
 * the live [ClassificationInputSnapshot] (nullable before classifier seeds),
 * and the engine's current output sample rate (nullable before session open).
 *
 * **No custom `equals` / `hashCode`.** There is no
 * Deduped-Update-Carrier (DUC) equality gating — every diag emission runs
 * `advance()`, which is per-axis no-op on unchanged values. Equality
 * collapse here would silently swallow legitimate per-session-flag updates
 * (BP-purity, convolver-ever) that ride the same emission. The default
 * data-class equality is structural and fine for unit tests / debug; it
 * is not consulted by the writer's collector path.
 */
data class SanctumAxisSample(
    val diag: PlaybackDiagnostics,
    val ci: ClassificationInputSnapshot?,
    val sampleRateHz: Int?,
)
