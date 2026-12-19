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

package com.voxmachinaaudio.player.ui.util

import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode

/**
 * Pure decision layer for [com.voxmachinaaudio.player.ui.screens.NowPlayingScreen]'s
 * five-page pager.
 *
 * Holds the five-slot derivation (feeds the staged quintuple, repeat-mode-aware),
 * the settle-dispatch decision (invisible correctness — the 5-page pager and its
 * 0/4 stranding guard), and the queue-open derived clamp.
 *
 * **Test-infra reality:**
 * Robolectric compositions DO run in this repo; what is absent is any JVM test
 * that drives a pager drag. That is why the settle-dispatch decision and the
 * five-slot derivation live here as Compose-free, JVM-testable pure functions —
 * the [com.voxmachinaaudio.player.ui.layout.decideTwoPane] precedent this
 * file follows verbatim. `NowPlayingScreen` calls these functions; it owns no
 * derivation logic of its own for either concern.
 *
 * No Compose imports. No Android framework dependency. JVM-testable.
 */

/** Number of pages in the widened procession pager (`beyondViewportPageCount = 2` PINNED). */
const val PROCESSION_WINDOW_SIZE = 5

/** Center page index of the five-page procession — prev2/prev/CURRENT/next/next2. */
const val PROCESSION_CENTER_PAGE = 2

/**
 * The five-page procession window, derived from ONE source
 * ([QueueSnapshot.displayOrder][com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot.displayOrder] +
 * `currentDisplayIndex` + `repeatMode`, all fields of the SAME `QueueSnapshot`)
 * — including `repeatMode`: a hard-array-bounds `deriveProcessionWindow` would
 * disagree with the legacy `previousTrack`/`nextTrack` fields at a queue edge under
 * `RepeatMode.ALL`/`ONE`, where `QueueManager.nextTrack()`/`previousTrack()`
 * (`QueueManager.kt:75-128`, `resolveNextIndex`/`resolvePreviousIndex`
 * `:482-522`) WRAP or FREEZE rather than returning null. See
 * [deriveProcessionWindow]'s KDoc for the full legacy-mirror citation. This
 * type and [deriveProcessionWindow] are the ONLY derivation path; the single
 * source is THREE fields of one snapshot.
 *
 * @property slots five entries, index 0..4 = prev2/prev/current/next/next2
 *   ([PROCESSION_CENTER_PAGE] = 2 is "current"). `null` at a legitimately empty
 *   queue-boundary slot under `RepeatMode.OFF` (truth, not artifact) or
 *   when [currentDisplayIndex] itself is invalid (empty queue). Under
 *   `RepeatMode.ALL`/`ONE`, an edge slot resolves to the WRAPPED/FROZEN entry
 *   per [deriveProcessionWindow]'s legacy mirror — never null purely because
 *   of position, only because the queue itself is empty/invalid.
 * @property rebindKey the five slots' `entryId`s (or `null` for an empty slot),
 *   in the same order as [slots]. The staged-quintuple rebind key
 *   (`NowPlayingScreen` rebind) — ANY queue
 *   mutation OR repeat-mode toggle that changes any of the five slots changes
 *   this key, by construction. `repeatMode` is
 *   deliberately NOT itself a member of this tuple — see
 *   [deriveProcessionWindow]'s KDoc "Rebind-key completeness" section for the
 *   case-by-case proof that every repeat-mode-driven behavior change already
 *   manifests as a slot difference, so a bare 5-entryId tuple stays complete.
 */
data class ProcessionWindow(
    val slots: List<QueueDisplayEntry?>,
    val rebindKey: List<Long?>,
) {
    init {
        require(slots.size == 5) { "ProcessionWindow.slots must have exactly 5 entries, got ${slots.size}" }
        require(rebindKey.size == 5) { "ProcessionWindow.rebindKey must have exactly 5 entries, got ${rebindKey.size}" }
    }
}

