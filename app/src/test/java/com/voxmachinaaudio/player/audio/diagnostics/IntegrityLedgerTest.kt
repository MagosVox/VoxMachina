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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Sealed Witness — IntegrityLedger ring buffer correctness.
 *
 * Exercises: sequential append, lookup, wrap-around overflow, generation
 * isolation, reconciledCrc nullable field, and clear semantics.
 */
class IntegrityLedgerTest {

    @Test
    fun `append and lookup by generation and byte count`() {
        val ledger = IntegrityLedger(256)
        ledger.append(1000L, 0xABCD1234L)
        ledger.append(2000L, 0xDEADBEEFL)

        val entry = ledger.lookup(0, 2000L)
        assertNotNull(entry)
        assertEquals(0xDEADBEEFL, entry!!.crc)
        assertEquals(0, entry.generation)

        val first = ledger.lookup(0, 1000L)
        assertNotNull(first)
        assertEquals(0xABCD1234L, first!!.crc)
    }

    @Test
    fun `lookup returns null for non-existent byte count`() {
        val ledger = IntegrityLedger(256)
        ledger.append(1000L, 0x1234L)
        assertNull(ledger.lookup(0, 9999L))
    }

    @Test
    fun `overflow evicts oldest entries`() {
        val capacity = 8
        val ledger = IntegrityLedger(capacity)

        // Append capacity+1 entries
        for (i in 1..capacity + 1) {
            ledger.append(i * 1000L, i.toLong())
        }

        // Entry 1 (1000L) was overwritten by entry 9 (9000L)
        assertNull(ledger.lookup(0, 1000L))

        // Entry 2 (2000L) is still present (ring has entries 2..9)
        val entry2 = ledger.lookup(0, 2000L)
        assertNotNull(entry2)
        assertEquals(2L, entry2!!.crc)

        // Latest entry (9000L) present
        val latest = ledger.lookup(0, 9000L)
        assertNotNull(latest)
        assertEquals(9L, latest!!.crc)
    }

    @Test
    fun `clear increments generation and invalidates all lookups`() {
        val ledger = IntegrityLedger(256)
        ledger.append(1000L, 0x1111L)
        ledger.append(2000L, 0x2222L)

        assertEquals(0, ledger.generation)
        ledger.clear()
        assertEquals(1, ledger.generation)

        // Old generation lookups return null
        assertNull(ledger.lookup(0, 1000L))
        assertNull(ledger.lookup(0, 2000L))

        // New generation is empty — lookup returns null
        assertNull(ledger.lookup(1, 1000L))

        // Append at new generation, lookup succeeds
        ledger.append(500L, 0x3333L)
        val entry = ledger.lookup(1, 500L)
        assertNotNull(entry)
        assertEquals(0x3333L, entry!!.crc)
        assertEquals(1, entry.generation)
    }

    @Test
    fun `reconciledCrc nullable field stored and retrieved`() {
        val ledger = IntegrityLedger(256)

        // Integer: no reconciled CRC
        ledger.append(1000L, 0xAAAAL)
        val intEntry = ledger.lookup(0, 1000L)
        assertNotNull(intEntry)
        assertNull(intEntry!!.reconciledCrc)

        // DSD DSF: with reconciled CRC
        ledger.append(2000L, 0xBBBBL, reconciledCrc = 0xCCCCL)
        val dsdEntry = ledger.lookup(0, 2000L)
        assertNotNull(dsdEntry)
        assertEquals(0xCCCCL, dsdEntry!!.reconciledCrc)
        assertEquals(0xBBBBL, dsdEntry.crc)
    }

    @Test
    fun `multiple generations with same byte count do not cross-contaminate`() {
        val ledger = IntegrityLedger(256)

        // Gen 0: entry at 1000 bytes
        ledger.append(1000L, 0x1111L)
        ledger.clear()

        // Gen 1: entry at same 1000 bytes, different CRC
        ledger.append(1000L, 0x2222L)

        // Gen 0 lookup returns null (cleared)
        assertNull(ledger.lookup(0, 1000L))

        // Gen 1 lookup returns the new entry
        val entry = ledger.lookup(1, 1000L)
        assertNotNull(entry)
        assertEquals(0x2222L, entry!!.crc)
    }

    @Test
    fun `dynamic capacity from reservoir depth`() {
        // Simulates: 48kHz S24_IN_32 stereo, 30s reservoir
        // checkpointInterval = 480 * 8 = 3840
        // native reservoir capacity = 30 * 384000 = 11_520_000 (the ledger is sized from
        // the capacity native actually holds, not from TransportBudget's readout)
        // ledgerCapacity = 11_520_000 / 3840 + 64 = 3064
        val capacity = 11_520_000 / 3840 + 64
        val ledger = IntegrityLedger(capacity)

        // Fill to capacity — no overflow
        for (i in 1..capacity) {
            ledger.append(i * 3840L, i.toLong())
        }

        // First entry still present
        val first = ledger.lookup(0, 3840L)
        assertNotNull(first)
        assertEquals(1L, first!!.crc)

        // Append one more — first entry evicted
        ledger.append((capacity + 1) * 3840L, (capacity + 1).toLong())
        assertNull(ledger.lookup(0, 3840L))

        // Second entry still present
        val second = ledger.lookup(0, 2 * 3840L)
        assertNotNull(second)
    }

    // ---- Hardening: missed checkpoint counter ----

    @Test
    fun `missedCheckpoints starts at zero`() {
        val ledger = IntegrityLedger(8)
        assertEquals(0, ledger.missedCheckpoints)
    }

