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

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * The beat over one stretch of a track, judged on that stretch alone, in seconds. A stretch without a steady beat has a
 * period of 0.
 *
 * @property periodSec the beat period there.
 * @property beatSec a beat: the first one from the decoded start, or for [TempoGrid.tail] the last one, back from the
 *   decoded end. Every other beat of the stretch is a whole number of periods from it.
 */
data class BeatGrid(val periodSec: Double, val beatSec: Double) {
    companion object {
        /** No steady beat: all zeros. */
        val NONE = BeatGrid(0.0, 0.0)
    }
}

/**
 * What is kept of one track's tempo.
 *
 * @property head the beat of the stretch from the first sound.
 * @property tail the beat of the stretch to the last sound.
 * @property firstBlockEndSec where the first block ends, from the decoded start.
 * @property blockStepSec the distance from one block's end to the next.
 * @property blocks the beat of a stretch ending at [firstBlockEndSec], and then every [blockStepSec] after it, up to
 *   the last sound.
 */
data class TempoGrid(
    val head: BeatGrid,
    val tail: BeatGrid,
    val firstBlockEndSec: Double,
    val blockStepSec: Double,
    val blocks: List<BeatGrid>,
) {
    /** The grid of the latest block ending at or before [timeSec] seconds; [BeatGrid.NONE] when no block ends by it. */
    fun blockEndingBy(timeSec: Double): BeatGrid {
        if (blocks.isEmpty() || !(timeSec >= firstBlockEndSec)) return BeatGrid.NONE
        return blocks[min(((timeSec - firstBlockEndSec) / blockStepSec).toInt(), blocks.lastIndex)]
    }

    /**
     * Little-endian 4-byte floats: the head's period and beat, the tail's, the first block's end and the block step,
     * then each block's period and beat.
     */
    fun encode(): ByteArray {
        val out = ByteBuffer.allocate(HEADER_BYTES + blocks.size * BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        out.put(head).put(tail).putFloat(firstBlockEndSec.toFloat()).putFloat(blockStepSec.toFloat())
        for (block in blocks) out.put(block)
        return out.array()
    }

    private fun ByteBuffer.put(grid: BeatGrid): ByteBuffer =
        putFloat(grid.periodSec.toFloat()).putFloat(grid.beatSec.toFloat())

    companion object {
        /** No beat anywhere. */
        val NONE = TempoGrid(BeatGrid.NONE, BeatGrid.NONE, 0.0, 0.0, emptyList())

        private const val HEADER_BYTES = 6 * Float.SIZE_BYTES
        private const val BLOCK_BYTES = 2 * Float.SIZE_BYTES

        /** The inverse of [encode], to 4-byte float precision; [NONE] for an array that is not one. */
        fun decode(bytes: ByteArray): TempoGrid {
            if (bytes.size < HEADER_BYTES || (bytes.size - HEADER_BYTES) % BLOCK_BYTES != 0) return NONE
            val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val values = DoubleArray(floats.remaining()) { floats.get(it).toDouble() }
            if (values.any { !(it >= 0.0 && it.isFinite()) }) return NONE
            val count = (bytes.size - HEADER_BYTES) / BLOCK_BYTES
            val step = values[5]
            if (count > 0 && step <= 0.0) return NONE
            val blocks = List(count) { BeatGrid(values[6 + 2 * it], values[7 + 2 * it]) }
            return TempoGrid(BeatGrid(values[0], values[1]), BeatGrid(values[2], values[3]), values[4], step, blocks)
        }
    }
}
