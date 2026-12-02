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

package com.voxmachinaaudio.player.widget

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log

/**
 * Blurred background bitmap helper.
 *
 * RemoteViews CANNOT apply a live [android.graphics.RenderEffect] across Binder (RenderEffect
 * is a Compose/View-layer construct; RemoteViews only carries serialised bitmaps). We pre-blur
 * the album art bitmap here before injecting it via [android.widget.RemoteViews.setImageViewBitmap].
 *
 * Algorithm: three passes of a separable box blur (horizontal + vertical per pass) on a
 * downscaled copy. Three box-blur passes approximate a Gaussian and produce a smooth
 * frosted-glass appearance — no blocky banding artefacts. Each pass H+V in sequence.
 * The higher resolution retains perceptible color regions and structure from the cover art;
 * the moderate blur radius softens it to a frosted-glass wash rather than a uniform smear.
 *
 * Implementation is a TRUE running-sum (sliding-window) box blur — O(pixels) per pass,
 * radius-INDEPENDENT. A single [Bitmap.getPixels] reads the whole bitmap once into an IntArray;
 * a single [Bitmap.setPixels] writes it back after all passes (plus the folded darken step).
 * Two full-size ping-pong IntArrays are reused across all passes — no per-row or per-column
 * allocations. RGB channel arithmetic uses inline bit-shifts; [android.graphics.Color] method
 * calls are absent from the inner loop. Alpha is carried unchanged through blur; darken is
 * folded into the final write pass to eliminate a separate getPixels/setPixels round-trip.
 *
 * Pixel-budget cap: bg output area is always ≤[BG_MAX_PIXELS] px ARGB_8888.
 * Each bucket's output is sized to preserve the bucket aspect ratio at ≤BG_MAX_PIXELS total pixels,
 * yielding per-bucket resolution proportional to its aspect ratio rather than capped by one edge.
 * Pre-31: one bucket RemoteViews per updateAppWidget (one bitmap). API 31+: the RemoteViews(Map<SizeF>)
 * carries all three bucket RemoteViews, each with one bg bitmap. Bitmap PIXEL data is parceled via
 * shared memory (ashmem) as a file descriptor since Android O — NOT inlined into the Binder
 * transaction — so the per-update Binder payload stays small; each bitmap (~880 KB at BG_MAX_PIXELS)
 * is well under single-bitmap RemoteViews caps. The push is wrapped in try/catch (degrades to a
 * stale render, never a crash).
 * Per-bucket at BG_MAX_PIXELS=220,000:
 *   STRIP (270×56, ~4.82:1) → ≈1030×213 px ≈ 877 KB  (wide, thin — long edge benefits most)
 *   SLAB  (270×130, ~2.08:1) → ≈676×325 px ≈ 878 KB
 *   TALL  (270×220, ~1.23:1) → ≈520×423 px ≈ 880 KB
 * All buckets ≈ 880 KB — well within the conservative ~1 MB Binder ceiling for the bg alone.
 *
 * Sharp rectangle corners: [prepare] accepts [targetW]/[targetH] — the
 * widget bucket's logical dimensions in dp (or any consistent unit representing the aspect ratio).
 * The source bitmap is centerCrop-cropped to the target aspect BEFORE downscaling, so the output
 * bitmap is widget-shaped. Displaying it with android:scaleType="fitXY" maps the baked rounded
 * corners precisely onto the widget edges on all API levels. The former approach of relying on
 * android:scaleType="centerCrop" of a square bitmap + a separate rounded mask drawable failed on
 * pre-31 because centerCrop of a square to a wide widget area placed the mask corners inside the
 * widget rect, leaving square black corners exposed at the widget boundary.
 *
 * Resolution cap: [prepare] and [prepareSubstrate] cap output area at [BG_MAX_PIXELS] pixels
 * (pixel-budget model), distributing resolution proportionally across the bucket aspect ratio.
 * Source bitmaps smaller than the budget are not upscaled.
 *
 * Darkening: after blur, each pixel is multiplied by [DARKEN_FACTOR] (0.468). This factor folds
 * in both the prior 0.72 image darken AND the former widget_scrim_wash (~35% black overlay) that
 * has been removed. The combined effective luminance: 0.72 × (1 − 0.35) = 0.72 × 0.65 = 0.468.
 * Removing the scrim wash eliminates a second independently-rounded surface that could produce
 * its own corner misalignment — the baked bitmap is now the sole rounded surface under the ring.
 *
 * Corner masking — elliptical, ring-fraction-derived:
 * The auramite ring (widget_border_auramite_vector.xml) has a viewport of 400×300 and an outer
 * rounded-rect corner radius of 22 units. Displayed fitXY, its on-screen corner arc scales with
 * the rendered dimensions. [applyCornerMask] computes per-axis radii from the SAME viewport
 * fractions so the baked bitmap corner arc is geometrically identical to the ring outer arc under
 * any fitXY rendering:
 *   rxPx = (RING_OUTER_RADIUS / RING_VIEWPORT_W) × outW  = 0.055 × outW
 *   ryPx = (RING_OUTER_RADIUS / RING_VIEWPORT_H) × outH  ≈ 0.0733 × outH
 *
 * The mask uses the standard axis-aligned ellipse equation per corner quadrant:
 *   (dx/rxPx)² + (dy/ryPx)² > 1  →  transparent (with ~1px anti-alias fringe at ==1).
 *
 * This approach is fully device-density-independent: both the bitmap and the ring are displayed
 * fitXY into the same widget rect, so the corner geometry tracks that rect identically on every
 * device and every bucket aspect. No dp/density arithmetic is required.
 *
 * This helper is PURE LOGIC on [Bitmap] — no [Context] required for the blur itself. Context
 * is only needed by [prepareSubstrate] for resource resolution.
 */
