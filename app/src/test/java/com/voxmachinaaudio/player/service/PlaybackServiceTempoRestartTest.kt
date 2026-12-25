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

package com.voxmachinaaudio.player.service

import android.content.ContextWrapper
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import sun.misc.Unsafe

/**
 * The background pass restart the service asks for when the policy becomes Wide or Heretical, through the real
 * `applyFidelityPolicy` over a service and engine allocated without their constructors and owning no output. With
 * library measurement not consented to, every restart request ends in one "declined" log line, which counts them.
 * The allocated service's output owner is unset, so each apply saves and publishes the policy and then takes the
 * "unhandled combination" branch: no pipeline is touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackServiceTempoRestartTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
        .let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun <T> allocate(type: Class<T>): T = type.cast(unsafe.allocateInstance(type))!!

    private fun field(owner: Class<*>, instance: Any, name: String, value: Any?) =
        owner.getDeclaredField(name).apply { isAccessible = true }.set(instance, value)

    @Before
    fun setUp() = runBlocking {
        LoudnessAcquisitionPreferenceStore.clearAllForTest(context)
        TransitionPreferenceStore.clearAllForTest(context)
        TransitionPreferenceStore(context, scope).setTransitionSeconds(5)
    }

    @After
    fun tearDown() {
        runBlocking {
            TransitionPreferenceStore.clearAllForTest(context)
            PlaybackStateStore(context).saveFidelityPolicy(FidelityPolicy.WIDE)
        }
        scope.cancel()
    }

    /** Applies [policy] over [from] and returns how many restarts were asked for. */
    private fun requests(from: FidelityPolicy, policy: FidelityPolicy, persist: Boolean): Int {
        runBlocking { PlaybackStateStore(context).saveFidelityPolicy(policy) }
        val serviceJob = Job()
        val service = allocate(PlaybackService::class.java)
        val engine = allocate(PlaybackEngine::class.java)
        field(PlaybackEngine::class.java, engine, "usbConnectionManager", allocate(UsbConnectionManager::class.java))
        val selected = MutableStateFlow(from)
        val lock = Mutex()
        field(ContextWrapper::class.java, service, "mBase", context)
        field(PlaybackService::class.java, service, "engine", engine)
        field(PlaybackService::class.java, service, "_selectedPolicy", selected)
        field(PlaybackService::class.java, service, "flipMutex", lock)
        field(PlaybackService::class.java, service, "stateStore", PlaybackStateStore(context))
        field(PlaybackService::class.java, service, "serviceScope", CoroutineScope(Dispatchers.Unconfined + serviceJob))
        field(
            PlaybackService::class.java, service, "creedWitnessTrigger",
            allocate(CreedWitnessTrigger::class.java),
        )
        fun asked() = ShadowLog.getLogs().count { it.msg == "Backfill re-kick declined: disabled" }
        val before = asked()
        runBlocking {
            service.applyFidelityPolicy(policy, persist)
            withTimeout(10_000) { serviceJob.children.toList().forEach { it.join() } }
        }
        assertEquals("the policy was applied", policy, selected.value)
        return asked() - before
    }

    /**
     * TA1: a persisted change from each policy without a crossfade to Wide and to Heretical, between those two, a policy
     *   applied over itself, a change that is not persisted, and a persisted change away, each with a length set.
     * TA2: choosing a mode with a crossfade starts the tempo measurement once; moving between the two, or reapplying a
     *   stored policy, does not.
     * TA3: local contract: only a persisted change from no crossfade into one asks for the restart.
     * Breaks caught: Heretical left out, a restart on every move between the two.
     */
    @Test
    fun `only a persisted change into a crossfading policy asks for a restart`() {
        val crossfading = setOf(FidelityPolicy.WIDE, FidelityPolicy.HERETICAL)
        for (to in crossfading) {
            for (from in FidelityPolicy.entries - crossfading) {
                assertEquals("$from to $to", 1, requests(from, to, persist = true))
            }
            assertEquals("$to over $to", 0, requests(to, to, persist = true))
            assertEquals("not persisted", 0, requests(FidelityPolicy.BIT_PERFECT, to, persist = false))
            assertEquals("away from $to", 0, requests(to, FidelityPolicy.BIT_PERFECT, persist = true))
        }
        assertEquals("Wide to Heretical", 0, requests(FidelityPolicy.WIDE, FidelityPolicy.HERETICAL, persist = true))
        assertEquals("Heretical to Wide", 0, requests(FidelityPolicy.HERETICAL, FidelityPolicy.WIDE, persist = true))
    }
}
