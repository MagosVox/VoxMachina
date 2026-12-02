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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootedScrollTexts]: every listener-facing string of the folder-playlist surfaces (Rite of the Rooted Scroll, G2),
 * pinned after the `TransferSummaryTextsTest` precedent: the Compose layer carries no copy of its own, so the copy
 * is judged here, once.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedScrollTextsTest {

    private fun everyLine(): List<String> = buildList {
        add(RootedScrollTexts.FROM_FOLDER_LABEL)
        add(RootedScrollTexts.LIVE_PROMISE)
        add(RootedScrollTexts.PICKER_TITLE)
        add(RootedScrollTexts.PICKER_ROOT_HINT)
        add(RootedScrollTexts.PICKER_ONLY_WITH_TRACKS)
        add(RootedScrollTexts.OTHER_SOURCES_REASON)
        add(RootedScrollTexts.PICKER_PENDING)
        add(RootedScrollTexts.PICKER_NO_LIBRARY)
        add(RootedScrollTexts.PICKER_ONLY_OPAQUE)
        add(RootedScrollTexts.PICKER_LEAF)
        add(RootedScrollTexts.FROM_FOLDER_EMPTY)
        add(RootedScrollTexts.CREATE_TITLE)
        add(RootedScrollTexts.FOLDER_A11Y)
        add(RootedScrollTexts.INCLUDE_SUBFOLDERS)
        add(RootedScrollTexts.ZERO_COUNT_WARNING)
        add(RootedScrollTexts.ZERO_COUNT_WARNING_SUBFOLDERS_ON)
        add(RootedScrollTexts.NAVIGATE_UP)
        add(RootedScrollTexts.NAME_TAKEN)
        add(RootedScrollTexts.NAME_INVALID)
        add(RootedScrollTexts.STORE_FAILED_CREATE)
        add(RootedScrollTexts.STORE_FAILED_CHANGE)
        add(RootedScrollTexts.ORDER_NOT_SAVED)
        add(RootedScrollTexts.SHELF_ORDER_NOT_SAVED)
        add(RootedScrollTexts.NOT_FOUND)
        add(RootedScrollTexts.GROUP_HEADER)
        add(RootedScrollTexts.KEEP_LABEL)
        add(RootedScrollTexts.KEEP_FAILED)
        add(RootedScrollTexts.EXPORT_REASON_NO_TRACKS)
        add(RootedScrollTexts.EXPORT_REASON_PENDING)
        add(RootedScrollTexts.NO_TRACKS_CARD)
        add(RootedScrollTexts.NO_TRACKS_MOVED_HINT)
        add(RootedScrollTexts.STORE_UNREADABLE)
        for (n in listOf(0, 1, 2, 1234)) {
            add(RootedScrollTexts.chooseCount(n, hasSubfolders = true))
            add(RootedScrollTexts.chooseCount(n, hasSubfolders = false))
            add(RootedScrollTexts.pickerRowSubtitle(0, n))
            add(RootedScrollTexts.pickerRowSubtitle(1, n))
            add(RootedScrollTexts.pickerRowSubtitle(3, n))
            add(RootedScrollTexts.otherSourcesSubtitle(n))
            add(RootedScrollTexts.liveCount(n))
            add(RootedScrollTexts.keepResult(n, "Rock"))
            add(RootedScrollTexts.unavailablePopup(n))
            add(RootedScrollTexts.unavailableA11y(n))
        }
        add(RootedScrollTexts.chooseAction("Rock"))
        add(RootedScrollTexts.ruleLine("Internal storage  › Music", true))
        add(RootedScrollTexts.ruleLine("Internal storage", false))
        add(RootedScrollTexts.noTracksAbsent("Rock"))
        add(RootedScrollTexts.noTracksDirect("Rock"))
        add(RootedScrollTexts.deleteBody("Rock"))
    }

    /**
     * TA1: Renders every string and every template of the object at 0, 1, 2 and 1234, and scans each for the
     *   words "scroll" and "rule", curly quotes and dashes, contractions, the banned vocabulary ("honest", the
     *   Warhammer and Mechanicus terms, "bit-exact"), blame of the phone, device or storage, and blankness.
     * TA2: The listener meets "playlist", "folder", "library", "Archives" and "the Engine", never "scroll" or
     *   "rule", in a visible string or an accessibility description; the copy is elevated, never casual, and never
     *   blames the hardware.
     * TA3: Preserves Linguistica section 0 (vocabulary), `registry.V3` (no Mechanicus lexicon in user-visible
     *   text), the standing rules "never the word honest", "never blame the hardware or the phone" and
     *   `feedback_no_casual_register_in_copy_and_voice`.
     */
    @Test
    fun no_line_carries_a_banned_word_a_contraction_or_a_curly_quote() {
        val banned = listOf(
            "scroll", "rule", "honest", "omnissiah", "mechanicus", "archmagos", "machine god", "machine-god", "heretic",
            "emperor", "forge", "bit-exact", "n't", "gonna", "wanna", "oops", "sorry", "your phone", "your device",
            "hardware", "your storage",
        )
        for (line in everyLine()) {
            assertFalse("blank line", line.isBlank())
            for (word in banned) assertFalse("'$line' contains '$word'", line.contains(word, ignoreCase = true))
            for (ch in listOf('‘', '’', '“', '”', '—', '–')) {
                assertFalse("'$line' holds a typographic mark", line.contains(ch))
            }
        }
    }

    /**
     * TA1: Reads both NoTracks texts (6a and 6b) for a folder name and the card's count slot string.
     * TA2: A folder playlist whose folder holds nothing never tells the listener anything was deleted: the folder
     *   may have moved, been emptied, or be waiting for tracks, and the Engine only knows that it holds none.
     * TA3: Preserves Linguistica section 6 ("neither says deleted") and the never-hide-the-truth rule in the
     *   other direction: no claim the Engine cannot witness.
     */
    @Test
    fun the_no_tracks_texts_never_say_deleted() {
        for (line in listOf(RootedScrollTexts.noTracksAbsent("Rock"), RootedScrollTexts.noTracksDirect("Rock"), RootedScrollTexts.NO_TRACKS_CARD, RootedScrollTexts.NO_TRACKS_MOVED_HINT)) {
            assertFalse("'$line'", line.contains("deleted", ignoreCase = true))
        }
        assertTrue(RootedScrollTexts.noTracksDirect("Rock").contains("Include subfolders"))
        assertFalse(RootedScrollTexts.noTracksAbsent("Rock").contains("Include subfolders"))
    }

    /**
     * TA1: Reads the moved-folder hint and the shelf-order failure line; asserts the hint says "swipe", not "long-press",
     *   and names From Folder, and the failure line speaks of the order of the playlists, and compares the failure line
     *   with `STORE_FAILED_CHANGE`.
     * TA2: The one line that teaches how to delete a folder playlist names the gesture that now deletes it (a swipe on its
     *   card) and not the long-press, which now lifts the card for reordering, so the Engine never teaches a gesture that
     *   does something else; and a reorder that could not be saved says so in terms of the order of the playlists, in
     *   the Engine's plain register, true of the group as it stands.
     * TA3: Preserves Arrayed Shelf lock §5.6 and F6 ("the one shipped line that teaches the old gesture is rewritten
     *   instead ... so the Engine never teaches a false gesture") and `charter.md` §VI.1 (a failed write is said). Catches the
     *   mutation that restores "long-press" to the hint, drops "swipe" from it, or reuses the single-playlist failure line
     *   (which speaks of one playlist) for the order of many.
     */
    @Test
    fun the_moved_folder_hint_teaches_the_swipe_and_the_shelf_failure_speaks_of_the_order() {
        val hint = RootedScrollTexts.NO_TRACKS_MOVED_HINT
        assertTrue(hint, hint.contains("swipe"))
        assertFalse(hint, hint.contains("long-press", ignoreCase = true))
        assertTrue(hint, hint.contains("From Folder"))
        val failure = RootedScrollTexts.SHELF_ORDER_NOT_SAVED
        assertTrue(failure, failure.contains("order"))
        assertTrue(failure, failure.contains("playlists"))
        assertTrue(failure, failure.contains("as they were"))
        assertFalse("not the single-playlist line", failure == RootedScrollTexts.STORE_FAILED_CHANGE)
    }

    /**
     * TA1: Calls the templates at 1 and at other counts and compares to the exact singular and plural forms; pins
     *   the Keep label and result, the From Folder label, the group header and the picker action.
     * TA2: "1 track" never reads "1 tracks"; the Keep menu item says the result is a copy; the result says what
     *   was written and that it no longer follows the folder; the buttons and headers read as ruled.
     * TA3: Preserves Linguistica sections 1, 3, 5 and FG-3 (the Keep label "Keep a copy as a playlist"), and the
     *   shipped count pattern of the cards.
     */
    @Test
    fun counts_are_singular_at_one_and_the_ruled_labels_stand() {
        assertEquals("1 track", RootedScrollTexts.liveCount(1))
        assertEquals("0 tracks", RootedScrollTexts.liveCount(0))
        assertEquals("1 track in all", RootedScrollTexts.chooseCount(1, hasSubfolders = true))
        assertEquals("12 tracks", RootedScrollTexts.chooseCount(12, hasSubfolders = false))
        assertEquals("1 subfolder · 4 tracks in all", RootedScrollTexts.pickerRowSubtitle(1, 4))
        assertEquals("2 subfolders · 4 tracks in all", RootedScrollTexts.pickerRowSubtitle(2, 4))
        assertEquals("1 track", RootedScrollTexts.pickerRowSubtitle(0, 1))
        assertEquals("From Folder", RootedScrollTexts.FROM_FOLDER_LABEL)
        assertEquals("FOLDER PLAYLISTS", RootedScrollTexts.GROUP_HEADER)
        assertEquals("Keep a copy as a playlist", RootedScrollTexts.KEEP_LABEL)
        assertEquals(
            "The Engine kept 3 tracks as \"Rock\": a copy as of now, no longer following the folder.",
            RootedScrollTexts.keepResult(3, "Rock"),
        )
        assertEquals("Choose \"Rock\"", RootedScrollTexts.chooseAction("Rock"))
        assertEquals("This playlist includes 1 song\nnot available on this device.", RootedScrollTexts.unavailablePopup(1))
        assertEquals("2 unavailable tracks", RootedScrollTexts.unavailableA11y(2))
        assertEquals("1 unavailable track", RootedScrollTexts.unavailableA11y(1))
        assertEquals("Internal storage · this\u00A0folder\u00A0only", RootedScrollTexts.ruleLine("Internal storage", false))
        assertEquals("Internal storage · with\u00A0subfolders", RootedScrollTexts.ruleLine("Internal storage", true))
    }

    /**
     * TA1: Reads EVERY constant and EVERY template of the object (the templates at 0, 1 and several, and with a name)
     *   and compares each, character for character, with the ruled wording of Magos Linguistica's table as amended by
     *   the Senioris (Fixup A: the leaf line, the NoTracks 6b text, the recursive zero-count line, the bound mode phrases).
     * TA2: The listener reads exactly the words that were ruled, in the places they were ruled, and the delete body says
     *   that only the playlist is removed and that the folder and its files are not touched.
     * TA3: Preserves Linguistica sections 0 to 8 and FG-3. Catches the mutation that alters any word, any constant or
     *   any template (the other tests here scan for classes of words; this one pins every word). The manual playlist's
     *   own delete body is pinned byte-identical in `RootedScrollG2SurfacesGrepTest`, where its source lives.
     */
    @Test
    fun every_constant_and_template_reads_exactly_as_ruled() {
        val nb = "\u00A0"
        val dot = "\u00b7"
        assertEquals("From Folder", RootedScrollTexts.FROM_FOLDER_LABEL)
        assertEquals(
            "This playlist follows the folder. As the library gains or loses tracks there, the playlist does too.",
            RootedScrollTexts.LIVE_PROMISE,
        )
        assertEquals("CHOOSE A FOLDER", RootedScrollTexts.PICKER_TITLE)
        assertEquals("Open a folder, then choose it.", RootedScrollTexts.PICKER_ROOT_HINT)
        assertEquals("Only folders that hold tracks, directly or beneath them, are listed.", RootedScrollTexts.PICKER_ONLY_WITH_TRACKS)
        assertEquals("Cannot be chosen: the Engine cannot trace these sources to a folder.", RootedScrollTexts.OTHER_SOURCES_REASON)
        assertEquals(
            "The Engine has not yet gathered its library. Its folders will appear here once it has.",
            RootedScrollTexts.PICKER_PENDING,
        )
        assertEquals("The Archives hold no tracks, so there is no folder to choose.", RootedScrollTexts.PICKER_NO_LIBRARY)
        assertEquals(
            "Every track in the Archives comes from a source the Engine cannot trace to a folder, so there is none to choose.",
            RootedScrollTexts.PICKER_ONLY_OPAQUE,
        )
        assertEquals("No subfolder here holds tracks.", RootedScrollTexts.PICKER_LEAF)
        assertEquals("Navigate up", RootedScrollTexts.NAVIGATE_UP)
        assertEquals("From Folder is unavailable: the Archives hold no tracks.", RootedScrollTexts.FROM_FOLDER_EMPTY)
        assertEquals("New Playlist From Folder", RootedScrollTexts.CREATE_TITLE)
        assertEquals("Folder", RootedScrollTexts.FOLDER_A11Y)
        assertEquals("Include subfolders", RootedScrollTexts.INCLUDE_SUBFOLDERS)
        assertEquals(
            "No tracks lie directly in this folder. The playlist stays empty until some are added, or subfolders are included.",
            RootedScrollTexts.ZERO_COUNT_WARNING,
        )
        assertEquals(
            "No tracks lie in this folder or beneath it. The playlist stays empty until some are added.",
            RootedScrollTexts.ZERO_COUNT_WARNING_SUBFOLDERS_ON,
        )
        assertEquals(RootedScrollTexts.ZERO_COUNT_WARNING, RootedScrollTexts.zeroCountWarning(includeSubfolders = false))
        assertEquals(RootedScrollTexts.ZERO_COUNT_WARNING_SUBFOLDERS_ON, RootedScrollTexts.zeroCountWarning(includeSubfolders = true))
        assertEquals("A folder playlist with this name already exists", RootedScrollTexts.NAME_TAKEN)
        assertEquals("A name is needed.", RootedScrollTexts.NAME_INVALID)
        assertEquals("The playlist could not be saved, so none was created.", RootedScrollTexts.STORE_FAILED_CREATE)
        assertEquals("The change could not be saved, so the playlist is as it was.", RootedScrollTexts.STORE_FAILED_CHANGE)
        assertEquals("This playlist no longer exists.", RootedScrollTexts.NOT_FOUND)
        assertEquals("FOLDER PLAYLISTS", RootedScrollTexts.GROUP_HEADER)
        assertEquals("with${nb}subfolders", RootedScrollTexts.MODE_WITH_SUBFOLDERS)
        assertEquals("this${nb}folder${nb}only", RootedScrollTexts.MODE_THIS_FOLDER_ONLY)
        assertEquals("Keep a copy as a playlist", RootedScrollTexts.KEEP_LABEL)
        assertEquals("The playlist could not be saved, so no copy was made.", RootedScrollTexts.KEEP_FAILED)
        assertEquals("No tracks to export", RootedScrollTexts.EXPORT_REASON_NO_TRACKS)
        assertEquals("Waiting for the library", RootedScrollTexts.EXPORT_REASON_PENDING)
        assertEquals("No tracks from this folder", RootedScrollTexts.NO_TRACKS_CARD)
        assertEquals(
            "If the folder has moved, swipe this playlist's card to delete it, then make a new one with From Folder.",
            RootedScrollTexts.NO_TRACKS_MOVED_HINT,
        )
        assertEquals(
            "The new order could not be saved, so the playlists are as they were.",
            RootedScrollTexts.SHELF_ORDER_NOT_SAVED,
        )
        assertEquals(
            "The Engine could not read its folder playlists, so they are not shown. Until it can, new ones cannot be saved.",
            RootedScrollTexts.STORE_UNREADABLE,
        )
        // Templates.
        assertEquals("Choose \"Rock\"", RootedScrollTexts.chooseAction("Rock"))
        assertEquals("0 tracks", RootedScrollTexts.liveCount(0))
        assertEquals("1 track", RootedScrollTexts.liveCount(1))
        assertEquals("7 tracks", RootedScrollTexts.liveCount(7))
        assertEquals("7 tracks in all", RootedScrollTexts.chooseCount(7, hasSubfolders = true))
        assertEquals("7 tracks", RootedScrollTexts.chooseCount(7, hasSubfolders = false))
        assertEquals("3 subfolders $dot 7 tracks in all", RootedScrollTexts.pickerRowSubtitle(3, 7))
        assertEquals("1 subfolder $dot 1 track in all", RootedScrollTexts.pickerRowSubtitle(1, 1))
        assertEquals("7 tracks", RootedScrollTexts.pickerRowSubtitle(0, 7))
        assertEquals("Cannot be chosen: the Engine cannot trace these sources to a folder. 7 tracks", RootedScrollTexts.otherSourcesSubtitle(7))
        assertEquals("Cannot be chosen: the Engine cannot trace these sources to a folder. 1 track", RootedScrollTexts.otherSourcesSubtitle(1))
        assertEquals("Internal storage $dot with${nb}subfolders", RootedScrollTexts.ruleLine("Internal storage", true))
        assertEquals("Internal storage $dot this${nb}folder${nb}only", RootedScrollTexts.ruleLine("Internal storage", false))
        assertEquals(
            "Internal storage${RootedDisplayPath.SEPARATOR}Music $dot with${nb}subfolders",
            RootedScrollTexts.ruleLineOf(RootedScroll("r", "Rock", "/storage/emulated/0/Music", true), removableCount = 0),
        )
        assertEquals(
            "The Engine kept 1 track as \"Rock (2)\": a copy as of now, no longer following the folder.",
            RootedScrollTexts.keepResult(1, "Rock (2)"),
        )
        assertEquals("This playlist includes 2 songs\nnot available on this device.", RootedScrollTexts.unavailablePopup(2))
        assertEquals("This playlist includes 1 song\nnot available on this device.", RootedScrollTexts.unavailablePopup(1))
        assertEquals("2 unavailable tracks", RootedScrollTexts.unavailableA11y(2))
        assertEquals("1 unavailable track", RootedScrollTexts.unavailableA11y(1))
        assertEquals(
            "The Archives hold no tracks from \"Rock\". The playlist fills again when tracks appear in that folder.",
            RootedScrollTexts.noTracksAbsent("Rock"),
        )
        assertEquals(
            "No tracks lie directly in \"Rock\", and its subfolders are left out. Turn on Include subfolders to bring them in.",
            RootedScrollTexts.noTracksDirect("Rock"),
        )
        assertEquals(
            "Strike \"Rock\" from the register? Only the playlist is removed; the folder and its files are not touched, and it can be made again with From Folder.",
            RootedScrollTexts.deleteBody("Rock"),
        )
        assertTrue("the delete body says the files are not touched", RootedScrollTexts.deleteBody("x").contains("its files are not touched"))
    }

    /**
     * TA1: Maps every kind of `RootedScrollResult` (Created, Updated, Deleted, NotFound, NameTaken, InvalidName,
     *   StoreFailed) through `refusalOf`, once as an edit and once as a create; asserts each text equals the
     *   constant the create dialog, the rename dialog, the edit toast and the delete toast said before the
     *   consolidation (the create column also pins the old `else` branch: every non-name result reads "none was
     *   created").
     * TA2: A refused name, a store that could not write and a playlist that has gone each say the same sentence
     *   wherever the listener meets them (the create dialog, the rename dialog, the toast after a switch change or a
     *   delete), and a success says nothing.
     * TA3: Preserves Linguistica section 0 and the G-i rule (the Compose layer carries no copy of its own; one
     *   mapping, one set of sentences). Catches the mutation that swaps the create and edit texts for a store
     *   failure, or lets a success speak.
     */
    @Test
    fun refusalOf_is_the_one_mapping_from_a_typed_result_to_its_text() {
        val rule = RootedScroll("r", "Rock", "/m", true)
        val results = listOf(
            RootedScrollResult.Created(rule), RootedScrollResult.Updated(rule), RootedScrollResult.Deleted("r"),
            RootedScrollResult.NotFound, RootedScrollResult.NameTaken, RootedScrollResult.InvalidName, RootedScrollResult.StoreFailed,
        )
        val edit = results.map { RootedScrollTexts.refusalOf(it) }
        assertEquals(
            listOf(
                null, null, null,
                RootedScrollTexts.NOT_FOUND, RootedScrollTexts.NAME_TAKEN, RootedScrollTexts.NAME_INVALID, RootedScrollTexts.STORE_FAILED_CHANGE,
            ),
            edit,
        )
        val create = results.map { RootedScrollTexts.refusalOf(it, forCreate = true) }
        assertEquals(
            listOf(
                null, RootedScrollTexts.STORE_FAILED_CREATE, RootedScrollTexts.STORE_FAILED_CREATE,
                RootedScrollTexts.STORE_FAILED_CREATE, RootedScrollTexts.NAME_TAKEN, RootedScrollTexts.NAME_INVALID, RootedScrollTexts.STORE_FAILED_CREATE,
            ),
            create,
        )
        assertEquals("The change could not be saved, so the playlist is as it was.", RootedScrollTexts.STORE_FAILED_CHANGE)
        assertEquals("The playlist could not be saved, so none was created.", RootedScrollTexts.STORE_FAILED_CREATE)
        assertEquals("This playlist no longer exists.", RootedScrollTexts.NOT_FOUND)
    }
}
