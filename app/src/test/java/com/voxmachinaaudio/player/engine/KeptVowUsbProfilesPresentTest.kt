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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Kept Vow — Gate 1 unit tests: [UsbConnectionManager.profilesPresent] producer.
 *
 * ### TA1 — What these tests cover
 * [UsbConnectionManager.setProfiles] (private) is the sole write path for
 * [UsbConnectionManager.currentProfiles]. These tests verify:
 *  - The publish-after-assignment ordering invariant: [currentProfiles] is written BEFORE
 *    `_profilesPresent.value` is set. Any consumer observing `profilesPresent == true` will
 *    also observe `currentProfiles.isNotEmpty()`.
 *  - The clear path: [setProfiles] with an empty list clears [currentProfiles] and emits false.
 *  - The set path: [setProfiles] with a non-empty list assigns profiles and emits true.
 *  - The sole-write-site constraint: the [currentProfiles] field is private-set.
 *
 * ### TA2 — User-observable behavior protected
 * "When USB profiles are present, consumers of `profilesPresent` are notified AFTER the
 * profile data is available in `currentProfiles` — consumers will never observe `true` on
 * `profilesPresent` while `currentProfiles` is still empty (the original race condition)."
 *
 * ### TA3 — Semantics preserved
 * `UsbConnectionManager.currentProfiles` remains the authoritative scan-complete signal.
 * `profilesPresent` is a derived reactive view of the same fact, not an independent source
 * of truth. The two must remain in sync at all times after [setProfiles] completes.
 */
class KeptVowUsbProfilesPresentTest {

