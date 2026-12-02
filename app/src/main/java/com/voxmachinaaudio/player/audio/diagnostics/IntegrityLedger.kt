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

/**
 * Ring-buffer ledger of Kotlin-side source CRC snapshots for the Sealed Witness.
 *
 * The Kotlin assembler hashes formatted output at pacing speed and appends
 * `(generation, cumulativeBytes, crc, reconciledCrc?)` after each chunk.
 * The native worker splits its transport CRC at chunk boundaries and snapshots
 * a checkpoint. [buildIntegrity()][com.voxmachinaaudio.player.engine.session.PacedStreamingSession]
 * correlates: looks up the ledger entry matching the native checkpoint's
 * `(generation, bytePosition)` and compares CRCs.
 *
 * Named consumer (diag.E1): `buildIntegrity()` in `PacedStreamingSession`.
 *
 * @param capacity Ring buffer capacity. Sized to reservoir depth in chunk-count
 *   terms (the native reservoir's own capacity, read after the open that sized it:
 *   `capacity / checkpointInterval + 64`) to ensure the
 *   native checkpoint can always find its matching ledger entry even when the
 *   Kotlin assembler is a full reservoir depth ahead.
 */
class IntegrityLedger(private val capacity: Int) {

    /** Single ledger entry — immutable snapshot at a chunk boundary. */
    data class Entry(
        val generation: Int,
        val cumulativeBytes: Long,
        /**
         * Kotlin assembler's source CRC at this checkpoint.
         *
         * Semantics depend on session class:
         * - **Mono-dupe sessions** ([com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource]
         *   present): `crc` is the hash of a **modeled padded per-channel reference** —
         *   the upstream mono bytes
         *   (via [MonoToStereoByteSource.lastReadMonoBytes][com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource.lastReadMonoBytes])
         *   run through [com.voxmachinaaudio.player.audio.BytePassthroughFormatter]
         *   with a 1-channel spec — NOT the raw un-padded mono bytes. This is compared
         *   against native L-CRC/R-CRC taken **post-gain**.
         *   The reader ([buildIntegrity][com.voxmachinaaudio.player.engine.session.PacedStreamingSession])
         *   compares `crc` against native L-CRC and R-CRC: `lCrc == crc && rCrc == crc`
         *   to derive [IntegrityDigest.channelDupeMatch].
         * - **All other sessions** (integer non-mono-dupe, DSD, FLOAT32): `crc` is the
         *   hash of the full post-format byte chunk (= reservoir content). The reader
         *   compares `crc` against the native transport checkpoint CRC to derive
         *   [IntegrityDigest.status].
         *
         * The [cumulativeBytes] field always advances by the stereo chunk size
         * regardless of session type — it is the ledger correlation key and must
         * match native's stereo-cumulative [g_integrity_bytes_hashed].
         */
        val crc: Long,
        /** CRC of the post-transform DSD output (bit-reversed and/or transposed).
         *  Non-null when the session reshapes (reverseBits || dsdBytesPerSample > 1);
         *  null for integer, and for DFF at dsdBytesPerSample == 1. */
        val reconciledCrc: Long? = null,
    )

    private val entries = arrayOfNulls<Entry>(capacity)
    private var writePos = 0

    /** Current generation — monotonic counter. Mutated by [clear] (+1) and by
     *  [resetToGeneration] (set to an explicit target). `resetToGeneration` is
     *  the canonical path after a native `FlushReservoir` because the native
     *  checkpoint generation is the authoritative master. */
    var generation: Int = 0
        private set

    /**
     * Count of lookup misses where a valid checkpoint was expected but the
     * ledger entry had been evicted or not yet appended. Non-zero signals
     * capacity pressure — the ring buffer is too small for the reservoir depth.
     * Observable on the diagnostic surface; reset by [clear].
     */
    var missedCheckpoints: Int = 0
        private set

    /**
     * Last checkpoint byte position successfully looked up within the current
     * generation. Used by [buildIntegrity()][com.voxmachinaaudio.player.engine.session.PacedStreamingSession]
     * to assert monotonic progress — a backward jump without a generation
     * change indicates memory corruption or a native bug.
     */
    var lastCheckpointBytes: Long = 0L
        private set

