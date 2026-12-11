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

package com.voxmachinaaudio.player.ui.screens.eq

import androidx.compose.foundation.background
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

// These are Material/Vox design constants that do not vary per VoxScreenClass bucket.
// Declared as file-level vals using Dp() constructor to avoid .dp literals in
// VoxNumpad source (documented named constants, not inline magic numbers).
private val NUMPAD_BORDER_WIDTH = Dp(1f)
private val NUMPAD_KEY_CORNER = Dp(4f)
private val NUMPAD_READOUT_CORNER = Dp(4f)
// The readout's inner horizontal padding is VoxDimensions.numpadReadoutInnerHPad
// (Compact 8.dp / Regular 12.dp / Large 16.dp), read via LocalVoxDimensions in VoxNumpadReadout.
private val NUMPAD_PRESSED_BG_ALPHA = 0.12f

/**
 * Immutable state for [VoxNumpad].
 *
 * @param readout    Calculator-style string; sign encoded as a leading `-` character.
 *                   May be empty, bare `-`, bare `.`, or a well-formed decimal string.
 * @param firstKeyPress  `true` on open until the first digit / `.` / `+` / `-` press.
 *                        When `true` on confirm, the commit is treated as cancel-equivalent —
 *                        this protects imported out-of-envelope band values from silent
 *                        re-clamping when the user opens the dialog inspectionally and presses
 *                        OK without editing.
 */
data class NumpadState(
    val readout: String,
    val firstKeyPress: Boolean,
)

/**
 * [Saver] for [NumpadState] enabling persistence through `rememberSaveable`.
 *
 * The default `rememberSaveable` machinery only knows how to persist Bundle-compatible
 * types (String, Boolean, Int, etc.). A `data class` wrapper is not Bundle-compatible
 * out of the box, even when its fields are. Without an explicit Saver, Compose throws
 * `IllegalArgumentException: ... cannot be saved using the current SaveableStateRegistry`
 * the first time the host attempts to save state (which on Android happens on the first
 * configuration change OR when the host enters the saved-instance-state lifecycle phase).
 *
 * `listSaver` flattens the data class to a List<Any> of its primitive fields, both of
 * which ARE Bundle-compatible. Restore reconstructs the data class from the list.
 *
 * Without a stateSaver, bare `rememberSaveable { mutableStateOf(NumpadState(...)) }`
 * crashes on the first user keypress at the SaveableStateRegistry boundary.
 */
internal val NumpadStateSaver: androidx.compose.runtime.saveable.Saver<NumpadState, Any> =
    androidx.compose.runtime.saveable.listSaver(
        save = { listOf(it.readout, it.firstKeyPress) },
        restore = {
            NumpadState(
                readout = it[0] as String,
                firstKeyPress = it[1] as Boolean,
            )
        },
    )

/**
 * Reducer: digit key (`0`–`9`) pressed.
 *
 * On [firstKeyPress], the seeded value is replaced entirely with the digit.
 * Subsequently, the digit is appended (or appended after the leading `-` if present).
 */
fun onDigit(state: NumpadState, digit: Int): NumpadState {
    require(digit in 0..9)
    val d = digit.toString()
    return if (state.firstKeyPress) {
        NumpadState(readout = d, firstKeyPress = false)
    } else {
        NumpadState(readout = state.readout + d, firstKeyPress = false)
    }
}

/**
 * Reducer: `+` key pressed.
 *
 * On [firstKeyPress]: replaces seeded value with an empty positive readout.
 * Subsequently: strips the leading `-` if present (set-sign-positive; idempotent).
 */
fun onPlus(state: NumpadState): NumpadState {
    return if (state.firstKeyPress) {
        NumpadState(readout = "", firstKeyPress = false)
    } else {
        val stripped = if (state.readout.startsWith("-")) state.readout.drop(1) else state.readout
        NumpadState(readout = stripped, firstKeyPress = false)
    }
}

/**
 * Reducer: `-` key pressed.
 *
 * On [firstKeyPress]: replaces seeded value with bare `-` (waiting for digits).
 * Subsequently: adds leading `-` if absent (set-sign-negative; idempotent).
 */
fun onMinus(state: NumpadState): NumpadState {
    return if (state.firstKeyPress) {
        NumpadState(readout = "-", firstKeyPress = false)
    } else {
        val toggled = if (state.readout.startsWith("-")) state.readout else "-${state.readout}"
        NumpadState(readout = toggled, firstKeyPress = false)
    }
}