internal object WidgetBlurHelper {

    private const val TAG = "WidgetBlurHelper"

    /**
     * Bake-version token for the widget background bitmap cache.
     *
     * Increment this constant whenever the bake logic changes in a way that produces
     * geometrically or visually different output — corner radius formula, darken factor,
     * blur parameters, or substrate source. [LesserWitnessController] compares the stored
     * value in SharedPreferences ([PREF_KEY_BG_BAKE_VERSION]) against this constant on
     * controller init; a mismatch triggers deletion of all cached widget bg bitmaps
     * (both art and substrate, all three buckets) and a fresh bake with current logic.
     *
     * History:
     *   1 — original circular fixed-radius corner mask
     *   2 — elliptical ring-fraction corner mask + folded-in scrim darkening
     *   3 — pixel-budget resolution cap (BG_MAX_PIXELS) replacing BG_MAX_DIM flat edge cap;
     *       three-pass box blur for smooth frosted-glass appearance
     */
    const val BAKE_VERSION = 3

    /**
     * SharedPreferences key storing the last-applied [BAKE_VERSION].
     *
     * Default when absent = 0, which is always < [BAKE_VERSION], so an absent key (fresh
     * install or first run after adding this feature) triggers a clean sweep and bake.
     */
    const val PREF_KEY_BG_BAKE_VERSION = "widget_bg_bake_version"

    /**
     * Maximum pixel area for the blurred background bitmap (INV-C5).
     *
     * Each bucket's output bitmap has width × height ≤ this value. Resolution is distributed
     * proportionally across the bucket aspect ratio rather than capping a single edge, so wide
     * buckets (STRIP) get a long-but-thin bitmap instead of a tiny square. Source bitmaps
     * smaller than the budget are not upscaled — their native resolution is used directly.
     *
     * At 220,000 px ARGB_8888 = 880,000 bytes ≈ 860 KB per bucket. Bitmap pixel data is parceled
     * via shared memory (ashmem) as a file descriptor since Android O, so per-bitmap Binder payload
     * stays small regardless of bitmap count — each ~880 KB bitmap is well within single-bitmap caps.
     *
     * Per-bucket approximate dimensions at this budget:
     *   STRIP (270×56 aspect, ~4.82:1) → ≈1030×213 px
     *   SLAB  (270×130 aspect, ~2.08:1) → ≈676×325 px
     *   TALL  (270×220 aspect, ~1.23:1) → ≈520×423 px
     */
    const val BG_MAX_PIXELS = 220_000

    /**
     * Darken factor applied pixel-wise after blur.
     *
     * 0.468 = 0.72 image darken × (1 − 0.35 wash) = 0.72 × 0.65. There is no separate scrim
     * wash drawable over the bitmap: its darkening is folded in here, so the baked bitmap is the
     * only rounded surface under the ring and cannot misalign with the ring outer arc.
     * Tune on device.
     */
    private const val DARKEN_FACTOR = 0.468f

    /**
     * Auramite ring viewport and outer corner radius constants.
     *
     * Locked to widget_border_auramite_vector.xml:
     *   viewportWidth=400, viewportHeight=300, outer rounded-rect corner radius=22.
     * If the vector changes these values, update these constants to match.
     *
     * These constants drive [applyCornerMask]'s per-axis radius computation, ensuring the
     * baked bitmap corner arc is geometrically identical to the ring outer arc under fitXY.
     */
    const val RING_VIEWPORT_W = 400f
    const val RING_VIEWPORT_H = 300f
    const val RING_OUTER_RADIUS = 22f

