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

package com.voxmachinaaudio.player.data.enrichment.writeback

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WriteBackLock] unit tests — Rite of the Attested Identity, Gate 5 Phase C.
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A step 1,
 * §11 G5 Phase C. Pure Kotlin/coroutines — no Robolectric required.
 */
class WriteBackLockTest {

    @Test
    fun `same key serializes concurrent callers`() = runTest {
        val lock = WriteBackLock()
        val order = mutableListOf<String>()

        coroutineScope {
            val a = async {
                lock.withLock("content://doc/A") {
                    order += "A-enter"
                    delay(50)
                    order += "A-exit"
                }
            }
            delay(10)
            val b = async {
                lock.withLock("content://doc/A") {
                    order += "B-enter"
                    order += "B-exit"
                }
            }
            a.await()
            b.await()
        }

        assertEquals(listOf("A-enter", "A-exit", "B-enter", "B-exit"), order)
    }

    @Test
    fun `different keys never block each other`() = runTest {
        val lock = WriteBackLock()
        val order = mutableListOf<String>()

        coroutineScope {
            val a = async {
                lock.withLock("content://doc/A") {
                    order += "A-enter"
                    delay(50)
                    order += "A-exit"
                }
            }
            val b = async {
                lock.withLock("content://doc/B") {
                    order += "B-enter"
                    order += "B-exit"
                }
            }
            a.await()
            b.await()
        }

        // B, on a different key, completes entirely while A is still
        // sleeping inside its own critical section — proves no cross-key
        // blocking.
        assertEquals(listOf("A-enter", "B-enter", "B-exit", "A-exit"), order)
    }

    @Test
    fun `isLocked reports true only while a key's critical section is active`() = runTest {
        val lock = WriteBackLock()
        assertFalse(lock.isLocked("content://doc/A"))

        coroutineScope {
            val a = async {
                lock.withLock("content://doc/A") {
                    delay(30)
                }
            }
            delay(10)
            assertTrue(lock.isLocked("content://doc/A"))
            a.await()
        }

        assertFalse(lock.isLocked("content://doc/A"))
    }

    @Test
    fun `withLock releases on exception so a subsequent acquire is not stranded`() = runTest {
        val lock = WriteBackLock()
        val result = runCatching {
            lock.withLock("content://doc/A") {
                throw IllegalStateException("boom")
            }
        }
        assertTrue(result.isFailure)
        assertFalse(lock.isLocked("content://doc/A"))

        // A subsequent acquire for the same key must not deadlock.
        var ran = false
        lock.withLock("content://doc/A") { ran = true }
        assertTrue(ran)
    }
}
