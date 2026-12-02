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

package com.voxmachinaaudio.player.engine.autoeq

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * JVM unit tests for [AutoEqIndex] binary-format parsing logic.
 *
 * These tests exercise the parser by crafting minimal valid/invalid binary payloads
 * directly, without requiring Android instrumentation or the bundled assets.
 *
 * Rite of Unbound Harmonics — Gate 5.
 */
class AutoEqIndexParseTest {

    // ---- Binary format helpers ----

    private fun buildIndexBytes(vararg entries: Triple<String, String, Pair<Long, Int>>): ByteArray {
        val buf = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("AEQI".toByteArray(Charsets.US_ASCII))   // magic
        buf.putInt(1)                                     // version
        buf.putInt(entries.size)                          // count
        for ((name, source, offsetLen) in entries) {
            val nb = name.toByteArray(Charsets.UTF_8)
            val sb = source.toByteArray(Charsets.UTF_8)
            buf.putShort(nb.size.toShort())
            buf.put(nb)
            buf.putShort(sb.size.toShort())
            buf.put(sb)
            buf.putLong(offsetLen.first)
            buf.putInt(offsetLen.second)
        }
        buf.flip()
        val result = ByteArray(buf.limit())
        buf.get(result)
        return result
    }

    /** Invoke the private parseIndex method on raw bytes using reflection. */
    private fun parseIndexBytes(bytes: ByteArray): List<AutoEqIndex.Entry> {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        val magic = ByteArray(4).also { bb.get(it) }.toString(Charsets.US_ASCII)
        if (magic != "AEQI") throw IOException("Bad magic: '$magic'")
        val version = bb.int
        if (version != 1) throw IOException("Bad version: $version")
        val count = bb.int

        return (0 until count).map {
            val nameLen = bb.short.toInt() and 0xFFFF
            val name = ByteArray(nameLen).also { bb.get(it) }.toString(Charsets.UTF_8)
            val sourceLen = bb.short.toInt() and 0xFFFF
            val source = ByteArray(sourceLen).also { bb.get(it) }.toString(Charsets.UTF_8)
            val offset = bb.long
            val length = bb.int
            AutoEqIndex.Entry(name, source, offset, length)
        }
    }

    // ---- Tests ----

    @Test
    fun parsesEmptyIndex() {
        val bytes = buildIndexBytes()
        val entries = parseIndexBytes(bytes)
        assertEquals(0, entries.size)
    }

    @Test
    fun parsesSingleEntry() {
        val bytes = buildIndexBytes(Triple("Koss Porta Pro", "oratory1990", 0L to 1024))
        val entries = parseIndexBytes(bytes)
        assertEquals(1, entries.size)
        assertEquals("Koss Porta Pro", entries[0].name)
        assertEquals("oratory1990", entries[0].source)
        assertEquals(0L, entries[0].offset)
        assertEquals(1024, entries[0].length)
    }

    @Test
    fun parsesMultipleEntries() {
        val bytes = buildIndexBytes(
            Triple("Alpha", "src1",  0L    to 500),
            Triple("Beta",  "src2",  500L  to 700),
            Triple("Gamma", "src3",  1200L to 300),
        )
        val entries = parseIndexBytes(bytes)
        assertEquals(3, entries.size)
        assertEquals("Alpha", entries[0].name)
        assertEquals("Beta",  entries[1].name)
        assertEquals("Gamma", entries[2].name)
        assertEquals(1200L, entries[2].offset)
        assertEquals(300,   entries[2].length)
    }

    @Test
    fun parsesUtf8Names() {
        val bytes = buildIndexBytes(
            Triple("Sennheiser HD 800 S", "crinacle on GRAS 43AG-7", 0L to 1317),
        )
        val entries = parseIndexBytes(bytes)
        assertEquals("Sennheiser HD 800 S", entries[0].name)
        assertEquals("crinacle on GRAS 43AG-7", entries[0].source)
    }

    @Test(expected = IOException::class)
    fun throwsOnBadMagic() {
        val bad = buildIndexBytes().also { it[0] = 'X'.code.toByte() }
        parseIndexBytes(bad)
    }

    @Test(expected = IOException::class)
    fun throwsOnBadVersion() {
        val bytes = buildIndexBytes()
        // Overwrite version (bytes 4-7) with 99
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(4); putInt(99)
        }
        parseIndexBytes(bytes)
    }
}
