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

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import kotlin.random.Random

/**
 * Codex-redaction text widget — copies the BP-fidelity-badge bit-flipping pattern found at
 * [NowPlayingScreen.kt:5448][com.voxmachinaaudio.player.ui.screens] and parameterizes it
 * for the Sanctum redaction surface.
 *
 * Two composables are provided:
 * - [RedactedTitleFlip]: continuous per-character substitution on a selected substring of a
 *   fixed title string. Two modes:
 *   - **Alpha mode (default):** random lowercase letter substitution at ~13 Hz (~12–16 Hz
 *     per-character interval). Designed for `titleSmall` scale, where the larger letterforms
 *     make the alphabet scramble read as chaotic glitch. No current call site uses it: every
 *     [RedactedTitleFlip] call in `CodexScreen` and `HeretikaScreen` passes `flipBinary = true`.
 *   - **Binary mode (`flipBinary = true`):** random 0/1 bit substitution at ~7–10 Hz
 *     (~100–160 ms per-character interval). Used for the Table of Contents reuse at
 *     `bodySmall` scale, where the tighter letterforms made the alphabet substitution read
 *     as a smooth alphabet scroll rather than glitch. Binary characters at a slower
 *     stuttery cadence sit visually closer to the entry body's [RedactedBinaryFlip].
 *   Both modes flip each character on an independent sub-interval (asynchronous,
 *   non-lockstep) to produce a multi-character scramble pattern rather than a uniform
 *   per-frame update.
 * - [RedactedBinaryFlip]: 4 s random-binary-noise / 1 s steady-phase cycle. Used for the
 *   272-bit body string in entry XXXIV pre-unlock. Hard-edge transitions between phases (no
 *   cross-fade — the abrupt switch is the "broken transmission" aesthetic). Uses
 *   [withFrameNanos] frame-loop, consistent with BitPerfectBadge.
 *
 * ## Lifecycle / battery
 * Both composables are driven by a [LaunchedEffect] with no explicit key. LazyColumn naturally
 * unmounts items scrolled far outside the viewport, so the [LaunchedEffect] cancels
 * automatically when the entry is not visible. No additional visibility-gating is needed —
 * documented here so future maintainers do not add redundant `onGloballyPositioned` logic.
 *
 * When `sanctumUnlocked = true`, neither composable is mounted (the caller renders static
 * text instead), so there is zero animation cost in the post-unlock path.
 */

// ---- Character-class helpers ----

/** Returns a random lowercase letter to substitute for [ch] (different character guaranteed). */
private fun randomLetter(ch: Char, rng: Random): Char {
    var result: Char
    do {
        result = ('a'.code + rng.nextInt(26)).toChar()
    } while (result == ch)
    return result
}

/** Returns a random binary character ('0' or '1') — no guard against repetition, since with
 *  only two values a "must be different" rule degenerates into deterministic toggle (which
 *  reads as a regular square wave rather than stuttery noise). Random per-tick selection at
 *  the per-character cadence is what makes the surface feel like bit-flipping. */
private fun randomBit(rng: Random): Char = if (rng.nextBoolean()) '1' else '0'

// ---- RedactedTitleFlip ----

