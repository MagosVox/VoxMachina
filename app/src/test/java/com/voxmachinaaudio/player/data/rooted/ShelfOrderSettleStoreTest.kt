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

package com.voxmachinaaudio.player.data.rooted

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.ShelfOrderSettle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * The window reducer `ShelfOrderSettle` driven by the REAL [RootedScrollStore] over a real DataStore file (no Android
 * Context, as `RootedScrollStoreTest`): the settle, the write, the typed answer and the store's own emission are the
 * production ones, so what the window waits for is what the store really reads back. The reducer's every exit over
 * plain ids is `ShelfOrderSettleTest`'s.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries its
 * own block.
 */
class ShelfOrderSettleStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val key = stringPreferencesKey("rooted_scrolls")

    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: RootedScrollStore

    @Before
    fun setUp() {
        dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { tmp.newFile("shelf_${UUID.randomUUID()}.preferences_pb").absolutePath.toPath() },
        )
        store = RootedScrollStore(dataStore)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun rule(id: String, name: String): String =
        JSONObject().put("id", id).put("name", name).put("folder", "/m/$name").put("includeSubfolders", true).toString()

    private fun seed(vararg elements: String) = runBlocking { dataStore.edit { it[key] = elements.joinToString(",", "[", "]") }; Unit }

    private fun raw(): String? = runBlocking { dataStore.data.first()[key] }

    /** The ids the store emits now: what the Playlists tab's folder group is handed. */
    private fun flowIds(): List<String> = runBlocking { store.scrolls.first() }!!.map { it.id }

    /**
     * TA1: Seeds the real store with `[A1, A2, B, C]`, where A2 is a LATER copy of A's id with another name; settles a
     *   drag to `[b, c, a]` through `ShelfOrderSettle.settle`, writes it with the real `reorder`, answers the window with
     *   the real result against a flow value from BEFORE the write, then ticks with the store's real emission.
     * TA2: When the saved file keeps an old stray copy of a playlist where it stood, so that the order the tab reads back
     *   is not the one the listener left, the tab still stops waiting once it shows what was saved, and does not release
     *   the cards early on the stale list.
     * TA3: Preserves the Scrutator's G2 P1 and fork G2-F1 (the window's target is `Applied.order`, "what the store
     *   saved", never the settled order), Arrayed Shelf lock §5.1.6 and I-AS-3, against the production store (G3 carry 4).
     *   Catches the mutation that projects over the settled order (the window would never close: `[b, a, c]` never shows
     *   `[b, c, a]`), that closes at the answer, or that is handed anything but the store's own read-back.
     */
    @Test
    fun the_window_over_a_real_store_closes_on_what_the_store_reads_back_even_past_a_stray_copy() {
        seed(rule("a", "A1"), rule("a", "A2-later"), rule("b", "B"), rule("c", "C"))
        val before = flowIds()
        assertEquals(listOf("a", "b", "c"), before)

        val settledIds = listOf("b", "c", "a")
        val step = ShelfOrderSettle.settle(null, settledIds, readable = true)
        val result = runBlocking { store.reorder(step.write!!) }
        assertEquals(ShelfOrderResult.Applied(listOf("b", "a", "c")), result)

        val stale = ShelfOrderSettle.answered(step.window, result, latest = before, readable = true)
        assertEquals("the flow has not shown the write: the window holds", step.window!!.copy(target = listOf("b", "a", "c")), stale.window)
        assertFalse(stale.told)

        val fresh = flowIds()
        assertEquals(listOf("b", "a", "c"), fresh)
        assertNull(ShelfOrderSettle.ticked(stale.window, fresh, readable = true))
        assertFalse("the settled order is never what the store reads back here", ShelfOrderSettle.caughtUp(fresh, settledIds))
    }

    /**
     * TA1: Seeds three folder playlists, settles `[c, a, b]`, writes it with the real `reorder`, reads the store's real
     *   emission BEFORE answering (the flow ticked ahead of the answer), then answers the window with that latest value.
     * TA2: When the Engine has already shown the saved order by the time the save reports it has finished, the cards are
     *   released at once and do not wait for a further change that will not come.
     * TA3: Preserves the Scrutator's G2 carry (2): `Applied.order` is evaluated against the latest flow value at the
     *   answer, with the production store's own emission. Catches the mutation that waits for a later tick.
     */
    @Test
    fun a_real_emission_that_arrived_before_the_answer_closes_the_window_at_the_answer() {
        seed(rule("a", "A"), rule("b", "B"), rule("c", "C"))
        val step = ShelfOrderSettle.settle(null, listOf("c", "a", "b"), readable = true)
        val result = runBlocking { store.reorder(step.write!!) }
        val latest = flowIds()
        assertEquals(listOf("c", "a", "b"), latest)

        val answer = ShelfOrderSettle.answered(step.window, result, latest = latest, readable = true)
        assertNull(answer.window)
        assertFalse(answer.told)
    }

    /**
     * TA1: Settles the order the real store already holds (answers `Unchanged`), and settles against a store that holds
     *   text that is not an array (answers `Failed`, writes nothing); answers the window with each real result.
     * TA2: Putting the cards back where they were closes the waiting state at once and says nothing; a list that cannot
     *   be saved to leaves the cards as they were, says so, and writes nothing over the file.
     * TA3: Preserves lock §5.1.6 (`Unchanged` closes it at once; `Failed` closes it and is said) and §5.2 (a malformed array
     *   is never overwritten), against the production store. Catches the mutation that leaves the window open on either.
     */
    @Test
    fun the_real_stores_unchanged_and_failed_answers_close_the_window_and_only_failure_is_told() {
        seed(rule("a", "A"), rule("b", "B"))
        val same = ShelfOrderSettle.settle(null, listOf("a", "b"), readable = true)
        val unchanged = runBlocking { store.reorder(same.write!!) }
        assertEquals(ShelfOrderResult.Unchanged, unchanged)
        val closed = ShelfOrderSettle.answered(same.window, unchanged, latest = flowIds(), readable = true)
        assertNull(closed.window)
        assertFalse(closed.told)

        runBlocking { dataStore.edit { it[key] = "this is not an array" } }
        val step = ShelfOrderSettle.settle(null, listOf("b", "a"), readable = true)
        val failed = runBlocking { store.reorder(step.write!!) }
        assertEquals(ShelfOrderResult.Failed, failed)
        assertEquals("nothing was written over it", "this is not an array", raw())
        val told = ShelfOrderSettle.answered(step.window, failed, latest = emptyList(), readable = true)
        assertNull(told.window)
        assertTrue(told.told)
    }
}