/**
 * Derive the five-page procession window from [displayOrder] + [currentDisplayIndex]
 * + [repeatMode] — the sole source (see [ProcessionWindow]'s KDoc). Never reads
 * `previousTrack`/`nextTrack`.
 *
 * **Legacy mirror (verified at source, `QueueManager.kt`, not assumed
 * symmetric):**
 *  - `RepeatMode.OFF`: hard bounds — `resolveNextIndex`/`resolvePreviousIndex`
 *    (`:482-522`) return `null` past either edge. Honest void.
 *  - `RepeatMode.ALL`: modular wraparound — `nextTrack()` at the last track
 *    resolves to `displayOrder[0]`; `previousTrack()` at the first track
 *    resolves to `displayOrder[size-1]` (`resolveNextIndex`/`resolvePreviousIndex`,
 *    the `_repeatMode == RepeatMode.ALL -> 0` / `-> _tracks.size - 1` arms).
 *    The procession visually wraps — engine truth, not an artifact.
 *  - `RepeatMode.ONE`: **ASYMMETRIC — the two legacy functions do NOT mirror
 *    each other, verified by reading both, not assumed:**
 *     - `nextTrack()` (`:76-78`) short-circuits BEFORE calling
 *       `resolveNextIndex()` at all: `if (_repeatMode == RepeatMode.ONE) return
 *       currentTrack()` — next is ALWAYS the current track, unconditionally,
 *       regardless of position.
 *     - `previousTrack()` (`:124-128`) has **NO SUCH SHORT-CIRCUIT** — it calls
 *       `resolvePreviousIndex()` unconditionally, and that private function's
 *       `when` block (`:517-521`) has NO `RepeatMode.ONE` arm at all — only
 *       `RepeatMode.ALL` gets the wraparound arm. Under `ONE`, `previousTrack()`
 *       therefore behaves EXACTLY like `OFF`: normal single-step back, `null`
 *       at the first track. This is genuinely asymmetric and is mirrored
 *       EXACTLY here, not "fixed" toward a more symmetric-looking behavior —
 *       this function's job is legacy-truthful display, not aesthetic
 *       consistency.
 *
 * **±2 iteration.** `QueueManager`'s own functions only peek ONE step. The
 * ±2 procession slots are resolved by applying the SAME single-step rule
 * ITERATIVELY (`stepNext`/`stepPrevious` internal helpers, mirroring
 * `resolveNextIndex`/`resolvePreviousIndex` structurally) — `next2` is
 * "one more step past `next1`" using the identical per-step rule, including
 * `ONE`'s freeze (stepping from a frozen "next=current" under `ONE` yields
 * "current" again — `next2` is ALSO current) and `ALL`'s wrap (stepping past
 * the wrapped first entry continues wrapping normally, e.g. a 2-track ALL
 * queue's `next2` from the last track resolves back to the CURRENT track —
 * `size=2`: `next1` wraps to index 0, `next2` steps from 0 to 1 = the
 * original current index). Once a step resolves `null` (only reachable under
 * `OFF`, or transiently if a further step from an already-out-of-range value
 * occurred), further iterated steps stay `null` — no resurrection.
 *
 * **Degenerate single-track queue under `ALL`.** `stepNext(0)` with `size=1`:
 * `next=1`, `1<1` is false, `ALL` wraps to `0` — resolves to itself (the only
 * track). `stepPrevious(0)`: `prev=-1<0`, `ALL` wraps to `size-1=0` — also
 * itself. Every slot resolves to the SAME single entry — legitimate (matches
 * what `QueueManager.nextTrack()`/`previousTrack()` would themselves return
 * for a 1-track `ALL` queue: the same track, peeked repeatedly). The
 * `rebindKey` tuple is then five IDENTICAL `entryId`s — tolerated by
 * construction: the rebind block (`NowPlayingScreen.kt`) compares the
 * *previous* key to the *new* key for equality, not for internal uniqueness;
 * five-of-the-same is a stable, valid key like any other, and a genuine
 * mutation (e.g. adding a second track) changes at least one slot, changing
 * the tuple.
 *
 * **Rebind-key completeness (why `repeatMode` is NOT itself a key member).**
 * Every repeat-mode transition that changes OBSERVABLE procession truth
 * already changes at least one slot's `entryId`, verified case-by-case:
 *  - `OFF`↔`ALL` at an interior position (`currentDisplayIndex` more than 2
 *    away from either edge): PROVABLY IDENTICAL slots — the `ALL`-only wrap
 *    arms are structurally unreachable from an interior index at any step
 *    depth ≤2, so there is genuinely NOTHING to rebind (not a missed case —
 *    the truth itself is unchanged).
 *  - `OFF`↔`ALL` at or near a boundary (within 2 of either edge): the
 *    boundary-adjacent slot(s) flip between `null` (OFF) and a wrapped entry
 *    (ALL) — different `entryId` (or `null` vs non-`null`) — key changes.
 *  - `OFF`/`ALL`↔`ONE` at ANY position: `ONE`'s `next1`/`next2` freeze to the
 *    CURRENT entry's own `entryId`, which is provably different from
 *    whatever `OFF`/`ALL` would show there (a real neighbor's distinct
 *    `entryId`, or `null`) at any queue with more than one track — key
 *    changes. (A 1-track queue has only one possible `entryId` regardless of
 *    mode, so toggling modes there is a true no-op on display truth too —
 *    see the single-track case above; still not a missed case.)
 * No case exists where the FULL five-slot truth differs while all five
 * `entryId`s coincide — the bare 5-`entryId` tuple stays a complete rebind
 * key without appending `repeatMode` separately.
 */
