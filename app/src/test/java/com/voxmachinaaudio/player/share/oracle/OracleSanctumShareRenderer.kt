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

package com.voxmachinaaudio.player.share.oracle

import com.voxmachinaaudio.player.share.*

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import com.voxmachinaaudio.player.ui.components.CogMetal
import com.voxmachinaaudio.player.ui.components.CogMetalRenderer
import com.voxmachinaaudio.player.ui.theme.Auramite
import java.io.ByteArrayOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Rite of the Flown Standard — Phase 2 renderer.
 *
 * **Capture path — Compact-amended, on-device-validated (2026-05-21).**
 *
 * The campaign doc's Phase 1.5 spike adopted a "never-attached-Window"
 * criterion (f) which proved structurally impossible on TC44Grip:
 * `AbstractComposeView.onMeasure` calls `ensureCompositionCreated` which
 * walks up to the Window's decorView to resolve the `WindowRecomposer`.
 * Without a Window-attached ancestor, the call throws
 * `IllegalStateException: Cannot locate windowRecomposer`. Three sequential
 * runtime failures during Strike-the-Seal confirmed the structural ceiling;
 * three external Archmagi audits (Logis / Magos Juris / Magos Geometricus)
 * convergently recommended attaching the `ComposeView` to the host
 * `Activity`'s decorView and letting the activity hierarchy supply the
 * recomposer, lifecycle owner, and saved-state owner.
 *
 * The implemented capture sequence:
 *
 *  1. Resolve the host `Activity` by walking [Context.findActivity] up the
 *     ContextWrapper chain. `LocalContext.current` from a Composable
 *     resolves to the hosting `ComponentActivity`, which is what
 *     SanctumScreen hands in.
 *  2. Construct the `ComposeView` with `visibility = INVISIBLE` — direct
 *     `View.draw(Canvas)` bypasses the parent's draw-iteration so the
 *     INVISIBLE state has no impact on our explicit capture call, while
 *     the activity's draw pass skips it entirely (no on-screen artifact).
 *     Padding is not assigned `translationX` because `View.draw(Canvas)`
 *     does NOT itself apply the view's transformation matrix (that's
 *     `ViewGroup.drawChild`'s job), but a translated view still risks
 *     edge-case interaction with the activity's own draw matrix; cleaner
 *     to skip it entirely (Magos Geometricus P1 finding).
 *  3. Attach to `activity.window.decorView` (FrameLayout overlay; no
 *     layout pressure on the existing content view, no z-order conflict).
 *  4. Register an `OnPreDrawListener` that retries until
 *     `composeView.measuredHeight > 0 && composeView.isLaidOut` — Compose
 *     composition is asynchronous; the first preDraw may fire on an
 *     unsettled frame (Logis P1 finding mandating the retry guard).
 *  5. Inside the listener (settled state), RE-measure with explicit
 *     `EXACTLY width / UNSPECIFIED height` to override any height
 *     constraint the activity's root view chain may have imposed — the
 *     card is a variable-height specimen sheet and must not inherit the
 *     window's height ceiling (Geometricus P0 finding).
 *  6. Re-layout, draw the composition onto each PDF page's canvas (one content slice per page,
 *     `CARD_WIDTH_PX` wide; no intermediate bitmap), detach via `removeView`, resume the coroutine.
 *
 * The `Density(CARD_DENSITY = 3f, fontScale = CARD_FONT_SCALE = 2.0f)` override applied via
 * `CompositionLocalProvider` inside `setContent` survives this path
 * intact — `CompositionLocal` providers are subtree-scoped and take
 * precedence over the ambient provided by the host composition context
 * (Geometricus confirmation).
 *
 * `OffscreenOwner` from the prior rev has been deleted — the activity's
 * existing `ViewTreeLifecycleOwner` / `ViewTreeSavedStateRegistryOwner`
 * are discovered automatically by Compose's `findViewTreeXxx` ancestor
 * walks once attached.
 */
object OracleSanctumShareRenderer {

