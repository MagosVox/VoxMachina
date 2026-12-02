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

package com.voxmachinaaudio.player.ui.verse

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import com.voxmachinaaudio.player.data.lyrics.LrcParser
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.Lyrics

/*
 * The pure model of the verse band. Nothing in this file
 * touches Compose UI; every function is JVM-testable (VerseModelTest).
 */

/** `LyricRead` state for the displayed `trackKey` (composition table). */
enum class VerseCarrierState { Absent, Undetermined, Present }

/** The substrate behind the band. [AMBIENT] is the real ambient layer; the rest are harness stand-ins. */
internal enum class VerseSubstrate { AMBIENT, NEAR_WHITE, SATURATED_YELLOW, BUSY }

/**
 * Everything the band needs from outside `NowPlayingScreen`: the production seam, and nothing
 * else. (Public, with [VerseCarrierState], only because `NowPlayingScreen` is a public function
 * and Kotlin forbids a public signature from naming an internal type; everything else in
 * `ui/verse/` is internal.) This interface is the seam. It has two implementers: the debug
 * harness ([VerseHarnessFrame], supplied as `NowPlayingScreen(verse = ...)`), and the
 * ViewModel-backed `NowPlayingVerseFeed` (`ui/screens`) the standalone screen builds for itself
 * when no feed is supplied; the embedded pane gets none. Nothing in `ui/verse/` names the ViewModel.
 * Harness-only knobs (substrate stand-in, reduce-motion override,
 * the forced legibility floor, the geometry and machine sinks) are NOT here: they travel in
 * [VerseHarnessOptions] through a CompositionLocal that is null in production.
 *
 * Properties are read in composition by the host and must be backed by snapshot state.
 */
@Stable
interface VerseFeed {
    /** The displayed track's key; a change re-creates the leaf at its first line (the track-change seam). */
    val trackKey: String

    /** The carrier state for [trackKey]. */
    val carrier: VerseCarrierState

    /**
     * The read record. **The feed's obligation:** it is null unless [carrier] is
     * [VerseCarrierState.Present]; the host trusts this null-ness and does not re-check the carrier.
     */
    val read: LyricRead?

    /** `isVerseShown`: the listener's sticky choice. */
    val isVerseShown: Boolean

    /** `lyricAltShown`: the per-track source-swap choice. */
    val lyricAltShown: Boolean

    /** The playback position the verse tracks, in ms (the harness drives it from a fixture clock). */
    val positionMs: Long

    /** Incremented when the seek bar releases a seek or tap-seeks: the `SeekReleased` event. */
    val seekReleaseCount: Int

    fun onToggleVerse()
    fun onToggleAlt()
}

/**
 * The debug harness's side channel into the host and leaf: a CompositionLocal that is **null in
 * production** (see [LocalVerseHarnessOptions]), so none of this exists on the production seam.
 */
internal interface VerseHarnessOptions {
    /** The substrate stand-in to draw behind everything; [VerseSubstrate.AMBIENT] draws nothing. */
    val substrate: VerseSubstrate

    /**
     * The scrim preset to draw; `null` reads the production constant of [VerseTuning]. Read behind
     * [VerseDebugConfig.HARNESS] only ([VerseHarnessComparisons]): a release never asks.
     */
    val scrimPreset: VerseScrimPreset?

    /** The control-glyph sizes to draw; `null` reads the production constants of [VerseTuning]. Read as [scrimPreset] is. */
    val glyphScale: VerseGlyphScale?

    /**
     * Test-only: when true the band draws every line at its rest alpha, with no edge fade, so a
     * host row can capture the band with and without the fade and prove the lines wholly inside the
     * window pixel-identical. Production has no options, so it always fades.
     */
    val edgeFadeOff: Boolean get() = false

    /** When non-null, overrides the system reduce-motion read. */
    val reduceMotionOverride: Boolean?

