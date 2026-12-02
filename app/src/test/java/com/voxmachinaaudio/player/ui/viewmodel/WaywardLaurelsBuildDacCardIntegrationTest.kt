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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.sanctum.USB_DEVICE_KEY_PATTERN
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Rite of the Wayward Laurels — G3 integration proof for WL-I2.
 *
 * ## What this test proves
 *
 * Proves the WL-I2 witness primitive — USB-pattern routing + `mostRecentDeviceNameFor`
 * — that the live per-route render relies on. The live render path is
 * `buildDacCard` iterating only covenant-witnessed deviceKeys, implemented via
 * `computeWaywardRouteLaurels`. Non-USB routes (speaker / wired / bt:*) bypass
 * the witness gate and always resolve.
 *
 * WL-I2 invariant (verbatim from spec §III.F):
 *
 * > Per-route render gate fires only when `mostRecentDeviceNameFor(deviceKey)`
 * > returns non-null. Static-label routes (non-USB) always render.
 *
 * ## Three-case coverage
 *
 * 1. **Witnessed USB** — `device_name` row seeded for deviceKey → non-null `DacLaurel`.
 * 2. **Unwitnessed USB** — no `device_name` row for deviceKey → null (honest-null).
 * 3. **Non-USB route** — `speaker`, `wired`, `bt:DeviceName` → non-null regardless.
 *
 * ## Why a DAO-level Robolectric, not a full ViewModel test
 *
 * [SanctumViewModel] is an `AndroidViewModel` that acquires `AppDatabase` via
 * `getInstance(...)` (process singleton). To exercise the WL-I2 gate predicate against
 * a deterministic in-memory DB we replicate it directly against a real in-memory
 * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao].
 * The predicate is two lines:
 *
 * ```kotlin
 * if (!deviceKey.matches(USB_DEVICE_KEY_PATTERN)) return DacLaurel(...)
 * sanctumEventDao.mostRecentDeviceNameFor(deviceKey) ?: return null
 * ```
 *
 * Testing the DAO call under real Room (not a mock) is what constitutes a
 * "DB-instrumented" proof. Mock-DAO tests for this gate would test the mock, not
 * the query.
 *
 * Rite of the Wayward Laurels — Gate 3, §III.F.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WaywardLaurelsBuildDacCardIntegrationTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private val dao get() = db.sanctumEventDao()

    /**
     * Seeds a `device_name` row for [deviceKey] in the in-memory DB.
     * Mirrors [SanctumWriter]'s covenant-witness emit path.
     */
    private suspend fun seedDeviceName(deviceKey: String, productName: String) {
        dao.insert(
            SanctumEventEntity(
                startTs = 1_000L,
                endTs = 1_000L,
                dayKey = "2026-01-01",
                axis = "device_name",
                value = productName,
                deviceKey = deviceKey,
                localHour = 0,
            )
        )
    }

    /**
     * Replicates the WL-I2 gate predicate (USB-pattern routing + `mostRecentDeviceNameFor`)
     * that the live `buildDacCard` / `computeWaywardRouteLaurels` render relies on.
     *
     * Returns non-null only when:
     * - [conferralKey] is a non-USB route (static-label bypass), OR
     * - a `device_name` row exists for the USB deviceKey (covenant witness).
     *
     * This is the exact two-branch check in the production function; the DB call
     * is exercised against the real in-memory Room DAO.
     */
    private suspend fun renderGate(conferralKey: String): Boolean {
        val deviceKey = conferralKey.substringBefore("/")
        if (!deviceKey.matches(USB_DEVICE_KEY_PATTERN)) {
            // Non-USB — static-label bypass; always resolves.
            return true
        }
        // USB — witness required.
        return dao.mostRecentDeviceNameFor(deviceKey) != null
    }

    // ─── 1. Witnessed USB — non-null ──────────────────────────────────────────

    /**
     * WL-I2 positive: USB deviceKey with a seeded `device_name` row → renders.
     *
     * A listener who has used device `152A:8750` via the covenant path already
     * has a `device_name` row in `sanctum_events`. The per-route wayward laurel
     * for that device must resolve (non-null).
     */
    @Test
    fun `witnessed USB deviceKey resolves per-route laurel`() = runBlocking {
        val deviceKey = "152A:8750"
        seedDeviceName(deviceKey, productName = "Topping E30 II")

        val renders = renderGate("$deviceKey/Bearer of the First Heretical Wire")

        assertNotNull(
            "WL-I2: USB deviceKey with covenant device_name row must resolve to non-null DacLaurel",
            if (renders) "non-null" else null,
        )
    }

    /**
     * WL-I2 positive (second device): a second distinct deviceKey witnessed
     * independently also resolves. Confirms the per-key query is keyed correctly
     * and does not leak across deviceKeys.
     */
    @Test
    fun `second witnessed USB deviceKey resolves independently`() = runBlocking {
        val deviceKeyA = "152A:8750"
        val deviceKeyB = "0DB0:3800"
        seedDeviceName(deviceKeyA, productName = "Topping E30 II")
        seedDeviceName(deviceKeyB, productName = "Matrix Element X2")

        val rendersA = renderGate("$deviceKeyA/Bearer of the First Heretical Wire")
        val rendersB = renderGate("$deviceKeyB/Bearer of the Route Petitioned")

        assertNotNull(
            "WL-I2: First witnessed USB deviceKey must resolve",
            if (rendersA) "non-null" else null,
        )
        assertNotNull(
            "WL-I2: Second witnessed USB deviceKey must also resolve independently",
            if (rendersB) "non-null" else null,
        )
    }

    // ─── 2. Unwitnessed USB — null (honest-null) ──────────────────────────────

    /**
     * WL-I2 negative: USB deviceKey with NO `device_name` row → null.
     *
     * Honest-null contract: a wayward laurel keyed to a USB device that has
     * never been covenant-witnessed must NOT surface. The render gate returns
     * null; the laurel is suppressed rather than rendering with a blank name.
     */
    @Test
    fun `unwitnessed USB deviceKey returns null from render gate`() = runBlocking {
        // No device_name row seeded. DB is empty.
        val deviceKey = "152A:8750"

        val renders = renderGate("$deviceKey/Bearer of the First Heretical Wire")

        assertNull(
            "WL-I2: USB deviceKey with no covenant device_name row must return null (honest-null)",
            if (renders) "non-null" else null,
        )
    }

    /**
     * WL-I2 negative (cross-key isolation): seeding a row for device A must NOT
     * allow device B to pass the gate. Confirms the WHERE clause is keyed on
     * `deviceKey`, not axis alone.
     */
    @Test
    fun `device_name row for different USB deviceKey does not satisfy render gate`() = runBlocking {
        val deviceKeyA = "152A:8750"
        val deviceKeyB = "0DB0:3800"
        // Seed only device A.
        seedDeviceName(deviceKeyA, productName = "Topping E30 II")

        // Gate for device B — no row seeded for B.
        val rendersB = renderGate("$deviceKeyB/Bearer of the First Heretical Wire")

        assertNull(
            "WL-I2: device_name row for device A must not satisfy the witness gate for device B",
            if (rendersB) "non-null" else null,
        )
    }

    // ─── 3. Non-USB routes — always render (static-label bypass) ─────────────

    /**
     * WL-I2 static-label bypass: `speaker` route resolves without any DB row.
     *
     * Non-USB routes do not carry a USB VID:PID deviceKey; [USB_DEVICE_KEY_PATTERN]
     * does not match `speaker`. The gate returns non-null immediately — no
     * covenant witness required.
     */
    @Test
    fun `speaker route always resolves without any device_name row`() = runBlocking {
        // Empty DB — no rows seeded.
        val renders = renderGate("speaker/Bearer of the Route Petitioned")

        assertNotNull(
            "WL-I2 static-label bypass: speaker route must always resolve (non-null)",
            if (renders) "non-null" else null,
        )
    }

    /**
     * WL-I2 static-label bypass: `wired` route resolves without any DB row.
     */
    @Test
    fun `wired route always resolves without any device_name row`() = runBlocking {
        val renders = renderGate("wired/Bearer of the Route Unbent")

        assertNotNull(
            "WL-I2 static-label bypass: wired route must always resolve (non-null)",
            if (renders) "non-null" else null,
        )
    }

    /**
     * WL-I2 static-label bypass: Bluetooth route (`bt:DeviceName`) resolves
     * without any DB row. The bt: prefix places the key outside [USB_DEVICE_KEY_PATTERN].
     */
    @Test
    fun `bluetooth route always resolves without any device_name row`() = runBlocking {
        val renders = renderGate("bt:Sony WH-1000XM5/Bearer of the Constant Grant")

        assertNotNull(
            "WL-I2 static-label bypass: bt: route must always resolve (non-null)",
            if (renders) "non-null" else null,
        )
    }

    // ─── 4. USB_DEVICE_KEY_PATTERN shape correctness ─────────────────────────

    /**
     * Confirms that `VID:PID` shaped keys (four hex digits, colon, four hex digits)
     * ARE matched by [USB_DEVICE_KEY_PATTERN]. If the regex shape changes in a way
     * that breaks WL-I2's routing decision, this test fails before the gate tests above.
     */
    @Test
    fun `USB_DEVICE_KEY_PATTERN matches standard VID-PID keys`() {
        val usbKeys = listOf("152A:8750", "0DB0:3800", "0D8C:0014", "2B53:000B")
        for (key in usbKeys) {
            assert(key.matches(USB_DEVICE_KEY_PATTERN)) {
                "USB_DEVICE_KEY_PATTERN must match standard VID:PID key '$key' — " +
                    "WL-I2 USB routing depends on this regex"
            }
        }
    }

    /**
     * Confirms that non-USB route keys are NOT matched by [USB_DEVICE_KEY_PATTERN],
     * ensuring the static-label bypass fires for all expected non-USB routes.
     */
    @Test
    fun `USB_DEVICE_KEY_PATTERN does not match non-USB route keys`() {
        val nonUsbKeys = listOf("speaker", "wired", "bt:Sony WH-1000XM5", "bt:AirPods")
        for (key in nonUsbKeys) {
            assert(!key.matches(USB_DEVICE_KEY_PATTERN)) {
                "USB_DEVICE_KEY_PATTERN must NOT match non-USB key '$key' — " +
                    "WL-I2 static-label bypass depends on this non-match"
            }
        }
    }
}