/**
 * Renders [prefix] + a flipping region + [suffix] where every character in [flipTarget] is
 * independently replaced at an asynchronous per-character cadence (staggered so characters
 * do not flip in lockstep).
 *
 * Used for the pre-unlock Codex XXXIV title and for its sibling Table of Contents row.
 *
 * The flip logic mirrors [BitPerfectBadge][com.voxmachinaaudio.player.ui.screens.NowPlayingScreen]:
 * a [withFrameNanos] loop tracks per-character next-flip-nanos, selects a substitute
 * character on each fire (random lowercase letter in alpha mode, random 0/1 in binary mode),
 * and advances the timer by a random interval in [minIntervalMs, maxIntervalMs]. Asynchronous
 * per-character timing creates the crawling-static aesthetic at any point in time.
 *
 * @param prefix       Non-flipping leading string (chrome, rendered verbatim).
 * @param flipTarget   String whose characters flip continuously. In alpha mode the initial
 *                     display reflects this string; in binary mode the initial display is a
 *                     random bit per position (with `flipTarget` only providing the length).
 * @param suffix       Non-flipping trailing string (chrome, rendered verbatim).
 * @param color        Text color token.
 * @param style        Text style. Defaults to `titleSmall` for the Codex entry-title use site;
 *                     the Table of Contents reuse passes `bodySmall` (with TOC lineHeight /
 *                     letterSpacing) so the redacted row matches its sibling TOC entries.
 * @param flipBinary   When true, characters flip between '0' and '1' instead of random
 *                     lowercase letters. Default false. Default interval also slows
 *                     (~7–10 Hz vs ~12–16 Hz) when binary, so the flip reads as stuttery
 *                     bit-toggle rather than smooth scroll.
 *
 *                     **Binary mode forces `FontFamily.Monospace` on the ENTIRE resolved
 *                     style** — prefix, flipping region, and suffix all render in
 *                     monospace, NOT just the flip region. This is a DELIBERATE aesthetic
 *                     choice: the redacted row reads as a single
 *                     "data" register — prefix numeral, flipping noise, "+ +" chrome all in
 *                     monospace — reinforcing the corruption-signal aesthetic. Width-jitter
 *                     from differing '0' / '1' advance widths in proportional fonts is
 *                     eliminated as a side benefit; the primary intent is the unified data
 *                     register. A caller that passes `style` with their own `fontFamily`
 *                     while also setting `flipBinary = true` will have that family
 *                     OVERWRITTEN — binary-mode monospace is non-negotiable by design.
 * @param minIntervalMs Minimum ms between flips per character. Default 62 ms in alpha mode
 *                     (~16 Hz), 100 ms in binary mode (~10 Hz).
 * @param maxIntervalMs Maximum ms between flips per character. Default 83 ms in alpha mode
 *                     (~12 Hz), 160 ms in binary mode (~7 Hz).
 * @param frozen       Preview-seed param (the `initialAutoEqProfile`
 *                     precedent). Default `false` — every production call site is
 *                     byte-identical. When `true`, the per-character animation loop is
 *                     never launched and the initial character state is deterministic
 *                     (alpha mode: [flipTarget] verbatim, already deterministic by
 *                     construction; binary mode: a fixed `0`/`1` alternation by index
 *                     parity, replacing the otherwise-random initial bit draw) — so a
 *                     screenshot golden renders the same pixels on every run.
 */
@Composable
public fun RedactedTitleFlip(
    prefix: String,
    flipTarget: String,
    suffix: String,
    color: Color,
    modifier: Modifier = Modifier,
    style: TextStyle? = null,
    flipBinary: Boolean = false,
    minIntervalMs: Long = if (flipBinary) 100L else 62L,
    maxIntervalMs: Long = if (flipBinary) 160L else 83L,
    frozen: Boolean = false,
) {
    // Per-character display state — each position independently tracks its current displayed
    // char. Keyed on (flipTarget, flipBinary, frozen) so mode flip re-initializes cleanly.
    // Frozen + binary: deterministic 0/1-by-parity initial state (not a random draw) so the
    // very first frame is already reproducible, ahead of the loop-skip below.
    val displayed = remember(flipTarget, flipBinary, frozen) {
        Array(flipTarget.length) { i ->
            val initial = when {
                frozen && flipBinary -> if (i % 2 == 0) '0' else '1'
                flipBinary -> randomBit(Random.Default)
                else -> flipTarget[i]
            }
            mutableStateOf(initial)
        }
    }

    // Frozen (preview-seed): the animation loop is never launched at all — the
    // deterministic initial `displayed` state above is the only render, forever. Every
    // production caller defaults `frozen = false` and is therefore unaffected.
    if (!frozen) {
        // Keyed on (flipTarget, flipBinary): if flipTarget length ever changes while the
        // composable stays mounted, the existing coroutine's captured nextFlipNanos array
        // would desync from the re-remember()ed `displayed` array — either dead slots or
        // AIOOBE on indices past the new length.
        LaunchedEffect(flipTarget, flipBinary) {
            // Per-character next-flip timestamps (nanos). Staggered initial offsets spread the
            // first wave of flips across the first ~100 ms so characters don't all flip
            // simultaneously at t=0.
            val rng = Random.Default
            val nextFlipNanos = LongArray(flipTarget.length)
            val startNanos = withFrameNanos { it }
            for (i in flipTarget.length - 1 downTo 0) {
                // Stagger: each position's first flip is offset by i * ~12 ms (roughly one sub-frame)
                nextFlipNanos[i] = startNanos + i * 12_000_000L
            }

            while (true) {
                val now = withFrameNanos { it }
                for (i in flipTarget.indices) {
                    if (now >= nextFlipNanos[i]) {
                        displayed[i].value = if (flipBinary) {
                            randomBit(rng)
                        } else {
                            randomLetter(displayed[i].value, rng)
                        }
                        val intervalNanos =
                            (minIntervalMs + (rng.nextDouble() * (maxIntervalMs - minIntervalMs)).toLong()) * 1_000_000L
                        nextFlipNanos[i] = now + intervalNanos
                    }
                }
            }
        }
    }

    // Build the full string by concatenating prefix + flipping chars + suffix.
    // Recompose fires whenever any displayed[i].value changes — each is a separate State.
    //
    // Binary mode forces FontFamily.Monospace on the WHOLE Text (prefix + flip region +
    // suffix), not just the flipping chars. DELIBERATE — the redacted row reads as a single
    // "data" register; the numeral prefix and "+ +" chrome belong to the same corruption-signal
    // surface as the noise itself. Width-jitter from '0' vs '1'
    // advance-width differences in proportional fonts is eliminated as a side benefit.
    val baseStyle = style ?: MaterialTheme.typography.titleSmall
    val resolvedStyle = if (flipBinary) baseStyle.copy(fontFamily = FontFamily.Monospace) else baseStyle
    Text(
        text = buildString {
            append(prefix)
            for (i in flipTarget.indices) append(displayed[i].value)
            append(suffix)
        },
        style = resolvedStyle,
        color = color,
        modifier = modifier,
    )
}

