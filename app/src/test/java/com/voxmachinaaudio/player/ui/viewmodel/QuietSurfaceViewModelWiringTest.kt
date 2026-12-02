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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Quiet Surface — G2 [G-Verify BOUND] source-structural proof.
 * `memory/proposed/campaign_rite_of_the_quiet_surface.md` §4 G-Verify:
 * "G2's instrumented test MUST also assert the ViewModel wiring:
 * `quietSurfaceSeen` reflects persisted state, and `markQuietSurfaceSeen()`
 * persists through to `readSeenOnce` — closing the construction/mirror/
 * delegation regression window G1's store-only unit test does not cover."
 *
 * [QuietSurfacePreferenceStoreTest] already proves the STORE's own
 * `seen`/`markSeen`/`readSeenOnce` round-trip in full (G1). The window this
 * suite closes is different — and narrower: does `PlaybackViewModel` itself
 * actually WIRE the store correctly (construct once in `bindService`, mirror
 * `seen` into `_quietSurfaceSeen`, delegate `markQuietSurfaceSeen()` to
 * `store.markSeen()`)? A real end-to-end proof would call `bindService`
 * against a genuine `PlaybackService`, but — per this package's own
 * documented precedent ([PlaybackViewModelReseatCollectorGuardTest]'s KDoc:
 * "`bindService(service: PlaybackService, ...)` binds a concrete Android
 * `Service` with no injection seam, and no `PlaybackViewModel*Test` in this
 * package drives `bindService` against a fake service — so the contract is
 * witnessed at the source", reaffirmed by
 * [PlaybackViewModelAssayLoudnessBrokerWiringTest]'s "real ViewModel
 * construction is out of scope" posture) — that harness does not exist for
 * ANY `bindService`-scoped wiring in this codebase, and building one novel
 * seam just for this one flag would be exactly the kind of point-solution
 * `feedback_build_generalizable_not_point_solutions.md` warns against. This
 * suite follows the established precedent instead: source-structural
 * regex assertions pinned to the SPECIFIC construction/mirror/delegation
 * lines, so a future edit that silently drops the wiring (e.g. forgets the
 * `.collect`, or has `markQuietSurfaceSeen()` no-op / write the wrong store)
 * fails loudly.
 *
 * **Honesty note (Scrutator gate-close P1, this fixup):** this suite is a
 * SOURCE-STRUCTURAL check only — it proves the wiring shape exists, not
 * that it behaves correctly under real `bindService` timing. It does NOT,
 * and was never meant to, close the real cold-launch hydration-timing
 * window (a returning listener's persisted `seen == true` reading as stale
 * `false` before the DataStore disk read lands). That window is closed by
 * the `seenHydrated` gate added to `QuietSurfaceTriggerHost` (the trigger
 * now refuses to consult `seen` until hydration is proven), with its own
 * dedicated instrumented coverage in
 * `QuietSurfaceTriggerHostComposeTest` (`notHydrated_neverFires`,
 * `hydratedThenSeenTrue_neverFires`, `hydratedSeenFalse_firesOnce`) — not
 * by any regex assertion in this file.
 */
class QuietSurfaceViewModelWiringTest {

    private fun viewModelSource(): String =
        readSource("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$rel not found")
    }

    /**
     * TA1: `quietSurfacePreferenceStore` is constructed exactly at ONE call
     *      site — inside `bindService`, mirroring `loudnessAcquisitionPreferenceStore`'s
     *      own construction site (COND-1, G1) — and the result is both
     *      assigned to the field AND collected into `_quietSurfaceSeen`.
     * TA2: closes the regression window where a future edit could construct
     *      a second store instance (e.g. per-composable), racing two readers
     *      on one DataStore file — the exact hazard COND-1 was written
     *      against.
     * TA3: campaign §4 G1 COND-1 — "Store + exposed StateFlow constructed
     *      ONCE inside PlaybackViewModel."
     */
    @Test
    fun `quietSurfacePreferenceStore is constructed once in bindService and both assigned and mirrored`() {
        val src = viewModelSource()
        assertTrue(
            "Expected `val quietSurfaceStore = ...QuietSurfacePreferenceStore(context, viewModelScope)` in bindService.",
            Regex(
                """val\s+quietSurfaceStore\s*=\s*[\w.]*QuietSurfacePreferenceStore\(context,\s*viewModelScope\)""",
            ).containsMatchIn(src),
        )
        assertTrue(
            "Expected `quietSurfacePreferenceStore = quietSurfaceStore` (field assignment).",
            src.contains("quietSurfacePreferenceStore = quietSurfaceStore"),
        )
        // Pin construction, field-assignment, and the mirror collect in
        // ORDER and CLOSE TOGETHER — not merely present somewhere in the
        // 3000+ line file (same discipline as
        // PlaybackViewModelReseatCollectorGuardTest's `each_guard_wraps_its_own_collector_body_in_order`).
        val pattern = Regex(
            """val\s+quietSurfaceStore\s*=\s*[\w.]*QuietSurfacePreferenceStore\(context,\s*viewModelScope\)\s*""" +
                """quietSurfacePreferenceStore\s*=\s*quietSurfaceStore\s*""" +
                """viewModelScope\.launch\s*\{\s*quietSurfaceStore\.seen\.collect\s*\{\s*""" +
                """_quietSurfaceSeen\.value\s*=\s*it\s*\}\s*\}""",
        )
        assertTrue(
            "Expected construction, field-assignment, and the `seen`-mirroring `.collect` to appear " +
                "together in that order (wiring pinned to the correct body, not merely present somewhere).",
            pattern.containsMatchIn(src),
        )
    }

    /**
     * TA1: `markQuietSurfaceSeen()` delegates to `quietSurfacePreferenceStore?.markSeen()`
     *      inside a `viewModelScope.launch` (the persisted, async write path —
     *      distinct from the synchronous in-memory latch below).
     * TA2: a listener's explicit dismiss genuinely reaches the DataStore —
     *      not a silently-dropped no-op that would re-show the dialog on
     *      every future launch.
     * TA3: campaign §4 G1 write path + COND-2b — "the persisted `markSeen()`
     *      fires on EXPLICIT dismiss ONLY," delegated correctly here.
     */
    @Test
    fun `markQuietSurfaceSeen delegates to the store's async markSeen write`() {
        val src = viewModelSource()
        val pattern = Regex(
            """fun\s+markQuietSurfaceSeen\(\)\s*\{\s*""" +
                """viewModelScope\.launch\s*\{\s*quietSurfacePreferenceStore\?\.markSeen\(\)\s*\}\s*\}""",
        )
        assertTrue(
            "Expected `fun markQuietSurfaceSeen() { viewModelScope.launch { quietSurfacePreferenceStore?.markSeen() } }` verbatim shape.",
            pattern.containsMatchIn(src),
        )
    }

    /**
     * TA1: `markQuietSurfaceShownThisProcess()` is a SYNCHRONOUS `StateFlow`
     *      write — NOT wrapped in `viewModelScope.launch` — flipping
     *      `_quietSurfaceShownThisProcess.value` directly.
     * TA2: the in-memory latch closes the double-fire rotation race (COND-2a)
     *      ONLY if it is visible with no dispatch gap; a suspended write here
     *      would reopen exactly the race this latch exists to close.
     * TA3: campaign §4 G2 COND-2a — "flips true at `markQuietSurfaceShownThisProcess`
     *      — called at the instant the dialog is scheduled to display, BEFORE
     *      [markQuietSurfaceSeen]'s async DataStore write is issued"
     *      (class KDoc, `PlaybackViewModel.kt`).
     */
    @Test
    fun `markQuietSurfaceShownThisProcess is a synchronous StateFlow write, not an async launch`() {
        val src = viewModelSource()
        val pattern = Regex(
            """fun\s+markQuietSurfaceShownThisProcess\(\)\s*\{\s*""" +
                """_quietSurfaceShownThisProcess\.value\s*=\s*true\s*\}""",
        )
        assertTrue(
            "Expected `fun markQuietSurfaceShownThisProcess() { _quietSurfaceShownThisProcess.value = true }` " +
                "verbatim — a plain synchronous assignment, no `viewModelScope.launch` wrapper.",
            pattern.containsMatchIn(src),
        )

        // Negative check: the function body itself (not the whole file) must
        // not contain `viewModelScope.launch` — the whole point is a
        // dispatch-free write.
        val fnBodyMatch = Regex(
            """fun\s+markQuietSurfaceShownThisProcess\(\)\s*\{([\s\S]{0,120}?)\}""",
        ).find(src)
        assertTrue("markQuietSurfaceShownThisProcess() function body must be found in source.", fnBodyMatch != null)
        assertFalse(
            "markQuietSurfaceShownThisProcess() must NOT dispatch via viewModelScope.launch — " +
                "COND-2a requires a synchronous, no-dispatch-gap write.",
            fnBodyMatch!!.groupValues[1].contains("viewModelScope.launch"),
        )
    }

    /**
     * TA1: `quietSurfaceStore.seenHydrated` is mirrored into
     *      `_quietSurfaceSeenHydrated` via its own dedicated
     *      `viewModelScope.launch { ... .collect { ... } }`, alongside (not
     *      instead of) the `seen`-mirror already pinned above.
     * TA2: closes the exact regression window Scrutator raised at this
     *      fixup's gate close — a future edit could silently drop this
     *      `.collect` line (or the mirror it targets) and the file would
     *      still compile clean, `PlaybackViewModel`'s own unit tests would
     *      still pass, and `quietSurfaceSeenHydrated` would silently stay
     *      seeded `false` forever — re-opening the cold-launch hydration
     *      race the `seenHydrated` gate exists to close, with zero test
     *      signal anywhere in the suite.
     * TA3: campaign §4 G2 fixup — `seenHydrated` must be a live mirror of the
     *      store's own flow, constructed in the same `bindService` block as
     *      the `seen` mirror it sits beside.
     */
    @Test
    fun `quietSurfaceStore seenHydrated is mirrored into _quietSurfaceSeenHydrated in bindService`() {
        val src = viewModelSource()
        assertTrue(
            "Expected `viewModelScope.launch { quietSurfaceStore.seenHydrated.collect { " +
                "_quietSurfaceSeenHydrated.value = it } }` in bindService — a silent drop of this line " +
                "would compile clean and regress to the cold-launch hydration race with zero test signal.",
            Regex(
                """viewModelScope\.launch\s*\{\s*quietSurfaceStore\.seenHydrated\.collect\s*\{\s*""" +
                    """_quietSurfaceSeenHydrated\.value\s*=\s*it\s*\}\s*\}""",
            ).containsMatchIn(src),
        )
    }

    /**
     * TA1: both `quietSurfaceSeen` (persisted mirror) and
     *      `quietSurfaceShownThisProcess` (in-memory latch) are publicly
     *      exposed as read-only `StateFlow<Boolean>` — the shape
     *      `QuietSurfaceTriggerHost`'s caller (`MainActivity`) collects via
     *      `collectAsStateWithLifecycle()`.
     * TA2: the trigger host wiring in `MainActivity` compiles against and
     *      reads the correct live values, not a stale/private field.
     * TA3: campaign §4 G1/G2 — both guard flags must be externally
     *      observable for the two-layer guard (COND-2) to be wired at all.
     */
    @Test
    fun `both guard flags are exposed as public read-only StateFlow booleans`() {
        val src = viewModelSource()
        assertTrue(
            "Expected `val quietSurfaceSeen: StateFlow<Boolean> = _quietSurfaceSeen.asStateFlow()`.",
            src.contains("val quietSurfaceSeen: StateFlow<Boolean> = _quietSurfaceSeen.asStateFlow()"),
        )
        assertTrue(
            "Expected `val quietSurfaceShownThisProcess: StateFlow<Boolean> = _quietSurfaceShownThisProcess.asStateFlow()`.",
            src.contains(
                "val quietSurfaceShownThisProcess: StateFlow<Boolean> = _quietSurfaceShownThisProcess.asStateFlow()",
            ),
        )
    }
}