    @Test
    fun `recordMiss increments missedCheckpoints`() {
        val ledger = IntegrityLedger(8)
        ledger.recordMiss()
        ledger.recordMiss()
        assertEquals(2, ledger.missedCheckpoints)
    }

    @Test
    fun `clear resets missedCheckpoints`() {
        val ledger = IntegrityLedger(8)
        ledger.recordMiss()
        ledger.recordMiss()
        ledger.clear()
        assertEquals(0, ledger.missedCheckpoints)
    }

    // ---- Hardening: monotonic checkpoint assertion ----

    @Test
    fun `recordCheckpoint returns true for monotonically increasing bytes`() {
        val ledger = IntegrityLedger(8)
        assertTrue(ledger.recordCheckpoint(1000L))
        assertTrue(ledger.recordCheckpoint(2000L))
        assertTrue(ledger.recordCheckpoint(3000L))
    }

    @Test
    fun `recordCheckpoint returns false for non-increasing bytes`() {
        val ledger = IntegrityLedger(8)
        assertTrue(ledger.recordCheckpoint(2000L))
        assertFalse(ledger.recordCheckpoint(2000L))  // equal — not strictly greater
        assertFalse(ledger.recordCheckpoint(1000L))   // backward
    }

    @Test
    fun `clear resets lastCheckpointBytes so next checkpoint succeeds`() {
        val ledger = IntegrityLedger(8)
        assertTrue(ledger.recordCheckpoint(5000L))
        ledger.clear()
        assertEquals(0L, ledger.lastCheckpointBytes)
        assertTrue(ledger.recordCheckpoint(100L))  // would fail without reset
    }

    // ---- Hardening: eviction fail-safe ----

    @Test
    fun `undersized ledger evicts entries and lookup returns null -- fail safe not false positive`() {
        // Deliberately tiny capacity: 4 entries
        val ledger = IntegrityLedger(4)

        // Append 8 entries — first 4 evicted
        for (i in 1..8) {
            ledger.append(i * 100L, i * 111L)
        }

        // Evicted entries: lookup returns null (fail-safe)
        for (i in 1..4) {
            assertNull("Entry $i should be evicted", ledger.lookup(0, i * 100L))
        }

        // Surviving entries: lookup succeeds with correct CRC
        for (i in 5..8) {
            val entry = ledger.lookup(0, i * 100L)
            assertNotNull("Entry $i should survive", entry)
            assertEquals(i * 111L, entry!!.crc)
        }
    }

    // ---- resetToGeneration: Sealed Witness gen-sync (Gate 1e T14 double-flush) ----

    @Test
    fun `resetToGeneration sets generation directly to target, not target plus one`() {
        // TRAP GUARD: if the implementation delegated to clear() internally
        // (generation++), it would land at target+1. This test pins the contract.
        val ledger = IntegrityLedger(8)
        ledger.resetToGeneration(5)
        assertEquals(5, ledger.generation)
        ledger.resetToGeneration(7)
        assertEquals(7, ledger.generation)
    }

    @Test
    fun `resetToGeneration zeroes writePos and entries and miss counter and checkpoint bytes`() {
        val ledger = IntegrityLedger(8)
        ledger.append(100L, 0xAAAAL)
        ledger.append(200L, 0xBBBBL)
        ledger.recordMiss()
        ledger.recordCheckpoint(150L)
        assertEquals(1, ledger.missedCheckpoints)
        assertEquals(150L, ledger.lastCheckpointBytes)

        ledger.resetToGeneration(3)

        assertEquals(3, ledger.generation)
        assertEquals(0, ledger.missedCheckpoints)
        assertEquals(0L, ledger.lastCheckpointBytes)
        assertNull("prior entries must be evicted", ledger.lookup(0, 100L))
        assertNull("prior entries must be evicted", ledger.lookup(0, 200L))
    }

    @Test
    fun `resetToGeneration followed by append tags entries with target generation`() {
        // Models the T14 flow: native gen bumps by +2 via double-flush, Kotlin
        // calls resetToGeneration(2), assembler appends next chunk tagged gen=2,
        // buildIntegrity's lookup(2, bytes) succeeds. Drift closed.
        val ledger = IntegrityLedger(8)
        ledger.resetToGeneration(2)
        ledger.append(500L, 0xCAFEL)

        val entry = ledger.lookup(2, 500L)
        assertNotNull("entry must be tagged with target generation", entry)
        assertEquals(2, entry!!.generation)
        assertEquals(0xCAFEL, entry.crc)

        // Negative: lookup with wrong (old-style +1-drifted) generation must miss.
        assertNull("gen-drifted lookup must not match", ledger.lookup(1, 500L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `resetToGeneration rejects backward generation regression`() {
        val ledger = IntegrityLedger(8)
        ledger.clear() // generation = 1
        ledger.clear() // generation = 2
        assertEquals(2, ledger.generation)
        // Attempting to regress generation must fail — monotonic invariant.
        ledger.resetToGeneration(1)
    }

    @Test
    fun `resetToGeneration accepts equal generation as idempotent reset`() {
        val ledger = IntegrityLedger(8)
        ledger.clear() // generation = 1
        ledger.append(100L, 0x1111L)
        // Target equal to current gen: must not throw, must still clear entries.
        ledger.resetToGeneration(1)
        assertEquals(1, ledger.generation)
        assertNull(ledger.lookup(1, 100L))
    }
}
