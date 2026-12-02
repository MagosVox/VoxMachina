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

import androidx.compose.runtime.saveable.SaverScope
import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.RootedPickerModel
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure parts of the make-a-folder-playlist flow (Rite of the Rooted Scroll, G2 and Fixup A): the create dialog's
 * result, count and default-name mappings, the live name rule, the shared wait machine ([AwaitedSubmit]) and the
 * host's [RootedFlowState] with its saver, its hoisted create and its one-shot open. The composed dialog and picker
 * are attested by their screenshot previews and the wiring pins; what is decided WITHOUT a composition is decided here.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RootedCreateFlowTest {

    private fun song(id: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
    )

    private val rule = RootedScroll("r1", "Rock", "/m/Rock", includeSubfolders = true)

    private fun TestScope.newState(
        pickerOpen: Boolean = false,
        navStack: List<String> = emptyList(),
        chosen: String? = null,
    ) = RootedFlowState(this as CoroutineScope, pickerOpen, navStack, chosen)

    /**
     * TA1: Maps every `RootedScrollResult` a create can be answered with; asserts Created is no refusal, NameTaken
     *   and InvalidName read their own lines, and StoreFailed, NotFound and the edit-only successes read "nothing
     *   was created".
     * TA2: A refusal is shown in the dialog in the listener's words and the dialog stays; a created playlist shows
     *   none; a result that cannot answer a create never reads as a success.
     * TA3: Preserves Rooted Scroll section 5.4.3 (inline typed refusals, inputs kept) and `charter.md` section VI.4.
     */
    @Test
    fun a_create_result_maps_to_its_refusal_line() {
        assertNull(rootedCreateRefusal(RootedScrollResult.Created(rule)))
        assertEquals(RootedScrollTexts.NAME_TAKEN, rootedCreateRefusal(RootedScrollResult.NameTaken))
        assertEquals(RootedScrollTexts.NAME_INVALID, rootedCreateRefusal(RootedScrollResult.InvalidName))
        assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, rootedCreateRefusal(RootedScrollResult.StoreFailed))
        assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, rootedCreateRefusal(RootedScrollResult.NotFound))
        assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, rootedCreateRefusal(RootedScrollResult.Updated(rule)))
        assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, rootedCreateRefusal(RootedScrollResult.Deleted("r1")))
    }

    /**
     * TA1: Computes the dialog's count for a folder holding two direct tracks and a subfolder of three, with the
     *   library unsettled and settled and the switch off and on; and for a folder that is not in the tree.
     * TA2: While the library cannot be read as settled the count is blank, so there is no "0 tracks" and no warning
     *   over a library that is still loading; once settled it follows the switch.
     * TA3: Preserves I4 (no count of 0 unless the library is loaded and settled) and section 5.4.3 (live count).
     */
    @Test
    fun the_dialog_count_is_blank_until_settled_then_follows_the_switch() {
        val child = FolderNode("/m/Rock/Live", "Live", emptyList(), listOf(song(3), song(4), song(5)))
        val node = FolderNode("/m/Rock", "Rock", listOf(child), listOf(song(1), song(2)))
        val counts = RootedPickerModel.recursiveCounts(listOf(node))
        assertNull(rootedLiveCount(settled = false, node = node, counts = counts, includeSubfolders = true))
        assertEquals(2, rootedLiveCount(true, node, counts, includeSubfolders = false))
        assertEquals(5, rootedLiveCount(true, node, counts, includeSubfolders = true))
        assertEquals(0, rootedLiveCount(true, null, counts, includeSubfolders = true))
    }

    /**
     * TA1: Computes the default name for a folder that is free among the existing names, for one whose name is taken
     *   once and twice, for a padded name, and for a volume root on internal storage.
     * TA2: The create dialog opens with the folder's own name already in the field ("Rock"), numbered ("Rock (2)")
     *   only when a playlist of that name exists, so a listener who just presses Create gets a playlist and not a refusal.
     * TA3: Preserves lock section 5.4.3 (the default name is the folder's name, free among the folder playlists) and
     *   the picker's naming (a volume root is named by its volume label). Catches the mutation that passes the bare
     *   leaf name and never frees it (the prefill reverted to `leafName`).
     */
    @Test
    fun the_dialog_opens_with_the_folders_name_made_free() {
        assertEquals("Rock", rootedCreateInitialName("/storage/emulated/0/Music/Rock", 0, emptySet()))
        assertEquals("Rock (2)", rootedCreateInitialName("/storage/emulated/0/Music/Rock", 0, setOf("Rock")))
        assertEquals("Rock (3)", rootedCreateInitialName("/storage/emulated/0/Music/Rock", 0, setOf("Rock", "Rock (2)")))
        assertEquals("Rock", rootedCreateInitialName("/storage/emulated/0/Music/Rock/", 0, setOf("Jazz")))
        assertEquals("Internal storage", rootedCreateInitialName("/storage/emulated/0", 0, emptySet()))
    }

    /**
     * TA1: Decides the live verdict for a blank name, a padded free name, a taken name (also padded), a free name
     *   while a submit is in flight, and the same taken name against an empty set of existing names.
     * TA2: As the listener types, the dialog rejects a name that is already a playlist's, in the field's own colour
     *   and with its line, and Create stays dead for blank, taken and in-flight; a free name can be created.
     * TA3: Preserves Rooted Scroll section 5.4.3 (inline typed rejection as the listener types) and the manual
     *   dialog's behaviour, which is the same shell. Catches the mutation that drops the duplicate check or the
     *   in-flight check from `canCreate`.
     */
    @Test
    fun the_name_rule_rejects_blank_taken_and_in_flight() {
        val taken = setOf("Rock", "Jazz")
        assertEquals(CreateNameVerdict("", false, false), createNameVerdict("   ", taken, inert = false))
        assertEquals(CreateNameVerdict("Blues", false, true), createNameVerdict("  Blues ", taken, inert = false))
        assertEquals(CreateNameVerdict("Rock", true, false), createNameVerdict(" Rock ", taken, inert = false))
        assertEquals(CreateNameVerdict("Blues", false, false), createNameVerdict("Blues", taken, inert = true))
        assertEquals(CreateNameVerdict("Rock", false, true), createNameVerdict("Rock", emptySet(), inert = false))
    }

    @Suppress("UNCHECKED_CAST")
    private fun saved(state: RootedFlowState): List<Any?> = with(RootedFlowState.saver(CoroutineScope(Job()))) {
        SaverScope { true }.save(state)!! as List<Any?>
    }

    /**
     * TA1: Drives the state through open, drill, choose, dismiss, close and created; asserts the saved fields
     *   after each step, and the carried rule after `created` and `clearJustCreated`.
     * TA2: From Folder opens the picker at the root; choosing a folder opens the create dialog over the picker, which
     *   stays where it was; cancelling the dialog returns to the same folder; leaving the picker leaves nothing
     *   behind; a made playlist closes both and is carried to its page until the list shows it.
     * TA3: Preserves Ergonomicus rulings 1 and 2 and FG-4 (one state, hoisted beside the export selection, shared by
     *   both hosts).
     */
    @Test
    fun the_flow_state_walks_the_picker_to_the_dialog_and_back() = runTest {
        val state = newState()
        state.openPicker()
        assertTrue(state.pickerOpen)
        assertEquals(emptyList<String>(), state.navStack)
        state.updateNavStack(listOf("/m", "/m/Rock"))
        state.choose("/m/Rock")
        assertEquals("/m/Rock", state.chosenFolder)
        assertEquals("the picker stays where it was", listOf("/m", "/m/Rock"), state.navStack)
        state.dismissCreate()
        assertNull(state.chosenFolder)
        assertTrue(state.pickerOpen)
        assertEquals(listOf("/m", "/m/Rock"), state.navStack)
        state.choose("/m/Rock")
        state.created(rule)
        assertFalse(state.pickerOpen)
        assertNull(state.chosenFolder)
        assertEquals(emptyList<String>(), state.navStack)
        assertEquals(rule, state.justCreated)
        state.clearJustCreated()
        assertNull(state.justCreated)
        state.openPicker()
        state.closePicker()
        assertFalse(state.pickerOpen)
    }

    /**
     * TA1: Saves a state with the picker open, a two-step drill path, a chosen folder, the switch off and a typed name;
     *   restores it from the saved list; asserts the five fields equal. Saves a state with a carried `justCreated`
     *   and a raised `pendingOpen`, and asserts neither is in the saved list (its size stays five) and that a state
     *   restored from THAT list (taken after both were raised) has neither.
     * TA2: Rotating the phone, switching between the one-pane and two-pane layouts or reopening after the system
     *   killed the app returns the listener to the picker and the dialog where they were, with the switch and the name
     *   they had set; a page just made is carried only for the few frames before the list shows it, and is never
     *   replayed from storage.
     * TA3: Preserves FG-4 (the state survives rotation, the narrow/two-pane switch, a tab swap and process death) and
     *   Ergonomicus ruling 1 (justCreated is in-memory only). Catches the mutation that drops the name or the switch
     *   from the saved list.
     */
    @Test
    fun the_flow_state_survives_a_save_and_restore_but_not_its_carried_rule() = runTest {
        val state = newState(true, listOf("/m", "/m/Rock"), "/m/Rock")
        state.switchSubfolders(false)
        state.editName("My Rock")
        val list = saved(state)
        assertEquals(5, list.size)
        val restored = RootedFlowState.saver(this).restore(list)!!
        assertTrue(restored.pickerOpen)
        assertEquals(listOf("/m", "/m/Rock"), restored.navStack)
        assertEquals("/m/Rock", restored.chosenFolder)
        assertFalse(restored.includeSubfolders)
        assertEquals("My Rock", restored.createName)
        assertNull(restored.justCreated)
        assertNull(restored.pendingOpen)
        // A carried rule and a raised one-shot are in-memory only.
        state.submitCreate("My Rock", "/m/Rock") { _, _, _ -> RootedScrollResult.Created(rule) }
        advanceUntilIdle()
        assertEquals(rule, state.justCreated)
        assertEquals(rule, state.pendingOpen)
        assertEquals("neither the carried rule nor the one-shot is saved", 5, saved(state).size)
        val restoredLate = RootedFlowState.saver(this).restore(saved(state))!!
        assertNull(restoredLate.justCreated)
        assertNull("the restore taken after the one-shot was raised has none", restoredLate.pendingOpen)
    }

    /**
     * TA1: Builds a fresh state and reads its switch and the shared default constant; chooses a folder, turns the
     *   switch off, dismisses the dialog and chooses another folder; reads the switch and the typed name again.
     * TA2: The "Include subfolders" switch of a new folder playlist starts ON, the listener having to turn it off to
     *   make a playlist of the folder alone; a switch turned off for one folder does not carry over to the next dialog.
     * TA3: Preserves lock section 5.1 ("`includeSubfolders` defaults to `true`") and section 5.4.3 ("switch, on").
     *   Catches the mutation that makes the default false (the P0 of the Veritas first pass).
     */
    @Test
    fun the_switch_starts_on_and_starts_on_again_for_every_new_dialog() = runTest {
        val fresh = newState()
        assertTrue("a new state has the switch ON", fresh.includeSubfolders)
        assertTrue(RootedFlowState.DEFAULT_INCLUDE_SUBFOLDERS)
        fresh.choose("/m/Rock")
        assertTrue(fresh.includeSubfolders)
        fresh.switchSubfolders(false)
        assertFalse(fresh.includeSubfolders)
        fresh.dismissCreate()
        fresh.choose("/m/Jazz")
        assertTrue("the next dialog opens ON again", fresh.includeSubfolders)
        assertNull("and with no typed name", fresh.createName)
    }

    /**
     * TA1: Submits a create whose result is held back; reads the wait state from the same state object (as the OTHER host
     *   would after a swap) before, during and after the 400 ms mark; releases Created and reads the outcome.
     * TA2: A create started in portrait and finished in landscape neither loses its answer nor resets the dialog: the
     *   dialog reads "inert" the whole time, shows the indicator only after the wait passes about 400 ms, and once the
     *   playlist is made the picker is closed and exactly one open is raised for whichever host is composed then.
     * TA3: Preserves the Ergonomicus ruling on the host swap (Veritas G2 Fixup A, C3: the create runs from a scope at
     *   the flow's level) and Rooted Scroll section 5.4.3 (the dialog closes only on Created). Catches the mutation that
     *   lets the indicator show at once (the first `showIndicator` assertions fail), or raises no open / opens twice.
     *   It does NOT catch a create run in the dialog's own scope: this test calls the state holder directly, with no
     *   dialog. That mutation is caught by the grep pin
     *   `RootedScrollG2SurfacesGrepTest.the create dialog renders the hoisted state and starts on the free name with the switch on`
     *   (the dialog may hold no `rememberCoroutineScope`, `mutableStateOf(` or `rememberSaveable`).
     */
    @Test
    fun a_create_in_flight_is_held_by_the_state_and_opens_exactly_once() = runTest {
        val state = newState(true, listOf("/m"), "/m/Rock")
        val gate = CompletableDeferred<RootedScrollResult>()
        var received: Triple<String, String, Boolean>? = null
        state.editName("Rock")
        state.submitCreate("Rock", "/m/Rock") { n, f, i ->
            received = Triple(n, f, i)
            gate.await()
        }
        runCurrent()
        assertEquals(Triple("Rock", "/m/Rock", true), received)
        assertTrue(state.create.busy)
        assertFalse("no indicator for a quick answer", state.create.showIndicator)
        advanceTimeBy(INDICATOR_AFTER_MS - 1)
        assertFalse(state.create.showIndicator)
        advanceTimeBy(1)
        runCurrent()
        assertTrue("the indicator shows once the wait passes the mark", state.create.showIndicator)
        assertEquals("the dialog is still the same dialog", "/m/Rock", state.chosenFolder)
        gate.complete(RootedScrollResult.Created(rule))
        advanceUntilIdle()
        assertFalse(state.create.busy)
        assertFalse(state.create.showIndicator)
        assertFalse(state.pickerOpen)
        assertNull(state.chosenFolder)
        assertEquals(rule, state.justCreated)
        assertSame(rule, state.consumePendingOpen())
        assertNull("the one-shot is consumed once", state.consumePendingOpen())
    }

    /**
     * TA1: Submits a create answered NameTaken, edits the name, then submits one answered StoreFailed; reads the
     *   refusal, the kept inputs and the dialog's open state after each.
     * TA2: A refused create shows its line inside the dialog, keeps the folder, the switch (turned off here) and the
     *   typed name, leaves the dialog and the picker open and opens nothing; typing again clears the stale line.
     * TA3: Preserves Rooted Scroll section 5.4.3 (inline typed refusals, inputs kept, the dialog stays) and
     *   `charter.md` section VI.4. Catches the mutation that closes the dialog or resets the inputs on a refusal.
     */
    @Test
    fun a_refused_create_keeps_the_dialog_and_its_inputs_and_opens_nothing() = runTest {
        val state = newState(true, listOf("/m"), "/m/Rock")
        state.switchSubfolders(false)
        state.editName("Rock")
        state.submitCreate("Rock", "/m/Rock") { _, _, _ -> RootedScrollResult.NameTaken }
        advanceUntilIdle()
        assertEquals(RootedScrollTexts.NAME_TAKEN, state.create.refusal)
        assertFalse(state.create.busy)
        assertEquals("/m/Rock", state.chosenFolder)
        assertTrue(state.pickerOpen)
        assertFalse(state.includeSubfolders)
        assertEquals("Rock", state.createName)
        assertNull(state.pendingOpen)
        state.editName("Rock 2")
        assertNull("typing clears the stale refusal", state.create.refusal)
        var include: Boolean? = null
        state.submitCreate("Rock 2", "/m/Rock") { _, _, i ->
            include = i
            RootedScrollResult.StoreFailed
        }
        advanceUntilIdle()
        assertEquals(false, include)
        assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, state.create.refusal)
        assertNull(state.justCreated)
        assertNull(state.pendingOpen)
    }

    /**
     * TA1: Raises a typed refusal three times (a submit answered StoreFailed), and each time ends the dialog a different
     *   way before the next one opens: `dismissCreate()` (then `choose(other)`), a bare `choose(other)` over a shown
     *   refusal, and `closePicker()` (then `openPicker()` and `choose(other)`); reads `create.refusal` after each step.
     * TA2: A "could not create" line that was shown in one create dialog is never shown again in the next one: the
     *   listener who cancels, or opens another folder, or leaves and returns to the picker, meets a clean dialog with
     *   no stale complaint about a playlist they never tried to make.
     * TA3: Preserves Rooted Scroll section 5.4.3 (a refusal belongs to the dialog that was refused; typing clears it) and
     *   Fixup B (P1: the stale refusal). Catches the mutation that removes `create.clearRefusal()` from
     *   `resetCreateInputs`: the refusal survives the `dismissCreate`, the `choose` and the `closePicker`.
     */
    @Test
    fun a_shown_refusal_never_carries_into_a_new_dialog() = runTest {
        val state = newState(true, listOf("/m"), "/m/Rock")
        fun refuse() {
            state.submitCreate("Rock", "/m/Rock") { _, _, _ -> RootedScrollResult.StoreFailed }
            advanceUntilIdle()
            assertEquals(RootedScrollTexts.STORE_FAILED_CREATE, state.create.refusal)
        }

        refuse()
        state.dismissCreate()
        assertNull("Cancel clears the shown refusal", state.create.refusal)
        state.choose("/m/Jazz")
        assertNull("the next dialog opens clean", state.create.refusal)

        refuse()
        state.choose("/m/Blues")
        assertNull("choosing another folder clears the shown refusal", state.create.refusal)

        refuse()
        state.closePicker()
        assertNull("leaving the picker clears the shown refusal", state.create.refusal)
        state.openPicker()
        state.choose("/m/Rock")
        assertNull(state.create.refusal)
    }

    /**
     * TA1: Runs one submit under the shared wait machine with a held action and reads busy, indicator and refusal at
     *   0, 399 and 400 ms; submits again while busy; then ends a submit by a refusal, by success, and by a thrown
     *   cancellation.
     * TA2: A dialog that waits for an answer goes inert at once, shows its indicator only after about 400 ms, ignores a
     *   second tap while it waits, shows a refusal when answered with one, runs its success step while still inert (so it
     *   never re-enables before it closes), and is never left inert after its wait is cancelled.
     * TA3: Preserves the Reductor ruling that the create and the rename share ONE wait machine and ONE indicator
     *   threshold (Veritas G2 Fixup A, C5). Catches the mutation that sets busy false before the success step, never
     *   resets busy on cancellation, or lets a second submit start.
     */
    @Test
    fun the_shared_wait_machine_goes_inert_shows_its_indicator_late_and_always_lets_go() = runTest {
        val submit = AwaitedSubmit(this)
        assertFalse(submit.busy)
        val gate = CompletableDeferred<String?>()
        var runs = 0
        var busyAtSuccess: Boolean? = null
        submit.submit(action = { runs++; gate.await() }, onSuccess = { busyAtSuccess = submit.busy })
        runCurrent()
        assertTrue(submit.busy)
        assertFalse(submit.showIndicator)
        submit.submit(action = { runs++; null })
        runCurrent()
        assertEquals("a second submit while busy is ignored", 1, runs)
        advanceTimeBy(399)
        assertFalse(submit.showIndicator)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(submit.showIndicator)
        gate.complete(null)
        advanceUntilIdle()
        assertEquals("the success step runs while still inert", true, busyAtSuccess)
        assertFalse(submit.busy)
        assertFalse(submit.indicator)
        assertNull(submit.refusal)

        submit.submit(action = { "No." })
        advanceUntilIdle()
        assertEquals("No.", submit.refusal)
        assertFalse(submit.busy)
        submit.clearRefusal()
        assertNull(submit.refusal)

        val held = CompletableDeferred<String?>()
        submit.submit(action = { held.await() })
        runCurrent()
        assertTrue(submit.busy)
        held.cancel()
        advanceUntilIdle()
        assertFalse("a cancelled wait never leaves the dialog inert", submit.busy)
        assertFalse(submit.indicator)
    }
}