fun deriveProcessionWindow(
    displayOrder: List<QueueDisplayEntry>,
    currentDisplayIndex: Int,
    repeatMode: RepeatMode = RepeatMode.OFF,
): ProcessionWindow {
    val anchorValid = currentDisplayIndex in displayOrder.indices
    if (!anchorValid) {
        val emptySlots = List<QueueDisplayEntry?>(5) { null }
        return ProcessionWindow(slots = emptySlots, rebindKey = emptySlots.map { it?.entryId })
    }
    val size = displayOrder.size

    // Mirrors QueueManager.resolveNextIndex (QueueManager.kt:485-501), applied
    // to display-space (already shuffle-resolved — the UI never computes
    // ordering). ONE freezes at `index`
    // (nextTrack()'s unconditional currentTrack() short-circuit, :76-78).
    fun stepNext(index: Int): Int? {
        if (repeatMode == RepeatMode.ONE) return index
        val next = index + 1
        return when {
            next < size -> next
            repeatMode == RepeatMode.ALL -> 0
            else -> null
        }
    }

    // Mirrors QueueManager.resolvePreviousIndex (QueueManager.kt:506-522).
    // DELIBERATELY has NO RepeatMode.ONE arm — previousTrack() has no ONE
    // short-circuit at the source (verified, not assumed symmetric with
    // stepNext) and behaves exactly like OFF for backward navigation.
    fun stepPrevious(index: Int): Int? {
        val prev = index - 1
        return when {
            prev >= 0 -> prev
            repeatMode == RepeatMode.ALL -> size - 1
            else -> null
        }
    }

    val next1 = stepNext(currentDisplayIndex)
    val next2 = next1?.let(::stepNext)
    val prev1 = stepPrevious(currentDisplayIndex)
    val prev2 = prev1?.let(::stepPrevious)

    val resolvedIndices = listOf(prev2, prev1, currentDisplayIndex, next1, next2)
    val slots = resolvedIndices.map { idx -> if (idx != null && idx in displayOrder.indices) displayOrder[idx] else null }
    return ProcessionWindow(slots = slots, rebindKey = slots.map { it?.entryId })
}

/**
 * Outcome of a pager settle at a given page index, five-page procession.
 *
 * Pages 1/3 are the (renumbered) skip arms — the same guarded dispatch the
 * 3-page pager ran at pages 0/2. Pages 0/4 are NEW in the 5-page world (a
 * double-swipe during the settle-await window can reach them, which was
 * geometrically impossible at 3 pages): they get an
 * EXPLICIT [RubberBand] arm rather than falling through a `when` with no
 * matching branch, which would strand the pager off-center indefinitely.
 * Page 2 (center) is [None] — the pager is already home.
 *
 * [Recenter] is the re-assertion of a recenter
 * that a finger already dragging the pager refused: a skip is in flight, the
 * pager rests off centre, and the published queue has moved (a rebind is
 * pending). It dispatches nothing; it only returns the pager to centre.
 */
