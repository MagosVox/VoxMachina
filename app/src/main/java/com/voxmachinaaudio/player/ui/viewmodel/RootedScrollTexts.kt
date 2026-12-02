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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult

/**
 * Every listener-facing string of the Rooted Scroll's surfaces, as one pure
 * object pinned by a JVM test, after the `TransferSummaryTexts` precedent: the Compose layer carries no copy of
 * its own.
 *
 * **Vocabulary.** The listener meets "playlist", "folder", "library", "Archives" and "the Engine". The words
 * "scroll" and "rule" never reach the listener, in a visible string or an accessibility description. Quotes are
 * straight ASCII, as the shipped dialogs'. No Warhammer term, no "honest", no "bit-exact", and no "deleted" in
 * either NoTracks text.
 */
object RootedScrollTexts {

    private fun tracks(n: Int) = if (n == 1) "1 track" else "$n tracks"

    const val FROM_FOLDER_LABEL = "From Folder"

    const val LIVE_PROMISE =
        "This playlist follows the folder. As the library gains or loses tracks there, the playlist does too."

    const val PICKER_TITLE = "CHOOSE A FOLDER"
    const val PICKER_ROOT_HINT = "Open a folder, then choose it."
    const val PICKER_ONLY_WITH_TRACKS = "Only folders that hold tracks, directly or beneath them, are listed."

    /** The pinned primary: `Choose "{name}"` (the folder's leaf name, or the volume label at a volume root). */
    fun chooseAction(name: String) = "Choose \"$name\""

    /** The action's readout: `{n} tracks in all` when the folder has subfolders, else `{n} tracks`. */
    fun chooseCount(n: Int, hasSubfolders: Boolean) = if (hasSubfolders) "${tracks(n)} in all" else tracks(n)

    /** A row's subtitle over the RECURSIVE count: `{s} subfolders · {n} tracks in all`, or `{n} tracks` for a leaf. */
    fun pickerRowSubtitle(subfolders: Int, n: Int) =
        if (subfolders > 0) "$subfolders subfolder${if (subfolders == 1) "" else "s"} · ${tracks(n)} in all" else tracks(n)

    const val OTHER_SOURCES_REASON = "Cannot be chosen: the Engine cannot trace these sources to a folder."

    /** The disabled Other Sources row's subtitle: the reason, then the shipped count pattern. */
    fun otherSourcesSubtitle(n: Int) = "$OTHER_SOURCES_REASON ${tracks(n)}"
    const val PICKER_PENDING = "The Engine has not yet gathered its library. Its folders will appear here once it has."
    const val PICKER_NO_LIBRARY = "The Archives hold no tracks, so there is no folder to choose."
    const val PICKER_ONLY_OPAQUE =
        "Every track in the Archives comes from a source the Engine cannot trace to a folder, so there is none to choose."

    /**
     * Shown beneath a folder that has no subfolder, above its pinned action. It states what the listener sees, a list without rows, not a fact about the disk.
     */
    const val PICKER_LEAF = "No subfolder here holds tracks."

    /** The picker's back-chevron description (the in-body "up one level" control). */
    const val NAVIGATE_UP = "Navigate up"

    const val FROM_FOLDER_EMPTY = "From Folder is unavailable: the Archives hold no tracks."

    const val CREATE_TITLE = "New Playlist From Folder"
    const val FOLDER_A11Y = "Folder"
    const val INCLUDE_SUBFOLDERS = "Include subfolders"

    /** The live count beside the switch (`1 track`, `0 tracks`). */
    fun liveCount(n: Int) = tracks(n)
    const val ZERO_COUNT_WARNING =
        "No tracks lie directly in this folder. The playlist stays empty until some are added, or subfolders are included."

    /** The same warning with the switch ON: the count is recursive, so "directly" and "included" would be false. */
    const val ZERO_COUNT_WARNING_SUBFOLDERS_ON =
        "No tracks lie in this folder or beneath it. The playlist stays empty until some are added."

    /** The warning that matches the switch: the direct-tracks text with it off, the recursive text with it on. */
    fun zeroCountWarning(includeSubfolders: Boolean) =
        if (includeSubfolders) ZERO_COUNT_WARNING_SUBFOLDERS_ON else ZERO_COUNT_WARNING
    const val NAME_TAKEN = "A folder playlist with this name already exists"
    const val NAME_INVALID = "A name is needed."
    const val STORE_FAILED_CREATE = "The playlist could not be saved, so none was created."
    const val STORE_FAILED_CHANGE = "The change could not be saved, so the playlist is as it was."

    /**
     * A reorder refused at the settle edge because something changed during the drag: the library began a scan, the
     * store became unreadable, or the playlist left its track list. Not a store result, so it is not [refusalOf]'s; the words are the
     * failed change's, which are true of it.
     */
    const val ORDER_NOT_SAVED = STORE_FAILED_CHANGE

