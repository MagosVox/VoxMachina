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
import org.junit.Test

/**
 * Unit tests for the pure-logic core of [computeVisibleStartIndex] per the
 * Rite of the Winding Stair tail-elision refit (2026-05-19).
 *
 * Tail-only doctrine: when overflow forces elision, the leading "…" *replaces*
 * "Storage" entirely — it does NOT chain behind it. This preserves the deepest
 * navigation-useful segments and surrenders the distant root to a single
 * tappable "…".
 *
 * The composable supplies a `TextMeasurer`-backed `(String) -> Int` lambda at
 * runtime; here we supply a deterministic char-count proxy (1 px per char) so
 * the algorithm can be exercised without a Compose runtime.
 *
 * Char-cost cheat sheet for the proxy:
 *   "Storage" = 7,  " / " = 3,  "…" = 1
 *
 * Width formula for `start = k`:
 *   k == 0:  rootWidth + Σ_{i ∈ [0,n)}(sepWidth + segWidths[i])
 *            = 7 + Σ(3 + segLen[i])
 *   k > 0:   ellipsisWidth + Σ_{i ∈ [k,n)}(sepWidth + segWidths[i])
 *            = 1 + Σ(3 + segLen[i])  (Storage is dropped, replaced by "…")
 *
 * Fixtures cover:
 *   (a) empty list                            → 0
 *   (b) all-fit (no elision)                  → 0
 *   (c) overflow drops one leading segment    → 1
 *   (d) overflow drops several                → correct start
 *   (e) leaf alone exceeds available width    → lastIndex (ellipsis fallback)
 *   (f) maxWidthPx == 0 (zero-width guard)    → 0
 *   (g) single-segment that fits              → 0
 *   (h) single-segment that does not fit      → lastIndex
 *   (i) exact-fit boundaries                  → no off-by-one
 *   (j) deep path stress                      → monotonic collapse
 *   (k) wide non-default rootLabel            → elides on the REAL leading-label
 *       width, not the "Storage" literal (Gate 4 cure wave P1 — this seam was
 *       previously unpinned: the budget measured a hardcoded "Storage" regardless
 *       of what the composable actually rendered)
 *
 * All fixtures pass `rootLabel` explicitly (the function has no default) so a
 * fixture's char-cost math is always visible at the call site rather than
 * implied by a default the reader has to look up.
 *
 * Amended by the Rite of the Rooted Scroll G2: the function gained `minTargetPx` (the
 * 48dp floor in px, default 0 = the unpadded budget). Every fixture above omits it, so
 * each one is the "unpadded case is unchanged" proof; the padded budget is pinned by
 * the last two tests.
 */
class FolderBreadcrumbElisionTest {

    private val charProxy: (String) -> Int = { it.length }