    /**
     * Append a snapshot at the current generation.
     *
     * @param cumulativeBytes Total source bytes hashed so far (assembler-side).
     * @param crc Running CRC32 value at [cumulativeBytes].
     * @param reconciledCrc Optional CRC of the post-transform DSD output —
     *        non-null when the session reshapes (reverseBits || dsdBytesPerSample > 1).
     */
    fun append(cumulativeBytes: Long, crc: Long, reconciledCrc: Long? = null) {
        entries[writePos % capacity] = Entry(generation, cumulativeBytes, crc, reconciledCrc)
        writePos++
    }

    /**
     * Look up the entry matching [generation] and [cumulativeBytes].
     *
     * Scans backward from the write head. O(1) typical (native checkpoint
     * is always close to the latest entry), O(capacity) worst case bounded.
     *
     * @return Matching entry or null if not found (overwritten, wrong generation,
     *   or not yet appended).
     */
    fun lookup(generation: Int, cumulativeBytes: Long): Entry? {
        val count = minOf(writePos, capacity)
        for (i in 0 until count) {
            val idx = ((writePos - 1 - i) % capacity + capacity) % capacity
            val entry = entries[idx] ?: continue
            if (entry.generation == generation && entry.cumulativeBytes == cumulativeBytes) {
                return entry
            }
            // Entries are ordered by generation then byte count. If we've passed
            // the target generation, no point continuing.
            if (entry.generation < generation) break
        }
        return null
    }

    /** Record a lookup miss — called by buildIntegrity() when a valid
     *  checkpoint byte position yields no ledger entry. */
    fun recordMiss() { missedCheckpoints++ }

    /** Record a successful checkpoint lookup and enforce monotonic progress.
     *  @return false if [bytes] is not strictly greater than the last recorded
     *  position within this generation — indicates corruption or native bug. */
    fun recordCheckpoint(bytes: Long): Boolean {
        val monotonic = bytes > lastCheckpointBytes
        lastCheckpointBytes = bytes
        return monotonic
    }

    /**
     * Clear the ledger and increment generation by +1.
     *
     * Retained for the single-flush-per-reset contract (one caller increments,
     * both sides stay in lockstep). Not the correct primitive when native
     * generation may advance by more than one per reset event (e.g., T14
     * double-flush): use [resetToGeneration] instead.
     */
    fun clear() {
        generation++
        writePos = 0
        entries.fill(null)
        missedCheckpoints = 0
        lastCheckpointBytes = 0L
    }

    /**
     * Reset the ledger and slave `generation` to [target].
     *
     * Use this after a native `FlushReservoir` sequence where native-side
     * `g_integrity_live_generation` may have advanced by any amount
     * (T14 double-flush bumps native by +2). The caller reads the
     * post-flush native LIVE generation via `getIntegrityCrcs()` index 6
     * (`NativeIntegritySnapshot.liveGeneration`) and passes it here.
     *
     * Two-generation note: `lookup` is keyed on the SNAPSHOT
     * generation (index 9, `generationForLedgerLookup`), NOT the live generation
     * this method slaves `generation` to (index 6). They legitimately diverge during
     * a reset transient — the live gen bumps immediately on flush, while the snapshot
     * gen only catches up when the worker's next `ResetIntegrityWorkerSide` re-stamps
     * the checkpoint. That divergence is the mechanism that makes correlation safe:
     * ledger entries appended after this call carry the new (live) generation tag; a
     * lagging snapshot stamped with the OLD generation simply misses the (now-cleared)
     * old-gen entries → safe null, never a cross-generation false hit.
     *
     * Does NOT delegate to [clear] — writing `generation = target` directly
     * avoids the trap where `generation++` would land at `target + 1`.
     *
     * `require(target >= generation)` enforces monotonic invariant.
     *
     * @param target The authoritative native checkpoint generation to slave to.
     */
    fun resetToGeneration(target: Int) {
        require(target >= generation) {
            "resetToGeneration must not regress: target=$target, current=$generation"
        }
        generation = target
        writePos = 0
        entries.fill(null)
        missedCheckpoints = 0
        lastCheckpointBytes = 0L
    }
}
