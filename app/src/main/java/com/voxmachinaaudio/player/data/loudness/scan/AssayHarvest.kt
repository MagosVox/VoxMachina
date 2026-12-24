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

import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.measurementRowFor

/**
 * One-way assay-to-store harvest.
 *
 * **Completion-conditional, not unconditional.**
 * [harvest] takes a sealed [AssayResult] directly — there is no code path
 * here that could observe a mid-decode/dismissed assay, because a dismissed
 * assay's decode thread in [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.triggerAssay]
 * never reaches `runAssayDecodeAndHarvest`'s `if (result != null)` publish gate (the driver's
 * [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.cancel] short-
 * circuits before `finish()` — see that class's KDoc). By construction, a
 * caller can only ever obtain a completed [AssayResult] to pass here in the
 * first place; [harvest] additionally asserts [AssayResult.sealed] and
 * requires non-null [AssayResult.integratedLoudnessLufs] /
 * [AssayResult.truePeakDbtp] as a second, independent belt
 * (defense-in-depth — never trust a single upstream guarantee for a
 * store-write decision).
 *
 * **Provenance parity: the assay measures at
 * decoder output using the SAME [com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator]
 * the scanner's own [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]
 * uses** — [AssayResult.integratedLoudnessLufs] / [AssayResult.truePeakDbtp]
 * are populated by exactly that accumulator inside
 * [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.runGated]'s
 * [com.voxmachinaaudio.player.audio.assay.AssayMetricsAccumulator]. No
 * second measurement algorithm is introduced here — [harvest] only relocates
 * an already-computed value into the store, stamped [LoudnessProvenance.ASSAY_HARVEST]
 * so the store never conflates the two provenances (one VALUE per row
 * with its true origin tagged, not "provenance is erased" — [LoudnessProvenance]
 * exists precisely to keep [LoudnessProvenance.SCANNED] and
 * [LoudnessProvenance.ASSAY_HARVEST] rows distinguishable).
 *
 * **One-way: assay -> store, never store -> assay.** This file
 * contains no function that reads [LoudnessMeasurementDao] to influence an
 * assay decision. [harvest] writes through
 * [LoudnessMeasurementDao.upsertPreserving], which reads the row it replaces inside the write's own
 * transaction, only to keep a scan's low-band scalars and tempo for the same audio; that read never reaches the assay.
 *
 * Wired and consent-gated: [harvest] is reached through [harvestAssayForSong],
 * from the Charta's decode and from the Share card's decode (see
 * [LoudnessDecodeBroker] KDoc for the parallel wiring of its assay entry
 * points).
 */
internal object AssayHarvest {

    /**
     * Write [result]'s measured loudness through to the store for [song],
     * with [LoudnessProvenance.ASSAY_HARVEST] provenance, or do nothing if
     * [result] is not a completed, loudness-bearing measurement.
     *
     * @param song The live [SongEntity] the assay decoded — supplies the
     *   write-time anchor stamp (fingerprint + bitDepth + sampleRate +
     *   mimeType + fileSize), identical in shape to
     *   [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]'s
     *   own anchor columns (stamping the anchor from the live
     *   SongEntity).
     * @return true if a row was written, false if [result] carried no
     *   harvestable measurement (unsealed, DSD, or a silence-gated file with
     *   no integrated value — none of these are errors, just nothing to
     *   harvest).
     */
    suspend fun harvest(
        dao: LoudnessMeasurementDao,
        song: SongEntity,
        result: AssayResult,
    ): Boolean {
        if (!result.sealed) return false
        val lufs = result.integratedLoudnessLufs ?: return false
        val truePeak = result.truePeakDbtp ?: return false

        // The assay measures neither the low-band scan scalars nor tempo: the preserving upsert keeps a scan's own for
        // the same audio rather than NULLing them.
        dao.upsertPreserving(
            // The one row-builder: the stamp is floored at the newest cutoff.
            measurementRowFor(
                song = song,
                integratedLufs = lufs,
                truePeakDbtp = truePeak,
                provenance = LoudnessProvenance.ASSAY_HARVEST,
            ),
        )
        return true
    }
}

/**
 * The one "re-read, then harvest" of a completed Assay, shared by the Charta's decode
 * ([com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.harvestAssayResult], with the view model's DAOs) and
 * the Share decode ([com.voxmachinaaudio.player.share.ShareWitnessCraft], with its own DAO provider): the song is
 * re-read by [songId] through [songDao] (keyed by the decoded song, never the playing one) and [result] is handed to
 * [AssayHarvest.harvest] with [loudnessDao]. Nothing is written when the row is gone. Callers gate it on consent.
 */
internal suspend fun harvestAssayForSong(
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    loudnessDao: LoudnessMeasurementDao,
    songId: Long,
    result: AssayResult,
) {
    val liveSong = songDao.findSongById(songId) ?: return
    AssayHarvest.harvest(dao = loudnessDao, song = liveSong, result = result)
}
