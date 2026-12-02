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

import androidx.compose.ui.text.font.FontWeight
import com.voxmachinaaudio.player.ui.util.TOUCH_FLOOR_DP

/**
 * Every tunable of the verse band, in one place, so that tuning changes
 * figures here and nowhere else. Every constant here is a production figure; the harness's
 * eye-only comparisons (the lighter plateau, the prior glyph sizes) live beside the harness in
 * [VerseHarnessComparisons], read behind [VerseDebugConfig.HARNESS] only, so a release carries
 * nothing of them. Nothing below is ratified;
 * every value is a start value judged by
 * eye, on the moving harness ([VerseHarnessFrame]), never on a still.
 *
 * `internal`, not `private`: the band, the host, the reducer and the pure math each live in a
 * file of their own and all read these, and a file-private object could be read by only one of
 * them. It is the ONE object: no second home for a figure exists anywhere in `ui/verse/`.
 *
 * The dwell and ceiling are defaulted here ([DWELL_MS], [CEILING_MS]) and supplied to the machine
 * through [VerseContext], where they stay overridable: they are START values, to be ratified
 * on device.
 */
internal object VerseTuning {


    /**
     * `MatteBlack` plateau alpha across the whole verse viewport. **Derivation:** the text is
     * `SoftWhite` (0xF5F5F5, relative luminance about 0.913) over the worst substrate, pure white.
     * Compositing `MatteBlack` (0x050505) at 0.58 over white gives a backdrop channel of
     * 255 * 0.42 + 5 * 0.58, exactly 110/255, relative luminance about 0.156, so the contrast is
     * (0.913 + 0.05) / (0.156 + 0.05), about 4.68:1 (hand-figured and
     * recomputed by script). The 4.5:1 knife-edge lies at about 0.57
     * (about 4.51:1), so 0.58 clears the floor by 0.18 and no lower value may be tried without a
     * recomputation. 0.52 (backdrop channel 125, about 3.78:1) **fails on a white cover**: [VerseHarnessComparisons.PICK_LIGHT_PLATEAU_ALPHA] keeps it on the
     * harness only so the plateau can be confirmed by name. **Bucket-invariant:** contrast is a
     * function of the substrate and the text, never of the screen class, so no `VoxDimensions`
     * field is involved.
     */
    const val SCRIM_PLATEAU_ALPHA: Float = 0.58f

    /**
     * Height of the scrim's top ramp above the viewport, in dp: 36, eased, symmetric with the
     * bottom (the long preset). It runs up through the
     * vacated timestamp row. Measured (differential, verse hidden against
     * shown): at Compact the ramp's outer edge (host top less 36dp) is the seek track's last
     * row, so the track is untouched and the first darkening there is 0.4 percent (1 percent two
     * rows below it); at Compact-Short the track lies 29 to 32dp above the host top, inside the
     * ramp's faint tail, and its rows are darkened 2 to 7 percent.
     */
    const val SCRIM_TOP_RAMP_DP: Float = 36f

    /**
     * Height of the scrim's bottom ramp below the viewport, in dp: 36, equal to the top. It
     * lawfully draws **below the host**: the host ends 16dp above the canvas (the Column's own
     * pad), and the ramp's remainder falls in the navigation bar's reserved footprint (alpha 0
     * and pointer-swallowed while collapsed), still on the screen, never off the canvas.
     * `NowPlayingVerseHostComposeTest.scrim_doesNotBleedOutsideTheCanvas` states the lawful
     * region: the host's horizontal extent, from [SCRIM_TOP_RAMP_DP] above the host to this
     * far below it.
     */
    const val SCRIM_BOTTOM_RAMP_DP: Float = 36f

    /**
     * Stops emitted per ramp along the smoothstep curve `alpha = plateau * (3t^2 - 2t^3)`. The
     * piecewise-linear approximation errs by at most `(1/N)^2 / 8 * 6`, about 1.2 percent of the
     * plateau at N = 8, below the eye's banding threshold at these heights.
     */
    const val SCRIM_RAMP_STOPS: Int = 8


    /**
     * Line pitch as a multiple of the font size: one ratio. 22.0dp at 16sp, 23.4dp at 17sp. The
     * font size itself is `bodyLarge.fontSize + voxDims.artistNameDeltaSp`, never a literal, so
     * the pitch follows the bucket table (delta 0 on Compact and Regular, +1 on Large and the
     * tablets).
     */
    const val PITCH_RATIO: Float = 1.375f

    /** The active group's weight; the others rest at [REST_WEIGHT]. A weight swap can re-wrap a line. */
    val ACTIVE_WEIGHT: FontWeight = FontWeight.SemiBold

    /** The weight of every line outside the active group (and of every UNSYNCED line). */
    val REST_WEIGHT: FontWeight = FontWeight.Medium


    /** Floor alpha while the column tracks position: low, so only the falloff shows. */
    const val TRACKING_FLOOR_ALPHA: Float = 0f

    /** Floor alpha while the listener has paused tracking: legible, so a scrolled-away "now" is still findable. */
    const val PAUSED_FLOOR_ALPHA: Float = 0.45f

    /** Uniform alpha of every line of an UNSYNCED text (the contrast target binds all of them). */
    const val UNSYNCED_ALPHA: Float = 1f