enum class SettleAction { SkipPrevious, SkipNext, RubberBand, Recenter, None }

/**
 * Pure settle-dispatch decision for `NowPlayingScreen`'s
 * `LaunchedEffect(pagerState.isScrollInProgress)`, widened from 3 pages (0/1/2)
 * to 5 (0/1/2/3/4), center 2. [skipInFlight] and [rebindPending] are REQUIRED
 * (no defaults): [skipInFlight] carries the exactly-once dispatch guard, and a
 * default of `false` would fail open and dispatch a second skip at any call
 * that forgot it.
 *
 * - [skipInFlight]: the dispatch latch (`skipDispatchedThisCycle`) is held. A FORCER.
 * - [rebindPending]: the staged quintuple differs from the derived one, i.e. the
 *   published queue has moved and the deferred rebind waits for the centre page.
 *   A DETECTOR; it detects that the queue moved, not that the skip was confirmed.
 *
 * The in-flight rows resolve before the page table, which is otherwise unchanged:
 *
 * | skipInFlight | page | rebindPending | action |
 * |---|---|---|---|
 * | true | not 2 | true | [SettleAction.Recenter] (a recenter refused by a drag is re-asserted at rest) |
 * | true | not 2 | false | [SettleAction.None] (exactly-once guard: no second dispatch) |
 * | true | 2 | (any) | [SettleAction.None] |
 * | false | (any) | (any) | the page table below |
 *
 * The repeat-one dispatch-site snap in the SkipNext arm is decided in the
 * screen, outside this table; it is not a row here.
 *
 * | page | condition | action |
 * |---|---|---|
 * | 1 | `hasPrev && sessionActive` | [SettleAction.SkipPrevious] |
 * | 1 | else | [SettleAction.RubberBand] (guard preserved — no prev / no session) |
 * | 3 | `hasNext && sessionActive` | [SettleAction.SkipNext] |
 * | 3 | else | [SettleAction.RubberBand] (guard preserved — no next / no session) |
 * | 0, 4 | (any) | [SettleAction.RubberBand] (the stranding hazard; explicit, not a guard-gated arm — a 5-page pager should NEVER dispatch a skip from an outer slot, only recenter) |
 * | 2 | (any) | [SettleAction.None] — already home |
 * | anything else | (any) | [SettleAction.RubberBand] (defensive default — unreachable for a correctly-configured 5-page `rememberPagerState`, kept exhaustive-safe rather than throwing) |
 */
fun settleAction(
    page: Int,
    hasPrev: Boolean,
    hasNext: Boolean,
    sessionActive: Boolean,
    skipInFlight: Boolean,
    rebindPending: Boolean,
): SettleAction =
    when {
        skipInFlight && page != PROCESSION_CENTER_PAGE && rebindPending -> SettleAction.Recenter
        skipInFlight -> SettleAction.None
        page == 1 -> if (hasPrev && sessionActive) SettleAction.SkipPrevious else SettleAction.RubberBand
        page == 3 -> if (hasNext && sessionActive) SettleAction.SkipNext else SettleAction.RubberBand
        page == 0 || page == 4 -> SettleAction.RubberBand
        page == PROCESSION_CENTER_PAGE -> SettleAction.None
        else -> SettleAction.RubberBand
    }

// Queue-open art clamp: recede baseline plus a DERIVED squat clamp. The art concedes
// EXACTLY what the queue rail needs — never tuned, never more than necessary.

/**
 * Floor — a pathological (very tall) queue rail can never shrink
 * the queue-open art below this scale. Tunable named constant, not a
 * magic inline literal at any call site.
 */
const val QUEUE_OPEN_ART_SCALE_FLOOR = 0.35f

/**
 * Named margin, in dp, between the queue-open art's shrunk bottom edge and the
 * queue rail's top edge — the clamp frees `railHeightDp + marginDp`, not a
 * bare `railHeightDp`, so the rail never renders flush against the art.
 * Tunable named constant.
 */
