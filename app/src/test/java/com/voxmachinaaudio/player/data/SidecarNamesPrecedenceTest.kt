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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests pinning the [FolderArtFinder.SIDECAR_NAMES] precedence
 * invariants introduced in Rite of the Folder Witnesses — Gate 3.
 *
 * **Why pure-JVM instead of instrumented:** the SAF walker
 * ([FolderArtFinder.walkForSidecar]) requires a granted tree-URI fixture the
 * androidTest harness does not provision (see [FolderCueFinderTest] §scope-
 * minimum at Gate 2). The constant itself, however, is plain Kotlin: the
 * walker semantics ("first match in `SIDECAR_NAMES` order against the
 * lowercase display-name set wins") reduce to a straight forward-scan over
 * the list. These tests simulate that scan against a synthetic byName set —
 * the same data structure the walker builds at runtime.
 *
 * Coverage (Gate 3 §G3.5):
 *   T1 — only cover.png present → cover.png wins.
 *   T2 — cover.jpeg + front.jpg → cover.jpeg (family beats extension).
 *   T3 — only albumart.jpg present → albumart.jpg wins.
 *   T4 — cover.jpg + cover.png → cover.jpg (within-family extension order).
 *   T5 — albumart.jpeg + front.png → front.png (front-family > albumart-family).
 *   T6 — case-insensitive: COVER.JPG present → matched after lowercasing.
 *   T7 — cover.png + cover.webp → cover.png (webp ranks last within family;
 *        Rite of the Fourth Witness zero-regression invariant).
 *   T8 — only cover.webp present → cover.webp wins (the Fourth Witness admission).
 *
 * Also pins:
 *   I2-LC — every [FolderArtFinder.SIDECAR_NAMES] entry is all-lowercase.
 *   ORDER — list length is 20 and family blocks (of four) appear contiguously.
 */
class SidecarNamesPrecedenceTest {

    /**
     * Mirrors the walker selection at [FolderArtFinder.walkForSidecar] :120 —
     * returns the first SIDECAR_NAMES entry whose lowercase form is present
     * in [presentLowercased], or null if none match.
     */
    private fun pickWinner(presentLowercased: Set<String>): String? =
        FolderArtFinder.SIDECAR_NAMES.firstOrNull { it in presentLowercased }

    @Test
    fun `T1 cover_png alone wins`() {
        assertEquals("cover.png", pickWinner(setOf("cover.png")))
    }

    @Test
    fun `T2 cover_jpeg beats front_jpg — family outranks extension`() {
        assertEquals("cover.jpeg", pickWinner(setOf("cover.jpeg", "front.jpg")))
    }

    @Test
    fun `T3 albumart_jpg alone wins`() {
        assertEquals("albumart.jpg", pickWinner(setOf("albumart.jpg")))
    }

    @Test
    fun `T4 cover_jpg beats cover_png — within-family extension order`() {
        assertEquals("cover.jpg", pickWinner(setOf("cover.jpg", "cover.png")))
    }

    @Test
    fun `T5 front_png beats albumart_jpeg — front-family outranks albumart-family`() {
        assertEquals("front.png", pickWinner(setOf("front.png", "albumart.jpeg")))
    }

    @Test
    fun `T6 case-insensitive — uppercase COVER_JPG matches after lowercasing`() {
        // Walker lowercases display-name at insertion (FolderArtFinder.kt:117).
        // We simulate that here by lowercasing before lookup.
        val cursorDisplayName = "COVER.JPG"
        val present = setOf(cursorDisplayName.lowercase())
        assertEquals("cover.jpg", pickWinner(present))
    }

    /**
     * TA1 (what tested): `pickWinner(setOf("cover.png", "cover.webp"))` — the
     *   forward scan over SIDECAR_NAMES reaches `cover.png` (index 2) before
     *   `cover.webp` (index 3) and returns `cover.png`.
     * TA2 (user-observable): a folder holding BOTH a `.png` and a `.webp` cover
     *   continues to display the same `.png` cover it showed before this rite —
     *   admitting `.webp` never re-picks the art of a folder that already
     *   resolved one. No listener sees their cover change.
     * TA3 (semantics): preserves the SIDECAR_NAMES family-major / extension-minor
     *   precedence contract and the Rite of the Fourth Witness zero-regression
     *   invariant (`.webp` occupies the last, highest-index slot within each
     *   family). Honors charter A1 witness-over-surrogate — the real folder
     *   cover the listener placed is what the engine resolves.
     */
    @Test
    fun `T7 cover_png beats cover_webp — webp ranks last within family`() {
        // webp sits at a strictly LATER position (higher index 3) than png
        // (index 2) within the cover family, so the forward scan reaches png
        // first and an existing png winner is never displaced by admitting webp.
        assertEquals("cover.png", pickWinner(setOf("cover.png", "cover.webp")))
    }

    /**
     * TA1 (what tested): `pickWinner(setOf("cover.webp"))` — with no jpg/jpeg/png
     *   present, the forward scan reaches `cover.webp` (index 3) and returns it.
     * TA2 (user-observable): a folder whose ONLY cover art is `cover.webp` now
     *   displays that cover, where before this rite it showed a placeholder
     *   (no folder-art match) despite a perfectly good cover sitting beside the
     *   tracks.
     * TA3 (semantics): pins the Rite of the Fourth Witness admission — `.webp`
     *   is now a matched folder-sidecar extension. Honors charter A1
     *   witness-over-surrogate (a real on-disk cover is witnessed, not ignored).
     */
    @Test
    fun `T8 cover_webp alone wins — the Fourth Witness admission`() {
        assertEquals("cover.webp", pickWinner(setOf("cover.webp")))
    }

    @Test
    fun `I2-LC every SIDECAR_NAMES entry is all-lowercase`() {
        for (name in FolderArtFinder.SIDECAR_NAMES) {
            assertEquals(
                "SIDECAR_NAMES entry '$name' must be all-lowercase " +
                    "(walker lowercases cursor name at insertion)",
                name.lowercase(),
                name,
            )
        }
    }

    /**
     * TA1 (what tested): asserts `SIDECAR_NAMES.size == 20` and that each of the
     *   five families (cover/folder/album/front/albumart) occupies a contiguous
     *   block of four at `base = familyIdx * 4`, in `.jpg`/`.jpeg`/`.png`/`.webp`
     *   order; all entries non-null and non-blank.
     * TA2 (user-observable): every conventional folder-cover filename the engine
     *   claims to support resolves to the expected file at the expected priority
     *   — a listener's `cover.jpg`, `folder.png`, or `cover.webp` is matched and
     *   displayed rather than silently skipped or mis-prioritized.
     * TA3 (semantics): preserves the family-major / extension-minor precedence
     *   contract that `walkForSidecar`'s single forward scan depends on, and the
     *   Rite of the Fourth Witness list shape (20 = 5 families × 4 extensions,
     *   `.webp` last within each family).
     */
    @Test
    fun `ORDER list length is 20 and family blocks are contiguous`() {
        val names = FolderArtFinder.SIDECAR_NAMES
        assertEquals(20, names.size)
        // Family blocks of four, in declared order. Extension order within a
        // family is .jpg > .jpeg > .png > .webp — webp last (Fourth Witness).
        val expectedFamilies = listOf("cover", "folder", "album", "front", "albumart")
        expectedFamilies.forEachIndexed { familyIdx, family ->
            val base = familyIdx * 4
            assertEquals("$family.jpg", names[base])
            assertEquals("$family.jpeg", names[base + 1])
            assertEquals("$family.png", names[base + 2])
            assertEquals("$family.webp", names[base + 3])
        }
        // Defensive: no nulls, all non-blank.
        names.forEach { assertNotNull(it); assertTrue(it.isNotBlank()) }
    }
}