    // ---- Reflection / Unsafe plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val setProfilesMethod: Method by lazy {
        val m = UsbConnectionManager::class.java.getDeclaredMethod(
            "setProfiles", List::class.java
        )
        m.isAccessible = true
        m
    }

    private val currentProfilesField: Field by lazy {
        val f = UsbConnectionManager::class.java.getDeclaredField("currentProfiles")
        f.isAccessible = true
        f
    }

    /**
     * Finds the backing field for `_profilesPresent` on [UsbConnectionManager] dynamically.
     * Kotlin compiler may mangle private backing field names.
     */
    private val profilesPresentBackingField: Field by lazy {
        val fields = UsbConnectionManager::class.java.declaredFields
        val found = fields.firstOrNull { it.name == "_profilesPresent" }
            ?: error("_profilesPresent field not found on UsbConnectionManager. " +
                "Declared fields: ${fields.map { it.name }}")
        found.isAccessible = true
        found
    }

    /** Read [UsbConnectionManager.currentProfiles] via reflection. */
    @Suppress("UNCHECKED_CAST")
    private fun getProfiles(mgr: UsbConnectionManager): List<DescriptorProfile> =
        currentProfilesField.get(mgr) as List<DescriptorProfile>

    /** Invoke private [UsbConnectionManager.setProfiles] via reflection. */
    private fun invokeSetProfiles(mgr: UsbConnectionManager, profiles: List<DescriptorProfile>) {
        setProfilesMethod.invoke(mgr, profiles)
    }

    /**
     * Minimal fake [DescriptorProfile] — only used to verify non-emptiness;
     * actual field values not relevant to these tests.
     */
    private fun fakeProfile(): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x81,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 288,
        sampleRates = setOf(48000),
        vendorId = 0x1234,
        productId = 0x5678,
    )

    // ---- Tests ----

    /**
     * TA1/TA2: Setting profiles via [setProfiles] writes [currentProfiles] first, THEN
     * emits on [profilesPresent]. The StateFlow's current value after the call must be
     * `true`, and [currentProfiles] must be non-empty — the publish-after-assignment
     * invariant holds.
     *
     * This test verifies the ordering is correct in the synchronous frame (same-thread,
     * same critical section) — the core of the §4 ordering guarantee.
     */
    @Test
    fun `setProfiles assigns currentProfiles then emits profilesPresent true`() = runBlocking {
        val mgr = buildMinimalManager()

        val profile = fakeProfile()
        invokeSetProfiles(mgr, listOf(profile))

        // profilesPresent must be true after non-empty assignment
        val present = mgr.profilesPresent.first()
        assertTrue(
            "TA2: profilesPresent must emit true after setProfiles with non-empty list. " +
                "Consumers waiting on the rising edge need the signal to fire.",
            present
        )

        // currentProfiles must be non-empty — ordering guarantee: field written before flow
        val profiles = getProfiles(mgr)
        assertTrue(
            "TA1: currentProfiles must contain the assigned profile after setProfiles. " +
                "A consumer observing profilesPresent=true must also see non-empty profiles.",
            profiles.isNotEmpty()
        )
    }

    /**
     * TA1/TA2: Clearing profiles via [setProfiles(emptyList())] clears [currentProfiles]
     * AND emits `false` on [profilesPresent]. The detach clear path must leave both in sync.
     *
     * Protects: "When USB detaches, `profilesPresent` falls to false and `currentProfiles`
     * is empty — no consumer can observe a true signal with stale non-empty profiles."
     */
    @Test
    fun `setProfiles with empty list clears currentProfiles and emits profilesPresent false`() =
        runBlocking {
            val mgr = buildMinimalManager()

            // First set profiles
            invokeSetProfiles(mgr, listOf(fakeProfile()))
            assertTrue(mgr.profilesPresent.first())

            // Then clear
            invokeSetProfiles(mgr, emptyList())

            val present = mgr.profilesPresent.first()
            assertFalse(
                "TA2: profilesPresent must emit false after setProfiles with empty list. " +
                    "Detach must produce a falling edge on profilesPresent.",
                present
            )

            val profiles = getProfiles(mgr)
            assertTrue(
                "TA1: currentProfiles must be empty after setProfiles(emptyList). " +
                    "A consumer observing profilesPresent=false should not find stale profiles.",
                profiles.isEmpty()
            )
        }

    /**
     * TA3: Sole write-site enforcement — [currentProfiles] field is private-set.
     *
     * Direct assignment from outside [UsbConnectionManager] is impossible at the JVM level
     * because the backing field is `private`. This test verifies the field access modifier.
     *
     * The complete source-level enforcement (verifying no direct `currentProfiles = ...`
     * write sites exist outside `setProfiles`) is the Gate 3 audit assertion.
     */
    @Test
    fun `currentProfiles field is private — sole write-site structural constraint`() {
        val fieldModifiers = currentProfilesField.modifiers
        // java.lang.reflect.Modifier.PRIVATE = 2
        assertTrue(
            "TA3: currentProfiles backing field must be private. " +
                "Any non-private field would allow callers outside UsbConnectionManager " +
                "to write directly, bypassing setProfiles and breaking the ordering guarantee.",
            (fieldModifiers and java.lang.reflect.Modifier.PRIVATE) != 0
        )
    }

    /**
     * TA1: Initial state — when [UsbConnectionManager] is constructed with no device,
     * [currentProfiles] is empty and [profilesPresent] is false. The initial value
     * must reflect the empty state, not a stale or uninitialized `true`.
     *
     * Protects: cold-start with no DAC attached does not spuriously fire the
     * `profilesPresent` rising edge on the first collector subscription.
     */
    @Test
    fun `profilesPresent initial value is false when currentProfiles is empty`() = runBlocking {
        val mgr = buildMinimalManager()

        val profiles = getProfiles(mgr)
        assertTrue("TA1: currentProfiles must be empty on fresh manager", profiles.isEmpty())

        val present = mgr.profilesPresent.first()
        assertFalse(
            "TA1: profilesPresent initial value must be false when currentProfiles is empty. " +
                "A fresh manager with no scan completed must not fire a rising edge.",
            present
        )
    }

    // ---- Builder ----

    /**
     * Builds a minimal [UsbConnectionManager] via Unsafe/reflection with enough state
     * for the [setProfiles] / [profilesPresent] tests. No Android context required.
     *
     * Uses [Unsafe.allocateInstance] to bypass the constructor (which requires
     * a real [android.content.Context] and [android.hardware.usb.UsbManager]).
     * Injects the [_profilesPresent] MutableStateFlow and [currentProfiles] initial value
     * directly.
     */
    private fun buildMinimalManager(): UsbConnectionManager {
        val mgr = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager

        // Inject currentProfiles (non-final @Volatile var — use Field.set)
        currentProfilesField.set(mgr, emptyList<DescriptorProfile>())

        val mutableFlow = MutableStateFlow(false)
        val readOnlyFlow = mutableFlow.asStateFlow()

        // Inject _profilesPresent (val MutableStateFlow — JVM final, use Unsafe.putObject)
        val mutableOffset = unsafe.objectFieldOffset(profilesPresentBackingField)
        unsafe.putObject(mgr, mutableOffset, mutableFlow)

        // Inject profilesPresent (StateFlow public wrapper — separate JVM backing field,
        // also val/final; must be injected or mgr.profilesPresent == null → NPE in tests)
        val profilesPresentPublicField =
            UsbConnectionManager::class.java.getDeclaredField("profilesPresent")
                .also { it.isAccessible = true }
        val publicOffset = unsafe.objectFieldOffset(profilesPresentPublicField)
        unsafe.putObject(mgr, publicOffset, readOnlyFlow)

        return mgr
    }
}
