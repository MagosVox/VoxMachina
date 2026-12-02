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

package com.voxmachinaaudio.player.ui.screens.studio

import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.screens.eq.generateBands
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tuning Studio G0b.2 fix-pass — proof artifacts for the three P0s remediated
 * this pass (shell-routing misroute, data-loss confirm gates, AutoEQ-lock
 * reachability). Targets the pure, Compose-free predicates
 * [TuningStudioShell] dispatches on ([resolveStudioShellKind],
 * [studioMutationControlsEnabled], [studioCurveReplaceNeedsConfirm]) — these
 * predicates are exactly what the composable's `when`/`if` gates call, so a
 * regression in the extracted function is a regression in the production
 * composable's behavior. Composable-level (Compose UI) exercise is
 * infra-blocked in this test tree (no working `createComposeRule` JVM
 * harness — `RackFocusGuardTest` KDoc precedent) and not attempted here.
 */
class TuningStudioShellRoutingAndGuardsTest {

    // ---- resolveStudioShellKind (Fix 1 — shell routing P0) ----

    /**
     * TA1: `resolveStudioShellKind(isPhoneFormFactor = true, orientation = Landscape)`
     *   — the EXACT post-rotation state a phone (sw<600) is in once Tuning
     *   Studio's `onOpenTuningStudio` force-rotates it — returns
     *   [StudioShellKind.Phone].
     * TA2 (user-observable, the P0 this closes): before this fixup, this
     *   exact scenario (phone, force-rotated to landscape) misrouted to
     *   [StudioShellKind.TabletPortrait] because the pre-fixup routing keyed
     *   on `voxDims.screenClass`, which measures the POST-ROTATION landscape
     *   WIDTH and reclassifies as XLarge/XXLarge for any phone in landscape.
     *   A phone user opening the Studio got a height-starved tablet modal
     *   instead of the fullscreen phone shell.
     * TA3: `isPhoneFormFactor` (computed from `smallestScreenWidthDp`, an
     *   orientation-invariant device property) takes unconditional priority
     *   over `orientation` in the routing predicate.
     */
    @Test
    fun `resolveStudioShellKind — phone form factor in forced-landscape config resolves to Phone shell`() {
        assertEquals(
            StudioShellKind.Phone,
            resolveStudioShellKind(isPhoneFormFactor = true, orientation = VoxOrientation.Landscape),
        )
    }

    @Test
    fun `resolveStudioShellKind — phone form factor in portrait also resolves to Phone shell`() {
        assertEquals(
            StudioShellKind.Phone,
            resolveStudioShellKind(isPhoneFormFactor = true, orientation = VoxOrientation.Portrait),
        )
    }

    @Test
    fun `resolveStudioShellKind — non-phone landscape resolves to TabletLandscape`() {
        assertEquals(
            StudioShellKind.TabletLandscape,
            resolveStudioShellKind(isPhoneFormFactor = false, orientation = VoxOrientation.Landscape),
        )
    }

    @Test
    fun `resolveStudioShellKind — non-phone portrait resolves to TabletPortrait`() {
        assertEquals(
            StudioShellKind.TabletPortrait,
            resolveStudioShellKind(isPhoneFormFactor = false, orientation = VoxOrientation.Portrait),
        )
    }

    // ---- studioMutationControlsEnabled (Fix 3 — AutoEQ lock P0) ----