    /**
     * The edge fade: the full depth of the edge zone, at the top and at the bottom of
     * the window, over which the text of a line the window's edge CUTS fades to nothing at that
     * edge. It is a mask on the PIXELS, keyed on their distance from the edge, never on the line:
     * a row of text deeper inside than this is drawn exactly at its rest or falloff alpha
     * whatever its logical line does at the edge, and a cut line still reads as cut (fading, never
     * gone), so the "more below" cue stands. The zone deepens with the cut, from nothing at the
     * instant a line crosses the edge to this depth once it has crossed by this much, so a whole
     * line standing flush at the edge is untouched and a line sliding out never pops. The active
     * group is exempt. 16dp is the start value; the one knob of the fade: [VerseAlpha.edgeZones]
     * has no second one.
     */
    const val EDGE_FADE_DP: Float = 16f

    /**
     * Falloff by distance in logical lines from the active group, index 0 being the active line
     * itself. Distances past the end of a list fall to 0 (the floor then governs).
     */
    val FALLOFF_PREVIOUS: List<Float> = listOf(1f, 0.50f, 0.30f)
    val FALLOFF_NEXT: List<Float> = listOf(1f, 0.50f, 0.30f)

    /**
     * Asymmetric falloff on Compact and Compact-Short: the window holds only 1.5 to 2.1
     * logical lines, so emphasis leans to the next line, not the previous.
     */
    val FALLOFF_PREVIOUS_COMPACT: List<Float> = listOf(1f, 0.30f)
    val FALLOFF_NEXT_COMPACT: List<Float> = listOf(1f, 0.55f, 0.35f)


    /** A fling is bounded to `max(one viewport, FLING_BOUND_LINES logical lines)`; N = 8 start. */
    const val FLING_BOUND_LINES: Int = 8

    /** A seek that jumps many lines does a bounded glide: jump to within this many lines, glide the rest. */
    const val GLIDE_JUMP_LINES: Int = 3


    /** Dwell: how long a settled, scrolled-away column waits before it arms the return. */
    const val DWELL_MS: Long = 4_000L

    /** Ceiling: the longest the return may be deferred from settle, across a long instrumental. */
    const val CEILING_MS: Long = 15_000L


    /** A SYNCED text composes at this many rows or more. */
    const val MIN_ROWS_SYNCED: Int = 3

    /**
     * An UNSYNCED text composes at this many rows or more. The figure is 3: the 3-row strip
     * composes on Compact-Short (69.6dp) and both tablet-landscape cells (84dp). Rows are
     * discrete, so the figure reaches EVERY 3-row zone, not only those: Compact-Short, both
     * tablets, and the Regular and Large Tier-2 worst cases (78 and 82dp, 3.5 and 3.7 rows;
     * 84 and 92dp, 3.6 and 3.9 rows). A cell-named carve-out is not expressible in rows.
     * Raising it to 4 would withhold UNSYNCED on all of them, so it is not a tuning knob.
     */
    const val MIN_ROWS_UNSYNCED: Int = 3


    /**
     * Width of each side gutter while the verse is shown: a bucket-invariant sentinel
     * (`registry.S1`: it is a control gutter, not a spacing step), reserved on BOTH sides and on
     * every cell, whether or not a swap exists, so lines never reflow between tracks.
     */
    const val GUTTER_DP: Float = 40f

    /**
     * The verse control's glyph, in dp. 20dp matches the collapse chevron's glyph (`NowPlayingScreen.CollapseChevron`, a
     * 20dp icon), the one control that shares the screen with the verse. The band's companions
     * are 16sp text (cap height about 11.5dp) and that 20dp chevron; the 32dp transport icons
     * are gone while the verse shows, so they are not the yardstick. The button is
     * [CONTROL_TOUCH_DP] (`registry.B2`) and keeps its default footprint whatever the glyph.
     */
    const val TOGGLE_GLYPH_DP: Float = 20f

    /**
     * The swap's circular-arrows glyph, in dp: smaller than [TOGGLE_GLYPH_DP] because it heads a
     * stack. Hand-figure of the stack: 18 + 2 x (a 10sp line, about 13dp) is about 44dp, which
     * fits the 69.6dp cell (Compact-Short, the tightest) with about 12dp above and below.
     */
    const val SWAP_GLYPH_DP: Float = 18f

    /**
     * The two source names' size, in sp. The names are the stack's
     * smallest type; 10sp keeps three entries (glyph, LRC, Tag) inside the cell.
     */
    const val SWAP_NAME_SP: Float = 10f

    /**
     * The touch footprint of the verse control and of the swap column: the house floor
     * ([TOUCH_FLOOR_DP], 48dp), reused, never restated.
     */
    const val CONTROL_TOUCH_DP: Float = TOUCH_FLOOR_DP

    /**
     * How far the touch footprint overhangs the gutter on the side facing the text: a 48dp
     * footprint centred in a 40dp gutter overhangs 4dp each way. Derived, never a literal.
     */
    const val GUTTER_OVERHANG_DP: Float = (CONTROL_TOUCH_DP - GUTTER_DP) / 2f

    /** The app's off-but-present level (Shuffle/Repeat off): `SoftWhite` at this alpha. */
    const val CONTROL_OFF_ALPHA: Float = 0.35f

    /** The swap's circular-arrows glyph: always legible (it is the control), brighter than the off level. */
    const val SWAP_GLYPH_ALPHA: Float = 0.70f

    /**
     * Every fade the band and its chrome run: the band's fade when the verse is toggled, the
     * scrim's, the floor-alpha animation between tracking and paused, and the 200 ms arrival and
     * exit of the control and lines when the carrier answers. A snap under reduce-motion.
     */
    const val BAND_FADE_MS: Int = 200
}
