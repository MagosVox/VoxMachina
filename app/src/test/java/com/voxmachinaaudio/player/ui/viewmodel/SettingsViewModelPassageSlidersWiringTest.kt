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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pins for `SettingsViewModel`'s crossfade-slider wiring, Rite of the Woven Passage G3 (fold 1,
 * the thinner view model). The BEHAVIOUR (clamp, the hold-until-seeded rule, the seed never overwriting a touched
 * value, the feed carrying both mirror values) lives in [PassageSliderMirrorTest]; what stays here is what only the
 * real view model can show, and it cannot run in the JVM because the `TransitionPreferenceStore` is built inside
 * `bindService` from a live `Context` with no injection seam (the rationale of [SettingsViewModelRgSinkPersistWiringTest]).
 * DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves presence and order of the cited statements, not
 * their behaviour. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SettingsViewModelPassageSlidersWiringTest {

    private val source: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/SettingsViewModel.kt")
        assertTrue("SettingsViewModel.kt not found (test working directory is the module root)", file.exists())
        // Comment lines blanked (prose never counts as code), then whitespace normalised.
        file.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n").replace(Regex("\\s+"), " ")
    }

    private fun body(marker: String): String {
        val start = source.indexOf(marker)
        assertTrue("$marker not found", start >= 0)
        val end = source.indexOf(" fun ", start + marker.length).let { if (it < 0) source.length else it }
        return source.substring(start, end)
    }

    /**
     * TA1 (what tested): `bindService`'s body constructs `TransitionPreferenceStore(` exactly once, assigning the
     *   `transitionPreferenceStore` field (and the file constructs it nowhere else); the two one-shot reads
     *   (`readTransitionSecondsOnce(` / `readSkipSecondsOnce(`) are each wrapped in `try { ... } catch (t: Throwable)`
     *   that rethrows a `VirtualMachineError` and defaults to 0; and the read results reach `passageMirror.seed(`,
     *   the only seed call in the file.
     * TA2 (user-observable): The crossfade and skip-fade lengths a listener sets are saved and still there after the
     *   app is reopened; an unreadable saved value never crashes Settings, it shows Seamless.
     * TA3 (semantics): the build lock "the VM builds the store in bindService"; G3 fold 1 (Logis F2: a guarded seed
     *   read); the sibling idiom of the loudness-acquisition store (Rite of the Steadfast Sink).
     */
    @Test
    fun `bindService builds the store and seeds the mirror through guarded one-shot reads`() {
        val bind = body("fun bindService(service: PlaybackService, store: PlaybackStateStore) {")
        assertTrue(bind.contains("transitionPreferenceStore = TransitionPreferenceStore("))
        assertEquals(1, Regex("""TransitionPreferenceStore\(""").findAll(bind).count())
        assertEquals(
            "no construction outside bindService",
            1,
            Regex("""(?<!\.)\bTransitionPreferenceStore\(""").findAll(source).count(),
        )
        for (read in listOf("readTransitionSecondsOnce(", "readSkipSecondsOnce(")) {
            val at = bind.indexOf(read)
            assertTrue("$read missing", at >= 0)
            val guard = bind.substring((at - 40).coerceAtLeast(0), at)
            assertTrue("$read must sit inside a try", guard.contains("try {"))
            val tail = bind.substring(at).substringBefore("0 }")
            assertTrue("$read must be caught as Throwable", tail.contains("catch (t: Throwable)"))
            assertTrue("$read must rethrow a VirtualMachineError", tail.contains("if (t is VirtualMachineError) throw t"))
        }
        assertEquals(1, Regex("""passageMirror\.seed\(""").findAll(source).count())
        assertTrue(bind.contains("passageMirror.seed(storedL, storedS)"))
        assertTrue("the seed follows both reads", bind.indexOf("passageMirror.seed(") > bind.indexOf("readSkipSecondsOnce("))
    }

    /**
     * TA1 (what tested): the view model holds ONE `passageMirror = PassageSliderMirror {` whose feed is the engine's
     *   `setPassageSliders(l, s)`; that is the only `setPassageSliders(` in the file; `setTransitionSeconds` /
     *   `setSkipSeconds` commit through `passageMirror.commitTransition(seconds)` / `commitSkip(seconds)` and only AFTER
     *   that commit launch the store write of the clamped value (`transitionPreferenceStore?.setTransitionSeconds(clamped)`
     *   / `...setSkipSeconds(clamped)`); `transitionSeconds` / `skipSeconds` are the mirror's own flows; the view model
     *   never reads the store's flows for the feed.
     * TA2 (user-observable): Moving a slider changes what the Engine plays at once (before the disk write), the value
     *   saved is the value in force (the clamped one), and the length not being dragged is never reset.
     * TA3 (semantics): G3 build lock "the VM feeds setPassageSliders from a VM-held mirror, never from the flow's
     *   .value" (the Antecessor's race flag) and fold 1 (the pure mirror); the engine-then-store order of
     *   `setNormalizationSource`. Fails if the engine is fed from a store flow, a second feed site appears, or the store
     *   is written before the commit.
     */
    @Test
    fun `the setters commit to the mirror and then write the store`() {
        assertEquals(1, Regex("""PassageSliderMirror \{""").findAll(source).count())
        assertEquals("one engine feed site", 1, Regex("""setPassageSliders\(""").findAll(source).count())
        assertTrue(source.contains("PassageSliderMirror { l, s -> engine?.setPassageSliders(l, s)"))
        assertTrue(source.contains("val transitionSeconds: StateFlow<Int> = passageMirror.transition"))
        assertTrue(source.contains("val skipSeconds: StateFlow<Int> = passageMirror.skip"))

        for ((marker, commit, write) in listOf(
            Triple("fun setTransitionSeconds(seconds: Int) {", "passageMirror.commitTransition(seconds)", "transitionPreferenceStore?.setTransitionSeconds(clamped)"),
            Triple("fun setSkipSeconds(seconds: Int) {", "passageMirror.commitSkip(seconds)", "transitionPreferenceStore?.setSkipSeconds(clamped)"),
        )) {
            val b = body(marker)
            assertTrue("$marker: commits to the mirror", b.contains("val clamped = $commit"))
            assertTrue("$marker: writes the store", b.contains(write))
            assertTrue("$marker: commit precedes the store write", b.indexOf(commit) < b.indexOf(write))
            assertFalse("$marker: no direct engine call", b.contains("setPassageSliders("))
        }
        assertFalse(
            "the store's flows are never read for the engine feed",
            Regex("""transitionPreferenceStore\??\.(transitionSeconds|skipSeconds)""").containsMatchIn(source),
        )
    }
}
