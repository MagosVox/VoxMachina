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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Yielding Anchor — G1 wiring witness. Source-structural test: the fix is a
 * Compose-gesture seam (the `sh.calvin.reorderable` drag engine) that cannot be driven in
 * pure JVM without an instrumented harness (precedent: [com.voxmachinaaudio.player.data.StilledVigilG1WiringSourceGrepTest],
 * [com.voxmachinaaudio.player.heretical.ReleasedTrackTeardownSourceGrepTest]). It pins
 * the two halves of the I3 anchor exclusion that, together, let a history tile cross the
 * now-playing tile into the up-next tail:
 *
 *  - TARGET exclusion (this rite): `ReorderableItem(... enabled = !isCurrent)` removes the
 *    anchor's key from the library's `reorderableKeys` so it is never a swap target.
 *  - SOURCE exclusion (shipped with the parent rite): `longPressDraggableHandle(enabled =
 *    reorderEnabled && !isCurrent)` so the anchor is never a drag source.
 *
 * If the TARGET-exclusion call is dropped, the library targets the anchor on every
 * cross-anchor step, the model guard rejects it, and the cross snaps back — the exact
 * defect this rite cures. The witness fails loudly if that wiring regresses.
 */
class YieldingAnchorRailWiringSourceGrepTest {

    /**
     * TA1 (what tested): Greps QueueRail.kt source for `ReorderableItem(reorderState ...
     *   enabled = !isCurrent)` (regex anchored on `reorderState` to exclude KDoc prose);
     *   asserts exactly one such call site.
     * TA2 (user-observable): A listener can drag an already-played track from the rail's
     *   history across the now-playing tile into the up-next tail and it stays there. If this
     *   wiring regresses (the now-playing tile becomes a swap target again), that drag snaps
     *   back to just before the playing tile and the "re-hear this later" motion silently
     *   breaks — exactly the defect this rite cures.
     * TA3 (semantics): Preserves I3 target-exclusion enforced at the library layer — the
     *   now-playing tile's key is kept out of `reorderableKeys` so the reorder engine never
     *   selects it as a swap target. Rite of the Yielding Anchor.
     */
    @Test
    fun anchor_excluded_as_swap_target() {
        // The ReorderableItem CALL (not a KDoc mention) must carry `enabled = !isCurrent`
        // (target exclusion). Anchoring on `reorderState` pins the real stateful call site
        // and excludes any `ReorderableItem(enabled = !isCurrent)` prose in the KDoc/comments.
        val matches = Regex("""ReorderableItem\(reorderState[^\n]*enabled = !isCurrent""").findAll(readSource()).count()
        assertEquals(
            "The now-playing tile must be excluded as a library swap target via " +
                "`ReorderableItem(... enabled = !isCurrent)` at exactly one call site — " +
                "without it, cross-anchor reorder snaps back (Rite of the Yielding Anchor).",
            1,
            matches,
        )
    }

    /**
     * TA1 (what tested): Greps QueueRail.kt source; asserts the literal
     *   `enabled = reorderEnabled && !isCurrent` (the longPressDraggableHandle source-side
     *   exclusion) is still present.
     * TA2 (user-observable): The now-playing tile cannot be picked up and dragged — a
     *   long-press on it produces no pickup, so a listener can never accidentally grab and
     *   reorder the track that is currently playing.
     * TA3 (semantics): Preserves I3 source-exclusion — the current track is never a drag
     *   source. Guards against a regression that re-enables pickup on the anchor. Rite of the
     *   Yielding Anchor (source side shipped with the parent Restless Procession).
     */
    @Test
    fun anchor_excluded_as_drag_source() {
        // The source-side exclusion (shipped with the parent rite) must remain — the anchor
        // is neither source nor target. Guards against a regression that re-enables pickup.
        assertTrue(
            "The now-playing tile must remain excluded as a drag source via " +
                "`longPressDraggableHandle(enabled = reorderEnabled && !isCurrent)`.",
            readSource().contains("enabled = reorderEnabled && !isCurrent"),
        )
    }

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/ui/components/QueueRail.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("QueueRail.kt not found")
    }
}
