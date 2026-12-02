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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.engine.dsp.GraphicEqParser
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for the bundled AutoEQ index.
 *
 * Requires the generated assets to be present in app/src/main/assets/:
 *   autoeq_index.bin
 *   autoeq_profiles.bin
 *
 * Run with:  ./gradlew :app:connectedDebugAndroidTest --tests "*AutoEqIndexLoadTest*"
 *
 * Rite of Unbound Harmonics — Gate 5.
 */
@RunWith(AndroidJUnit4::class)
class AutoEqIndexLoadTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun tearDown() {
        AutoEqIndex.clearCache()
    }

    // ---- Load time budget (50 ms on mid-tier device) ----

    @Test
    fun indexLoadsWithin50ms() {
        val startMs = System.currentTimeMillis()
        val index = AutoEqIndex.loadIndex(context)
        val elapsed = System.currentTimeMillis() - startMs
        assertTrue(
            "Index load took ${elapsed}ms — exceeds 50ms budget",
            elapsed <= 50L,
        )
        assertTrue("Index must be non-empty", index.isNotEmpty())
    }

    // ---- Index correctness ----

    @Test
    fun indexContainsExpectedEntryCount() {
        val index = AutoEqIndex.loadIndex(context)
        // autoeq-2026-04-10 has 8848 graphic.txt files
        assertTrue(
            "Expected at least 8000 entries, got ${index.size}",
            index.size >= 8000,
        )
    }

    @Test
    fun indexIsSortedCaseInsensitivelyByName() {
        val index = AutoEqIndex.loadIndex(context)
        for (i in 1 until index.size) {
            val prev = index[i - 1].name.lowercase()
            val curr = index[i].name.lowercase()
            assertTrue(
                "Index not sorted at position $i: '$prev' > '$curr'",
                prev <= curr,
            )
        }
    }

    @Test
    fun indexContainsKossPortaPro() {
        val results = AutoEqIndex.search(context, "Koss Porta Pro")
        assertTrue(
            "Expected at least one Koss Porta Pro entry, got ${results.size}",
            results.isNotEmpty(),
        )
    }

    // ---- Search ----

    @Test
    fun searchIsCaseInsensitive() {
        val lower = AutoEqIndex.search(context, "koss porta pro")
        val upper = AutoEqIndex.search(context, "KOSS PORTA PRO")
        assertEquals(lower.size, upper.size)
    }

    @Test
    fun searchEmptyQueryReturnsAll() {
        val all  = AutoEqIndex.search(context, "")
        val full = AutoEqIndex.loadIndex(context)
        assertEquals(full.size, all.size)
    }

    @Test
    fun searchNoMatchReturnsEmpty() {
        val results = AutoEqIndex.search(context, "XYZZY_NO_MATCH_12345")
        assertEquals(0, results.size)
    }

    // ---- Profile loading ----

    @Test
    fun profileLoadsParsesCleanly() {
        val entry = AutoEqIndex.search(context, "Koss Porta Pro")
            .firstOrNull { it.source.contains("oratory", ignoreCase = true) }
            ?: AutoEqIndex.search(context, "Koss Porta Pro").first()

        val text = AutoEqIndex.loadProfile(context, entry)
        assertTrue("Profile text should not be blank", text.isNotBlank())
        assertTrue(
            "Profile must start with 'GraphicEQ:'",
            text.trimStart().startsWith("GraphicEQ:", ignoreCase = true),
        )

        val result = GraphicEqParser.parse(text)
        assertNotNull("GraphicEqParser must successfully parse the profile", result)
        assertTrue("Parsed profile must have bands", result!!.bands.isNotEmpty())
    }

    @Test
    fun allProfileOffsetLengthsArePositive() {
        val index = AutoEqIndex.loadIndex(context)
        for (entry in index) {
            assertTrue("${entry.name}/${entry.source}: offset must be >= 0", entry.offset >= 0)
            assertTrue("${entry.name}/${entry.source}: length must be > 0", entry.length > 0)
        }
    }

    // ---- Cache ----

    @Test
    fun secondLoadReturnsCachedInstance() {
        val first  = AutoEqIndex.loadIndex(context)
        val second = AutoEqIndex.loadIndex(context)
        assertSame("Second load must return the same cached list instance", first, second)
    }

    @Test
    fun clearCacheForcesFreshLoad() {
        val first = AutoEqIndex.loadIndex(context)
        AutoEqIndex.clearCache()
        val second = AutoEqIndex.loadIndex(context)
        // Different instance after cache clear, but same content
        assertEquals(first.size, second.size)
        assertEquals(first.first(), second.first())
    }
}