const val QUEUE_OPEN_RAIL_MARGIN_DP = 8f

/** The pre-clamp queue-open art scale ceiling — [queueOpenArtScale] never exceeds this. */
const val QUEUE_OPEN_ART_SCALE_CEILING = 0.55f

/**
 * Lever D — the absolute never-erased minimum, in dp, that the queue-open art may
 * shrink to on a TABLET-LANDSCAPE canvas. Replaces the flat
 * [QUEUE_OPEN_ART_SCALE_FLOOR] there: on the squat cells (1024×640 at either nav
 * mode; 841×673 3-button) the fixed 0.35 floor would override the derivation and
 * leave the rail overlapping the art by 2–24dp — a cut-off. Tunable named constant.
 */
const val LANDSCAPE_QUEUE_OPEN_ART_MIN_DP = 24f

/**
 * Lever D — the tablet-landscape queue-open clamp floor, DERIVED from
 * [LANDSCAPE_QUEUE_OPEN_ART_MIN_DP] so [queueOpenArtScale]'s own derivation
 * (`s = 1 − (rail + margin) / honestArtDp`) is allowed to run as far as the rail
 * needs, bounded only by "the art is never smaller than the minimum". Capped at
 * [QUEUE_OPEN_ART_SCALE_FLOOR] so a roomy cell can never receive a HIGHER floor
 * than the flat floor (Lever D only ever releases; it never binds where 0.35 did not).
 *
 * Arithmetic at the matrix cells the flat floor bound (rail 108 + margin 8 = 116).
 * These figures predate the 1.0 artwork ceiling and the 8dp art gap: they illustrate the
 * method, not current figures.
 *  - 1024×640 gesture, `honestArtDp=166`: floor 24/166=0.145; derived 0.301 wins →
 *    freed 116, art 50dp, rail clear (vs 8dp overlap at 0.35).
 *  - 1024×640 3-button, `honestArtDp=142`: floor 24/142=0.169; derived 0.183 wins →
 *    freed 116, art 26dp, rail clear (vs 24dp overlap).
 *  - 841×673 3-button, `honestArtDp=175`: floor 0.137; derived 0.337 wins (vs 2dp overlap).
 * A cell squatter than 1024×640 3-button lands on the minimum and overlaps again;
 * the matrix has no such cell.
 *
 * The caller passes this ONLY when `ResolvedBudget.tabletLandscape` is true
 * (`NowPlayingBudget.kt` — the composite predicate Levers A/B/C were solved under,
 * surfaced on the budget); every other landscape call passes
 * [QUEUE_OPEN_ART_SCALE_FLOOR] verbatim, and portrait never calls
 * [queueOpenArtScale] at all.
 */
fun tabletLandscapeQueueOpenArtScaleFloor(honestArtDp: Float): Float =
    if (honestArtDp <= 0f) QUEUE_OPEN_ART_SCALE_FLOOR
    else (LANDSCAPE_QUEUE_OPEN_ART_MIN_DP / honestArtDp).coerceAtMost(QUEUE_OPEN_ART_SCALE_FLOOR)

