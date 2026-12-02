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

package com.voxmachinaaudio.player

import com.voxmachinaaudio.player.ui.navigation.NavTab
import com.voxmachinaaudio.player.ui.navigation.ShellOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TA1 (what tested): calls the two production key functions the app shell feeds to Compose,
 * [shellOverlayContentKey] (the shell `AnimatedContent` `contentKey`) and [tabStateKey] (the
 * `SaveableStateProvider` key), for every [ShellOverlay] and every [NavTab]. For each it asserts
 * (a) the key is a `String`; (b) the key equals a HAND-WRITTEN literal (the class's binary name,
 * the enum constant's name), not a value derived from the code under test; (c) distinct inputs
 * give distinct keys. (A String's `hashCode()` is a function of its characters by definition, so
 * (a) and (b) already imply a value hash; an assertion that a copy of the literal hashes equal
 * would be vacuous and is not made.) A
 * source-text pin then reads `MainActivity.kt` (whitespace-normalised, on the precedent of
 * `MainActivityHereticalLnSiblingFlipWiringTest`) and asserts it contains
 * `contentKey = { shellOverlayContentKey(it) }` and `SaveableStateProvider(tabStateKey(tab))`
 * and does not contain `contentKey = { it::class }`.
 *
 * TA2 (user-observable): after the Android low-memory killer takes the app in the background and
 * the listener reopens it, every tab returns to the screen state it was left in (scroll
 * positions, selections, open dialogs), and a file picker that was open when the process died
 * still delivers its reply instead of dropping it in silence (device leg D-LEG-3, Borne Scroll
 * row 7). That holds only if the compound key under which `rememberSaveable` files its state is
 * the same in the process that saved it and the process that restores it.
 *
 * **What this test is, honestly.** A JVM test runs in ONE process, where identity hashes are
 * stable, so a `StateRestorationTester` round trip passes even on the broken code and is NOT an
 * attestation. This test instead pins the INPUT of the failure: the pre-fix keys were a `KClass`
 * and an enum constant, whose `hashCode()` is a per-process identity hash; they fail (a) and (b)
 * here. That is a proof that the two key functions are value-hashed. That the shell still
 * routes through them is a source-text PIN (not a proof): it fails if either call site is
 * reverted to the identity key, but it cannot see a composition that routes around the text. The
 * end-to-end attestation is the device re-run of row 7 (kill with `run-as <pkg> kill -9`,
 * reopen, the reply arrives and the state is kept).
 *
 * TA3 (semantics): preserves Borne Scroll campaign doc §7 G2-F and §10.9 D-LEG-3 seams 1 and 2:
 * a composition key above saveable state must hash by value, never by identity (Compose folds a
 * non-enum key, and a `ReusableContent` key, by `hashCode()`; `KClass` and `Enum` hash by
 * identity). Preserves Law XXVII (whole rite: the defect is cured at both keys, not one).
 */
class MainActivityShellKeysTest {

    /** A String equal to the hand-written literal hashes by its characters; a KClass or an enum constant is neither. */
    private fun assertValueHashedKey(expectedLiteral: String, key: Any) {
        assertTrue("key must be a String, was ${key::class.java.name}", key is String)
        assertEquals(expectedLiteral, key)
    }

    @Test
    fun `shellOverlayContentKey is the class binary name - a value-hashed String`() {
        val base = "com.voxmachinaaudio.player.ui.navigation.ShellOverlay"
        assertValueHashedKey("$base\$None", shellOverlayContentKey(ShellOverlay.None))
        assertValueHashedKey("$base\$NowPlaying", shellOverlayContentKey(ShellOverlay.NowPlaying))
        assertValueHashedKey("$base\$Dsp", shellOverlayContentKey(ShellOverlay.Dsp))
    }

    @Test
    fun `shellOverlayContentKey keeps the three overlays distinct`() {
        val keys = listOf(ShellOverlay.None, ShellOverlay.NowPlaying, ShellOverlay.Dsp)
            .map { shellOverlayContentKey(it) }
        assertEquals(3, keys.toSet().size)
    }

    @Test
    fun `tabStateKey is the enum constant name - a value-hashed String`() {
        assertValueHashedKey("Library", tabStateKey(NavTab.Library))
        assertValueHashedKey("Settings", tabStateKey(NavTab.Settings))
        assertValueHashedKey("Playlists", tabStateKey(NavTab.Playlists))
    }

    @Test
    fun `tabStateKey covers every tab and keeps them distinct`() {
        // A tab added later must not pass unexamined: the literal test above names three tabs.
        assertEquals(3, NavTab.entries.size)
        assertEquals(NavTab.entries.size, NavTab.entries.map { tabStateKey(it) }.toSet().size)
        assertNotEquals(tabStateKey(NavTab.Library), tabStateKey(NavTab.Playlists))
    }

    private val normalizedSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue(
            "MainActivity.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the shell AnimatedContent contentKey routes through shellOverlayContentKey`() {
        assertTrue(
            "the shell AnimatedContent must use contentKey = { shellOverlayContentKey(it) }",
            normalizedSource.contains("contentKey = { shellOverlayContentKey(it) }"),
        )
    }

    @Test
    fun `the tab SaveableStateProvider is keyed through tabStateKey`() {
        assertTrue(
            "the tab SaveableStateProvider must be keyed SaveableStateProvider(tabStateKey(tab))",
            normalizedSource.contains("SaveableStateProvider(tabStateKey(tab))"),
        )
    }

    @Test
    fun `the shell never keys its content by KClass identity`() {
        assertFalse(
            "contentKey = { it::class } is a per-process identity hash (Borne Scroll D-LEG-3)",
            normalizedSource.contains("contentKey = { it::class }"),
        )
    }
}