    /**
     * A reorder of the Playlists tab's cards that the store did not take: either
     * group's, told by the host. A sibling of [STORE_FAILED_CHANGE], which speaks of one playlist; this one speaks of
     * the cards' order, and is true of the group as it stands (nothing was written).
     */
    const val SHELF_ORDER_NOT_SAVED = "The new order could not be saved, so the playlists are as they were."
    const val NOT_FOUND = "This playlist no longer exists."

    /**
     * THE one mapping from a typed store result to the text it says, or null when it says nothing (a success):
     * the create dialog's inline refusal, the rename dialog's, the edit toast and the delete toast all read it,
     * so a result cannot say two things. [NAME_TAKEN] and [NAME_INVALID] read the same everywhere. A store that
     * could not write reads [STORE_FAILED_CHANGE] for an edit and [STORE_FAILED_CREATE] ("none was created") for
     * a create; a missing playlist reads [NOT_FOUND] for an edit. A create can answer only Created or a refusal,
     * so [forCreate] reads every other result (NotFound and the edit-only successes included) as
     * [STORE_FAILED_CREATE]; for an edit a successful result says nothing.
     */
    fun refusalOf(result: RootedScrollResult, forCreate: Boolean = false): String? = when (result) {
        RootedScrollResult.NameTaken -> NAME_TAKEN
        RootedScrollResult.InvalidName -> NAME_INVALID
        is RootedScrollResult.Created -> null
        RootedScrollResult.StoreFailed -> if (forCreate) STORE_FAILED_CREATE else STORE_FAILED_CHANGE
        RootedScrollResult.NotFound -> if (forCreate) STORE_FAILED_CREATE else NOT_FOUND
        is RootedScrollResult.Updated, is RootedScrollResult.Deleted -> if (forCreate) STORE_FAILED_CREATE else null
    }

    const val GROUP_HEADER = "FOLDER PLAYLISTS"

    /** The mode phrases, bound with no-break spaces so the mode never splits across a wrapped line. */
    const val MODE_WITH_SUBFOLDERS = "with subfolders"
    const val MODE_THIS_FOLDER_ONLY = "this folder only"

    /**
     * The rule line (the detail page's): the display path, then the mode. One line that marquees when too long, or
     * wraps under reduce-motion; never cut.
     */
    fun ruleLine(displayPath: String, includeSubfolders: Boolean) =
        "$displayPath · ${if (includeSubfolders) MODE_WITH_SUBFOLDERS else MODE_THIS_FOLDER_ONLY}"

    /**
     * THE producer of a folder playlist's rule line (shown on its detail page only; the Playlists tab's card
     * carries no path): the rule's folder as the listener names it ([RootedDisplayPath.display] over
     * [removableCount], the ONE count the host computes from the tree and every rule), then the mode.
     */
    fun ruleLineOf(rule: RootedScroll, removableCount: Int) =
        ruleLine(RootedDisplayPath.display(rule.folder, removableCount), rule.includeSubfolders)

    /** The overflow label says the result is a copy. */
    const val KEEP_LABEL = "Keep a copy as a playlist"

    /** The Keep result (Toast): `{name}` is the RETURNED playlist's name, `{n}` the count written. */
    fun keepResult(n: Int, name: String) =
        "The Engine kept ${tracks(n)} as \"$name\": a copy as of now, no longer following the folder."
    const val KEEP_FAILED = "The playlist could not be saved, so no copy was made."
    const val EXPORT_REASON_NO_TRACKS = "No tracks to export"
    const val EXPORT_REASON_PENDING = "Waiting for the library"

    /** The roll-up of members on an unreachable root: the shipped card's popup text, and its a11y description. */
    fun unavailablePopup(n: Int) = "This playlist includes $n song${if (n != 1) "s" else ""}\nnot available on this device."
    fun unavailableA11y(n: Int) = "$n unavailable ${if (n != 1) "tracks" else "track"}"

    /** The card's count slot, and the amber glyph's a11y description, in NoTracks. True under both variants. */
    const val NO_TRACKS_CARD = "No tracks from this folder"

    /** The folder is not in the tree, or subfolders are on. `{folder}` is the leaf name or the volume label. */
    fun noTracksAbsent(folder: String) =
        "The Archives hold no tracks from \"$folder\". The playlist fills again when tracks appear in that folder."

    /** The way out for a moved folder: where the delete lives and how to make another. Delete is a swipe. */
    const val NO_TRACKS_MOVED_HINT =
        "If the folder has moved, swipe this playlist's card to delete it, then make a new one with From Folder."

    /** Subfolders OFF and the folder IS in the tree. The inline action is [INCLUDE_SUBFOLDERS]. */
    fun noTracksDirect(folder: String) =
        "No tracks lie directly in \"$folder\", and its subfolders are left out. Turn on Include subfolders to bring them in."

    fun deleteBody(name: String) =
        "Strike \"$name\" from the register? Only the playlist is removed; the folder and its files are not touched, and it can be made again with From Folder."

    const val STORE_UNREADABLE =
        "The Engine could not read its folder playlists, so they are not shown. Until it can, new ones cannot be saved."
}
