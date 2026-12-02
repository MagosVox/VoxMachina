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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import kotlinx.coroutines.CoroutineScope

/**
 * The Playlists tab host's state for making a folder playlist, hoisted
 * beside the export selection so that BOTH hosts (the single-pane NavHost and the two-pane left pane) share
 * it and it survives rotation, the narrow/two-pane switch, a tab swap and process death:
 * - [pickerOpen]: the folder picker, as a layer over the Playlists screen (narrow) or its left pane (two-pane);
 * - [navStack]: the picker's drill path, a chain of folder paths;
 * - [chosenFolder]: the folder the listener chose; non-null means the create dialog is open;
 * - [includeSubfolders]: the create dialog's switch, which DEFAULTS ON;
 * - [createName]: the name the listener has typed, or null while they have typed nothing (the dialog then
 *   shows the free default name for the folder).
 *
 * Those five are saved. The create's own wait ([create]: busy, indicator, refusal) is NOT saved: a restored
 * "busy" with no coroutine behind it would be inert for ever. It IS hoisted: the dialog only renders it, and
 * the create runs in [scope], which lives with this state above the host swap, so a portrait/landscape swap
 * mid-create neither cancels the create nor resets the dialog.
 *
 * [justCreated] is deliberately NOT saved either: it is the rule a `Created` result handed the host, carried
 * into the new playlist's detail route for the few frames before the rule list shows it, so the page the
 * listener has just made is never bounced to a fallback (the missing-rule rule). It is
 * in-memory only, and the detail route clears it once the rule is in the list. [pendingOpen] is the same
 * rule, as a ONE-SHOT for whichever Playlists host is composed when the create completes: that host (and only
 * it, so never a stale navigation controller) opens the new playlist and consumes it.
 */
@Stable
class RootedFlowState internal constructor(
    scope: CoroutineScope,
    pickerOpen: Boolean,
    navStack: List<String>,
    chosenFolder: String?,
    includeSubfolders: Boolean = DEFAULT_INCLUDE_SUBFOLDERS,
    createName: String? = null,
) {
    var pickerOpen: Boolean by mutableStateOf(pickerOpen)
        private set
    var navStack: List<String> by mutableStateOf(navStack)
        private set
    var chosenFolder: String? by mutableStateOf(chosenFolder)
        private set
    var includeSubfolders: Boolean by mutableStateOf(includeSubfolders)
        private set
    var createName: String? by mutableStateOf(createName)
        private set
    var justCreated: RootedScroll? by mutableStateOf(null)
        private set
    var pendingOpen: RootedScroll? by mutableStateOf(null)
        private set

    /** The create dialog's wait: busy, indicator and a typed refusal. */
    internal val create = AwaitedSubmit(scope)

    /** From Folder tapped: the picker opens at the root. */
    fun openPicker() {
        pickerOpen = true
        navStack = emptyList()
        chosenFolder = null
        resetCreateInputs()
    }

    fun updateNavStack(stack: List<String>) {
        navStack = stack
    }

    /** The pinned action tapped: the create dialog opens over the picker, which stays where it is. */
    fun choose(folder: String) {
        resetCreateInputs()
        chosenFolder = folder
    }

    /** The create dialog closed without a playlist (Cancel, a tap outside, Back): the picker stays on the same folder. */
    fun dismissCreate() {
        chosenFolder = null
        resetCreateInputs()
    }

    /** The picker was left (Back at the root, the header glyph): nothing is stored, nothing remains. */
    fun closePicker() {
        pickerOpen = false
        navStack = emptyList()
        chosenFolder = null
        resetCreateInputs()
    }

    /** A playlist was made: the dialog and the picker are done, and the new rule is carried to its detail route. */
    fun created(rule: RootedScroll) {
        justCreated = rule
        closePicker()
    }

    /** The rule list now shows [justCreated]'s rule: the carried copy has done its work. */
    fun clearJustCreated() {
        justCreated = null
    }

    fun switchSubfolders(value: Boolean) {
        includeSubfolders = value
    }

    /** The listener typed [value] into the name field: it is theirs now, and a shown refusal is stale. */
    fun editName(value: String) {
        createName = value
        create.clearRefusal()
    }

    /**
     * Creates the playlist: [onCreate] gets the trimmed [name], [folder] and the switch as it stands NOW, in
     * [scope]. `Created` closes the picker and dialog ([created]) and raises [pendingOpen]; any other result
     * is shown inline ([rootedCreateRefusal]) with the inputs kept, and the dialog stays.
     */
    fun submitCreate(
        name: String,
        folder: String,
        onCreate: suspend (name: String, folder: String, includeSubfolders: Boolean) -> RootedScrollResult,
    ) {
        val include = includeSubfolders
        var made: RootedScroll? = null
        create.submit(
            action = {
                val result = onCreate(name, folder, include)
                if (result is RootedScrollResult.Created) {
                    made = result.rule
                    null
                } else {
                    rootedCreateRefusal(result)
                }
            },
            onSuccess = {
                made?.let { rule ->
                    created(rule)
                    pendingOpen = rule
                }
            },
        )
    }

    /** Takes the one-shot [pendingOpen] (null when none): the composed host that opens the playlist calls this first. */
    fun consumePendingOpen(): RootedScroll? = pendingOpen.also { pendingOpen = null }

    private fun resetCreateInputs() {
        includeSubfolders = DEFAULT_INCLUDE_SUBFOLDERS
        createName = null
        create.clearRefusal()
    }

    internal companion object {
        /** Lock 5.1 / 5.4.3: a folder playlist follows its subfolders unless the listener turns that off. */
        const val DEFAULT_INCLUDE_SUBFOLDERS = true

        fun saver(scope: CoroutineScope) = listSaver<RootedFlowState, Any?>(
            save = { listOf(it.pickerOpen, ArrayList(it.navStack), it.chosenFolder, it.includeSubfolders, it.createName) },
            restore = {
                @Suppress("UNCHECKED_CAST")
                RootedFlowState(
                    scope,
                    it[0] as Boolean,
                    (it[1] as List<String>).toList(),
                    it[2] as String?,
                    it[3] as Boolean,
                    it[4] as String?,
                )
            },
        )
    }
}

/** The host's [RootedFlowState], saved across process death; its create runs in a scope that outlives a host swap. */
@Composable
fun rememberRootedFlowState(): RootedFlowState {
    val scope = rememberCoroutineScope()
    return rememberSaveable(saver = RootedFlowState.saver(scope)) { RootedFlowState(scope, false, emptyList(), null) }
}