    @Test
    fun `empty path returns 0`() {
        assertEquals(0, computeVisibleStartIndex(emptyList(), maxWidthPx = 1000, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `zero width guard returns 0 even with segments`() {
        assertEquals(0, computeVisibleStartIndex(listOf("Music", "Coltrane"), maxWidthPx = 0, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `negative width guard returns 0`() {
        assertEquals(0, computeVisibleStartIndex(listOf("Music"), maxWidthPx = -1, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `single segment that fits returns 0`() {
        // k=0: 7 + (3+5) = 15; cap 50 → fits.
        assertEquals(0, computeVisibleStartIndex(listOf("Music"), maxWidthPx = 50, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `single segment that does not fit returns lastIndex via fallback`() {
        // segments = [BBBB(4), AAAA(4)], cap = 5.
        // k=0: 7 + (3+4)+(3+4) = 21 > 5.
        // k=1: 1 + (3+4)       = 8  > 5.
        // Loop exhausts → returns lastIndex = 1.
        assertEquals(1, computeVisibleStartIndex(listOf("BBBB", "AAAA"), maxWidthPx = 5, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `all segments fit returns 0`() {
        // [Music(5), Artists(7), Coltrane(8)]
        // k=0: 7 + (3+5)+(3+7)+(3+8) = 36; cap 100 → fits.
        val segments = listOf("Music", "Artists", "Coltrane")
        assertEquals(0, computeVisibleStartIndex(segments, maxWidthPx = 100, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `overflow drops one leading segment`() {
        // [Music(5), Artists(7), Coltrane(8)]
        // k=0: 7 + (3+5)+(3+7)+(3+8) = 36
        // k=1: 1 + (3+7)+(3+8)       = 22
        // cap = 25 → k=0 doesn't fit (36 > 25), k=1 fits (22 ≤ 25).
        val segments = listOf("Music", "Artists", "Coltrane")
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 25, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `overflow drops multiple leading segments`() {
        // [Music(5), Artists(7), Coltrane(8)]
        // k=0: 36; k=1: 22; k=2: 1 + (3+8) = 12.
        // cap = 15 → k=0 no, k=1 no (22 > 15), k=2 fits (12 ≤ 15).
        val segments = listOf("Music", "Artists", "Coltrane")
        assertEquals(2, computeVisibleStartIndex(segments, maxWidthPx = 15, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `leaf alone exceeds width falls back to lastIndex`() {
        // [Music(5), Artists(7), VeryLongAlbumName(17)]
        // k=0: 7 + (3+5)+(3+7)+(3+17) = 45
        // k=1: 1 + (3+7)+(3+17)       = 31
        // k=2: 1 + (3+17)             = 21
        // cap = 20 → none fit; loop exhausts, returns lastIndex = 2.
        // (TextOverflow.Ellipsis on the leaf then handles the remainder at render time.)
        val segments = listOf("Music", "Artists", "VeryLongAlbumName")
        assertEquals(2, computeVisibleStartIndex(segments, maxWidthPx = 20, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `exact fit boundary - storage anchor case`() {
        // [A(1), B(1)]
        // k=0: 7 + (3+1)+(3+1) = 15
        // cap = 15 → k=0 fits exactly; return 0 (no elision).
        // cap = 14 → k=0 fails (15 > 14); k=1: 1 + (3+1) = 5 ≤ 14 → return 1 (elide).
        val segments = listOf("A", "B")
        assertEquals(0, computeVisibleStartIndex(segments, maxWidthPx = 15, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 14, rootLabel = "Storage", measureWidth = charProxy))
    }

    @Test
    fun `deep path collapses monotonically`() {
        // 8 single-char segments. For start = k:
        //   k=0: 7 + 8*4 = 39
        //   k>0: 1 + (8-k)*4 = 33 - 4k
        // So:   k=1 → 29, k=2 → 25, k=3 → 21, k=4 → 17, k=5 → 13, k=6 → 9, k=7 → 5.
        val segments = List(8) { it.toString() }
        assertEquals(0, computeVisibleStartIndex(segments, maxWidthPx = 39, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 38, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 29, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(2, computeVisibleStartIndex(segments, maxWidthPx = 28, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(3, computeVisibleStartIndex(segments, maxWidthPx = 24, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(6, computeVisibleStartIndex(segments, maxWidthPx = 12, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(7, computeVisibleStartIndex(segments, maxWidthPx = 5, rootLabel = "Storage", measureWidth = charProxy))
        // Below 5: even leaf-only (1+4=5) cannot fit → fallback returns lastIndex = 7.
        assertEquals(7, computeVisibleStartIndex(segments, maxWidthPx = 4, rootLabel = "Storage", measureWidth = charProxy))
    }

    // ---- Gate 4 cure wave (P1): wide non-default rootLabel exercises the real
    // leading-label width, proving the budget no longer hardcodes "Storage". ----

    /**
     * TA1 (what tested): Calls `computeVisibleStartIndex` with a non-default,
     *   wider `rootLabel` ("MyMediaServer", 13 chars) and a single short segment
     *   at a generous width cap; asserts it returns 0 (no elision) exactly as
     *   the "Storage" fixtures above do at comparable margins.
     * TA2 (user-observable): a network browse root with a long server/share
     *   name still shows the full breadcrumb trail uncollapsed when there is
     *   ample width — the wide label alone does not force premature elision.
     * TA3 (semantics): Preserves the Gate 4 cure-wave contract that the
     *   elision budget measures the CALLER-SUPPLIED [rootLabel] the composable
     *   actually renders, not a hardcoded literal — this is the "no elision
     *   when it truly fits" control case for the wide-label lane.
     */
    @Test
    fun `wide rootLabel that fits at full width returns 0`() {
        // rootLabel = "MyMediaServer" (13, materially wider than "Storage"'s 7).
        // [Music(5)]
        // k=0: 13 + (3+5) = 21; cap 100 → fits.
        assertEquals(
            0,
            computeVisibleStartIndex(listOf("Music"), maxWidthPx = 100, rootLabel = "MyMediaServer", measureWidth = charProxy),
        )
    }

    /**
     * TA1 (what tested): At a single fixed `maxWidthPx` cap (28), calls
     *   `computeVisibleStartIndex` twice with the identical segment list —
     *   once with `rootLabel = "Storage"` (returns 0, fits) and once with
     *   `rootLabel = "MyMediaServer"` (returns 1, elides) — proving the two
     *   labels produce DIFFERENT elision decisions at the same width.
     * TA2 (user-observable): a network browse root with a long server/share
     *   name elides its trail at a width where the local "Storage" root would
     *   NOT have elided — the breadcrumb's collapse point genuinely tracks
     *   what's on screen, not a fixed assumption baked in from the local case.
     * TA3 (semantics): Preserves the Gate 4 cure-wave P1 fix directly — this
     *   is the differential case that WOULD have passed unpinned had the
     *   budget still measured the literal `"Storage"` regardless of the
     *   caller's actual `rootLabel` (the exact regression this cure closes).
     */
    @Test
    fun `wide rootLabel forces elision at a width the Storage-anchor would have fit`() {
        // rootLabel = "MyMediaServer" (13). [Music(5), Artists(7)].
        // k=0 (wide root):   13 + (3+5)+(3+7) = 31
        // k=0 (Storage root): 7 + (3+5)+(3+7) = 25
        // cap = 28 → the Storage-anchored budget (25) would fit at k=0 (no elision),
        // but the REAL wide-label budget (31) does not: proves the function is
        // measuring rootLabel, not a hardcoded "Storage" literal.
        val segments = listOf("Music", "Artists")
        assertEquals(
            0,
            computeVisibleStartIndex(segments, maxWidthPx = 28, rootLabel = "Storage", measureWidth = charProxy),
        )
        assertEquals(
            1,
            computeVisibleStartIndex(segments, maxWidthPx = 28, rootLabel = "MyMediaServer", measureWidth = charProxy),
        )
    }

    /**
     * TA1 (what tested): Given a 3-single-char-segment path at a fixed
     *   `maxWidthPx` cap (22), asserts `computeVisibleStartIndex` returns 0
     *   for `rootLabel = "Storage"` but 1 for `rootLabel = "MyMediaServer"` —
     *   a second independent differential fixture (deep-path shape, distinct
     *   from the 2-segment fixture above) proving the label-width dependency
     *   holds generally, not only for one segment-count shape.
     * TA2 (user-observable): the same "collapse point tracks the real label"
     *   guarantee as above, now proven on a deeper path shape (multiple
     *   ancestor segments, not just one) — the earlier-drop behavior a wide
     *   network root produces is consistent regardless of path depth.
     * TA3 (semantics): Preserves the Gate 4 cure-wave P1 fix (see the fixture
     *   above) with an independent segment-count shape, guarding against a
     *   regression that only special-cased the single/double-segment case.
     */
    @Test
    fun `wide rootLabel deep path elides earlier than Storage would at the same width`() {
        // rootLabel = "MyMediaServer" (13). 3 single-char segments.
        // k=0 (wide root):   13 + 3*4 = 25
        // k=0 (Storage root): 7 + 3*4 = 19
        // cap = 22 → Storage-anchored fits at k=0 (19 ≤ 22); wide-label does not
        // (25 > 22) and must drop to k=1: 1 + 2*4 = 9 ≤ 22.
        val segments = listOf("A", "B", "C")
        assertEquals(0, computeVisibleStartIndex(segments, maxWidthPx = 22, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 22, rootLabel = "MyMediaServer", measureWidth = charProxy))
    }

    /**
     * TA1 (what tested): Calls `computeVisibleStartIndex` on the path ["AA", "BB", "CCCC"] at `maxWidthPx = 36`
     *   with a floor of 10 px and with the floor omitted. Text-only budget at k=0: 7 + (3+2) + (3+2) + (3+4) = 24,
     *   fits. Padded budget at k=0: root 10 + (3+10) + (3+10) + (3+4, the leaf unpadded) = 43, does not fit; at k=1:
     *   the ellipsis 10 + (3+10) + (3+4) = 30, fits. Asserts 1 with the floor and 0 without it.
     * TA2 (user-observable): On a narrow phone a path whose names are short but whose tappable crumbs are padded
     *   to 48dp drops its leading crumb instead of squeezing the current folder's name to "..". This FAILS on the
     *   old budget, which returned 0 and let the leaf be cut.
     * TA3 (semantics): Preserves "any content cut-off is a no-go" (Geometric Canon), the Winding Stair tail-only
     *   strategy (the leaf is dropped last), and the Rooted Scroll G2 Senioris ruling that the budget counts each
     *   tappable element at max(text, 48dp floor).
     */
    @Test
    fun `padded tappable crumbs that overrun the strip drop a leading segment`() {
        val segments = listOf("AA", "BB", "CCCC")
        assertEquals(0, computeVisibleStartIndex(segments, maxWidthPx = 36, rootLabel = "Storage", measureWidth = charProxy))
        assertEquals(1, computeVisibleStartIndex(segments, maxWidthPx = 36, rootLabel = "Storage", minTargetPx = 10, measureWidth = charProxy))
    }

    /**
     * TA1 (what tested): Asserts the floor's boundaries. (a) The leaf is never padded: on ["A", "B", "C"] at width 30
     *   with a floor of 10, k=1 costs 10 + (3+10) + (3+1) = 27 with the leaf at its text (fits, result 1), whereas a
     *   padded leaf would cost 36 and force 2. (b) A floor of 1, at or below every measured text width, gives the
     *   floor-free result for ["AAAA", "B"] at every width from 5 to 40.
     * TA2 (user-observable): The current folder's name is measured as it is drawn (its text), the crumbs the
     *   listener can tap are measured as they are drawn (at least 48dp), and a phone wide enough for both shows the
     *   whole trail exactly as before.
     * TA3 (semantics): Preserves the unpadded budget as the `minTargetPx = 0` special case and the leaf-last rule.
     */
    @Test
    fun `the floor never pads the leaf and a floor below every text changes nothing`() {
        assertEquals(1, computeVisibleStartIndex(listOf("A", "B", "C"), maxWidthPx = 30, rootLabel = "Storage", minTargetPx = 10, measureWidth = charProxy))
        val segments = listOf("AAAA", "B")
        for (w in 5..40) {
            assertEquals(
                "width $w",
                computeVisibleStartIndex(segments, maxWidthPx = w, rootLabel = "Storage", measureWidth = charProxy),
                computeVisibleStartIndex(segments, maxWidthPx = w, rootLabel = "Storage", minTargetPx = 1, measureWidth = charProxy),
            )
        }
    }
}