    /**
     * Harness only: when non-null, forces the legibility floor (in rows) for BOTH kinds of text,
     * so the withheld path can be SEEN. The real
     * floors stay [VerseTuning.MIN_ROWS_SYNCED] / [VerseTuning.MIN_ROWS_UNSYNCED].
     */
    val minRowsOverride: Int?

    /** The host reports its geometry each time it changes, once it has measured (harness readout). */
    fun onGeometry(geometry: VerseGeometry)

    /** The leaf reports its machine on creation and `null` on disposal (harness readout of phase and timers). */
    fun onMachine(machine: VerseMachine?)

    /**
     * A recomposition of the named site ran (the overlay shell, the band slot, the band, the band content).
     * Test-only witness of which scopes a position tick reaches; called from the composition body, so a
     * production run, which has no options, pays nothing.
     */
    fun onRecompose(site: String) = Unit

    /**
     * The arrival alpha (0..1) the band's incoming text is drawn at, reported once per frame it changes while the
     * text is composed: the first value after a sticky advance is below 1 (the text fades in) unless
     * reduce-motion. Test-only witness; the host reads the animated value in composition ONLY when options exist,
     * so a production run, which has none, keeps the fade a draw-phase read.
     */
    fun onBandArrival(alpha: Float) = Unit
}

/** Null everywhere except under [VerseHarnessFrame]. */
internal val LocalVerseHarnessOptions = staticCompositionLocalOf<VerseHarnessOptions?> { null }

/** What the host measured about its zone, for the harness readout. */
internal data class VerseGeometry(
    val zoneHeightDp: Float,
    val hostWidthDp: Float,
    val textWidthDp: Float,
    val fontSizeSp: Float,
    val pitchDp: Float,
    val rows: Int,
    val subLegible: Boolean,
    val composition: VerseComposition,
)

/** What the composition table composes. */
internal data class VerseComposition(
    val control: Boolean,
    val band: Boolean,
    val swap: Boolean,
) {
    companion object {
        val NONE = VerseComposition(control = false, band = false, swap = false)

        /**
         * **The composition table, stated once, in code.**
         *
         * - control: `embeddedAwareCollapsed AND NOT subLegible AND (Present OR (isVerseShown AND
         *   Undetermined))`, so a lyricless track in bare ambient never flashes the control
         *   during its read;
         * - band: control AND `isVerseShown` (chrome holds through `Undetermined` while shown);
         * - swap: band AND `alternatePresent`.
         *
         * `embeddedAwareCollapsed` is the immediate boolean (`!embedded && isCollapsed`), never
         * the animated `transportAlpha`. In the embedded pane it is `false`, so nothing composes.
         */
        fun resolve(
            embeddedAwareCollapsed: Boolean,
            carrier: VerseCarrierState,
            isVerseShown: Boolean,
            subLegible: Boolean,
            alternatePresent: Boolean,
        ): VerseComposition {
            val control = embeddedAwareCollapsed && !subLegible &&
                (carrier == VerseCarrierState.Present ||
                    (isVerseShown && carrier == VerseCarrierState.Undetermined))
            val band = control && isVerseShown
            val swap = band && alternatePresent
            return VerseComposition(control, band, swap)
        }
    }
}

/** The legibility floor, in rows. */
internal object VerseLegibility {

    /** `floor(hostHeight / pitch)`, with a hair of tolerance so an exact multiple is not lost to float error. */
    fun rows(hostHeightDp: Float, pitchDp: Float): Int =
        if (pitchDp <= 0f) 0 else kotlin.math.floor(hostHeightDp / pitchDp + 1e-3f).toInt()