    /**
     * Box blur radius (in pixels, on the pixel-budget-capped bitmap). Radius 12 on a
     * ~520–1030-px-wide image ≈ 1.2–2.3% of width — produces a soft frosted-glass wash that
     * preserves perceptible color regions and rough shapes from the cover art while smoothing
     * fine detail.
     *
     * [BLUR_PASSES] separable box blur passes (H then V per pass) are applied. Three passes
     * approximate a Gaussian kernel and eliminate the blocky/banded artefacts of a single pass
     * at low radius on a blocky-downscale image. The three-pass equivalent sigma ≈
     * radius × sqrt(passes/3) ≈ 12 × 1.0 = 12 px effective Gaussian sigma.
     *
     * Tune BLUR_RADIUS and BLUR_PASSES on device.
     */
    private const val BLUR_RADIUS = 12

    /**
     * Number of box blur passes applied per bake. Three passes approximate a Gaussian and
     * produce a smooth frosted-glass appearance — no per-pixel colour banding from a single pass.
     * Each pass is O(pixels); three passes at radius 12 on a ~220k-pixel bitmap is fast on IO.
     */
    private const val BLUR_PASSES = 3

    /**
     * Prepare a blurred, darkened, corner-masked (unless [maskCorners] is false), widget-shaped background bitmap.
     *
     * The bitmap is cropped to the [targetW]×[targetH] aspect ratio (centerCrop semantics)
     * before downscaling, so the output bitmap matches the widget bucket's shape. Display it
     * with android:scaleType="fitXY" so the baked rounded corners land exactly on widget edges.
     *
     * Resolution is capped by [BG_MAX_PIXELS] (pixel budget): output width × height ≤ BG_MAX_PIXELS,
     * distributed proportionally across the bucket aspect ratio. Source bitmaps smaller than the
     * budget are not upscaled.
     *
     * The corner mask uses elliptical per-axis radii derived from the auramite ring's viewport
     * fractions — see [RING_VIEWPORT_W], [RING_VIEWPORT_H], [RING_OUTER_RADIUS]. No external
     * corner radius parameter is required; the geometry is derived from the output bitmap size.
     *
     * @param source       The album art bitmap. Must NOT be recycled. NOT mutated; caller retains ownership.
     * @param targetW      Target width in any consistent unit (dp preferred) representing the
     *                     widget bucket's aspect ratio. Used for centerCrop calculation only —
     *                     the actual output pixel dimensions are governed by [BG_MAX_PIXELS].
     * @param targetH      Target height matching [targetW]'s units.
     * @param maskCorners  True (the default, the widget's bake): the elliptical corner mask is applied.
     *                     False (the share card's backdrop): the mask is
     *                     skipped and the blurred, darkened bitmap is returned unmasked, its corners as
     *                     opaque as the source. The default output is unchanged, so [BAKE_VERSION] is too.
     * @return A new ARGB_8888 bitmap with width × height ≤ [BG_MAX_PIXELS], blurred ([BLUR_PASSES]
     *         passes, radius [BLUR_RADIUS]), darkened, masked (when [maskCorners]), and shaped to the
     *         [targetW]:[targetH] aspect ratio, with transparent corners when masked. The caller owns
     *         the returned bitmap.
     */
    fun prepare(
        source: Bitmap,
        targetW: Int = 1,
        targetH: Int = 1,
        maskCorners: Boolean = true,
    ): Bitmap {
        // Step 1: centerCrop-crop source to the target aspect ratio.
        // This ensures the output bitmap is widget-shaped, not square.
        // Result of this step: a square or wide/tall intermediate, still source-resolution.
        val cropped = centerCropToAspect(source, targetW, targetH)

        // Step 2: scale cropped bitmap to the pixel-budget cap (BG_MAX_PIXELS), preserving aspect.
        // Formula: given aspect a = croppedW / croppedH and budget P = BG_MAX_PIXELS,
        //   budgetW = sqrt(P * a),  budgetH = sqrt(P / a).
        // If the source is already smaller than the budget, use it as-is (no upscale).
        val croppedPixels = cropped.width.toLong() * cropped.height
        val (w, h) = if (croppedPixels <= BG_MAX_PIXELS) {
            // Source fits within budget — use native resolution (no upscaling).
            cropped.width to cropped.height
        } else {
            val aspect = cropped.width.toDouble() / cropped.height.toDouble()
            val bw = Math.sqrt(BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
            val bh = Math.sqrt(BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
            bw to bh
        }
        val down = if (w == cropped.width && h == cropped.height) cropped
                   else Bitmap.createScaledBitmap(cropped, w, h, true)
        // Recycle the crop intermediate if it is a distinct object (i.e. we actually cropped),
        // and it is not the same as the down-scaled result.
        if (cropped !== source && cropped !== down) cropped.recycle()

        // Step 3: ensure ARGB_8888 mutable copy for blur.
        // IMPORTANT: never use source itself as the working buffer — prepare() must not mutate
        // or recycle its source argument (recycle-ordering invariant).
        // Also never use 'down' if it is the same object as 'source' (no-upscale path through
        // centerCropToAspect when source is already the target aspect AND fits within budget).
        val working = if (down !== source && down.config == Bitmap.Config.ARGB_8888 && down.isMutable) {
            down
        } else {
            val copy = down.copy(Bitmap.Config.ARGB_8888, true)
            // Recycle the intermediate 'down' only if it is a distinct, non-source object.
            if (down !== source && down !== cropped) down.recycle()
            copy
        }

        // Step 4+5+6: blur, darken, then corner-mask (when maskCorners).
        //
        // OOM-safe try/finally: recycles `working` on ANY throw, including
        // OutOfMemoryError (which is a Throwable/Error — a bare catch(Exception) block
        // in callers does NOT catch it). With maskCorners (the default, the widget's bake),
        // `working` is always a distinct object from the returned `masked` bitmap —
        // applyCornerMask always copies via src.copy(...) and never returns its input — so
        // the `if (masked !== working)` guard on the happy path fires and working is recycled
        // after a successful call. Without it (the share card's backdrop), `masked` IS
        // `working`, the guard does not fire, and `working` is the returned bitmap.
        // The try/finally additionally recycles working on ANY throw (the !succeeded path).
        var succeeded = false
        val masked: android.graphics.Bitmap
        try {
            // Step 4+5: multi-pass running-sum box blur + folded darken.
            //
            // Single getPixels loads the whole bitmap once. Two ping-pong IntArrays (src/dst) are
            // reused across all passes — no per-row/column allocation. The H pass slides a running
            // sum across each row; the V pass slides it down each column; both are O(pixels) and
            // radius-independent. DARKEN_FACTOR is folded into the final setPixels write to avoid
            // a separate round-trip. Alpha is carried unchanged; RGB uses inline bit-shifts throughout
            // (no Color.red/green/blue calls in the hot path).
            blurAndDarken(working, BLUR_RADIUS, BLUR_PASSES, DARKEN_FACTOR)

            // Step 6: elliptical corner mask derived from ring viewport fractions.
            val rxPx = (RING_OUTER_RADIUS / RING_VIEWPORT_W) * working.width
            val ryPx = (RING_OUTER_RADIUS / RING_VIEWPORT_H) * working.height
            masked = if (maskCorners) applyCornerMask(working, rxPx, ryPx) else working
            succeeded = true
        } finally {
            // On ANY throw (OOM or otherwise), `succeeded` is still false and `masked` was
            // never assigned — recycle `working` to release the bitmap memory. On the happy
            // path, `succeeded` is true and `masked` is the output; we do NOT recycle here
            // (the `if (masked !== working)` guard below handles the happy-path case).
            if (!succeeded && !working.isRecycled) working.recycle()
        }
        if (masked !== working) working.recycle()
        return masked
    }

    // ---- Internal: aspect-crop ----

    /**
     * CenterCrop the [source] bitmap to the [targetW]:[targetH] aspect ratio.
     *
     * If the source already matches the target aspect (within 1px tolerance after projection),
     * the source is returned as-is (no copy). Otherwise a new bitmap is created containing
     * only the center-cropped region.
     *
     * The source is NEVER recycled here — callers handle recycling of any returned copies.
     */
    private fun centerCropToAspect(source: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (targetW <= 0 || targetH <= 0) return source
        val srcW = source.width
        val srcH = source.height
        if (srcW <= 0 || srcH <= 0) return source

        // Compute the crop rect that gives targetW:targetH centered in source.
        val targetAspect = targetW.toFloat() / targetH.toFloat()
        val srcAspect = srcW.toFloat() / srcH.toFloat()

        val cropW: Int
        val cropH: Int
        if (srcAspect > targetAspect) {
            // Source is wider than target — crop sides.
            cropH = srcH
            cropW = (srcH * targetAspect).toInt().coerceIn(1, srcW)
        } else {
            // Source is taller than target — crop top/bottom.
            cropW = srcW
            cropH = (srcW / targetAspect).toInt().coerceIn(1, srcH)
        }

        if (cropW == srcW && cropH == srcH) return source  // already the right aspect

        val x = (srcW - cropW) / 2
        val y = (srcH - cropH) / 2
        return Bitmap.createBitmap(source, x, y, cropW, cropH)
    }

    // ---- Internal: running-sum box blur + darken ----

    /**
     * Multi-pass separable running-sum box blur applied in-place to [bmp], with [darkenFactor]
     * folded into the final pixel write.
     *
     * ## Algorithm
     *
     * A TRUE sliding-window (running-sum) box blur is O(pixels) per pass and radius-independent:
     * - One [Bitmap.getPixels] loads the full pixel array once at the start.
     * - Two ping-pong IntArrays ([srcBuf] / [dstBuf]) are allocated once and reused across
     *   all [passes] — no per-row or per-column allocations occur inside the loop.
     * - **Horizontal pass**: for each row, a running sum of R/G/B channels is maintained.
     *   At x=0, the window is initialised by summing pixels from [0, min(radius, w-1)] with
     *   left-edge clamping (pixel at clamped(x-radius) is replicated), matching the existing
     *   boundary behaviour of the old [blurRow] implementation. Moving from x to x+1:
     *   add the pixel entering the window at min(x+radius+1, w-1) and subtract the pixel
     *   leaving at max(x-radius, 0) — the denominator is always (2×radius+1) because clamped
     *   reads replicate boundary pixels, so the window count is always full.
     * - **Vertical pass**: identical logic, striding by [w] rather than 1.
     * - Each pass ping-pongs: H writes [srcBuf]→[dstBuf], V writes [dstBuf]→[srcBuf].
     *   After [passes] complete, [srcBuf] holds the final blurred pixels.
     * - [darkenFactor] is applied during the final [Bitmap.setPixels] write: R/G/B channels
     *   are multiplied by the factor using integer arithmetic (`(channel * darkI) ushr 8`
     *   where `darkI = (darkenFactor * 256).toInt().coerceIn(0,255)`). This folds the darken
     *   step into the last write, eliminating the separate getPixels/setPixels round-trip.
     * - Alpha is carried unchanged throughout all passes and the darken step.
     * - All ARGB extraction uses inline bit-shifts — no [android.graphics.Color] method calls
     *   appear in any hot path.
     *
     * ## Complexity
     *
     * O(pixels × passes × 2) total work — radius-independent. At BLUR_PASSES=3, radius=12,
     * 220k pixels: ~6 passes × 220k = ~1.32 M pixel operations, each a handful of integer ops.
     *
     * ## Visual parity
     *
     * A correct running-sum box blur with clamped-index boundary semantics is mathematically
     * identical to the naive full-window-sum per pixel. Output is pixel-for-pixel identical
     * for all interior pixels; boundary pixels match because both approaches replicate the
     * boundary pixel for out-of-bounds indices (same clamping strategy).
     *
     * @param bmp          The mutable ARGB_8888 bitmap to blur in-place.
     * @param radius       Box blur radius. Window size = 2 × radius + 1.
     * @param passes       Number of H+V pass pairs to apply.
     * @param darkenFactor RGB multiply factor applied to each pixel in the final write (0..1).
     */
    private fun blurAndDarken(bmp: Bitmap, radius: Int, passes: Int, darkenFactor: Float) {
        val w = bmp.width
        val h = bmp.height
        val n = w * h

        // Allocate two full-size ping-pong buffers. srcBuf starts with the bitmap pixels;
        // dstBuf is the scratch target for each H pass. After each H+V pair, srcBuf holds
        // the result. Reused across all passes — zero per-pass allocation.
        val srcBuf = IntArray(n)
        val dstBuf = IntArray(n)

        // Single getPixels: load entire bitmap once.
        bmp.getPixels(srcBuf, 0, w, 0, 0, w, h)

        // Pre-compute the denominator: with clamped boundary semantics the window always
        // reads exactly (2*radius+1) samples (boundary pixels are replicated), so the
        // divisor is constant across all positions.
        val windowSize = 2 * radius + 1

        repeat(passes) {
            // ---- Horizontal pass: srcBuf → dstBuf ----
            for (y in 0 until h) {
                val rowBase = y * w

                // Initialise running sums for position x=0.
                // Window spans [-radius, +radius]; all left-of-zero indices clamp to 0.
                var rSum = 0; var gSum = 0; var bSum = 0
                for (k in -radius..radius) {
                    val px = srcBuf[rowBase + k.coerceIn(0, w - 1)]
                    rSum += (px ushr 16) and 0xFF
                    gSum += (px ushr  8) and 0xFF
                    bSum +=  px          and 0xFF
                }

                for (x in 0 until w) {
                    // Write averaged pixel (alpha carried unchanged).
                    val srcPx = srcBuf[rowBase + x]
                    dstBuf[rowBase + x] = (srcPx and 0xFF000000.toInt()) or
                        ((rSum / windowSize) shl 16) or
                        ((gSum / windowSize) shl  8) or
                         (bSum / windowSize)

                    // Slide window: add entering pixel (right edge, clamped), subtract leaving
                    // pixel (left edge, clamped). Both clamps replicate boundary pixels exactly
                    // as the old blurRow did with coerceIn(0, len-1).
                    val entering = srcBuf[rowBase + (x + radius + 1).coerceIn(0, w - 1)]
                    val leaving  = srcBuf[rowBase + (x - radius    ).coerceIn(0, w - 1)]
                    rSum += ((entering ushr 16) and 0xFF) - ((leaving ushr 16) and 0xFF)
                    gSum += ((entering ushr  8) and 0xFF) - ((leaving ushr  8) and 0xFF)
                    bSum += ( entering          and 0xFF) - ( leaving          and 0xFF)
                }
            }

            // ---- Vertical pass: dstBuf → srcBuf ----
            for (x in 0 until w) {
                // Initialise running sums for position y=0.
                // Window spans [-radius, +radius] rows; out-of-bounds rows clamp to row 0.
                var rSum = 0; var gSum = 0; var bSum = 0
                for (k in -radius..radius) {
                    val px = dstBuf[k.coerceIn(0, h - 1) * w + x]
                    rSum += (px ushr 16) and 0xFF
                    gSum += (px ushr  8) and 0xFF
                    bSum +=  px          and 0xFF
                }

                for (y in 0 until h) {
                    // Write averaged pixel (alpha carried unchanged).
                    val dstPx = dstBuf[y * w + x]
                    srcBuf[y * w + x] = (dstPx and 0xFF000000.toInt()) or
                        ((rSum / windowSize) shl 16) or
                        ((gSum / windowSize) shl  8) or
                         (bSum / windowSize)

                    // Slide window: add entering row (bottom, clamped), subtract leaving row
                    // (top, clamped).
                    val entering = dstBuf[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    val leaving  = dstBuf[(y - radius    ).coerceIn(0, h - 1) * w + x]
                    rSum += ((entering ushr 16) and 0xFF) - ((leaving ushr 16) and 0xFF)
                    gSum += ((entering ushr  8) and 0xFF) - ((leaving ushr  8) and 0xFF)
                    bSum += ( entering          and 0xFF) - ( leaving          and 0xFF)
                }
            }
            // After this pass: srcBuf holds H+V result, ready for next pass or final write.
        }

        // Fold darken into the final write. Integer approximation: darkI/256 ≈ darkenFactor.
        // Avoids float multiply per channel in a tight loop; coerceIn guards the [0,255] range.
        val darkI = (darkenFactor * 256f).toInt().coerceIn(0, 255)
        for (i in 0 until n) {
            val px = srcBuf[i]
            val r = ((px ushr 16) and 0xFF) * darkI ushr 8
            val g = ((px ushr  8) and 0xFF) * darkI ushr 8
            val b = ( px          and 0xFF) * darkI ushr 8
            srcBuf[i] = (px and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }

        // Single setPixels: write entire bitmap once.
        bmp.setPixels(srcBuf, 0, w, 0, 0, w, h)
    }

    // ---- Internal: corner mask ----

    /**
     * Apply an ELLIPTICAL rounded-rect mask to [src], returning a new ARGB_8888 bitmap with
     * corners masked to transparent.
     *
     * ## Elliptical geometry
     *
     * The mask uses per-axis radii [rxPx] (horizontal) and [ryPx] (vertical) so that the baked
     * corner arc matches the auramite ring outer arc under fitXY rendering on any device.
     * The ring (widget_border_auramite_vector.xml) has viewport 400×300 and outer radius 22;
     * callers derive:
     *   rxPx = (22 / 400) × bitmapW = 0.055 × bitmapW
     *   ryPx = (22 / 300) × bitmapH ≈ 0.0733 × bitmapH
     *
     * In a corner quadrant, a pixel at (dx, dy) relative to the nearest arc centre is masked
     * transparent when (dx/rxPx)² + (dy/ryPx)² > 1, with a ~1px anti-alias fringe where
     * the sum is near 1.0. Pixels fully inside the ellipse keep their original alpha.
     *
     * ## Implementation: pixel-level alpha zeroing (no Canvas XferMode)
     *
     * Android's [PorterDuff] XferModes are unreliable on software canvases without an
     * explicit [Canvas.saveLayer] call: the compositing model assumes the undrawn background
     * is transparent, but the software rasterizer may treat it as opaque, yielding wrong
     * alpha values in the corner regions. Rather than relying on the XferMode pipeline,
     * this implementation:
     *
     *   1. Copies the source pixels into the result bitmap via [Bitmap.copy] so the result
     *      carries the correct ARGB_8888 image data.
     *   2. Reads all pixels via [Bitmap.getPixels] into a scratch [IntArray].
     *   3. For each pixel in a corner quadrant, evaluates the ellipse equation. Pixels outside
     *      the ellipse have their alpha set to 0. Fringe pixels (within 1px of the ellipse
     *      boundary) have their alpha scaled linearly with proximity to the boundary.
     *   4. Writes the modified pixel array back via [Bitmap.setPixels].
     *
     * This approach is portable across software canvases (Robolectric JVM test harness,
     * HWUI software fallback, API-29 remote views) and requires no layering or compositing
     * state assumptions.
     *
     * @param src   Source bitmap. Not recycled by this function.
     * @param rxPx  Horizontal ellipse radius in pixels. Must be > 0.
     * @param ryPx  Vertical ellipse radius in pixels. Must be > 0.
     * @return A new ARGB_8888 bitmap with transparent elliptical corners. The source is not
     *         recycled. The caller owns the returned bitmap.
     */
    internal fun applyCornerMask(src: Bitmap, rxPx: Float, ryPx: Float): Bitmap {
        val w = src.width
        val h = src.height

        // Step 1: copy source to an ARGB_8888 mutable result.
        val result = src.copy(Bitmap.Config.ARGB_8888, true)
        // Explicitly mark the bitmap as having an alpha channel. Bitmap.copy() preserves
        // the source's hasAlpha() state; if the source was marked non-alpha (e.g. an opaque
        // JPEG decoded without the flag set), the result would also be non-alpha and the
        // transparent corner pixels written below would be silently dropped on some
        // rasterisers. We are intentionally introducing transparency here, so the flag must
        // be set regardless of the source's state.
        result.setHasAlpha(true)

        // Clamp each radius to half the corresponding dimension — prevents degenerate geometry.
        val rx = rxPx.coerceIn(0f, w / 2f)
        val ry = ryPx.coerceIn(0f, h / 2f)
        if (rx <= 0f || ry <= 0f) {
            // Degenerate: one axis is zero — no masking possible, return as-is.
            return result
        }

        // Step 2: read all pixels.
        val pixels = IntArray(w * h)
        result.getPixels(pixels, 0, w, 0, 0, w, h)

        // Step 3: zero alpha outside the elliptical rounded rect, with a ~1-pixel anti-alias
        // fringe. For each pixel in a corner quadrant, test the ellipse equation:
        //
        //   normalised = (dx/rx)² + (dy/ry)²
        //
        // where (dx, dy) is the offset from the nearest corner arc centre.
        //
        // Corner quadrant: px < rx || px > w-1-rx  (x-axis);  py < ry || py > h-1-ry  (y-axis).
        // Both axes must be in their corner regions for the ellipse test to apply.
        //
        // Anti-alias: map normalised ∈ [fringe_inner, fringe_outer] to alpha ∈ [255, 0].
        // fringe_inner = (r-0.5)/r → (normalised-based, on the ellipse boundary √norm≈1).
        // We use a 1-px fringe in each direction on the arc, parameterised via norm thresholds
        // computed from the arc semi-axes:
        //   norm_inner = ((rx-0.5)/rx)² + ... is complex. Instead, compute euclidean-scaled
        //   distance along the quadrant and apply the fringe there.
        //
        // For elliptical arcs the simplest fringe: compute the "normalised radius" (sqrt of norm),
        // compare to 1.0. Pixels with norm_sqrt > 1.0 + 0.5/min(rx,ry) are fully outside.
        // Pixels with norm_sqrt < 1.0 - 0.5/min(rx,ry) are fully inside. Linear ramp between.
        val minR = minOf(rx, ry)
        val fringeHalf = 0.5f / minR   // half-fringe in normalised-radius units

        for (py in 0 until h) {
            for (px in 0 until w) {
                val inCornerX = px < rx || px > w - 1 - rx
                val inCornerY = py < ry || py > h - 1 - ry
                if (!inCornerX || !inCornerY) continue  // inside straight edge — keep.

                // Nearest corner arc centre.
                val arcCx = if (px < rx) rx else (w - 1 - rx)
                val arcCy = if (py < ry) ry else (h - 1 - ry)
                val dx = px - arcCx
                val dy = py - arcCy

                // Normalised radius on the ellipse: norm_sqrt == 1.0 is exactly on the arc.
                val norm = (dx / rx) * (dx / rx) + (dy / ry) * (dy / ry)
                val normSqrt = Math.sqrt(norm.toDouble()).toFloat()

                val outerThreshold = 1.0f + fringeHalf
                val innerThreshold = 1.0f - fringeHalf

                val idx = py * w + px
                when {
                    normSqrt >= outerThreshold -> {
                        // Fully outside the arc — transparent.
                        pixels[idx] = 0
                    }
                    normSqrt > innerThreshold -> {
                        // Anti-alias fringe: scale existing alpha by proximity to arc.
                        val existingAlpha = Color.alpha(pixels[idx])
                        val fraction = ((outerThreshold - normSqrt) / (outerThreshold - innerThreshold))
                            .coerceIn(0f, 1f)
                        val newAlpha = (existingAlpha * fraction).toInt().coerceIn(0, 255)
                        pixels[idx] = (pixels[idx] and 0x00FFFFFF) or (newAlpha shl 24)
                    }
                    // else: normSqrt <= innerThreshold → fully inside arc → keep original alpha.
                }
            }
        }

        // Step 4: write back.
        result.setPixels(pixels, 0, w, 0, 0, w, h)
        return result
    }

    /**
     * Prepare a corner-masked substrate background bitmap for the given bucket dimensions.
     *
     * Decodes the etched-cogitator substrate drawable from [context] resources, centerCrop-crops
     * it to the [targetW]:[targetH] aspect, scales to the [BG_MAX_PIXELS] pixel-budget cap, and applies the
     * elliptical rounded-corner mask. No blur and no darkening are applied — the substrate is a
     * designed texture that should read as itself with only transparent corners.
     *
     * The corner mask uses the same ring-fraction-derived geometry as [prepare], so both art bg
     * and substrate bg share identical corner geometry and land precisely on the widget boundary.
     *
     * @param context        Android context for resource resolution.
     * @param targetW        Bucket width in dp (or any consistent aspect unit).
     * @param targetH        Bucket height matching [targetW]'s units.
     * @return A new ARGB_8888 bitmap with width × height ≤ [BG_MAX_PIXELS], aspect-cropped and
     *         corner-masked, ready for fitXY display. Caller owns the bitmap.
     *         Returns null if the substrate drawable cannot be decoded.
     */
    fun prepareSubstrate(
        context: android.content.Context,
        targetW: Int,
        targetH: Int,
    ): Bitmap? {
        val resId = try {
            context.resources.getIdentifier(
                "widget_substrate_etched_cogitator", "drawable", context.packageName
            )
        } catch (e: Exception) {
            Log.w(TAG, "prepareSubstrate: getIdentifier failed", e)
            0
        }
        if (resId == 0) {
            Log.w(TAG, "prepareSubstrate: substrate drawable not found — cannot bake substrate bg")
            return null
        }

        val opts = android.graphics.BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val source = try {
            android.graphics.BitmapFactory.decodeResource(context.resources, resId, opts)
        } catch (e: Exception) {
            Log.w(TAG, "prepareSubstrate: decodeResource failed", e)
            null
        } ?: return null

        return try {
            // Step 1: centerCrop to bucket aspect.
            val cropped = centerCropToAspect(source, targetW, targetH)

            // Step 2: scale to pixel-budget cap (BG_MAX_PIXELS), preserving aspect.
            // Source bitmaps smaller than the budget are used at native resolution (no upscale).
            val croppedPixels = cropped.width.toLong() * cropped.height
            val (w, h) = if (croppedPixels <= BG_MAX_PIXELS) {
                cropped.width to cropped.height
            } else {
                val aspect = cropped.width.toDouble() / cropped.height.toDouble()
                val bw = Math.sqrt(BG_MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
                val bh = Math.sqrt(BG_MAX_PIXELS / aspect).toInt().coerceAtLeast(1)
                bw to bh
            }
            val down = if (w == cropped.width && h == cropped.height) cropped
                       else Bitmap.createScaledBitmap(cropped, w, h, true)
            if (cropped !== source && cropped !== down) cropped.recycle()

            // Step 3: ensure ARGB_8888 mutable for corner masking.
            val working = if (down.config == Bitmap.Config.ARGB_8888 && down.isMutable) {
                down
            } else {
                val copy = down.copy(Bitmap.Config.ARGB_8888, true)
                if (down !== cropped && down !== source) down.recycle()
                copy
            }

            // Step 4: elliptical corner mask — same ring-fraction geometry as prepare().
            // No blur, no darken — substrate shows as itself with transparent corners.
            val rxPx = (RING_OUTER_RADIUS / RING_VIEWPORT_W) * working.width
            val ryPx = (RING_OUTER_RADIUS / RING_VIEWPORT_H) * working.height
            val result = applyCornerMask(working, rxPx, ryPx)
            if (result !== working) working.recycle()
            result
        } finally {
            if (!source.isRecycled) source.recycle()
        }
    }
}
