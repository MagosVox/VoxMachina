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

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * House search field: per-keystroke, no-submit by default.
 * [imeAction] defaults to [ImeAction.Default] —
 * the SAME default `TextField` itself resolves when no `keyboardOptions` arg
 * is passed at all. The
 * three existing [com.voxmachinaaudio.player.ui.screens.LibraryScreen]
 * call sites omit [imeAction]/[onSubmit] entirely, so they resolve
 * [ImeAction.Default]/`null` and get the plain IME glyph:
 * no submit affordance, no explicit-search IME action,
 * [onQueryChanged] fires on every keystroke. Only a caller
 * that explicitly passes `imeAction = ImeAction.Search` (see [onSubmit])
 * gets the submit affordance; every other caller is unchanged.
 *
 * **[imeAction]/[onSubmit]** let a caller opt into an
 * explicit-submit keyboard search action (the
 * network-browse search field is explicit-submit via `ImeAction.Search`, NOT
 * a per-keystroke debounce) without forking a second search-field
 * composable. [onSubmit] fires from [KeyboardActions.onSearch] only — the
 * built-in clear affordance ([onQueryChanged] with an empty string) is
 * unchanged and independent of [onSubmit]. When [onSubmit] is non-null the
 * leading search glyph is ALSO rendered as a tappable [IconButton]
 * (a submit path must have a VISIBLE trigger, not
 * rely solely on an IME action glyph some keyboards never show); when
 * [onSubmit] is `null` (every [com.voxmachinaaudio.player.ui.screens.LibraryScreen]
 * call site) the glyph stays the original plain, non-clickable [Icon].
 */
@Composable
public fun SearchBar(
    query: String,
    onQueryChanged: (String) -> Unit,
    placeholder: String = "Search...",
    modifier: Modifier = Modifier.fillMaxWidth().padding(horizontal = LocalVoxDimensions.current.horizontalPadding),
    imeAction: ImeAction = ImeAction.Default,
    onSubmit: (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val borderColor = if (isFocused) WarmWhiteAccent.copy(alpha = 0.3f) else DimWhite.copy(alpha = 0.12f)

    val searchTextStyle = MaterialTheme.typography.bodySmall
    TextField(
        value = query,
        onValueChange = onQueryChanged,
        textStyle = searchTextStyle,
        placeholder = { Text(placeholder, color = LocalTextContrastColors.current.secondary, style = searchTextStyle,
            maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = {
            // A tappable submit trigger only
            // when a caller actually wired [onSubmit]; every LibraryScreen call
            // site (onSubmit == null) keeps the original plain, non-clickable
            // Icon unchanged.
            if (onSubmit != null) {
                IconButton(onClick = onSubmit) {
                    Icon(Icons.Filled.Search, "Search",
                        tint = if (isFocused) WarmWhiteAccent else DimWhite)
                }
            } else {
                Icon(Icons.Filled.Search, "Search",
                    tint = if (isFocused) WarmWhiteAccent else DimWhite)
            }
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChanged("") }) {
                    Icon(Icons.Filled.Close, "Clear", tint = DimWhite)
                }
            }
        },
        singleLine = true,
        interactionSource = interactionSource,
        keyboardOptions = KeyboardOptions(imeAction = imeAction),
        keyboardActions = KeyboardActions(onSearch = { onSubmit?.invoke() }),
        colors = TextFieldDefaults.colors(
            focusedTextColor = SoftWhite,
            unfocusedTextColor = SoftWhite,
            cursorColor = WarmWhiteAccent,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier.border(1.dp, borderColor, RoundedCornerShape(8.dp)),
    )
}
