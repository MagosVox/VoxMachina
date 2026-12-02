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

package com.voxmachinaaudio.player.data.loudness.scan

import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.robolectric.shadows.ShadowLog
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Rite of the Abiding Measure G3 (L15): the production holder [AndroidMeasurementCpuHold] against Robolectric's PowerManager
 * shadow. This proves what the app asks of the platform (a lock exists after the first acquire, is held, is not
 * reference-counted so one release frees it after two acquires, and a release with nothing ever acquired touches no PowerManager
 * lock). It does NOT prove that Android honours the lock or keeps the processor awake; that is the device look.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidMeasurementCpuHoldTest {

    // TA1: acquires the production holder twice (a take and a renewal), then releases once; asserts the shadow's latest wake lock is
    //      held after the acquires, is not reference-counted, and is not held after the single release; a second release does not
    //      throw.
    // TA2: a scan that renews its hold at every track is let go by its one release at the end, so the phone can sleep again.
    // TA3: L15 ("partial, not reference-counted ... released behind isHeld"); I-AM-20.
    @Test
    fun `two acquires then one release leave the lock free and a stray release is harmless`() {
        val hold = AndroidMeasurementCpuHold(RuntimeEnvironment.getApplication())
        hold.acquire(600_000L)
        hold.acquire(600_000L)
        val lock: PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()
        assertTrue("held after acquire", lock.isHeld)
        assertFalse("not reference-counted", shadowOf(lock).isReferenceCounted)
        hold.release()
        assertFalse("one release frees it", lock.isHeld)
        hold.release()
        assertEquals(false, lock.isHeld)
    }

    // TA1: calls release() on a fresh holder that never acquired, through a context that counts PowerManager lookups; asserts it does
    //      not throw, no wake lock exists in the shadow, and the PowerManager was never even asked for.
    // TA2: a Normal pass, or a High-Speed pass that never rose above the floor, ends without ever touching the phone's power state.
    // TA3: L15 ("Nothing is held ... after a halt"); the holder's no-op release (nothing created on the way out).
    @Test
    fun `release before any acquire creates and touches no lock`() {
        val lookups = AtomicInteger(0)
        val ctx = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) lookups.incrementAndGet()
                return super.getSystemService(name)
            }
        }
        val hold = AndroidMeasurementCpuHold(ctx)
        hold.release()
        hold.release()

        assertEquals("the PowerManager was never asked for", 0, lookups.get())
        assertNull("no wake lock was created", ShadowPowerManager.getLatestWakeLock())
    }

    // TA1: eight threads, released together by a latch, each acquire once on ONE holder; asserts the PowerManager was asked for a
    //      lock exactly once and one release frees the lock. A guard against a racy lazy creation, not a proof of its absence: a
    //      racy build could pass by luck; the holder's @Synchronized is pinned in source separately.
    // TA2: a guard; the @Synchronized pin carries the proof (workers renewing at the same moment never leave a second lock behind).
    // TA3: L15 ("one lock object per pass"); I-AM-23 (one holder, one lock).
    @Test
    fun `workers acquiring at once on one holder create exactly one lock`() {
        val lookups = AtomicInteger(0)
        val ctx = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) lookups.incrementAndGet()
                return super.getSystemService(name)
            }
        }
        val hold = AndroidMeasurementCpuHold(ctx)
        val start = CountDownLatch(1)
        val threads = List(8) { thread { start.await(); hold.acquire(600_000L) } }
        start.countDown()
        threads.forEach { it.join(10_000) }

        assertEquals("one PowerManager lookup, one lock", 1, lookups.get())
        val lock: PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        hold.release()
        assertFalse("one release frees it", lock.isHeld)
        assertTrue(threads.none { it.isAlive })
    }
    private fun hookLogs(): List<String> = ShadowLog.getLogsForTag("MeasurementCpuHold").map { it.msg }

    // TA1: on a fresh holder: acquire (not held to held), acquire again (a renewal), release (frees a held lock), release again
    //      (nothing held), acquire once more; asserts, from the log, "taken" appears once after the first two acquires, "released" once
    //      after the first release and still once after the second, and "taken" twice at the end.
    // TA2: the device look reads these two lines to see when the processor was really held and let go; a renewal must not read as a
    //      new take, and a release with nothing held must not read as a release.
    // TA3: L15 (logs on real state change only); the device-look evidence of gate three.
    @Test
    fun `taken and released are logged once on real state changes only`() {
        ShadowLog.clear()
        val hold = AndroidMeasurementCpuHold(RuntimeEnvironment.getApplication())
        fun taken() = hookLogs().count { it.endsWith("taken") }
        fun released() = hookLogs().count { it.endsWith("released") }

        hold.acquire(600_000L)
        hold.acquire(600_000L)
        assertEquals("taken once, not again on a renewal", 1, taken())
        assertEquals(0, released())
        hold.release()
        assertEquals("released once", 1, released())
        hold.release()
        assertEquals("not again with nothing held", 1, released())
        hold.acquire(600_000L)
        assertEquals("a take after a release is a new take", 2, taken())
    }
}
