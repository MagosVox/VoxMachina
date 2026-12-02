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

package com.voxmachinaaudio.player.share

import android.graphics.Canvas
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.FilamentCogPainter
import com.voxmachinaaudio.player.ui.components.FilamentGeometry
import com.voxmachinaaudio.player.ui.components.LuminousLight
import com.voxmachinaaudio.player.ui.components.LuminousVariant
import kotlin.math.sqrt

/**
 * One gear train laid down the whole stacked card.
 *
 * Page-width gears (each [FilamentGeometry] laid out for a [SIDE] square frame, so its near cog's tip diameter is
 * 0.98 of the page width) stand one after another down the STACKED height of the pages (the cumulative page tops),
 * so stacked pages join exactly and each page shows its own stretch. Gear 0 is centred on the page, gear 1 stands
 * [SIDE_OFFSET] to the right of centre, gear 2 is centred again, gear 3 stands to the left, and so on: the
 * centres of neighbours are [SIDE_OFFSET] apart across and [pitch] down, where the distance between them is the
 * rims' mesh distance (tip radius plus root radius). Gear 0's centre is half a frame down, so a one-page card
 * shows one whole gear.
 *
 * The metal is rendered once by the caller ([com.voxmachinaaudio.player.ui.components.CogMetalRenderer])
 * at [METAL_LONG_PX]; the [FilamentCogPainter] scales it by `fit = SIDE / METAL_LONG_PX` = 2. Drawing
 * allocates no bitmap and renders no metal: it is canvas draws only. The light is paintBackdrop's: one stock
 * [LuminousLight] in the FILAMENT_COG variant, never ticked, default palette (no cover).
 */
internal class SanctumGearTrain(private val metal: CogMetal) {
    private val geometry = FilamentGeometry().apply { layout(SIDE, SIDE, SHARE_CARD_DENSITY) }
    private val light = LuminousLight().apply {
        selectVariant(LuminousVariant.FILAMENT_COG)
        colours.setTargets(null)
        colours.step(ShareWitnessRenderer.PALETTE_SNAP_S)
    }
    private val painter = FilamentCogPainter()

    /** The rims' mesh distance, and the vertical pitch it leaves between neighbouring centres. */
    private val mesh = geometry.rTip + geometry.rRoot
    private val pitch = sqrt(mesh * mesh - SIDE_OFFSET * SIDE_OFFSET)

    private fun centreX(k: Int): Float = SIDE / 2f + when {
        k % 2 == 0 -> 0f
        k % 4 == 1 -> SIDE_OFFSET
        else -> -SIDE_OFFSET
    }

    private fun centreY(k: Int): Float = SIDE / 2f + k * pitch

    /**
     * Draws the window of the train that falls on the page whose stacked top is [pageTop] and whose height is
     * [pageHeight], clipped to the page. Far cogs stand on every second gear (the centred ones), under all near cogs.
     */
    fun draw(canvas: Canvas, width: Int, pageTop: Int, pageHeight: Int) {
        canvas.save()
        canvas.clipRect(0, 0, width, pageHeight)
        canvas.translate(0f, -pageTop.toFloat())
        val bottom = (pageTop + pageHeight).toFloat()
        var k = 0
        val visible = ArrayList<Int>()
        while (centreY(k) - REACH < bottom) {
            if (centreY(k) + REACH > pageTop) visible.add(k)
            k++
        }
        for (g in visible) if (g % 2 == 0) drawGear(canvas, g, far = true)
        for (g in visible) drawGear(canvas, g, far = false)
        canvas.restore()
    }

    private fun drawGear(canvas: Canvas, k: Int, far: Boolean) {
        canvas.save()
        canvas.translate(centreX(k) - SIDE / 2f, centreY(k) - SIDE / 2f)
        if (far) painter.drawFarCogs(canvas, geometry, metal, light, arrival = 1f)
        else painter.drawCog(canvas, geometry, metal, light, arrival = 1f)
        canvas.restore()
    }

    companion object {
        /** One gear's square frame: the page width, 3240 px (near tip diameter 0.98 x 3240 = 3175 px). */
        const val SIDE: Float = CARD_WIDTH_PX.toFloat()

        /** The metal's fixed long side: half the frame, so the painter's fit is 2 (the blur hides the scale). */
        const val METAL_LONG_PX: Float = SIDE / 2f

        /** Odd gears stand this far right or left of centre: 0.43 of the frame, 1,393 px. */
        const val SIDE_OFFSET: Float = 0.43f * SIDE

        /**
         * How far a gear's drawing reaches from its centre (the frame's centre; the frame is [SIDE] square, so a
         * centre-to-edge half side is 1,620). The near cog's metal reaches 0.53 x 3240 = 1,717. The far cogs reach
         * furthest. Each far bitmap's content reaches `1.006 r + 3 sigma + 2 px` (the tip, the blur kernel's three
         * sigma, two pixels of padding) in metal pixels, doubled by the painter's fit of 2 (r = RADIUS x 3240 and
         * sigma = SIGMA x 3240 at the frame's scale, so the half-extent is `1.006 r + 3 sigma + 4`), measured from
         * the cog's centre at (CX x 3240, CY x 3240), that is CY x 3240 - 1,620 from the frame's centre:
         *  - cog 0 (r 1,166, sigma 52, centre 1,555 below): half-extent 1,333, ends 2,888 below (the greatest reach
         *    below; only even gears carry far cogs);
         *  - cog 2 (r 972, sigma 65, centre 1,523 above): half-extent 1,176, ends 2,699 above (the greatest reach
         *    above; cog 3 ends 2,535 above, cog 1 1,344).
         * The cull covers the whole drawn bitmap box, not only the content: cog 0's box, its 8 px ceil padding
         * included, was measured at 2,891.2 px from the frame centre at the real 1,620 px metal. 2,900 covers that
         * with a margin, so no page whose top or bottom falls near a gear's far edge culls a gear whose blur tail
         * a neighbouring page drew.
         */
        const val REACH: Float = 2900f
    }
}
