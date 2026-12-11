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

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM proof of the keyset drain helpers over a fake, mutable, id-sorted backing list. */
class KeysetDrainTest {

    private class Source(ids: List<Long>) {
        val rows = ids.toMutableList()
        var calls = 0
        val afterIds = mutableListOf<Long>()

        suspend fun page(afterId: Long, limit: Int): List<Long> {
            calls++
            afterIds += afterId
            return rows.filter { it > afterId }.sorted().take(limit)
        }
    }

    private fun drain(src: Source, pageSize: Int): List<Long> =
        runBlocking { drainKeyset(pageSize, { it }, src::page) }

    @Test
    fun `seed is Long MIN_VALUE`() {
        assertEquals(Long.MIN_VALUE, KEYSET_START_ID)
        val src = Source(listOf(1, 2))
        drain(src, 10)
        assertEquals(Long.MIN_VALUE, src.afterIds.first())
    }

    @Test
    fun `empty source returns empty after one page`() {
        val src = Source(emptyList())
        assertTrue(drain(src, 5).isEmpty())
        assertEquals(1, src.calls)
    }

    @Test
    fun `short page terminates without an extra call`() {
        val src = Source((1L..7L).toList())
        assertEquals((1L..7L).toList(), drain(src, 5))
        assertEquals(2, src.calls) // 5 + 2 (short)
    }

    @Test
    fun `exact multiple of page size terminates with one extra empty page`() {
        val src = Source((1L..10L).toList())
        assertEquals((1L..10L).toList(), drain(src, 5))
        assertEquals(3, src.calls) // 5, 5, 0
    }

    @Test
    fun `negative positive and extreme ids are all returned in order without duplicates`() {
        val ids = listOf(
            Long.MIN_VALUE + 1, -1_000_000L, -2L, -1L, 0L, 1L, 2L, 99L, Long.MAX_VALUE - 1, Long.MAX_VALUE,
        )
        for (pageSize in listOf(1, 2, 3, 4, 10, 11)) {
            val result = drain(Source(ids.shuffled()), pageSize)
            assertEquals("pageSize=$pageSize", ids.sorted(), result)
            assertEquals(result.size, result.toSet().size)
        }
    }

    @Test
    fun `forEachKeysetPage hands pages in order and advances the cursor`() = runBlocking {
        val src = Source((1L..7L).toList())
        val pages = mutableListOf<List<Long>>()
        forEachKeysetPage(3, { it: Long -> it }, src::page) { pages += it }
        assertEquals(listOf(listOf(1L, 2L, 3L), listOf(4L, 5L, 6L), listOf(7L)), pages)
        assertEquals(listOf(Long.MIN_VALUE, 3L, 6L), src.afterIds)
    }

    @Test
    fun `deletes and inserts between pages never skip a stable row nor repeat one`() {
        val stable = (1L..30L).map { it * 10 } // 10..300, present throughout
        val src = Source(stable)
        val seen = mutableListOf<Long>()
        var pageNo = 0
        runBlocking {
            forEachKeysetPage(4, { it: Long -> it }, src::page) { page ->
                seen += page
                pageNo++
                when (pageNo) {
                    1 -> { // insert behind the cursor and ahead; delete one ahead
                        src.rows += listOf(5L, 15L, Long.MIN_VALUE + 5, 105L)
                        src.rows -= 200L
                    }
                    2 -> { // delete rows already visited; delete one ahead
                        src.rows -= listOf(10L, 40L)
                        src.rows -= 250L
                        src.rows += 255L
                    }
                }
            }
        }
        val survivors = stable.filter { it != 200L && it != 250L }
        // every row present throughout (stable minus later-deleted) is seen exactly once... except
        // rows deleted before their page was read, which must be absent.
        assertFalse("200 deleted before its page", 200L in seen)
        assertFalse("250 deleted before its page", 250L in seen)
        for (id in survivors) assertTrue("row $id skipped", id in seen)
        assertEquals("duplicates returned", seen.size, seen.toSet().size)
        assertEquals("not in ascending order", seen.sorted(), seen)
        // Inserted behind the cursor (below the last handed id) must not be returned.
        assertFalse(5L in seen)
        assertFalse(Long.MIN_VALUE + 5 in seen)
    }

    @Test
    fun `work-list drain that flips rows out of the predicate visits each initial row exactly once`() {
        val initial = (-50L..50L step 5L).toList()
        val unresolved = initial.toMutableSet()
        val page: suspend (Long, Int) -> List<Long> = { after, limit ->
            unresolved.filter { it > after }.sorted().take(limit)
        }
        val visited = mutableListOf<Long>()
        runBlocking {
            forEachKeysetPage(4, { it: Long -> it }, page) { rows ->
                visited += rows
                unresolved.removeAll(rows.toSet()) // artResolved flips to 1
            }
        }
        assertEquals(initial.sorted(), visited)
        assertEquals(visited.size, visited.toSet().size)
        assertTrue(unresolved.isEmpty())
    }

    @Test
    fun `work-list drain that never resolves still terminates and visits each row once`() {
        val initial = (1L..9L).toList()
        val page: suspend (Long, Int) -> List<Long> = { after, limit ->
            initial.filter { it > after }.take(limit)
        }
        val visited = mutableListOf<Long>()
        runBlocking { forEachKeysetPage(4, { it: Long -> it }, page) { visited += it } }
        assertEquals(initial, visited)
    }
}