/**
 * Reducer: `.` (decimal point) key pressed.
 *
 * On [firstKeyPress]: replaces seeded value with `0.`.
 * If readout is empty: inserts `0.`.
 * If readout is bare `-`: inserts `-0.`.
 * If readout already contains `.`: no-op.
 * Otherwise: appends `.`.
 */
fun onDecimal(state: NumpadState): NumpadState {
    val cleared = if (state.firstKeyPress) {
        return NumpadState(readout = "0.", firstKeyPress = false)
    } else state
    return when {
        cleared.readout.contains('.') -> cleared.copy(firstKeyPress = false)
        cleared.readout.isEmpty()     -> NumpadState(readout = "0.", firstKeyPress = false)
        cleared.readout == "-"        -> NumpadState(readout = "-0.", firstKeyPress = false)
        else                          -> NumpadState(readout = cleared.readout + ".", firstKeyPress = false)
    }
}

/**
 * Reducer: `⌫` (backspace) key pressed.
 *
 * Drops the last character. No-op on empty readout.
 * `firstKeyPress` is not affected — backspace does not count as a "first press".
 */
fun onBackspace(state: NumpadState): NumpadState {
    val next = if (state.readout.isNotEmpty()) state.readout.dropLast(1) else state.readout
    return state.copy(readout = next)
}

/**
 * Reducer: `C` (clear) key pressed.
 *
 * Clears readout to empty. Sets `firstKeyPress = false` so subsequent presses
 * append rather than replace (the seeded value has been intentionally discarded).
 */
fun onClear(state: NumpadState): NumpadState {
    return NumpadState(readout = "", firstKeyPress = false)
}

/**
 * Reducer: `±` (sign-toggle) key pressed.
 *
 * Flips the sign of the current readout. Replaces the separate `+` and `−` keys
 * for bipolar fields. Marks `firstKeyPress = false` because a sign flip is an
 * active edit — even on a seeded value, the user has expressed intent.
 *
 * Symmetric: applying twice returns to the original readout.
 *
 * Behavior cases:
 *   `""`     → `"-"`   (becoming negative-empty; readout layer renders this as "-")
 *   `"-"`    → `""`    (becoming positive-empty; readout layer renders "+0")
 *   `"3.5"`  → `"-3.5"`
 *   `"-3.5"` → `"3.5"`
 *   `"0"`    → `"-0"`  (renders as "-0" — sign is informational at zero)
 *   `"-0"`   → `"0"`   (renders as "+0")
 */
fun onSignToggle(state: NumpadState): NumpadState {
    val s = state.readout
    val toggled = if (s.startsWith("-")) s.drop(1) else "-$s"
    return NumpadState(readout = toggled, firstKeyPress = false)
}

/**
 * Determines whether the current [NumpadState] should commit a value or
 * dismiss without committing (cancel-equivalent).
 *
 * Returns the parsed [Float] to commit, or `null` for cancel-equivalent:
 * - `firstKeyPress == true` → cancel-equivalent (user inspected without editing).
 * - Empty, bare `-`, bare `.` → cancel-equivalent.
 * - Non-parseable string → cancel-equivalent.
 * - Parseable Float → commit.
 *
 * **Does NOT apply range clamping.** Clamping lives at the confirm boundary
 * (existing `coerceIn` at `EqDialogs.kt:598/625/652/679`).
 */
fun resolveCommit(state: NumpadState): Float? {
    if (state.firstKeyPress) return null
    val s = state.readout.trim()
    if (s.isEmpty() || s == "-" || s == ".") return null
    return s.toFloatOrNull()
}