    /**
     * Full pipeline: compose card, capture to a multi-page PDF (one page per
     * [PAGE_HEIGHT_PX] vertical slice of the natural card height; final
     * page is short-trimmed to the remainder).
     *
     * PDF was chosen over PNG (Regent ruling 2026-05-21) so small text
     * renders as vector glyph runs — crisp at any zoom level, no rasterisation
     * artefacts on share-target previews. The Play QR + any gradient brushes
     * flatten to embedded raster; everything else (text, lines, paths) is
     * vector.
     *
     * Pagination: layout-aware. Each `BetweenSections()` site in the card
     * reports its Y position via `onGloballyPositioned`; the renderer
     * picks page breaks at the largest section boundary that fits within
     * the per-page maximum ([PAGE_HEIGHT_PX] worth of content). Each PDF
     * page is then sized exactly to its actual content + chrome margins
     * (variable page height) so no MatteBlack gutter is wasted at the
     * bottom of a page that broke early. The fallback is a hard cut at
     * the maximum content height — reached only when a single section
     * exceeds the page ceiling.
     *
     * [wheelMetal] renders the cog metal once, at the long side asked (a test seam shaped like `ShareWitnessRenderer.finishPng`'s
     * `backdrop`; production passes nothing). A throw (never a null: the seam is non-null) strikes every page plain on matte black; a cancellation rethrows.
     *
     * [context] must be (or wrap) an `Activity` — the capture path requires
     * a host Activity to attach the `ComposeView` to. From a Composable's
     * scope, `LocalContext.current` satisfies this.
     */
    internal suspend fun renderToPdf(
        context: Context,
        snapshot: SanctumShareSnapshot,
        wheelMetal: suspend (long: Float) -> CogMetal = { long ->
            val running = currentCoroutineContext()
            CogMetalRenderer.render(long) { running.ensureActive() }
        },
    ): ByteArray {
        // Layout-aware pagination — collect Y positions of legal page-break
        // candidates (each `BetweenSections()` site in the card) during the
        // composition's layout pass. The reporter is invoked from
        // `onGloballyPositioned` on the same UI thread we read it from after
        // layout settles, so no synchronisation is needed; a plain HashMap
        // keyed by break-index is sufficient.
        val breakMap = HashMap<Int, Int>()
        val reporter: BreakPointReporter = { idx, y -> breakMap[idx] = y }
        // Rite of the Kindred Seal Amendment B: the cog metal rendered ONCE off the main thread at a fixed size
        // (SanctumGearTrain.METAL_LONG_PX = 1,620 px), before the capture; a gear train drawn down the stacked
        // pages from it, canvas draws only. Recycled in the finally that opens before the render. G2.3: if the
        // metal cannot be rendered every page is struck plain on matte black.
        var metal: CogMetal? = null
        try {
            metal = try {
                withContext(Dispatchers.Default) { wheelMetal(SanctumGearTrain.METAL_LONG_PX) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("SanctumShare", "the Wheel could not be painted; the card is struck plain on matte black", t)
                null
            }
            val train = metal?.let { SanctumGearTrain(it) }
            val markTypeface = FiligreeGlyph.typeface(context)
            return composeOffscreen(
                context = context,
                widthPx = CARD_WIDTH_PX,
                density = Density(density = CARD_DENSITY, fontScale = CARD_FONT_SCALE),
                content = {
                    SanctumShareCard(
                        snapshot = snapshot,
                        breakPointReporter = reporter,
                    )
                },
            ) { composeView, width, totalHeight ->
                val pdf = PdfDocument()
                try {
                    // The content clip sits CONTENT_INSET from the page's top and bottom edges: inside the
                    // frame hairline, clear of the corner marks' gaps above and of the footer numeral below
                    // (see the constants). Effective per-page content stride is the page height ceiling less
                    // both insets; the next page picks up exactly where the prior page's clip ended.
                    val effectiveContentHeight = PAGE_HEIGHT_PX - CONTENT_INSET * 2

                    // Sorted break-point Y positions from the composition's layout.
                    val breakCandidates = breakMap.values.sorted()

                    // Layout-aware pagination: greedy fit. For each page, find the LARGEST break candidate
                    // that fits within the page's effective content height. Falls back to a hard cut at the
                    // page's max content height only when a single unit exceeds the page.
                    val pageRanges = mutableListOf<IntRange>()
                    var currentTop = 0
                    while (currentTop < totalHeight) {
                        val maxEnd = (currentTop + effectiveContentHeight).coerceAtMost(totalHeight)
                        val pageEnd = if (maxEnd >= totalHeight) {
                            totalHeight
                        } else {
                            breakCandidates.lastOrNull { it in (currentTop + 1)..maxEnd } ?: maxEnd
                        }
                        pageRanges.add(currentTop until pageEnd)
                        currentTop = pageEnd
                    }
                    val pageCount = pageRanges.size
                    // The pages' stacked tops (cumulative page heights): the train's coordinate space.
                    var stackTop = 0
                    val groundPaint = Paint().apply {
                        color = PAGE_BG_COLOR
                        style = Paint.Style.FILL
                    }

                    for ((i, range) in pageRanges.withIndex()) {
                        val sliceTop = range.first
                        val sliceHeight = range.last + 1 - range.first

                        // Variable page height: each PDF page is its slice plus the two insets, never
                        // taller than PAGE_HEIGHT_PX. A page is the content slice (at most PAGE_HEIGHT_PX less
                        // both insets, from the pagination above) plus the insets; the gear train is drawn
                        // per page from its stacked top and does not set any page's height.
                        val pageHeightThis = sliceHeight + CONTENT_INSET * 2
                        val pageInfo = PdfDocument.PageInfo
                            .Builder(width, pageHeightThis, /* pageNumber = */ i + 1)
                            .create()
                        val page = pdf.startPage(pageInfo)
                        val canvas = page.canvas

                        // Matte-black ground, then this page's window of the gear train (its stacked top
                        // translated to the page's top, clipped to the page), then the content, then the chrome.
                        canvas.drawRect(0f, 0f, width.toFloat(), pageHeightThis.toFloat(), groundPaint)
                        train?.draw(canvas, width, stackTop, pageHeightThis)
                        stackTop += pageHeightThis

                        canvas.save()
                        canvas.clipRect(0, CONTENT_INSET, width, pageHeightThis - CONTENT_INSET)
                        canvas.translate(0f, (CONTENT_INSET - sliceTop).toFloat())
                        composeView.draw(canvas)
                        canvas.restore()

                        drawPageChrome(canvas, width, pageHeightThis, i + 1, pageCount, markTypeface)

                        pdf.finishPage(page)
                    }
                    ByteArrayOutputStream().use { os ->
                        pdf.writeTo(os)
                        os.toByteArray()
                    }
                } finally {
                    pdf.close()
                }
            }
        } finally {
            metal?.recycle()
        }
    }

    /**
     * Draws the per-page chrome over the content: the Shared Witness card's frame (a fine Auramite hairline
     * broken at the four corners, a "+" mark in each gap) and a centred "I / III" footer numeral. The ground
     * and the Wheel are laid by the caller. G2.5: no saveLayer and no Clear; the hairline is four path segments
     * that stop short of each corner by the mark's half advance plus [FRAME_MARK_PAD], and the mark is a glyph
     * centred on the corner, in the card's own filigree typeface ([FiligreeGlyph]).
     *
     * Disjoint on every page height (G-I1), by construction:
     *  - hairline: outer edge [PAGE_FRAME_INSET] (132 px) from each page edge, inner edge 138 px; a corner's gap
     *    reaches at most 135 + [FILIGREE_GLYPH_PX] / 2 + [FRAME_MARK_PAD] = 222 px along the edge, for any glyph
     *    whose advance does not exceed its em;
     *  - content clip: [CONTENT_INSET] = 228 px from the top and from the bottom, past that gap;
     *  - footer numeral: baseline [FOOTER_BASELINE_UP] = 174 px above the bottom edge; its glyphs rise at most
     *    one em (42 px), to 216 px, under the clip's bottom edge at 228 px, and its descent stays above the
     *    hairline's inner edge at 138 px; the corner gaps are at the page's sides, the numeral at its centre.
     */
    private fun drawPageChrome(
        canvas: android.graphics.Canvas,
        width: Int,
        height: Int,
        pageNumber: Int,
        pageCount: Int,
        markTypeface: Typeface,
    ) {
        // 1. The hairline: the stroke is centred on its path, so the path sits half a stroke inside the
        // frame's outer edge (the Share card's 1 dp border drawn inside its 22 dp padding).
        val edge = PAGE_FRAME_INSET + PAGE_FRAME_STROKE / 2f
        val left = edge
        val top = edge
        val right = width - edge
        val bottom = height - edge

        val markPaint = Paint().apply {
            isAntiAlias = true
            color = FiligreeGlyph.COLOR.toArgb()
            typeface = markTypeface
            textSize = FILIGREE_GLYPH_PX
            textAlign = Paint.Align.CENTER
        }
        // Each gap: half the glyph's advance either side of the corner, plus the pad.
        val gap = markPaint.measureText(FiligreeGlyph.TEXT) / 2f + FRAME_MARK_PAD

        val hairline = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = PAGE_FRAME_STROKE.toFloat()
            color = Auramite.copy(alpha = 0.22f).toArgb()
        }
        val frame = Path().apply {
            moveTo(left + gap, top)
            lineTo(right - gap, top)
            moveTo(left + gap, bottom)
            lineTo(right - gap, bottom)
            moveTo(left, top + gap)
            lineTo(left, bottom - gap)
            moveTo(right, top + gap)
            lineTo(right, bottom - gap)
        }
        canvas.drawPath(frame, hairline)

        // 2. The four marks, each centred on its corner by the glyph's own ink bounds.
        val ink = Rect()
        markPaint.getTextBounds(FiligreeGlyph.TEXT, 0, FiligreeGlyph.TEXT.length, ink)
        val baselineShift = -ink.exactCenterY()
        for (cx in floatArrayOf(left, right)) {
            for (cy in floatArrayOf(top, bottom)) {
                canvas.drawText(FiligreeGlyph.TEXT, cx, cy + baselineShift, markPaint)
            }
        }

        // 3. Footer numeral: centred, romanised "i / n" as the card's numeric idiom.
        val footerText = "${pageNumber.toRomanNumeral()}  /  ${pageCount.toRomanNumeral()}"
        val footerPaint = Paint().apply {
            isAntiAlias = true
            color = PAGE_FOOTER_COLOR
            textSize = PAGE_FOOTER_TEXT_SIZE.toFloat()
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.20f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        canvas.drawText(footerText, width / 2f, (height - FOOTER_BASELINE_UP).toFloat(), footerPaint)
    }

    /**
     * Compose pass — see class-level KDoc for the architectural rationale.
     *
     * Runs on `AndroidUiDispatcher.Main` (Compose has main-thread invariants);
     * suspends until the OnPreDrawListener fires on a settled composition.
     * The [capture] lambda receives the laid-out [ComposeView] plus its
     * captured pixel dimensions and returns the caller's preferred output
     * (bitmap, PDF bytes, etc.). The view is detached automatically after
     * the lambda returns or throws.
     *
     * Rite of the Shared Witness G1: generalised from the Sanctum card to any
     * [content] at any [widthPx] and [density]. [density] is installed over
     * `LocalDensity` (it isolates the bitmap from the Activity's Configuration);
     * a caller that needs a theme or `LocalVoxDimensions` provides them inside
     * [content]. The Sanctum's own call passes exactly its former constants, so
     * its output is unchanged.
     */
    internal suspend fun <T> composeOffscreen(
        context: Context,
        widthPx: Int,
        density: Density,
        content: @Composable () -> Unit,
        capture: (composeView: ComposeView, width: Int, height: Int) -> T,
    ): T = withContext(AndroidUiDispatcher.Main) {
        val activity = context.findActivity()
            ?: error(
                "SanctumShareRenderer requires an Activity context to host the " +
                    "ComposeView during capture; got ${context.javaClass.name}",
            )
        val decorView = activity.window.decorView as ViewGroup

        suspendCancellableCoroutine { cont ->
            val composeView = ComposeView(activity).apply {
                // INVISIBLE: parent's draw-iteration skips this view, so the
                // user sees nothing on-screen during the ~1-frame attachment.
                // Direct `composeView.draw(canvas)` bypasses the parent draw
                // pass entirely, so visibility has no effect on the capture.
                visibility = View.INVISIBLE
                layoutParams = ViewGroup.LayoutParams(
                    widthPx,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setContent {
                    CompositionLocalProvider(
                        // The caller's fixed density (the Sanctum: XXHDPI, 1 dp =
                        // CARD_DENSITY px, fontScale CARD_FONT_SCALE).
                        //
                        // fontScale is the renderer's chosen body-text scale, NOT
                        // the system's user-accessibility value. Overriding
                        // LocalDensity here is what isolates the bitmap from the
                        // activity's Configuration; the chosen scale is a
                        // deterministic design parameter (see CARD_FONT_SCALE doc
                        // in SanctumShareCard.kt).
                        LocalDensity provides density,
                    ) {
                        content()
                    }
                }
            }

            var resumed = false

            val preDrawListener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (resumed) return true
                    // Retry-until-settled: Compose composition is async; the
                    // first preDraw may fire before composition applies its
                    // first measured layout. Return true (let the current
                    // draw pass run) and stay registered for the next.
                    if (composeView.measuredHeight <= 0 || !composeView.isLaidOut) {
                        return true
                    }
                    resumed = true
                    composeView.viewTreeObserver.removeOnPreDrawListener(this)

                    try {
                        // Re-measure with our own constraints so the activity-
                        // root's constraint chain (which may impose AT_MOST on
                        // height) does not leak into the captured geometry.
                        composeView.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        )
                        val capturedHeight = composeView.measuredHeight
                        if (capturedHeight <= 0) {
                            // Errant P1 2026-05-22: guard resume against an
                            // already-cancelled continuation (would otherwise
                            // throw IllegalStateException to no one).
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IllegalStateException(
                                        "Re-measured composeView height is non-positive ($capturedHeight)",
                                    ),
                                )
                            }
                            return true
                        }
                        composeView.layout(0, 0, widthPx, capturedHeight)

                        val result = capture(composeView, widthPx, capturedHeight)
                        if (cont.isActive) {
                            cont.resume(result)
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    } finally {
                        if (composeView.parent != null) {
                            decorView.removeView(composeView)
                        }
                    }
                    return true
                }
            }

