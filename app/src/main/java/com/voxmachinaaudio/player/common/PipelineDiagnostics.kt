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

package com.voxmachinaaudio.player.common

/**
 * Shared diagnostics supertype consumed by both pipelines.
 *
 * This is a **plain interface** (not `sealed`). Kotlin 2.2 requires direct sealed subtypes
 * to share the parent's *package* — not merely the same Gradle module — and structural
 * segregation forbids relocating the concrete diagnostics types into `common/`. Exhaustiveness
 * is therefore enforced by a unit test (`PipelineDiagnosticsExhaustivenessTest`),
 * not the compiler.
 *
 * Concrete subtypes:
 * - `audio.diagnostics.PlaybackDiagnostics` — standard USB pipeline.
 * - `heretical.diagnostics.HereticalDiagnostics` — android route pipeline.
 *
 * The interface body is intentionally empty and carries zero imports. `common/` is a pure
 * marker surface importing nothing from either pipeline — the strongest form of
 * hermetic segregation (charter.H1). Each addition to `common/` requires an explicit, recorded review decision.
 */
interface PipelineDiagnostics