    /**
     * TA1/TA2: `isAutoEqLocked = true` disables Studio mutation controls
     *   (mode chips, band stepper, Apply Now) even when
     *   `dspMutationEnabled = true` — the Studio previously had no
     *   reachability into EqScreen's local AutoEQ-locked state at all, so an
     *   AutoEQ-locked user could freely mutate the Studio's mode/bands/Apply
     *   while EqScreen's own band list sat correctly locked underneath.
     * TA3: AND-combines with the pre-existing I-ADOPTION-GATED
     *   `dspMutationEnabled` predicate rather than replacing it.
     */
    @Test
    fun `studioMutationControlsEnabled — AutoEQ-locked disables controls even when dspMutationEnabled is true`() {
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = true, isAutoEqLocked = true))
    }

    @Test
    fun `studioMutationControlsEnabled — unlocked and adoption-gated-true enables controls`() {
        assertTrue(studioMutationControlsEnabled(dspMutationEnabled = true, isAutoEqLocked = false))
    }

    @Test
    fun `studioMutationControlsEnabled — dspMutationEnabled false disables controls regardless of lock`() {
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = false, isAutoEqLocked = false))
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = false, isAutoEqLocked = true))
    }

    // ---- studioMutationControlsEnabled 3-arg overload (Gate G1 fix-pass,
    //      Logis P2) — proof artifact for the `isPainting` fold-in item 6/7
    //      splits on above: the 3-arg overload disables controls while a
    //      paint stroke is in flight, and matches the pre-existing 2-arg
    //      (default isPainting=false) behavior when a stroke is NOT in
    //      flight, so the pre-G1 call sites (the 2-arg tests above) are
    //      unaffected. ----

    @Test
    fun `studioMutationControlsEnabled — isPainting=true disables controls regardless of the other two args`() {
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = true, isAutoEqLocked = false, isPainting = true))
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = true, isAutoEqLocked = true, isPainting = true))
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = false, isAutoEqLocked = false, isPainting = true))
        assertFalse(studioMutationControlsEnabled(dspMutationEnabled = false, isAutoEqLocked = true, isPainting = true))
    }

    @Test
    fun `studioMutationControlsEnabled — isPainting=false matches the 2-arg (default) behavior`() {
        for (dspMutationEnabled in listOf(true, false)) {
            for (isAutoEqLocked in listOf(true, false)) {
                assertEquals(
                    studioMutationControlsEnabled(dspMutationEnabled, isAutoEqLocked),
                    studioMutationControlsEnabled(dspMutationEnabled, isAutoEqLocked, isPainting = false),
                )
            }
        }
    }

    // ---- studioCurveReplaceNeedsConfirm (Fix 2 — data-loss guards P0) ----

    /**
     * TA1: A GRAPHIC curve with a hand-edited band (dirty, no matching
     *   preset) returns `true` from [studioCurveReplaceNeedsConfirm] — the
     *   mode-switch / GRAPHIC band-count paths in [TuningStudioShell] arm
     *   `pendingModeSwitch` / `pendingGraphicBandCount` (confirm dialog)
     *   instead of calling `onConfigChanged` directly.
     * TA2 (the P0 this closes): before this fixup, tapping the mode chip or
     *   GRAPHIC band stepper on a hand-tuned curve silently regenerated
     *   fresh flat bands with NO confirmation — a customized EQ curve could
     *   be destroyed by a single mis-tap. The confirm gate now interposes
     *   between "user tapped a mutating control" and "bands actually
     *   regenerate."
     * TA3: Thin wrapper over the SAME `isDirty` (`EqFormatUtils.kt`) EqScreen's
     *   `changeBandCount` already uses — no second dirty-detection heuristic.
     */
    @Test
    fun `studioCurveReplaceNeedsConfirm — dirty GRAPHIC curve with no matching preset needs confirm`() {
        val bands = generateBands(10, EqMode.GRAPHIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 4.5f)
        }
        assertTrue(studioCurveReplaceNeedsConfirm(EqMode.GRAPHIC, bands, 10, emptyList()))
    }

    @Test
    fun `studioCurveReplaceNeedsConfirm — flat default curve does NOT need confirm`() {
        val bands = generateBands(10, EqMode.GRAPHIC)
        assertFalse(studioCurveReplaceNeedsConfirm(EqMode.GRAPHIC, bands, 10, emptyList()))
    }

    @Test
    fun `studioCurveReplaceNeedsConfirm — curve matching a saved preset does NOT need confirm`() {
        val bands = generateBands(10, EqMode.GRAPHIC).toMutableList().also {
            it[0] = it[0].copy(gainDb = 4.5f)
        }
        val preset = EqPresetStore.EqPreset(name = "Saved", mode = EqMode.GRAPHIC, bands = bands)
        assertFalse(studioCurveReplaceNeedsConfirm(EqMode.GRAPHIC, bands, 10, listOf(preset)))
    }

    @Test
    fun `studioCurveReplaceNeedsConfirm — dirty PARAMETRIC curve also needs confirm`() {
        // PARAMETRIC mode-switch confirm uses the same predicate as GRAPHIC
        // (only the band-COUNT stepper's PARAMETRIC branch is unguarded —
        // targeted single-band surgery, not a regenerate).
        val bands = generateBands(5, EqMode.PARAMETRIC).toMutableList().also {
            it[1] = it[1].copy(gainDb = -3.0f)
        }
        assertTrue(studioCurveReplaceNeedsConfirm(EqMode.PARAMETRIC, bands, 5, emptyList()))
    }

    // ---- shouldArmStroke (Gate G3 — paint-stroke arm-timing predicate) ----

    @Test
    fun `shouldArmStroke — active with zero prior drags is a stroke start, arms`() {
        assertTrue(shouldArmStroke(active = true, activeDragCount = 0))
    }

    @Test
    fun `shouldArmStroke — active mid-stroke (a second pointer) does NOT re-arm`() {
        assertFalse(shouldArmStroke(active = true, activeDragCount = 1))
        assertFalse(shouldArmStroke(active = true, activeDragCount = 2))
    }

    @Test
    fun `shouldArmStroke — inactive (stroke end) never arms, regardless of count`() {
        assertFalse(shouldArmStroke(active = false, activeDragCount = 0))
        assertFalse(shouldArmStroke(active = false, activeDragCount = 1))
    }

    // ---- resolveStudioApplyTapOutcome (Alteration Forbidden parity fix-pass,
    //      Regent ruling 2026-07-16) ----

    /**
     * TA1 (the P0 this closes): under BIT_PERFECT, an Apply Now tap ALWAYS
     *   routes to the "Alteration Forbidden" popup, never to [StudioApplyTapOutcome.Apply]
     *   — regardless of `mutationControlsEnabled`. Before this fixup,
     *   [TuningStudioShell]'s Apply Now had no `isBitPerfect` gate at all: a
     *   BP session reachable via the inline curve strip got a fully-live
     *   gilded Apply Now that silently no-oped downstream (a control that lies).
     */
    @Test
    fun `resolveStudioApplyTapOutcome — BIT_PERFECT always routes to the popup, never Apply`() {
        assertEquals(
            StudioApplyTapOutcome.ShowAlterationForbiddenPopup,
            resolveStudioApplyTapOutcome(isBitPerfect = true, mutationControlsEnabled = true),
        )
        assertEquals(
            StudioApplyTapOutcome.ShowAlterationForbiddenPopup,
            resolveStudioApplyTapOutcome(isBitPerfect = true, mutationControlsEnabled = false),
        )
    }

    /** TA2: not BP-locked and mutation-enabled — the ordinary Apply path, unchanged. */
    @Test
    fun `resolveStudioApplyTapOutcome — not bit-perfect and mutation-enabled routes to Apply`() {
        assertEquals(
            StudioApplyTapOutcome.Apply,
            resolveStudioApplyTapOutcome(isBitPerfect = false, mutationControlsEnabled = true),
        )
    }

    /**
     * TA3: not BP-locked but mutation-disabled (adoption gate / AutoEQ-lock /
     *   mid-stroke) — no-op. Unreachable via the UI in practice (the button's
     *   `enabled` is false in this case, so Compose swallows the tap before
     *   `onClick` ever fires) but covered here as the defense-in-depth
     *   double-gate this file's `selectMode`/`decrementBand`/`incrementBand`
     *   already establish the idiom for (FIX C notes).
     */
    @Test
    fun `resolveStudioApplyTapOutcome — not bit-perfect and mutation-disabled is Blocked`() {
        assertEquals(
            StudioApplyTapOutcome.Blocked,
            resolveStudioApplyTapOutcome(isBitPerfect = false, mutationControlsEnabled = false),
        )
    }
}