    /**
     * Sub-legible when rows < [VerseTuning.MIN_ROWS_SYNCED] (3) or, for an UNSYNCED text, rows <
     * [VerseTuning.MIN_ROWS_UNSYNCED] (3 for both kinds of text). A
     * `null` [lyrics] (the read has not answered) uses the SYNCED figure so chrome held through
     * `Undetermined` is not withheld by a text that has not arrived. [forcedFloor], when
     * non-null, replaces both figures (the harness's withheld-path override only).
     *
     * The predicate keys on the host height from `ResolvedBudget` and **not on
     * `deficitWarning`**: Compact-Short is a Tier-3 deficit cell AND its 3-row
     * strip composes, so keying on the flag would withhold a cell that must compose. The
     * deficit already shows in the zone height (the play button is scaled to 0.60).
     */
    fun isSubLegible(rows: Int, lyrics: Lyrics?, forcedFloor: Int? = null): Boolean = when {
        forcedFloor != null -> rows < forcedFloor
        lyrics is Lyrics.Unsynced -> rows < VerseTuning.MIN_ROWS_UNSYNCED
        else -> rows < VerseTuning.MIN_ROWS_SYNCED
    }

    /**
     * Line pitch in dp: `fontSize * PITCH_RATIO`, where fontSize = bodyLarge size + the bucket
     * delta. **Geometric Canon Amendment V:** the sp value is read as dp, which is lawful only
     * because font scale is pinned at 1.0 (the Engine accommodates no OS font-scale lever); were
     * the pin ever lifted, the pitch and the rows counted in it would have to be re-derived.
     */
    fun pitchDp(bodyLargeSizeSp: Float, artistNameDeltaSp: Int): Float =
        (bodyLargeSizeSp + artistNameDeltaSp) * VerseTuning.PITCH_RATIO
}

/**
 * The active line over a SYNCED text, found on **effective** times
 * (`max(0, timeMs + offsetMs)`, [LrcParser.effectiveTimeMs]; the offset is applied here, once,
 * and nowhere else). Lines sharing one effective time are one event (the original + translation
 * pair): all active together, the group centred as a whole (top-aligned at its first line when
 * it is taller than the viewport).
 *
 * This is the one place the active-line rule lives; the band consumes it with the hoisted position
 * rather than writing a second search.
 */
internal class VerseTimeline(val lyrics: Lyrics.Synced) {
    private val effective = LongArray(lyrics.lines.size) {
        LrcParser.effectiveTimeMs(lyrics.lines[it].timeMs ?: 0L, lyrics.offsetMs)
    }

    /** The first line of the active event at [positionMs], or [NO_ACTIVE] before the first stamp. */
    fun activeFirst(positionMs: Long): Int {
        var lo = 0
        var hi = effective.size - 1
        var found = NO_ACTIVE
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (effective[mid] <= positionMs) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (found == NO_ACTIVE) return NO_ACTIVE
        while (found > 0 && effective[found - 1] == effective[found]) found--
        return found
    }

    /** The last line of the event whose first line is [first]. */
    fun groupLast(first: Int): Int {
        if (first < 0) return first
        var last = first
        while (last + 1 < effective.size && effective[last + 1] == effective[first]) last++
        return last
    }

    companion object {
        const val NO_ACTIVE = -1
    }
}

/** How the column is lit (`alpha = max(floor(mode), falloff(|i - active|))`). */
internal enum class VerseAlphaMode { TRACKING, PAUSED, STATIC }

internal object VerseAlpha {

    /** The floor of [mode]: low while tracking, legible while paused, irrelevant for STATIC. */
    fun floor(mode: VerseAlphaMode): Float = when (mode) {
        VerseAlphaMode.PAUSED -> VerseTuning.PAUSED_FLOOR_ALPHA
        else -> VerseTuning.TRACKING_FLOOR_ALPHA
    }