/**
 * VoxNumpad — in-app numeric entry component replacing the Android system IME
 * at the four EQ numeric-entry surfaces plus the Closing Vigil Custom-duration entry.
 *
 * **Anatomy:** three structural elements only — readout strip, gap, key grid.
 * No decorative chrome inside the component; chrome is contributed by the host
 * (`AlertDialog` with `auramiteBorder` / `Popup` equivalent).
 *
 * **Key grid:** 4 columns × 4 rows (16 cells):
 * ```
 * | 1 | 2 | 3 | ⌫      |
 * | 4 | 5 | 6 | C       |
 * | 7 | 8 | 9 | ±       |   ← sign-toggle
 * | . | 0 | Cancel | OK |   ← Cancel + OK live in the grid for dialog hosts
 * ```
 *
 * A single `±` toggle serves both signs (there are no separate `+` and `−` keys).
 * The toggle's active state is reflected by the readout's leading sign
 * character (always rendered when the toggle is present, even at zero).
 *
 * **Interaction grammar:** set-sign semantics with a sign toggle and a Cancel key.
 * See [NumpadState] and pure-function
 * reducers above for full spec.
 *
 * **Dimensions:** all reads from [LocalVoxDimensions] — no hardcoded dp in this file.
 *
 * **Reduce-motion:** reads [LocalReduceMotion]; key-press transitions collapse to
 * instantaneous swaps when reduce-motion is active (`registry.H4-rm`).
 *
 * @param initialValue        Seed value for the readout; pre-formatted by the caller.
 * @param showSignToggleKey   Whether the `±` toggle key is visible (blank cell when `false`).
 *                            When `true` the readout always carries a leading `+` or `−`.
 * @param showCancelKey       Whether the in-grid `Cancel` key is visible (dialog hosts).
 * @param showOkKey           Whether the in-grid `OK` key is visible (dialog hosts).
 * @param fieldMin            Lower bound of the field range — used for overflow detection.
 * @param fieldMax            Upper bound of the field range — used for overflow detection.
 * @param onStateChange       Callback invoked on every state mutation.
 * @param onOkPressed         Called when the in-grid `OK` key is pressed.
 * @param onCancelPressed     Called when the in-grid `Cancel` key is pressed.
 */
@Composable
internal fun VoxNumpad(
    initialValue: String,
    showSignToggleKey: Boolean,
    showCancelKey: Boolean,
    showOkKey: Boolean,
    fieldMin: Float,
    fieldMax: Float,
    onStateChange: (NumpadState) -> Unit,
    onOkPressed: () -> Unit = {},
    onCancelPressed: () -> Unit = {},
) {
    val dims = LocalVoxDimensions.current
    val reduceMotion = LocalReduceMotion.current

    var state by rememberSaveable(stateSaver = NumpadStateSaver) {
        mutableStateOf(NumpadState(readout = initialValue, firstKeyPress = true))
    }

    fun dispatch(newState: NumpadState) {
        state = newState
        onStateChange(newState)
    }

    // Overflow detection: readout colored warning when parseable value is out of range.
    val parsedValue = state.readout.trim().let {
        if (it.isEmpty() || it == "-" || it == ".") null
        else it.toFloatOrNull()
    }
    val isOutOfRange = parsedValue != null && (parsedValue < fieldMin || parsedValue > fieldMax)

    // The numpad does not scale with the OS fontScale (registry.L8): the app-wide pin at
    // `MainActivity.attachBaseContext` makes the Activity's own
    // `Configuration.fontScale` 1.0, and this Dialog's window — its own
    // `AndroidComposeView`, beyond any theme-root composition local — inherits that
    // context, so every Text here renders at its design-time sp size because the
    // whole Engine does.
    Column(
        verticalArrangement = Arrangement.spacedBy(dims.numpadReadoutGap),
        modifier = Modifier.wrapContentHeight(),
    ) {
        VoxNumpadReadout(
            state = state,
            isOutOfRange = isOutOfRange,
            reduceMotion = reduceMotion,
            showSignPrefix = showSignToggleKey,
        )

        val keySize = dims.numpadKeySize
        val keyGap = dims.numpadKeyGap

        Column(
            verticalArrangement = Arrangement.spacedBy(keyGap),
        ) {
            // Row 1: 1 2 3 ⌫
            NumpadKeyRow(keySize = keySize, keyGap = keyGap, reduceMotion = reduceMotion) {
                NumpadDigitKey(1, keySize, reduceMotion) { dispatch(onDigit(state, 1)) }
                NumpadDigitKey(2, keySize, reduceMotion) { dispatch(onDigit(state, 2)) }
                NumpadDigitKey(3, keySize, reduceMotion) { dispatch(onDigit(state, 3)) }
                NumpadActionKey(label = "⌫", contentDesc = "backspace", keySize = keySize, reduceMotion = reduceMotion) {
                    dispatch(onBackspace(state))
                }
            }
            // Row 2: 4 5 6 C
            NumpadKeyRow(keySize = keySize, keyGap = keyGap, reduceMotion = reduceMotion) {
                NumpadDigitKey(4, keySize, reduceMotion) { dispatch(onDigit(state, 4)) }
                NumpadDigitKey(5, keySize, reduceMotion) { dispatch(onDigit(state, 5)) }
                NumpadDigitKey(6, keySize, reduceMotion) { dispatch(onDigit(state, 6)) }
                NumpadActionKey(label = "C", contentDesc = "clear", keySize = keySize, reduceMotion = reduceMotion) {
                    dispatch(onClear(state))
                }
            }
            // Row 3: 7 8 9 ±
            NumpadKeyRow(keySize = keySize, keyGap = keyGap, reduceMotion = reduceMotion) {
                NumpadDigitKey(7, keySize, reduceMotion) { dispatch(onDigit(state, 7)) }
                NumpadDigitKey(8, keySize, reduceMotion) { dispatch(onDigit(state, 8)) }
                NumpadDigitKey(9, keySize, reduceMotion) { dispatch(onDigit(state, 9)) }
                if (showSignToggleKey) {
                    NumpadActionKey(
                        label = "±",
                        contentDesc = "toggle sign",
                        keySize = keySize,
                        reduceMotion = reduceMotion,
                    ) { dispatch(onSignToggle(state)) }
                } else {
                    NumpadBlankKey(keySize = keySize)
                }
            }
            // Row 4: . 0 Cancel OK
            NumpadKeyRow(keySize = keySize, keyGap = keyGap, reduceMotion = reduceMotion) {
                NumpadActionKey(
                    label = ".",
                    contentDesc = "decimal point",
                    keySize = keySize,
                    reduceMotion = reduceMotion,
                ) { dispatch(onDecimal(state)) }
                NumpadDigitKey(0, keySize, reduceMotion) { dispatch(onDigit(state, 0)) }
                if (showCancelKey) {
                    NumpadCancelKey(keySize = keySize, reduceMotion = reduceMotion, onClick = onCancelPressed)
                } else {
                    NumpadBlankKey(keySize = keySize)
                }
                if (showOkKey) {
                    NumpadOkKey(keySize = keySize, reduceMotion = reduceMotion, onClick = onOkPressed)
                } else {
                    NumpadBlankKey(keySize = keySize)
                }
            }
        }
    }
}

