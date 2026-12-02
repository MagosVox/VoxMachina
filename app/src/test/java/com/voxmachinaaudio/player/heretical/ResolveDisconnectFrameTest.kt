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

package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Proof contract for [HereticalPipeline.Companion.resolveDisconnectFrame].
 *
 * Banished Unset — FIX 2-2.
 *
 * ## What is tested
 *
 * The pure companion helper encapsulates the double-noisy-event bookmark logic used in
 * [HereticalPipeline.pauseForRouteDisconnectToSpeaker]. All four semantic cases are
 * verified at the JVM unit tier by calling the REAL companion function directly —
 * no Android context required.
 *
 * Semantics (from KDoc on [HereticalPipeline.Companion.resolveDisconnectFrame]):
 * - `pending == null` → use incoming unconditionally (no prior frame to protect).
 * - `incoming > 0L`  → use incoming (real position data captured; wins regardless of pending).
 * - Both false       → keep pending (duplicate noisy event returned zero/empty; protect position).
 *
 * ## Coverage
 *
 * §1  (null, 5000) → 5000 — first noisy event with real position.
 * §2  (5000, 0)    → 5000 — duplicate event with zero frame; existing bookmark preserved.
 * §3  (null, 0)    → 0    — first event with zero position (track at start); 0 is valid.
 * §4  (3000, 7000) → 7000 — second event has real position; wins over existing bookmark.
 *
 * ## Scope limitation
 *
 * The surrounding suspend mechanics (session close, DataStore persist, `cachedSelectedRoute`
 * update, barrier flag) are service-tier and require instrumentation; they are covered
 * separately in the full integration suite.
 */
class ResolveDisconnectFrameTest {

    /**
     * §1 — null pending, non-zero incoming → incoming wins.
     *
     * TA1 (what tested): Calls HereticalPipeline.resolveDisconnectFrame(null, 5000L);
     *   asserts the return value is 5000L.
     *
     * TA2 (user-observable): When the first BT/wired disconnect event fires with a real
     *   playback position, the Engine resumes from that position after re-opening on speaker —
     *   the seek bar does not reset to 0:00.
     *
     * TA3 (semantics): Preserves Banished Unset disconnect-frame invariant — no prior frame
     *   means incoming always wins; there is no stale bookmark to protect.
     */
    @Test
    fun nullPending_nonzeroIncoming_returnsIncoming() {
        assertEquals(
            "resolveDisconnectFrame(null, 5000): no prior frame — incoming wins",
            5000L,
            HereticalPipeline.resolveDisconnectFrame(null, 5000L),
        )
    }

    /**
     * §2 — non-null pending, zero incoming → pending preserved (duplicate event guard).
     *
     * TA1 (what tested): Calls HereticalPipeline.resolveDisconnectFrame(5000L, 0L);
     *   asserts the return value is 5000L (existing bookmark preserved).
     *
     * TA2 (user-observable): When a second (duplicate) becomingNoisy event fires with a
     *   zero frame, the Engine still resumes from the first event's captured position —
     *   the seek bar does not reset to 0:00 due to the spurious duplicate.
     *
     * TA3 (semantics): Preserves Banished Unset disconnect-frame invariant — duplicate noisy
     *   event with zero/empty frame must not overwrite the already-captured bookmark.
     */
    @Test
    fun nonNullPending_zeroIncoming_preservesPending() {
        assertEquals(
            "resolveDisconnectFrame(5000, 0): duplicate noisy event — existing bookmark preserved",
            5000L,
            HereticalPipeline.resolveDisconnectFrame(5000L, 0L),
        )
    }

    /**
     * §3 — null pending, zero incoming → 0 accepted (valid: track at start).
     *
     * TA1 (what tested): Calls HereticalPipeline.resolveDisconnectFrame(null, 0L);
     *   asserts the return value is 0L.
     *
     * TA2 (user-observable): When disconnect fires at the very beginning of a track
     *   (position 0), the Engine resumes from 0:00 — correct; not treated as a missing frame.
     *
     * TA3 (semantics): Preserves Banished Unset disconnect-frame invariant — with no prior
     *   bookmark, 0 is a valid position and must be accepted, not suppressed.
     */
    @Test
    fun nullPending_zeroIncoming_returnsZero() {
        assertEquals(
            "resolveDisconnectFrame(null, 0): no prior frame — 0 is valid (track at start)",
            0L,
            HereticalPipeline.resolveDisconnectFrame(null, 0L),
        )
    }

    /**
     * §4 — non-null pending, non-zero incoming → incoming wins (real position beats stale bookmark).
     *
     * TA1 (what tested): Calls HereticalPipeline.resolveDisconnectFrame(3000L, 7000L);
     *   asserts the return value is 7000L.
     *
     * TA2 (user-observable): When a second noisy event fires with a later (real) position,
     *   the Engine resumes from the later position — the earlier stale bookmark is not used.
     *
     * TA3 (semantics): Preserves Banished Unset disconnect-frame invariant — a non-zero
     *   incoming always wins because it carries real position data more current than the
     *   prior bookmark.
     */
    @Test
    fun nonNullPending_nonzeroIncoming_returnsIncoming() {
        assertEquals(
            "resolveDisconnectFrame(3000, 7000): incoming has real position — wins over pending",
            7000L,
            HereticalPipeline.resolveDisconnectFrame(3000L, 7000L),
        )
    }
}
