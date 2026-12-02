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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.data.loudness.TemperedRow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The incoming track's tempered row, carried from the drain-swap PREPARE to the join (a sibling prefetch of the tempered row in every normalisation mode).
 *
 * The payload-typed sibling of [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache], with the
 * same discipline and none of its code shared, so normalisation's cache stays untouched. The discipline:
 * - a token is minted synchronously at PREPARE;
 * - an entry is inserted when the read lands, evicting at a cap of four;
 * - the join consumes the entry;
 * - a landing decides whether to keep, take or drop its entry by token, current track and swap fence;
 * - a failed read drops only an older prepare's entry.
 *
 * It differs from normalisation's cache in two ways:
 * - Every row is carried. An unmeasured row (null) and the sentinel are carried too, so the join resolves them to
 *   identity with a named reason.
 * - A landing never applies. The stage changes only at a reset site, so a row that lands after its join goes to
 *   [TemperedPublisher]'s pending slot instead.
 */
internal class TemperedRowPendingCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    /** One prepare's landed read: [row] is null for a track with no loudness measurement. */
    data class PendingEntry(val token: Long, val row: TemperedRow?)

    private val entries = ConcurrentHashMap<Long, PendingEntry>()
    private val nextToken = AtomicLong(0L)

    /** A fresh token for one prepare, minted synchronously at PREPARE so a later prepare of the same song outranks it. */
    fun mintToken(): Long = nextToken.incrementAndGet()

    fun insertWithEviction(songId: Long, entry: PendingEntry) {
        if (entries.size >= maxEntries && !entries.containsKey(songId)) {
            entries.keys.firstOrNull()?.let { entries.remove(it) }
        }
        entries[songId] = entry
    }

    /** The join takes the entry for [songId], or null when no read has landed. */
    fun consumeOnJoin(songId: Long): PendingEntry? = entries.remove(songId)

    /** The entry for [songId], left in place (the DSD launch's no-I/O resolvability check). */
    fun peek(songId: Long): PendingEntry? = entries[songId]

    /**
     * Whether the entry [myToken] inserted is still the live one for [songId]. A later prepare, the join's consume, a
     * cold start or the cap supersedes it.
     */
    fun isLive(songId: Long, myToken: Long): Boolean = entries[songId]?.token == myToken

    /** Drop [songId]'s entry when it is still [myToken]'s. */
    fun remove(songId: Long, myToken: Long) {
        entries.computeIfPresent(songId) { _, entry -> if (entry.token == myToken) null else entry }
    }

    /** A failed read drops an entry an OLDER prepare of [songId] left (never a newer one). */
    fun discardSupersededBy(songId: Long, myToken: Long) {
        entries.computeIfPresent(songId) { _, entry -> if (entry.token < myToken) null else entry }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 4
    }
}