/**
 * Derived queue-open art scale — a recede baseline plus a derived squat clamp.
 * The fixed [QUEUE_OPEN_ART_SCALE_CEILING]
 * (0.55) is the ceiling and stays INERT wherever it
 * already frees enough room for the queue rail beneath the shrunk art
 * (1280×800: the ceiling clears with ~57dp to spare).
 * At a squat aspect where the ceiling would leave the rail colliding with the
 * art (1280×650: the ceiling alone leaves the
 * rail ~10.4dp INTO the art), this function derives the minimum shrink that
 * clears the rail instead — the art concedes exactly `railHeightDp +
 * [QUEUE_OPEN_RAIL_MARGIN_DP]`, no more. Floored at [QUEUE_OPEN_ART_SCALE_FLOOR]
 * so a pathological rail can never erase the art entirely.
 *
 * **Derivation:** the freed gap at scale `s` is `honestArtDp * (1 - s)` —
 * a top-anchored scale (`TransformOrigin(0.5f, 0f)`) leaves the art's top edge
 * fixed and raises its bottom edge by exactly `height * (1 - s)`, so the whole
 * shrink converts to free space beneath the art.
 * Requiring `honestArtDp * (1 - s) >= railHeightDp + marginDp` and solving for
 * the SMALLEST such `s` (maximum art size that still clears the rail) gives
 * `s = 1 - (railHeightDp + marginDp) / honestArtDp`.
 *
 * **Floor (Lever D):** the fixed
 * [QUEUE_OPEN_ART_SCALE_FLOOR] would reintroduce the overlap on squat
 * tablet-landscape cells (the derivation wants 0.30 at 1024×640; the floor
 * would override it). The caller passes [tabletLandscapeQueueOpenArtScaleFloor]
 * when `ResolvedBudget.tabletLandscape` is true and the constant verbatim
 * elsewhere — see that function's KDoc for the per-cell arithmetic.
 *
 * **Numeric witnesses (predate the 1.0 artwork ceiling and the 8dp art gap: they illustrate
 * the method, not current figures; contentWidthDp=1224,
 * railHeightDp≈108 — see [queueOpenRailHeightDp]):**
 *  - 1280×800 (`honestArtDp=367.0`): `1 - (108+8)/367 = 0.684` →
 *    `coerceIn(0.35, 0.55) = 0.55` — CLAMP INERT, the fixed value
 *    (the ceiling is not the binding constraint here).
 *  - 1280×650 squat (`honestArtDp=217.0`): `1 - (108+8)/217 = 0.465` →
 *    `coerceIn(0.35, 0.55) = 0.465` — the art concedes to ~0.465 instead of
 *    0.55, freeing exactly `217 × (1-0.465) ≈ 116dp = railHeightDp(108) +
 *    marginDp(8)`, closing the squat-geometry collision.
 *
 * Portrait/narrow mode does NOT call this function — `NowPlayingScreen.kt`'s
 * wiring keeps the LITERAL `0.55f` there (byte-identity; portrait's
 * queue-open geometry never collides, so there is nothing for the clamp to
 * derive against — reusing this function there would be a needless behavior
 * change).
 */
fun queueOpenArtScale(
    honestArtDp: Float,
    railHeightDp: Float,
    marginDp: Float = QUEUE_OPEN_RAIL_MARGIN_DP,
    floor: Float = QUEUE_OPEN_ART_SCALE_FLOOR,
    ceiling: Float = QUEUE_OPEN_ART_SCALE_CEILING,
): Float {
    if (honestArtDp <= 0f) return floor
    val derivedScale = 1f - (railHeightDp + marginDp) / honestArtDp
    return derivedScale.coerceIn(floor, ceiling)
}

/**
 * Conservative (two-line, worst-case) estimate of `QueueRail`'s own intrinsic
 * height in dp — thumbnail (`queueThumbnailWidthDp - 8`, `QueueRail.kt:426`) +
 * 4dp spacer (`QueueRail.kt:480`) + TWO label-line heights (`QueueRail.kt:482-505`
 * — title always renders; artist renders whenever [OneFilePlaybackRequest.artist]
 * is present). Assuming both lines (the taller case) is the SAFE direction: an
 * actual no-artist rail item is shorter than this estimate, so
 * [queueOpenArtScale] never under-shrinks the art relative to what a real,
 * possibly-taller rail item would need — it may over-shrink by at most one
 * label-line's worth on an all-titles-no-artist queue, never under-shrink.
 *
 * Pure function of [QueueRail]'s own known layout constants and the caller's
 * measured `labelLineHeightDp` (from `MaterialTheme.typography.labelSmall.lineHeight`,
 * the SAME style `QueueRailItem`'s title/artist `Text`s use) — no Compose
 * dependency here; the caller supplies the one Compose-derived input.
 */
fun queueOpenRailHeightDp(queueThumbnailWidthDp: Float, labelLineHeightDp: Float): Float =
    (queueThumbnailWidthDp - 8f) + 4f + labelLineHeightDp * 2f
