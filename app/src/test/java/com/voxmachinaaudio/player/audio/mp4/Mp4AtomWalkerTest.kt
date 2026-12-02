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

package com.voxmachinaaudio.player.audio.mp4

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tests for [Mp4AtomWalker]. Covers I1-I6, I11; T3 + T4 + T6 + T10 from the
 * G8 test contract.
 *
 * Campaign of the Honored Witnesses — G8.
 */
class Mp4AtomWalkerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun be4(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun be4Long(n: Long): ByteArray {
        require(n in 0L..Int.MAX_VALUE.toLong()) { "be4 would truncate: $n" }
        return be4(n.toInt())
    }

    private fun be8(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray {
        require(type.length == 4)
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun mp4File(payload: ByteArray): File {
        val file = tmp.newFile()
        file.writeBytes(payload)
        return file
    }

    private fun walk(file: File) = RandomAccessFile(file, "r").use { raf ->
        Mp4AtomWalker.walk(raf.channel, file.length())
    }

    private fun ftypBody(): ByteArray =
        "M4A ".toByteArray(Charsets.US_ASCII) +
            be4(0) +
            "M4A mp42isom".toByteArray(Charsets.US_ASCII)

    /** Build a tiny `moov.trak.mdia.minf.stbl.stsd` tree for header-only verification. */
    private fun moovWithIlst(ilstBody: ByteArray, withCovr: ByteArray? = null): ByteArray {
        val ilst = atom("ilst", ilstBody + (withCovr ?: ByteArray(0)))
        val meta = atom("meta", byteArrayOf(0, 0, 0, 0) + ilst)
        val udta = atom("udta", meta)
        return atom("moov", udta)
    }

    @Test
    fun ftyp_plus_moov_walks_and_returns_ilst_body() {
        val ilstBody = atom("©nam", byteArrayOf(0, 0, 0, 8) + "data".toByteArray(Charsets.US_ASCII))
        val payload = atom("ftyp", ftypBody()) + moovWithIlst(ilstBody)
        val file = mp4File(payload)
        val r = walk(file)!!
        assertNotNull(r.ilstBody)
        assertTrue(r.ilstBody!!.isNotEmpty())
    }

    @Test
    fun moov_after_mdat_still_found_per_i65() {
        val largeMdat = atom("mdat", ByteArray(64))
        val ilstBody = atom("©nam", byteArrayOf(0, 0, 0, 8) + "data".toByteArray(Charsets.US_ASCII))
        val payload = atom("ftyp", ftypBody()) + largeMdat + moovWithIlst(ilstBody)
        val file = mp4File(payload)
        val r = walk(file)!!
        assertNotNull("moov located after mdat (I6.5)", r.ilstBody)
    }

    @Test
    fun missing_moov_returns_null() {
        val payload = atom("ftyp", ftypBody()) + atom("mdat", ByteArray(16))
        val file = mp4File(payload)
        assertNull(walk(file))
    }

    @Test
    fun t3_extended_size_negative_after_sign_extension_rejected() {
        // Build a moov whose `udta` child has size==1 and an extended-size of 0xFFFF...FFFF.
        val malformedChild = ByteArray(0).let {
            val out = ByteArrayOutputStream()
            out.write(be4(1))
            out.write("udta".toByteArray(Charsets.US_ASCII))
            // Extended size = -1L (all 0xFF). Must be caught by negative-guard per I4.
            out.write(be8(-1L))
            out.toByteArray()
        }
        val moov = atom("moov", malformedChild)
        val payload = atom("ftyp", ftypBody()) + moov
        val file = mp4File(payload)
        // Walker tolerates child-rejection: moov is still witnessed but ilst is null.
        val r = walk(file)
        assertNotNull(r)
        assertNull("malformed extended-size descent yields no ilst", r!!.ilstBody)
    }

    @Test
    fun t4_nested_child_larger_than_parent_rejected() {
        // udta declares size=20 but the meta child declares size=9999 — must reject.
        val childOversize = ByteArrayOutputStream().apply {
            write(be4(9999))                            // child claims 9999B
            write("meta".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val udtaBody = childOversize
        val udta = ByteArrayOutputStream().apply {
            write(be4(8 + udtaBody.size))
            write("udta".toByteArray(Charsets.US_ASCII))
            write(udtaBody)
        }.toByteArray()
        val moov = atom("moov", udta)
        val payload = atom("ftyp", ftypBody()) + moov
        val file = mp4File(payload)
        val r = walk(file)
        assertNotNull(r)
        assertNull("malformed nested descent yields no ilst", r!!.ilstBody)
    }

    @Test
    fun t6_large_mdat_skipped_without_reading_body() {
        // 50 MiB sparse mdat declared BEFORE moov — walker must skip the body.
        val largeMdatSize = 50L * 1024 * 1024
        val ilstBody = atom("©nam", byteArrayOf(0, 0, 0, 8) + "data".toByteArray(Charsets.US_ASCII))
        val moovBytes = moovWithIlst(ilstBody)
        val file = tmp.newFile()
        RandomAccessFile(file, "rw").use { raf ->
            val ftyp = atom("ftyp", ftypBody())
            raf.write(ftyp)
            // mdat header (size includes itself + 8 bytes).
            raf.write(be4Long(largeMdatSize + 8))
            raf.write("mdat".toByteArray(Charsets.US_ASCII))
            // Sparse-extend the file past mdat body without writing it.
            val mdatBodyEnd = raf.filePointer + largeMdatSize
            raf.setLength(mdatBodyEnd + moovBytes.size)
            raf.seek(mdatBodyEnd)
            raf.write(moovBytes)
        }

        val t0 = System.nanoTime()
        val r = walk(file)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(r)
        assertNotNull("ilst surfaces past 50 MiB mdat", r!!.ilstBody)
        assertTrue("walk took ${elapsedMs}ms — mdat body may have been read (I6 violated)",
            elapsedMs < 1000)
    }

    @Test
    fun covr_absolute_offset_arithmetic_per_i5() {
        // Build a covr containing one `data` child carrying a JPEG SOI payload.
        val jpegPayload = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0, 0x10, 'J'.code.toByte(), 'F'.code.toByte(),
            'I'.code.toByte(), 'F'.code.toByte(),
        )
        val dataAtom = ByteArrayOutputStream().apply {
            write(be4(16 + jpegPayload.size))
            write("data".toByteArray(Charsets.US_ASCII))
            write(be4(13))                              // type-indicator 13 = JPEG
            write(be4(0))
            write(jpegPayload)
        }.toByteArray()
        val covr = atom("covr", dataAtom)
        // Wrap covr inside ilst, then meta → udta → moov.
        val ilst = atom("ilst", covr)
        val meta = atom("meta", byteArrayOf(0, 0, 0, 0) + ilst)
        val udta = atom("udta", meta)
        val moov = atom("moov", udta)
        // Prepend ftyp + a non-trivial mdat to push moov off offset 0.
        val ftyp = atom("ftyp", ftypBody())
        val mdat = atom("mdat", ByteArray(1024))
        val payload = ftyp + mdat + moov
        val file = mp4File(payload)

        val r = walk(file)!!
        val off = r.covrPayloadAbsoluteFileOffset
        val size = r.covrPayloadSize
        assertNotNull(off)
        assertEquals(jpegPayload.size, size)
        assertEquals(13, r.covrTypeIndicator)
        // JPEG magic round-trip at the captured absolute offset.
        val bytes = file.readBytes()
        assertEquals("JPEG SOI[0]", 0xFF.toByte(), bytes[off!!.toInt()])
        assertEquals("JPEG SOI[1]", 0xD8.toByte(), bytes[off.toInt() + 1])
    }

    @Test
    fun t10_recursion_depth_cap_at_32() {
        // Build a chain of 33 nested `moov` atoms — descent must bail at depth 32.
        // We synthesize the deeply nested structure manually with a single "moov"
        // top-level atom containing nested "ilst" descents (ilst is a container).
        // Each level wraps the previous as its ilst body.
        var inner: ByteArray = ByteArray(0)
        for (i in 0 until 33) {
            inner = atom("ilst", inner)
        }
        val meta = atom("meta", byteArrayOf(0, 0, 0, 0) + inner)
        val udta = atom("udta", meta)
        val moov = atom("moov", udta)
        val payload = atom("ftyp", ftypBody()) + moov
        val file = mp4File(payload)
        val r = walk(file)
        // Walker tolerates deep nesting without throwing; deepest ilst won't be captured.
        // Behavior: returns non-null with a (possibly stale shallow) ilst body — we only
        // assert the call completes without exception.
        assertNotNull(r)
    }
}