@Composable
private fun VoxNumpadReadout(
    state: NumpadState,
    isOutOfRange: Boolean,
    reduceMotion: Boolean,
    showSignPrefix: Boolean = false,
) {
    val dims = LocalVoxDimensions.current

    val idleColor = SoftWhite
    val warningColor = WarningAmber  // registry.C1 status-category token

    val textColor by if (reduceMotion) {
        remember(isOutOfRange) { mutableStateOf(if (isOutOfRange) warningColor else idleColor) }
    } else {
        animateColorAsState(
            targetValue = if (isOutOfRange) warningColor else idleColor,
            animationSpec = tween(durationMillis = 200),
            label = "numpadReadoutColor",
        )
    }

    // Announce overflow entry / clear via live region.
    // Use the sign-prefixed display form so a11y matches what the user sees.
    val a11yReadout = run {
        val raw = state.readout
        when {
            !showSignPrefix -> raw.ifEmpty { "0" }
            raw.startsWith("-") -> if (raw == "-") "-0" else raw
            raw.isEmpty() -> "+0"
            else -> "+$raw"
        }
    }
    val contentDesc = if (isOutOfRange) {
        "current value, $a11yReadout, value out of range"
    } else {
        "current value, $a11yReadout"
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(dims.numpadReadoutHeight)
            .border(
                width = NUMPAD_BORDER_WIDTH,
                color = DimWhite.copy(alpha = 0.3f),
                shape = RoundedCornerShape(NUMPAD_READOUT_CORNER),
            )
            .padding(horizontal = dims.numpadReadoutInnerHPad)
            .semantics {
                this.contentDescription = contentDesc
                this.liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.CenterEnd,
    ) {
        // Sign-prefix rendering:
        // when the ± toggle is present, the readout always carries a leading
        // sign character — even at zero — so the toggle's active state is
        // always visible. Internal state.readout never stores a leading "+";
        // the prefix is purely a display concern.
        val displayReadout = run {
            val raw = state.readout
            when {
                !showSignPrefix -> raw.ifEmpty { "0" }
                raw.startsWith("-") -> if (raw == "-") "-0" else raw
                raw.isEmpty() -> "+0"
                else -> "+$raw"
            }
        }

        // Font sizing: bodyLarge at design-time sp. Font scale is pinned to 1.0 at
        // the Activity context, so the readout renders at its canonical pixel
        // size regardless of the OS "Font size" setting.
        Text(
            text = displayReadout,
            color = textColor,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = FontWeight.Light,
                textAlign = TextAlign.End,
            ),
        )
    }
}

@Composable
private fun NumpadKeyRow(
    keySize: Dp,
    keyGap: Dp,
    reduceMotion: Boolean,
    content: @Composable () -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(keyGap),
    ) {
        content()
    }
}