    /**
     * The falloff of logical line [index] given the active group `[activeFirst, activeLast]`
     * (`activeFirst == NO_ACTIVE` before the first stamp: line 0 then sits one step "next" of a
     * virtual active line, so it carries the near-line falloff). Distance is in logical lines,
     * never in a fraction of the viewport.
     */
    fun falloff(index: Int, activeFirst: Int, activeLast: Int, compactAsymmetric: Boolean): Float {
        val previous = if (compactAsymmetric) VerseTuning.FALLOFF_PREVIOUS_COMPACT else VerseTuning.FALLOFF_PREVIOUS
        val next = if (compactAsymmetric) VerseTuning.FALLOFF_NEXT_COMPACT else VerseTuning.FALLOFF_NEXT
        return when {
            activeFirst == VerseTimeline.NO_ACTIVE -> next.getOrElse(index + 1) { 0f }
            index in activeFirst..activeLast -> 1f
            index < activeFirst -> previous.getOrElse(activeFirst - index) { 0f }
            else -> next.getOrElse(index - activeLast) { 0f }
        }
    }

    /**
     * `alpha = max(floor, falloff)`; [VerseAlphaMode.STATIC] (UNSYNCED) is uniform. [floor] is
     * the floor as drawn: the band passes its ANIMATED floor (the value between
     * the floors of the two modes while the tween runs), so the tested rule is the shipped one.
     */
    fun alpha(
        index: Int,
        activeFirst: Int,
        activeLast: Int,
        floor: Float,
        mode: VerseAlphaMode,
        compactAsymmetric: Boolean,
    ): Float {
        if (mode == VerseAlphaMode.STATIC) return VerseTuning.UNSYNCED_ALPHA
        return maxOf(floor, falloff(index, activeFirst, activeLast, compactAsymmetric))
    }

    /**
     * The edge zones of a line outside the active group, in the line's OWN coordinates,
     * from where the last layout put it: [topPx] is the line's top inside the window (negative
     * above it), [heightPx] its height, [viewportPx] the window's, [fadePx] the zone's full depth
     * ([VerseTuning.EDGE_FADE_DP]). A zone exists only at an edge that CUTS the line (part of it
     * outside the window there), and its depth is the smaller of [fadePx] and the part cut off, so
     * it grows from nothing at the crossing instant (no pop as a line slides out) to [fadePx], and a
     * whole line flush at the edge has none. Each entry is the zone's overlap with the line,
     * `[from, to)`, and the mask the band draws over it is 0 at the window's edge ([EdgeZone.zeroY])
     * and 1 one depth inside ([EdgeZone.fullY]), by pixel, so the line's rows outside the zones are
     * not touched at all. A line with no zone (whole, or wholly outside the window) gets an empty
     * list: no mask, no layer, its pixels do not move. The band never calls this for the active
     * group: the current line is never dimmed by its own position. Pure arithmetic; the band reads
     * the layout.
     */
    fun edgeZones(topPx: Float, heightPx: Float, viewportPx: Float, fadePx: Float): List<EdgeZone> {
        if (heightPx <= 0f || fadePx <= 0f) return emptyList()
        val zones = ArrayList<EdgeZone>(2)
        val cutTop = -topPx
        if (cutTop > 0f) {
            val depth = minOf(fadePx, cutTop)
            val to = minOf(heightPx, cutTop + depth)
            if (to > cutTop) zones += EdgeZone(cutTop, to, zeroY = cutTop, fullY = cutTop + depth)
        }
        val cutBottom = topPx + heightPx - viewportPx
        if (cutBottom > 0f) {
            val depth = minOf(fadePx, cutBottom)
            val edgeY = viewportPx - topPx
            val from = maxOf(0f, edgeY - depth)
            if (edgeY > from) zones += EdgeZone(from, edgeY, zeroY = edgeY, fullY = edgeY - depth)
        }
        return zones
    }

    /** One edge zone's overlap with a line, `[from, to)` in the line's coordinates; the mask is 0 at [zeroY] and 1 at [fullY]. */
    data class EdgeZone(val from: Float, val to: Float, val zeroY: Float, val fullY: Float)
}

/** The source names the swap's readout shows: four characters or fewer. */
internal object VerseSourceNames {
    const val SIDECAR: String = "LRC"
    const val EMBEDDED: String = "Tag"

    fun of(carrier: LyricCarrier?): String = if (carrier == LyricCarrier.SIDECAR_LRC) SIDECAR else EMBEDDED
}