// ---- RedactedBinaryFlip ----

/**
 * Renders a 272-bit ASCII-binary string with a cyclic noise/steady animation.
 *
 * **Cycle (5 s total):**
 * - 0:00 → 4:00 — **Noise phase:** every bit position displays a randomly-chosen 0 or 1,
 *   refreshing at ~9 Hz (~110 ms per frame-step). The display looks like random binary noise.
 * - 4:00 → 5:00 — **Steady phase:** displays [steadyMessage] verbatim, perfectly stable.
 * - Loop forever. Hard-edge transition at 4 s and 5 s (instant switch, no cross-fade).
 *
 * The "broken transmission" aesthetic is the abrupt state changes — pure noise snapping to
 * intelligible signal, then back.
 *
 * Uses a [withFrameNanos] frame-loop, consistent with BitPerfectBadge. The loop runs only
 * while this composable is mounted; LazyColumn unmounts it when scrolled off-screen.
 *
 * @param steadyMessage The exact binary string to display during the steady phase.
 *                      Must contain only '0', '1', and ' ' characters.
 * @param color         Text color token.
 */
@Composable
public fun RedactedBinaryFlip(
    steadyMessage: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    // State holding the currently-displayed text.
    var displayText by remember { mutableStateOf(steadyMessage) }

    // Precompute the total bit-position count (positions that can flip — 0 or 1 slots only).
    // Space characters at byte-boundary gaps are preserved verbatim in both phases.
    val bitPositions: IntArray = remember(steadyMessage) {
        steadyMessage.indices.filter { steadyMessage[it] != ' ' }.toIntArray()
    }

    LaunchedEffect(Unit) {
        val rng = Random.Default
        val noisePhaseDurationMs = 4_000L
        val cycleMs = 5_000L
        val noiseFrameIntervalMs = 111L // ~9 Hz

        val startNanos = withFrameNanos { it }
        var lastNoiseFrameNanos = startNanos

        while (true) {
            val now = withFrameNanos { it }
            val cycleMs_ = ((now - startNanos) / 1_000_000L) % cycleMs

            if (cycleMs_ < noisePhaseDurationMs) {
                // Noise phase: refresh at ~9 Hz
                if (now - lastNoiseFrameNanos >= noiseFrameIntervalMs * 1_000_000L) {
                    // Build a noise string that preserves space positions for readability.
                    val sb = StringBuilder(steadyMessage.length)
                    for (ch in steadyMessage) {
                        sb.append(if (ch == ' ') ' ' else if (rng.nextBoolean()) '1' else '0')
                    }
                    displayText = sb.toString()
                    lastNoiseFrameNanos = now
                }
            } else {
                // Steady phase: display the exact message.
                if (displayText != steadyMessage) {
                    displayText = steadyMessage
                }
            }
        }
    }

    val style = MaterialTheme.typography.bodySmall.copy(
        fontFamily = FontFamily.Monospace,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
    )

    Box(modifier = modifier, contentAlignment = Alignment.TopStart) {
        Text(
            text = displayText,
            style = style,
            color = color,
        )
    }
}