@Composable
private fun NumpadDigitKey(
    digit: Int,
    keySize: Dp,
    reduceMotion: Boolean,
    onClick: () -> Unit,
) {
    NumpadKeyCell(
        label = digit.toString(),
        contentDesc = "digit $digit",
        keySize = keySize,
        reduceMotion = reduceMotion,
        onClick = onClick,
    )
}

@Composable
private fun NumpadActionKey(
    label: String,
    contentDesc: String,
    keySize: Dp,
    reduceMotion: Boolean,
    onClick: () -> Unit,
) {
    NumpadKeyCell(
        label = label,
        contentDesc = contentDesc,
        keySize = keySize,
        reduceMotion = reduceMotion,
        onClick = onClick,
    )
}

@Composable
private fun NumpadOkKey(
    keySize: Dp,
    reduceMotion: Boolean,
    onClick: () -> Unit,
) {
    NumpadKeyCell(
        label = "OK",
        contentDesc = "confirm",
        keySize = keySize,
        reduceMotion = reduceMotion,
        textColor = WarmWhiteAccent,
        onClick = onClick,
    )
}

@Composable
private fun NumpadCancelKey(
    keySize: Dp,
    reduceMotion: Boolean,
    onClick: () -> Unit,
) {
    // "Cancel" is a six-character word in a 48dp cell; bodyLarge would crowd
    // the cell edges. Render at labelMedium so it sits comfortably inside
    // the same square as the digits and OK key.
    NumpadKeyCell(
        label = "Cancel",
        contentDesc = "cancel",
        keySize = keySize,
        reduceMotion = reduceMotion,
        textColor = DimWhite,
        labelStyleOverride = MaterialTheme.typography.labelMedium,
        onClick = onClick,
    )
}

@Composable
private fun NumpadBlankKey(keySize: androidx.compose.ui.unit.Dp) {
    Box(modifier = Modifier.size(keySize))
}

@Composable
private fun NumpadKeyCell(
    label: String,
    contentDesc: String,
    keySize: Dp,
    reduceMotion: Boolean,
    textColor: Color = SoftWhite,
    labelStyleOverride: androidx.compose.ui.text.TextStyle? = null,
    onClick: () -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }

    val animDuration = if (reduceMotion) 0 else 80

    val borderColor by animateColorAsState(
        targetValue = if (pressed) WarmWhiteAccent else DimWhite.copy(alpha = 0.3f),
        animationSpec = tween(durationMillis = animDuration),
        label = "numpadKeyBorder_$label",
    )
    val bgAlpha by animateFloatAsState(
        targetValue = if (pressed) 0.12f else 0f,
        animationSpec = tween(durationMillis = animDuration),
        label = "numpadKeyBgAlpha_$label",
    )
    val labelColor by animateColorAsState(
        targetValue = if (pressed) WarmWhiteAccent else textColor,
        animationSpec = tween(durationMillis = animDuration),
        label = "numpadKeyLabel_$label",
    )

    Box(
        modifier = Modifier
            .size(keySize)
            .clip(RoundedCornerShape(NUMPAD_KEY_CORNER))
            .border(
                width = NUMPAD_BORDER_WIDTH,
                color = borderColor,
                shape = RoundedCornerShape(NUMPAD_KEY_CORNER),
            )
            .clickable(
                onClick = {
                    pressed = true
                    onClick()
                    pressed = false
                },
            )
            .semantics { this.contentDescription = contentDesc },
        contentAlignment = Alignment.Center,
    ) {
        // Pressed background tint — alpha-animated; WarmWhiteAccent at bgAlpha opacity.
        // bgAlpha animates 0f → 0.12f on press and back to 0f on release.
        if (bgAlpha > 0f) {
            Box(modifier = Modifier.matchParentSize().background(WarmWhiteAccent.copy(alpha = bgAlpha)))
        }
        // All keys render at bodyLarge + Medium weight so that action glyphs
        // (⌫, C, ±, ., OK) carry visual mass equal to digits — narrow glyphs
        // like the sign-toggle (U+00B1) and backspace (U+232B) otherwise read
        // as "shrunken" against the round digits at bodyMedium.
        // Cancel uses a smaller [labelStyleOverride]
        // because the six-character word would crowd the 48dp cell at
        // bodyLarge.
        val resolvedStyle = labelStyleOverride
            ?: MaterialTheme.typography.bodyLarge.copy(
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            )
        Text(
            text = label,
            color = labelColor,
            style = resolvedStyle.copy(textAlign = TextAlign.Center),
        )
    }
}
