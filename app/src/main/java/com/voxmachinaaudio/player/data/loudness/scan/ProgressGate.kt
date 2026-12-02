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

package com.voxmachinaaudio.player.data.loudness.scan

/**
 * Side-effect-free progress-gated cancellation decision.
 *
 * **The rule:** "an in-flight measurement is never cancelled by
 * playhead movement alone... A worker abandons only when the track has left
 * the domain entirely... AND integration progress is below a threshold
 * (~50%); past threshold it runs to completion while its sibling re-anchors
 * immediately."
 *
 * No coroutines, no I/O — [shouldAbandon] is a plain function of two facts
 * (still-in-domain?, progress-fraction) so the exact threshold boundary is
 * unit-testable without any decoder/scanner machinery running.
 */
internal object ProgressGate {

    /**
     * @param stillInDomain True if the track being measured is still present
     *   in the current fan-out work list (i.e. it has NOT left the domain —
     *   no queue mutation removed it and no re-anchor's fresh order excludes
     *   it). A track that IS still in-domain is never abandoned, regardless
     *   of [progressFraction] — domain-exit is a NECESSARY condition for
     *   abandonment, not merely a contributing one.
     * @param progressFraction Current integration progress, `[0.0, 1.0)` (the
     *   decoder's own progress callback never reaches 1.0 before completion —
     *   see [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.measure]'s
     *   `onProgress` KDoc). A null value means no denominator was available
     *   (e.g. zero/unknown duration) — treated as "cannot prove sufficient
     *   progress," i.e. the SAME direction of failure as low progress
     *   (abandon-eligible), never the opposite — a missing progress signal
     *   must never accidentally protect a decode from abandonment it would
     *   otherwise be subject to.
     * @return true if the caller should cancel the in-flight decode
     *   ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder.cancel]),
     *   false if it should be left to run to completion.
     */
    fun shouldAbandon(stillInDomain: Boolean, progressFraction: Float?): Boolean {
        if (stillInDomain) return false
        val fraction = progressFraction ?: return true
        return fraction < QueueDomainScanner.PROGRESS_ABANDON_THRESHOLD
    }
}
