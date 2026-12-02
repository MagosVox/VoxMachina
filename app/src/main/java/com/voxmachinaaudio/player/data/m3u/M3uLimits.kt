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

package com.voxmachinaaudio.player.data.m3u

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The result of a bounded read of one picked file (see [M3uLimits.readBounded]). */
sealed interface BoundedRead {
    data class Bytes(val bytes: ByteArray) : BoundedRead
    data object TooLarge : BoundedRead
    data object Unreadable : BoundedRead
}

/**
 * The import's bound on a playlist file, and the pure stream read that enforces it. No Android
 * dependencies — JVM-testable.
 *
 * `OpenableColumns.SIZE` is not relied upon (a provider may omit or misreport it); the stream
 * itself is read, and read no further than the cap plus one byte.
 */
object M3uLimits {

    /** 16 MiB. A longer file is a typed `TOO_LARGE` failure. */
    const val MAX_BYTES: Int = 16 * 1024 * 1024

    /**
     * Reads [input] fully when it holds at most [limit] bytes ([BoundedRead.Bytes]); reads at
     * most `limit + 1` bytes and answers [BoundedRead.TooLarge] when it holds more. Does not
     * close [input]; an I/O failure propagates to the caller (the edge adapter maps it to
     * [BoundedRead.Unreadable]).
     */
    fun readBounded(input: InputStream, limit: Int = MAX_BYTES): BoundedRead {
        val out = ByteArrayOutputStream(minOf(limit + 1, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val want = minOf(buffer.size.toLong(), limit + 1L - total).toInt()
            val n = input.read(buffer, 0, want)
            if (n < 0) break
            out.write(buffer, 0, n)
            total += n
            if (total > limit) return BoundedRead.TooLarge
        }
        return BoundedRead.Bytes(out.toByteArray())
    }
}
