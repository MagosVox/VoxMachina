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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwappableDsdByteSourceTest {

    private fun createFakeStreamInfo() = DsdStreamInfo(
        sampleRateHz = 2822400,
        channelCount = 2,
        sampleCountPerChannel = 2822400,
        dsdRate = DsdRate.DSD64,
        durationMs = 1000,
        blockSizePerChannel = 4096,
        dataOffset = 92,
        dataSize = 2822400L / 8 * 2,
        bitOrder = DsdBitOrder.LSB_FIRST,
    )

    /** Creates a DsdByteSource backed by a finite byte sequence. */
    private fun createFiniteSource(totalBytesPerChannel: Int): DsdByteSource {
        val streamInfo = createFakeStreamInfo()
        // Build a fake stream with exactly totalBytesPerChannel * channelCount data bytes
        // preceded by dataOffset bytes of header (zeros).
        val totalBytes = streamInfo.dataOffset.toInt() + totalBytesPerChannel * streamInfo.channelCount
        val data = ByteArray(totalBytes)
        // Fill data region with sequential pattern for verification
        for (i in streamInfo.dataOffset.toInt() until totalBytes) {
            data[i] = ((i - streamInfo.dataOffset.toInt()) % 256).toByte()
        }
        val stream = java.io.ByteArrayInputStream(data)
        // Skip past header
        stream.skip(streamInfo.dataOffset)
        return DsdByteSource(stream, streamInfo)
    }

    @Test
    fun `readBytes delegates to current source`() {
        val source = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(source)

        val output = ByteArray(4096 * 2)  // 2 channels
        val bytesRead = swappable.readBytes(output, 4096)

        assertEquals(4096, bytesRead)
        assertFalse(swappable.isExhausted)
    }

    @Test
    fun `prepareSwap stages pending source`() {
        val sourceA = createFiniteSource(4096)
        val sourceB = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(sourceA)

        assertFalse(swappable.hasPendingSwap)
        swappable.prepareSwap(sourceB, 1000L, 0L, { 0L })
        assertTrue(swappable.hasPendingSwap)
    }

    @Test
    fun `auto-commit on drain reads from new source`() {
        // Source A: small (exhausts quickly)
        val sourceA = createFiniteSource(4096)
        val sourceB = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(sourceA)

        var committedDuration = 0L
        swappable.onSwapCommitted = { duration -> committedDuration = duration }

        // Drain source A
        val output = ByteArray(4096 * 2)
        while (!sourceA.isExhausted) {
            swappable.readBytes(output, 4096)
        }

        // Stage B
        swappable.prepareSwap(sourceB, 5000L, 0L, { 0L })

        // Next read should auto-commit and read from B
        val bytesRead = swappable.readBytes(output, 4096)
        assertTrue("Should read from new source", bytesRead > 0)
        assertEquals("Commit callback should fire with duration", 5000L, committedDuration)
        assertFalse("Pending should be cleared", swappable.hasPendingSwap)
    }

    @Test
    fun `cancelPendingSwap clears pending`() {
        val sourceA = createFiniteSource(4096)
        val sourceB = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(sourceA)

        swappable.prepareSwap(sourceB, 1000L, 0L, { 0L })
        assertTrue(swappable.hasPendingSwap)

        swappable.cancelPendingSwap()
        assertFalse(swappable.hasPendingSwap)
    }

    @Test
    fun `isExhausted only when current exhausted AND no pending`() {
        val sourceA = createFiniteSource(4096)
        val sourceB = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(sourceA)

        // Drain A
        val output = ByteArray(4096 * 2)
        while (!sourceA.isExhausted) {
            swappable.readBytes(output, 4096)
        }

        // A exhausted but B pending → NOT exhausted
        swappable.prepareSwap(sourceB, 1000L, 0L, { 0L })
        assertFalse("Should not be exhausted with pending", swappable.isExhausted)

        // Auto-commit and drain B
        while (swappable.readBytes(output, 4096) > 0) { /* drain */ }
        assertTrue("Should be exhausted after both sources drained", swappable.isExhausted)
    }

    @Test
    fun `close cancels pending and closes current`() {
        var sourceAClosed = false
        var sourceBClosed = false

        val streamInfo = createFakeStreamInfo()
        val streamA = object : java.io.InputStream() {
            override fun read() = -1
            override fun close() { sourceAClosed = true }
        }
        val streamB = object : java.io.InputStream() {
            override fun read() = -1
            override fun close() { sourceBClosed = true }
        }
        val sourceA = DsdByteSource(streamA, streamInfo)
        val sourceB = DsdByteSource(streamB, streamInfo)
        val swappable = SwappableDsdByteSource(sourceA)

        swappable.prepareSwap(sourceB, 1000L, 0L, { 0L })
        swappable.close()

        assertTrue("Source A should be closed", sourceAClosed)
        assertTrue("Source B (pending) should be closed", sourceBClosed)
    }

    @Test
    fun `prepareSwap replaces existing pending (PS1 single slot)`() {
        var sourceBClosed = false

        val streamInfo = createFakeStreamInfo()
        val streamA = object : java.io.InputStream() {
            override fun read() = -1
        }
        val streamB = object : java.io.InputStream() {
            override fun read() = -1
            override fun close() { sourceBClosed = true }
        }
        val streamC = object : java.io.InputStream() {
            override fun read() = -1
        }
        val sourceA = DsdByteSource(streamA, streamInfo)
        val sourceB = DsdByteSource(streamB, streamInfo)
        val sourceC = DsdByteSource(streamC, streamInfo)
        val swappable = SwappableDsdByteSource(sourceA)

        swappable.prepareSwap(sourceB, 1000L, 0L, { 0L })
        swappable.prepareSwap(sourceC, 2000L, 0L, { 0L })  // replaces B

        assertTrue("Source B should be closed (replaced)", sourceBClosed)
        assertTrue("Should still have pending", swappable.hasPendingSwap)
    }

    // ─── Gate 2 — honest interleave contract (charter.C5) ──────────────────

    /**
     * Fake raw [DsdByteReader] that returns a pre-baked de-interleaved byte
     * pattern from [readBytes] — simulating the shape produced by
     * [DsdByteSource.readBytes] (`[ch0 bytes][ch1 bytes]`).
     *
     * NOT a [BufferedDsdByteReader], so [SwappableDsdByteSource.readBytesInterleaved]
     * must take the transpose fallback.
     */
    private class FakeRawDeinterleavedReader(
        private val channels: Int,
        private val bytesPerChannelAvailable: Int,
        private val payload: ByteArray,
    ) : DsdByteReader {
        private var consumed = false
        override val channelCount: Int = channels
        override val dsdRateHz: Long = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable: Boolean = false
        override var isExhausted: Boolean = false
            private set

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (consumed) {
                isExhausted = true
                return 0
            }
            require(bytesPerChannel == bytesPerChannelAvailable) {
                "test fake expected bytesPerChannel=$bytesPerChannelAvailable got $bytesPerChannel"
            }
            System.arraycopy(payload, 0, output, 0, payload.size)
            consumed = true
            return bytesPerChannel
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
    }

    /**
     * Fake [BufferedDsdByteReader] subclass whose [readBytesInterleaved] returns
     * a known interleaved pattern. [readBytes] (the de-interleaved path) throws —
     * the test relies on the fast path being taken.
     *
     * We reuse a real ring-buffer-less construction by building a concrete
     * BufferedDsdByteReader subclass via delegation isn't possible (final class);
     * instead we compose a minimal DsdByteReader that mimics the contract and
     * use a structural dispatch based on `is BufferedDsdByteReader` — so this
     * test instead covers the branch via a separate affordance.
     */

    @Test
    fun `Gate 2 primary branch — raw DsdByteReader is transposed to interleaved layout`() {
        // 2 channels, 4 bytes per channel.
        // De-interleaved payload: ch0=[11,22,33,44], ch1=[AA,BB,CC,DD]
        val payload = byteArrayOf(
            0x11, 0x22, 0x33, 0x44,
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(),
        )
        val reader = FakeRawDeinterleavedReader(
            channels = 2,
            bytesPerChannelAvailable = 4,
            payload = payload,
        )
        val swappable = SwappableDsdByteSource(reader)

        val output = ByteArray(8)
        val bytesRead = swappable.readBytesInterleaved(output, 4)

        assertEquals(4, bytesRead)
        // Expected interleaved: [ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]
        val expected = byteArrayOf(
            0x11, 0xAA.toByte(),
            0x22, 0xBB.toByte(),
            0x33, 0xCC.toByte(),
            0x44, 0xDD.toByte(),
        )
        assertArrayEquals(expected, output)
    }

    @Test
    fun `Gate 2 fast-path regression guard — BufferedDsdByteReader is not transposed`() {
        // Build a real BufferedDsdByteReader whose ring buffer is pre-seeded
        // with a known interleaved pattern. If the fast path is taken,
        // readBytesInterleaved returns the buffer bytes directly — byte-for-byte.
        // If the transpose path were taken, readBytes would fire (NotImplemented-style
        // fallback on the buffer shape) and corrupt output.
        //
        // We cannot easily instantiate BufferedDsdByteReader from a test (requires
        // a producer pipeline), so we use a structural check via a minimal wrapper:
        // extend BufferedDsdByteReader is impossible (final). Instead, verify the
        // fast-path branch exists structurally. For a runtime guard, we pivot: verify that a raw reader IS
        // transposed (the primary-branch test above already proves the fallback
        // transposes). A mis-routed fast path would fail that test because the
        // delegated `cur.readBytesInterleaved` would not exist on a raw reader.
        //
        // To give the fast-path guard teeth at runtime, we assert that a
        // BufferedDsdByteReader-typed receiver dispatches to readBytesInterleaved
        // rather than readBytes. We do this by examining source structure:
        val source = loadSwappableDsdByteSourceSource()
        val methodStart = source.indexOf("fun readBytesInterleaved(")
        assertTrue("readBytesInterleaved method must exist", methodStart >= 0)
        val methodBody = source.substring(methodStart, minOf(methodStart + 2000, source.length))
        assertTrue(
            "Fast path must delegate to cur.readBytesInterleaved when cur is BufferedDsdByteReader",
            methodBody.contains("cur is BufferedDsdByteReader") &&
                methodBody.contains("cur.readBytesInterleaved(output, bytesPerChannel)"),
        )
        assertTrue(
            "Fast path must NOT call readAndTranspose when cur is BufferedDsdByteReader " +
                "(transpose is the `else` branch only)",
            // The body contains readAndTranspose ONLY in the else branch; the
            // `if (cur is BufferedDsdByteReader)` block uses cur.readBytesInterleaved.
            // Structural check: the first occurrence of `cur.readBytesInterleaved`
            // appears before the first occurrence of `readAndTranspose(cur,` in the body.
            methodBody.indexOf("cur.readBytesInterleaved(output") <
                methodBody.indexOf("readAndTranspose(cur,"),
        )
        // Scrutator S4 named gap (acknowledged, not closed by this test):
        // This assertion guards DISPATCH SHAPE only — that the fast-path branch
        // exists and precedes the transpose call-site in source order. It does
        // NOT verify that `BufferedDsdByteReader.readBytesInterleaved` itself
        // honors the interleaved contract. A future refactor that leaves this
        // dispatch textually intact but changes `BufferedDsdByteReader.readBytesInterleaved`
        // to internally re-route through de-interleaved `readBytes` would pass this
        // test and silently regress. Runtime coverage deferred until
        // `BufferedDsdByteReader` gains a test-friendly factory constructor
        // (follow-up cleanup campaign).
    }

    @Test
    fun `Gate 2 retry branch — post-commit non-buffered source is transposed`() {
        // Initial source has 4 bytes/channel then exhausts.
        val payloadA = byteArrayOf(
            0x01, 0x02, 0x03, 0x04,
            0x05, 0x06, 0x07, 0x08,
        )
        val readerA = FakeRawDeinterleavedReader(
            channels = 2,
            bytesPerChannelAvailable = 4,
            payload = payloadA,
        )
        // Pending source: distinct known pattern.
        val payloadB = byteArrayOf(
            0x10, 0x20, 0x30, 0x40,
            0x50, 0x60, 0x70, 0x80.toByte(),
        )
        val readerB = FakeRawDeinterleavedReader(
            channels = 2,
            bytesPerChannelAvailable = 4,
            payload = payloadB,
        )

        val swappable = SwappableDsdByteSource(readerA)
        // Trivial generation function matching expectedGeneration so preventive guard
        // does not fire and pending can commit.
        swappable.prepareSwap(
            newSource = readerB,
            newDurationFrames = 1000L,
            expectedGeneration = 42L,
            generationFn = { 42L },
        )

        val output = ByteArray(8)

        // First call: reads initial source, transposed interleaved from A.
        val first = swappable.readBytesInterleaved(output, 4)
        assertEquals(4, first)
        val expectedA = byteArrayOf(
            0x01, 0x05,
            0x02, 0x06,
            0x03, 0x07,
            0x04, 0x08,
        )
        assertArrayEquals("Primary branch must transpose initial source", expectedA, output)

        // Second call: A is exhausted (consumed flag set); auto-commit to B,
        // retry branch transposes B's de-interleaved payload.
        val second = swappable.readBytesInterleaved(output, 4)
        assertEquals(4, second)
        val expectedB = byteArrayOf(
            0x10, 0x50,
            0x20, 0x60,
            0x30, 0x70,
            0x40, 0x80.toByte(),
        )
        assertArrayEquals(
            "Retry branch must transpose post-commit non-buffered source",
            expectedB,
            output,
        )
    }

    private fun loadSwappableDsdByteSourceSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/audio/dsd/SwappableDsdByteSource.kt"
        val paths = listOf(
            rel,
            "app/$rel",
            "../app/$rel",
        )
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("SwappableDsdByteSource.kt not found on any known path.")
    }

    @Test
    fun `implements DsdByteReader interface`() {
        val source = createFiniteSource(4096)
        val swappable = SwappableDsdByteSource(source)

        // Verify DsdByteReader contract
        val reader: DsdByteReader = swappable
        assertEquals(2, reader.channelCount)
        assertEquals(2822400L, reader.dsdRateHz)
        assertEquals(DsdRate.DSD64, reader.dsdRate)
        assertFalse(reader.isExhausted)
        assertFalse(reader.isSeekable)  // underlying source has no factory
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Six Closures HC-3 — cancel wrapper-chain reach
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Minimal cancel-observing fake. Implements [DsdByteReader] directly (no
     * subclassing of the heavy [DsdByteSource] surface needed); cancel calls
     * are recorded for assertion. All other methods are stubs sufficient for
     * the wrapper's cancel() path.
     */
    private class CancelObservingReader : DsdByteReader {
        var cancelCount = 0
        override val channelCount: Int = 2
        override val dsdRateHz: Long = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted: Boolean = false
        override val isSeekable: Boolean = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() {}
        override fun cancel() { cancelCount++ }
    }

    /**
     * G2-T3b — cancel forwards to BOTH the current source AND a pending swap
     * source. Pins the wrapper-chain reach: production pacing-loop callers
     * hold this wrapper, not the raw `DsdByteSource`. Without this forwarder
     * an in-flight cancel from the engine thread cannot reach the inner
     * native decoder.
     */
    @Test
    fun `G2-T3b cancel forwards to current and pending`() {
        val current = CancelObservingReader()
        val pending = CancelObservingReader()
        val swappable = SwappableDsdByteSource(current)
        swappable.prepareSwap(pending, 1000L, 0L, { 0L })

        swappable.cancel()

        assertEquals("current source must observe cancel", 1, current.cancelCount)
        assertEquals("pending source must observe cancel", 1, pending.cancelCount)
    }
}
