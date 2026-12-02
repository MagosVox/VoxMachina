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

package com.voxmachinaaudio.player.data.heretika.threshold

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Path-level proof artifacts for Rite of the Other Account §Amendment 1
 * (The Rumble Beat) — Logis re-preflight P0 #2 closure.
 *
 * Test 1 — Second-call suppression: verifies the announcer's
 * `SharedFlow<Unit>` emits AT MOST once across multiple
 * `checkAndAnnounce()` invocations against the same preference-backed guard
 * (A1.1-I1). The preference guard governs idempotency; the row write is
 * the witness substrate (verified separately at A2's own atomicity tests).
 *
 * Harness mirrors [com.voxmachinaaudio.player.data.rediscovery.threshold.AuguryUnlockAnnouncerTest]
 * — in-memory DataStore on a unique temp file per test, `StandardTestDispatcher`,
 * `runTest` with `advanceUntilIdle` to settle the async preference write.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HeretikaFrontispieceUnlockAnnouncerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    private fun makePreferenceStore(): SanctumPreferenceStore {
        val file = tmp.newFile("heretika_announcer_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return SanctumPreferenceStore(dataStore)
    }

    @Test
    fun `checkAndAnnounce sets the preference guard on first call`() = runTest(dispatcher) {
        val prefs = makePreferenceStore()
        val announcer = HeretikaFrontispieceUnlockAnnouncer(prefs)

        assertFalse(
            "guard must start false on a fresh store",
            prefs.heretikaSummonsAnnounced.first(),
        )

        announcer.checkAndAnnounce()
        advanceUntilIdle()

        assertTrue(
            "guard must be set true after the first checkAndAnnounce",
            prefs.heretikaSummonsAnnounced.first(),
        )
    }

    @Test
    fun `second checkAndAnnounce does not re-fire SharedFlow`() = runTest(dispatcher) {
        val prefs = makePreferenceStore()
        val announcer = HeretikaFrontispieceUnlockAnnouncer(prefs)

        // Start a collector that captures up to 2 emissions, but with a timeout
        // so the test doesn't hang waiting for a second that should never come.
        val collector = async {
            withTimeoutOrNull(timeMillis = 250L) {
                announcer.announcementSignal.take(2).toList()
            }
        }

        announcer.checkAndAnnounce()
        advanceUntilIdle()
        announcer.checkAndAnnounce()
        advanceUntilIdle()

        val collected = collector.await()
        // Two valid outcomes prove "AT MOST ONE emit":
        //  - collected == null     → timeout fired after the first emit; second never came
        //  - collected.size == 1   → only one emit was observed within the timeout
        // If two emits arrived, take(2).toList() would have returned a list of size 2 cleanly
        // without timing out, which is the fail case.
        if (collected != null) {
            assertEquals(
                "announcer must emit at most one Unit signal across two checkAndAnnounce calls",
                1, collected.size,
            )
        }
        // collected == null is also acceptable — collector timed out waiting for a 2nd emit.
        assertTrue(
            "guard remains set after the second call",
            prefs.heretikaSummonsAnnounced.first(),
        )
    }

    @Test
    fun `checkAndAnnounce no-op when guard is already true`() = runTest(dispatcher) {
        val prefs = makePreferenceStore()
        // Pre-seed the guard — simulates a fresh announcer on a device where the
        // preference was set by a prior process. Process-death-then-relaunch path.
        prefs.setHeretikaSummonsAnnounced(value = true)
        advanceUntilIdle()

        val announcer = HeretikaFrontispieceUnlockAnnouncer(prefs)

        val collector = async {
            withTimeoutOrNull(timeMillis = 250L) {
                announcer.announcementSignal.first()
            }
        }

        announcer.checkAndAnnounce()
        advanceUntilIdle()

        val emitted = collector.await()
        assertNull(
            "no emission when guard is already true at construction",
            emitted,
        )
    }
}
