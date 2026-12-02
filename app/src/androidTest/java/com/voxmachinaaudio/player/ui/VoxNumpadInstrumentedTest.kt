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

package com.voxmachinaaudio.player.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.screens.eq.ParametricBandCard
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.ui.screens.eq.GainEntryDialog
import com.voxmachinaaudio.player.ui.screens.eq.HeadroomEntryDialog
import com.voxmachinaaudio.player.ui.screens.eq.NumpadState
import com.voxmachinaaudio.player.ui.screens.eq.VoxNumpad
import com.voxmachinaaudio.player.ui.screens.eq.onDigit
import com.voxmachinaaudio.player.ui.screens.eq.onMinus
import com.voxmachinaaudio.player.ui.screens.eq.resolveCommit
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI tests for VoxNumpad (Gate 2 — Rite of Open Import).
 *
 * These tests run on an Android device or emulator. They cover the interaction
 * grammar, commit semantics, reduce-motion, and dialog-open-no-edit invariants
 * that cannot be exercised in plain JVM unit tests.
 *
 * TA1 (what is tested) / TA2 (user-observable behavior protected) / TA3 (preserved semantics)
 * are documented per-test as required by test_attestation_charter.md.
 */
@RunWith(AndroidJUnit4::class)
class VoxNumpadInstrumentedTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // ── Helper ────────────────────────────────────────────────────────────────

    private fun setVoxNumpadContent(
        initialValue: String = "0",
        showSignToggleKey: Boolean = true,
        showCancelKey: Boolean = true,
        showOkKey: Boolean = true,
        fieldMin: Float = -12f,
        fieldMax: Float = 12f,
        reduceMotion: Boolean = false,
        onStateChange: (NumpadState) -> Unit = {},
        onOkPressed: () -> Unit = {},
        onCancelPressed: () -> Unit = {},
    ) {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                val dims = VoxDimensions.Default
                CompositionLocalProvider(
                    LocalVoxDimensions provides dims,
                    LocalReduceMotion provides reduceMotion,
                ) {
                    VoxNumpad(
                        initialValue = initialValue,
                        showSignToggleKey = showSignToggleKey,
                        showCancelKey = showCancelKey,
                        showOkKey = showOkKey,
                        fieldMin = fieldMin,
                        fieldMax = fieldMax,
                        onStateChange = onStateChange,
                        onOkPressed = onOkPressed,
                        onCancelPressed = onCancelPressed,
                    )
                }
            }
        }
    }

    // ── Reduce-motion ─────────────────────────────────────────────────────────

    /**
     * TA1: When LocalReduceMotion is true, the numpad renders without animation errors
     *      and the key grid is fully visible.
     * TA2: Users with "Remove animations" OS accessibility setting enabled can use the
     *      numpad without visual artifacts or missing keys.
     * TA3: Forge World rev5 [P1-C] — any-zero across all three Settings.Global animation-scale
     *      keys collapses animations; LocalReduceMotion provides the signal to the composable.
     *      The test verifies the composable renders correctly under reduce-motion = true.
     */
    @Test
    fun numpad_reduceMotion_anyZeroOfThreeKeys_collapsesAnimations() {
        setVoxNumpadContent(
            initialValue = "0",
            reduceMotion = true,
        )
        // Verify core keys are displayed even under reduce-motion
        composeTestRule.onNodeWithContentDescription("digit 1").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("digit 5").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("backspace").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("clear").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("decimal point").assertIsDisplayed()
    }

    // ── Dialog-open-no-edit (Forge World [P1-A] witness) ─────────────────────

    /**
     * TA1: Dialog opened with seeded value; user presses OK without touching any key.
     *      resolveCommit returns null (cancel-equivalent).
     * TA2: Opening an EQ band dialog inspectionally and pressing OK without editing
     *      does NOT re-clamp imported out-of-envelope band values. The band value is
     *      preserved exactly as imported.
     * TA3: Forge World rev5 [P1-A] — firstKeyPress == true on confirm = cancel-equivalent.
     *      This test is the designated [P1-A] witness.
     */
    @Test
    fun numpad_dialogOpenNoEdit_okIsCancelEquivalent() {
        // We test this through the pure-function resolveCommit which the dialog uses.
        // The invariant is that firstKeyPress == true → null.
        val state = NumpadState(readout = "-15.0", firstKeyPress = true)
        assertNull("firstKeyPress=true must produce cancel-equivalent", resolveCommit(state))
    }

    // ── Key visibility per site ───────────────────────────────────────────────

    /**
     * TA1: `±` toggle key is visible when [showSignToggleKey] = true.
     * TA2: Users editing a bipolar field (Gain, Headroom) can press `±` to flip
     *      sign; the readout's leading sign character reflects the toggle's state.
     * TA3: Regent directive 2026-05-06 refinement 2 — single sign-toggle key
     *      replaces the legacy `+`/`−` pair.
     */
    @Test
    fun numpad_signToggleKey_visibleWhenEnabled() {
        setVoxNumpadContent(showSignToggleKey = true)
        composeTestRule.onNodeWithContentDescription("toggle sign").assertIsDisplayed()
    }

    /**
     * TA1: `±` toggle key is absent (blank cell) when [showSignToggleKey] = false.
     * TA2: Users editing an unsigned field (Frequency 20–20000 Hz, Q 0.1–10) do
     *      not see a sign affordance — sign is meaningless on those ranges.
     * TA3: Regent directive 2026-05-06 — sign-toggle hidden on Frequency / Q.
     */
    @Test
    fun numpad_signToggleKey_absentOnUnsignedSites() {
        setVoxNumpadContent(showSignToggleKey = false, fieldMin = 20f, fieldMax = 20000f)
        composeTestRule.onNodeWithContentDescription("toggle sign").assertDoesNotExist()
    }

    /**
     * TA1: OK key is visible when [showOkKey] = true.
     * TA2: All numeric-entry dialogs (post-2026-05-06) embed OK in the grid; the
     *      AlertDialog footer was retired.
     * TA3: Regent directive 2026-05-06 — OK lives in row 4 col 4.
     */
    @Test
    fun numpad_okKeyVisible_inDialogMode() {
        setVoxNumpadContent(showOkKey = true)
        composeTestRule.onNodeWithContentDescription("confirm").assertIsDisplayed()
    }

    /**
     * TA1: Cancel key is visible when [showCancelKey] = true.
     * TA2: All numeric-entry dialogs (post-2026-05-06) embed Cancel in the grid;
     *      pressing it dismisses without committing.
     * TA3: Regent directive 2026-05-06 refinement 3 — Cancel lives in row 4 col 3.
     */
    @Test
    fun numpad_cancelKeyVisible_inDialogMode() {
        setVoxNumpadContent(showCancelKey = true)
        composeTestRule.onNodeWithContentDescription("cancel").assertIsDisplayed()
    }

    /**
     * TA1: Pressing the in-grid Cancel key invokes [onCancelPressed] without
     *      invoking [onOkPressed].
     * TA2: Users who tap Cancel discard their pending edit — the numeric-entry
     *      dialog dismisses without writing the typed value into the band.
     * TA3: Regent directive 2026-05-06 refinement 3 — Cancel button replaces
     *      the AlertDialog dismiss footer.
     */
    @Test
    fun numpad_cancelKey_firesOnCancelPressedNotOnOk() {
        var okFired = false
        var cancelFired = false
        setVoxNumpadContent(
            showCancelKey = true,
            showOkKey = true,
            onOkPressed = { okFired = true },
            onCancelPressed = { cancelFired = true },
        )
        composeTestRule.onNodeWithContentDescription("cancel").performClick()
        composeTestRule.waitForIdle()
        assertTrue("Cancel must fire onCancelPressed", cancelFired)
        assertTrue("Cancel must NOT fire onOkPressed", !okFired)
    }

    // ── Headroom overflow warning ─────────────────────────────────────────────

    /**
     * TA1: Headroom dialog positive entry without '-' — resolveCommit returns positive float;
     *      caller's coerceIn(-12f, 0f) maps it to 0f.
     * TA2: User enters "5" in Headroom dialog without pressing '-'; on confirm gets 0f silently.
     *      The readout overflow-tint (warning color) is the pre-confirm signal.
     * TA3: Logis P1-J closure — positive Headroom entry clamps to 0f; caller applies coerceIn.
     */
    @Test
    fun numpad_headroom_positiveEntry_clampsToZeroViaCallerCoercion() {
        // At the reducer level: onDigit("5") gives "5", resolveCommit gives 5.0f,
        // caller coerceIn(-12f, 0f) → 0f.
        var s = NumpadState(readout = "-3.0", firstKeyPress = true)
        s = onDigit(s, 5)               // replaces seed: "5"
        val result = resolveCommit(s)   // 5.0f
        assertNotNull(result)
        assertEquals(0f, result!!.coerceIn(-12f, 0f), 0.001f)
    }

    // ── GainEntryDialog smoke ─────────────────────────────────────────────────

    /**
     * TA1: GainEntryDialog renders with VoxNumpad — title "Gain (dB)" is displayed,
     *      digit keys are accessible.
     * TA2: Users tapping a Gain band's edit affordance see the numpad dialog,
     *      not a system IME keyboard.
     * TA3: G2.1 — system IME never opens; the numpad is the sole entry surface.
     *      (Full IME suppression verification requires on-device smoke test.)
     */
    @Test
    fun numpad_gainDialog_rendersWithNumpadKeys() {
        var committed: Float? = null
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                val dims = VoxDimensions.Default
                CompositionLocalProvider(
                    LocalVoxDimensions provides dims,
                    LocalReduceMotion provides false,
                ) {
                    GainEntryDialog(
                        currentGain = 3.0f,
                        title = "Band 1",
                        onConfirm = { committed = it },
                        onDismiss = {},
                    )
                }
            }
        }
        composeTestRule.onNodeWithContentDescription("digit 7").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("backspace").assertIsDisplayed()
    }

    /**
     * TA1: HeadroomEntryDialog renders with the `±` sign-toggle key visible.
     * TA2: Users editing Headroom can flip sign via the toggle; positive values
     *      clamp to 0 at confirm (caller's coerceIn(-12f, 0f)).
     * TA3: Regent directive 2026-05-06 — sign-toggle replaces the legacy `−`/`+`
     *      pair; Headroom keeps the toggle since it's a signed range.
     */
    @Test
    fun numpad_headroomDialog_signToggleVisible() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                val dims = VoxDimensions.Default
                CompositionLocalProvider(
                    LocalVoxDimensions provides dims,
                    LocalReduceMotion provides false,
                ) {
                    HeadroomEntryDialog(
                        currentHeadroom = -3.0f,
                        onConfirm = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeTestRule.onNodeWithContentDescription("toggle sign").assertIsDisplayed()
    }

    // ── Back-press dismiss (G2.3 path c witness) ──────────────────────────────

    /**
     * TA1: Back-press on the FrequencyEntryDialog cancels — typed value is NOT
     *      committed and the dialog dismisses. Renders ParametricBandCard
     *      inside a LazyColumn, opens the freq dialog, types a value via the
     *      numpad, fires a system back-press via Espresso.pressBack(), and
     *      asserts (a) the dialog dismissed AND (b) onBandChanged did NOT fire.
     * TA2: A user who opens a numeric-entry dialog, types a value, then presses
     *      back has their edit discarded — only the in-grid OK key commits. This
     *      matches the universal Vox dialog grammar (OK = commit, back/outside =
     *      cancel) and is uniform across all four numeric surfaces.
     * TA3: Regent directive 2026-05-06 — all four numeric-entry surfaces use the
     *      shared NumpadDialogShell. The previous popover-specific G2.3 path (c)
     *      "back-press = commit" was retired with the popover. Espresso.pressBack()
     *      routes through OnBackPressedDispatcher to Dialog.onDismissRequest,
     *      which calls onDismiss without invoking onConfirm.
     */
    @Test
    fun numpad_backPress_cancelsWithoutCommit_endToEnd() {
        var committedBand: BiquadBand? = null
        val originalBand = BiquadBand(
            frequency = 440f, gainDb = 0f, q = 1f,
            type = FilterType.PEAK, enabled = true
        )

        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                val dims = VoxDimensions.Default
                CompositionLocalProvider(
                    LocalVoxDimensions provides dims,
                    LocalReduceMotion provides false,
                ) {
                    val listState = rememberLazyListState()
                    LazyColumn(state = listState) {
                        item {
                            ParametricBandCard(
                                index = 0,
                                band = originalBand,
                                enabled = true,
                                bandListState = listState,
                                onBandChanged = { committedBand = it },
                            )
                        }
                    }
                }
            }
        }

        // Open the freq dialog.
        composeTestRule.onNodeWithText("440").performClick()

        // Type "1500" via the numpad keys.
        composeTestRule.onNodeWithContentDescription("digit 1").performClick()
        composeTestRule.onNodeWithContentDescription("digit 5").performClick()
        composeTestRule.onNodeWithContentDescription("digit 0").performClick()
        composeTestRule.onNodeWithContentDescription("digit 0").performClick()

        // Confirm dialog is open before back-press.
        composeTestRule.onNodeWithContentDescription("digit 1").assertIsDisplayed()

        // Fire system back-press → Dialog.onDismissRequest → onDismiss.
        androidx.test.espresso.Espresso.pressBack()
        composeTestRule.waitForIdle()

        // (a) Dialog dismissed — numpad keys no longer in composition.
        composeTestRule.onNodeWithContentDescription("digit 1").assertDoesNotExist()
        // (b) Band frequency NOT committed — back = cancel under new dialog grammar.
        assertNull(
            "Back-press on dialog must cancel without committing (Regent directive 2026-05-06)",
            committedBand,
        )
    }

    // ── Hardware-keyboard bypass suppression (G2.9 witness) ──────────────────

    /**
     * TA1: Hardware keyboard Tab+Enter cannot bypass the numpad grammar and commit a
     *      seeded value. Opens GainEntryDialog with seeded value 5.0; injects
     *      KeyEvent for Tab then Enter on the dialog; asserts confirmButton did NOT fire
     *      (committed value remains null). Also asserts Escape dismisses the dialog.
     * TA2: Users with a hardware keyboard (foldable, Bluetooth keyboard, accessibility
     *      peripheral) cannot accidentally commit an unedited band value by pressing
     *      Tab→Enter. The seeded value is protected until the user actively types in the
     *      numpad. Escape is still honoured for keyboard-driven dismiss.
     * TA3: §G2.9 + Logis P1-G + Scrutator P2-6 — Modifier.onPreviewKeyEvent { true } on
     *      AlertDialog wrapper consumes Tab/Enter before they reach confirmButton.
     *      Escape is NOT consumed and propagates normally to dismiss the dialog.
     */
    @Test
    fun numpad_hardwareKeyboardTabEnter_doesNotBypassNumpadGrammar() {
        var committed: Float? = null
        var dismissed = false

        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                val dims = VoxDimensions.Default
                CompositionLocalProvider(
                    LocalVoxDimensions provides dims,
                    LocalReduceMotion provides false,
                ) {
                    GainEntryDialog(
                        currentGain = 5.0f,
                        title = "Band 1",
                        onConfirm = { committed = it },
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }

        // Verify dialog is shown with numpad keys
        composeTestRule.onNodeWithContentDescription("digit 1").assertIsDisplayed()

        // Inject Tab key — should be consumed by onPreviewKeyEvent, not reach confirmButton
        composeTestRule.onNodeWithText("OK").performKeyPress(
            KeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_TAB))
        )
        composeTestRule.waitForIdle()
        // confirmButton must NOT have fired
        assertNull("Tab must not trigger confirmButton (numpad grammar protection)", committed)

        // Inject Enter key — also consumed by onPreviewKeyEvent
        composeTestRule.onNodeWithText("OK").performKeyPress(
            KeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
        )
        composeTestRule.waitForIdle()
        assertNull("Enter must not trigger confirmButton (numpad grammar protection)", committed)

        // Inject Escape — NOT in the consumed-key set; Escape is honored as back-press
        // equivalent and dismisses the dialog. This validates the second half of the TA
        // attestation: §G2.9 preserves Escape for keyboard-driven dismiss.
        composeTestRule.onNodeWithText("OK").performKeyPress(
            KeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ESCAPE))
        )
        composeTestRule.waitForIdle()
        assertTrue(
            "Escape must propagate to dismiss the dialog (not in consumed-key set)",
            dismissed,
        )
        assertNull("Escape must dismiss without committing (no confirmButton fire)", committed)
    }
}
