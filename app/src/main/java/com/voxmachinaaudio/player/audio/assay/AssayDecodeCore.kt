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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker

/**
 * The result-returning core of the assay decode: the
 * driver run and the broker finish, and nothing that touches the Charta's slot or the screen's flows, so a caller with
 * no generation (the Share card's decode, [com.voxmachinaaudio.player.share.ShareWitnessCraft]) can never publish
 * into the screen. The Charta's five-argument wrapper (`runAssayDecodeAndHarvest`) calls this, publishes by its
 * generation, then harvests; the Share decode calls this, then harvests. One decode path for both.
 *
 * **Slot-leak guard.** [LoudnessDecodeBroker.assayFinished] fires in a `finally`, on every
 * exit path — normal return, or ANY thrown exception — so the broker's attempt is never left held. [assayToken] names
 * this decode's own attempt; a finish removes only that attempt.
 *
 * **Propagates, never swallows.** `try`/`finally` with no `catch`: an exceptional [decode] still re-throws after the
 * broker slot is released.
 */
internal fun runAssayDecodeCore(
    decode: () -> AssayResult?,
    assayToken: LoudnessDecodeBroker.AssayToken?,
): AssayResult? {
    val result = try {
        decode()
    } finally {
        // assayFinished fires REGARDLESS of whether the decode produced
        // a harvestable result, completed normally, or threw — an attempt must
        // never be left held by a completed/cancelled/failed/THROWN decode
        // (LoudnessDecodeBroker.assayFinished's own KDoc: it removes only this
        // decode's own attempt, so a second live decode of the same song is
        // never ended by this one).
        if (assayToken != null) {
            LoudnessDecodeBroker.shared.assayFinished(assayToken)
        }
    }

    return result
}