            cont.invokeOnCancellation {
                // invokeOnCancellation runs on the cancelling dispatcher,
                // NOT necessarily the Main thread (Errant P1 2026-05-22).
                // decorView.removeView from a non-Main thread crashes; post
                // back to Main. removeOnPreDrawListener is thread-tolerant
                // but the View-tree mutation is not.
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    try {
                        composeView.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
                    } catch (_: Throwable) { /* observer may already be dead */ }
                    if (composeView.parent != null) {
                        decorView.removeView(composeView)
                    }
                }
            }

            composeView.viewTreeObserver.addOnPreDrawListener(preDrawListener)
            decorView.addView(composeView)
        }
    }

    /** Walk up the ContextWrapper chain until an Activity is found. */
    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    // CARD_WIDTH_PX + CARD_DENSITY are imported from SanctumShareCard (file-level
    // const) so the card composition + renderer see one source of truth.
    // The page-height ceiling: no page is taller (Amendment B: the train is laid over the stacked pages, so it no longer depends on this).
    // Sized at 1920dp x CARD_DENSITY to match the original 9:16 phone-portrait card concept.
    private const val PAGE_HEIGHT_PX = 1920 * 3 // 5760

    // Per-page chrome, G2.5. The Share card's geometry at this card's width: that card is 540 dp at
    // density 2 (1080 px), this one 3240 px, so one Share dp is PX_PER_SHARE_DP = 2 x (3240 / 1080) = 6 px.
    //
    // Layout (top to bottom of every page; the bottom mirrors it):
    //   [0 .. 132]        ground and Wheel                  (22 Share dp: the Share frame's inset)
    //   [132 .. 138]      hairline (1 Share dp), broken at the corners for the marks
    //   [138 .. 228]      gutter: clears the corner gaps (to 222 px at most)
    //   [228 .. h - 228]  content clip
    //   bottom gutter:    footer numeral (baseline 174 px above the edge), then the hairline
    private const val PX_PER_SHARE_DP = 6
    private const val PAGE_FRAME_INSET = 22 * PX_PER_SHARE_DP // 132 px
    private const val PAGE_FRAME_STROKE = 1 * PX_PER_SHARE_DP // 6 px
    private const val FRAME_MARK_PAD = 3 * PX_PER_SHARE_DP // 18 px: the Share mark's 3 dp either side
    private const val FILIGREE_GLYPH_PX: Float = 20 * SHARE_CARD_FONT_SCALE * PX_PER_SHARE_DP // 138 px: 20 sp at 1.15
    private const val CONTENT_INSET = 228 // 132 + 6 + 90
    private const val PAGE_FOOTER_TEXT_SIZE = 14 * 3 // 42 px
    private const val FOOTER_BASELINE_UP = 174
    private const val PAGE_BG_COLOR: Int = 0xFF050505.toInt() // MatteBlack, matches ui/theme/Color.kt
    private val PAGE_FOOTER_COLOR: Int = Gray2.toArgb() // the Share card's lifted Gray2
}
