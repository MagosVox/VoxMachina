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

package com.voxmachinaaudio.player.engine.session

/** The kind of a track's source, as the Passage's cost ceiling distinguishes it. */
internal enum class PassageSourceKind {
    /** A PCM source of any container. */
    PCM,

    /** A DSD source (DSF/DFF), decimated to the float domain before the chain. */
    DSD,
}

/**
 * The Passage's cost ceiling - cap at admission.
 *
 * A pair over the ceiling plays no crossfade: it takes the gapless path. The table is pure.
 *
 * **Basis: the bench** (`TwoBranchCrossfadeCostBench`, run on the G8). Every case was SUSTAINED up to DSD256 -> 705.6 kHz with two decimation
 * branches on one pacing thread. The hold runs one chain plus the mix, inside that envelope.
 *
 * **768 kHz output.** The same bench ran on the G8
 * at 768 kHz output: every case SUSTAINED. The worst case, DSD256 + DSD256 on one pacing thread, had a 1 s-window
 * load of 0.809 and a max lateness of 35.9 ms against the 100 ms lead, level with the 384 kHz record (0.80,
 * 35.3 ms). The positive control was OVERRUN and the negative control SUSTAINED. `PassageMix` cost 26.6 ms per
 * second of audio at 768 kHz (24.5 at 705.6 kHz). Only the output rate moved; the source bounds are unchanged.
 * Declared unmeasured at 768 kHz: the EQ/convolver chain (the G8's EQ room pair is already over budget
 * there with one branch), real decoder I/O, and DST.
 *
 * **The benched envelope, and nothing beyond it:**
 * - a source of PCM at any rate up to [MAX_PCM_SOURCE_RATE_HZ], or DSD up to [MAX_DSD_SOURCE_RATE_HZ] (DSD256);
 * - an output rate up to [MAX_OUTPUT_RATE_HZ].
 *
 * Anything beyond (an output rate above 768 kHz, a PCM source above 705.6 kHz, DSD above DSD256) is REFUSED
 * until it is measured; this table is the one place the envelope is extended. An unknown source rate (zero or negative) is refused: admission is never assumed.
 */
internal object PassageAdmission {
    /** The highest benched output rate: 768 kHz. */
    const val MAX_OUTPUT_RATE_HZ = 768_000

    /** The highest benched PCM source rate: 705.6 kHz. */
    const val MAX_PCM_SOURCE_RATE_HZ = 705_600

    /** The highest benched DSD source rate: DSD256, 11.2896 MHz. */
    const val MAX_DSD_SOURCE_RATE_HZ = 11_289_600

    /** The incoming tempo may differ from the outgoing one by this fraction of the outgoing tempo. */
    const val TEMPO_LIMIT = 0.10

    // The limit itself is admitted; this covers the division's rounding.
    private const val TEMPO_SLACK = 1e-9

    /**
     * Whether the outgoing track's held tail may be stretched to the incoming tempo: both periods are beats, the tempo
     * ratio B over A is within [TEMPO_LIMIT], and the output rate is within the crossfade's own [MAX_OUTPUT_RATE_HZ].
     */
    fun admitsStretch(aPeriodSec: Double, bPeriodSec: Double, outputRateHz: Int): Boolean {
        if (outputRateHz !in 1..MAX_OUTPUT_RATE_HZ) return false
        return tempoMatches(aPeriodSec, bPeriodSec)
    }

    /** Whether both periods are beats and B's tempo is within [TEMPO_LIMIT] of A's. A period of 0 or NaN never matches. */
    fun tempoMatches(aPeriodSec: Double, bPeriodSec: Double): Boolean {
        if (!(aPeriodSec > 0.0 && bPeriodSec > 0.0)) return false
        val tempo = aPeriodSec / bPeriodSec
        return tempo >= 1.0 - TEMPO_LIMIT - TEMPO_SLACK && tempo <= 1.0 + TEMPO_LIMIT + TEMPO_SLACK
    }

    /**
     * Whether a pair with this source and output rate is inside the benched envelope.
     *
     * @param sourceKind PCM or DSD.
     * @param sourceRateHz the source's rate in Hz (the DSD bit rate for DSD); non-positive is unknown and refused.
     * @param outputRateHz the session's output rate in Hz; non-positive is unknown and refused.
     */
    fun admits(sourceKind: PassageSourceKind, sourceRateHz: Int, outputRateHz: Int): Boolean {
        if (sourceRateHz <= 0 || outputRateHz <= 0) return false
        if (outputRateHz > MAX_OUTPUT_RATE_HZ) return false
        return when (sourceKind) {
            PassageSourceKind.PCM -> sourceRateHz <= MAX_PCM_SOURCE_RATE_HZ
            PassageSourceKind.DSD -> sourceRateHz <= MAX_DSD_SOURCE_RATE_HZ
        }
    }
}
