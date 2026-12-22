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

package com.voxmachinaaudio.player.data.db

import com.voxmachinaaudio.player.data.enrichment.payloadBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [readPayloadInPieces]: the pieces it asks for, the array it builds, and how it fails on a gap. */
class PayloadPieceReadTest {

    private val piece = 1024 * 1024

    /** What [piece] queries over [stored] would return: 1-based start, clipped at the end. */
    private fun substr(stored: ByteArray, start: Long, count: Int): ByteArray =
        stored.copyOfRange((start - 1).toInt(), minOf(stored.size.toLong(), start - 1 + count).toInt())

    /**
     * TA1 (what tested): Runs readPayloadInPieces at empty, one byte, each side of one piece and several
     *   pieces; asserts the returned bytes equal the source and each query asked the expected 1-based start
     *   and count.
     *
     * TA2 (user-observable): Undoing an accepted change restores the original tags or cover whole,
     *   whatever their size.
     *
     * TA3 (semantics): Local contract: a payload is assembled from 1 MiB pieces, none for an empty value.
     */
    @Test
    fun assemblesEveryLengthFromOneBasedPieces() = runBlocking {
        for (size in listOf(0, 1, piece - 1, piece, piece + 1, 2 * piece, 3 * piece + 7)) {
            val stored = payloadBytes(size)
            val asked = mutableListOf<Pair<Long, Int>>()
            val read = readPayloadInPieces({ size.toLong() }) { start, count ->
                asked += start to count
                substr(stored, start, count)
            }
            assertArrayEquals("size $size", stored, read)
            val expected = (0 until size step piece).map { (it + 1L) to minOf(piece, size - it) }
            assertEquals("size $size: piece queries", expected, asked)
        }
    }

    /**
     * TA1 (what tested): A null length returns null and no piece is queried.
     *
     * TA2 (user-observable): A song with nothing stored offers nothing to restore, instead of restoring an
     *   empty result or closing the app.
     *
     * TA3 (semantics): Local contract: readPayloadInPieces returns null for no row or a NULL value.
     */
    @Test
    fun noRowOrNullPayloadIsNullAndAsksNoPiece() = runBlocking {
        assertNull(readPayloadInPieces({ null }) { _, _ -> throw AssertionError("no piece may be asked") })
    }

    /**
     * TA1 (what tested): Cuts one byte from, or drops, the first, middle and last piece; asserts an
     *   IllegalStateException and no array.
     *
     * TA2 (user-observable): A truncated backup is never written over the listener's file.
     *
     * TA3 (semantics): Local contract: a payload is returned whole or not at all.
     */
    @Test
    fun aShortOrAbsentPieceThrows() = runBlocking {
        val stored = payloadBytes(2 * piece + 10)
        for (badAt in listOf(1L, 1L + piece, 1L + 2 * piece)) {
            for (absent in listOf(false, true)) {
                val read = runCatching {
                    readPayloadInPieces({ stored.size.toLong() }) { start, count ->
                        val whole = substr(stored, start, count)
                        when {
                            start != badAt -> whole
                            absent -> null
                            else -> whole.copyOf(whole.size - 1)
                        }
                    }
                }
                val failure = read.exceptionOrNull()
                assertTrue("piece at $badAt, absent=$absent: $read", failure is IllegalStateException)
            }
        }
    }
}
