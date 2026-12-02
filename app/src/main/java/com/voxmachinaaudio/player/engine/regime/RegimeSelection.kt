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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget

/**
 * Regime selection outcome. Always one of [Selected] or [Rejected].
 *
 * Never null. Never throws. The zero-candidate path is [Rejected].
 * Propagates cleanly to UI notification, diagnostics, and trial report.
 *
 * Charter Laws:
 * - B1 (Admission explicit): outcome is always typed — Selected or Rejected.
 * - B2 (Reasons named): [Rejected.reason] is a [TrackRejectionReason] enum value.
 * - B3 (Policy output carries truth): carries regime, streamSpec, policy, principle,
 *   candidate counts, and full selectionLog — enough truth to act.
 * - I.1 (Build for truth): no null, no exception, no "unknown" — typed sealed outcome.
 * - I.7 (Diagnostics are part of the design): [selectionLog] flows into trial report.
 * - VI.1 (No silent fallback): Rejected is explicit failure, never silent degradation.
 * - G2 (Workflow outcomes distinct): maps to completed / rejected workflow outcomes.
 */
sealed interface RegimeSelection {

    /** Structured log of admission and ranking decisions. Flows into trial report. */
    val selectionLog: List<String>

    /**
     * A regime was successfully selected.
     *
     * Carries both the regime identity (for TransitionFeasibility)
     * and the full StreamSpec (for SessionFactory consumption).
     */
    data class Selected(
        val regime: TransportRegime,
        /** Full transport contract for SessionFactory consumption. */
        val streamSpec: StreamSpec,
        val policy: FidelityPolicy,
        val principle: RegimeSelectionPrinciple,
        val candidateCount: Int,
        val admittedCount: Int,
        val excludedCount: Int,
        override val selectionLog: List<String>,
        /** Captured once for the pipeline attempt, including Auto and Native/DoP before possible DSP coercion. */
        val wideOutputTargetSnapshot: WideOutputTarget? = null,
    ) : RegimeSelection

    /**
     * No admissible regime exists. Named reason explains why.
     *
     * Not null. Not an exception. Not a fallback.
     * A typed failure that propagates through the diagnostic surface.
     */
    data class Rejected(
        val reason: TrackRejectionReason,
        val policy: FidelityPolicy,
        val candidateCount: Int,
        override val selectionLog: List<String>,
    ) : RegimeSelection
}
