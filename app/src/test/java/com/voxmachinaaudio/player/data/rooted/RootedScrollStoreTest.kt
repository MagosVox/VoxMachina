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

package com.voxmachinaaudio.player.data.rooted

import androidx.datastore.core.DataStore
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.Song
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.UUID

/**
 * The REAL [RootedScrollStore] over a real DataStore file in a temp folder (no Android Context: the
 * internal DataStore constructor, as `HvcQuirksStore`'s tests do). The stored text is read back raw, so
 * every assertion about "what is on disk" is about the bytes the listener's device would keep.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
class RootedScrollStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val key = stringPreferencesKey("rooted_scrolls")

    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: RootedScrollStore

    @Before
    fun setUp() {
        dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { tmp.newFile("rooted_${UUID.randomUUID()}.preferences_pb").absolutePath.toPath() },
        )
        store = RootedScrollStore(dataStore)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun seed(json: String) = runBlocking { dataStore.edit { it[key] = json }; Unit }

    private fun raw(): String? = runBlocking { dataStore.data.first()[key] }

    private fun readOrNull(): List<RootedScroll>? = runBlocking { store.scrolls.first() }

    private fun read(): List<RootedScroll> = readOrNull()!!

    private fun rule(id: String, name: String, folder: String = "/m/a", include: Boolean = true): JSONObject =
        JSONObject().put("id", id).put("name", name).put("folder", folder).put("includeSubfolders", include)

    private fun keysOf(obj: JSONObject): Set<String> = obj.keys().asSequence().toSet()

    /**
     * TA1: Reads a store that was never written; calls rename, setIncludeSubfolders, setOrder and delete on an
     *   id, each against it.
     * TA2: A listener who has made no scroll sees none, and an edit aimed at a scroll that is not there
     *   (a stale card after a delete on another screen) is answered "not found" and writes nothing.
     * TA3: Preserves Rooted Scroll §5.2 (typed results, never silent) and I5 (only a listener's edit of
     *   an existing rule writes one).
     */
    @Test
    fun an_empty_store_reads_empty_and_every_edit_on_an_absent_id_is_NotFound_and_writes_nothing() {
        assertEquals(emptyList<RootedScroll>(), read())
        runBlocking {
            assertEquals(RootedScrollResult.NotFound, store.rename("nope", "X"))
            assertEquals(RootedScrollResult.NotFound, store.setIncludeSubfolders("nope", false))
            assertEquals(RootedScrollResult.NotFound, store.setOrder("nope", listOf("/m/k.flac")))
            assertEquals(RootedScrollResult.NotFound, store.delete("nope"))
        }
        assertEquals(null, raw())
    }

    /**
     * TA1: Creates a scroll, then reads the raw stored text and inspects the element's key set and the
     *   scroll list read back.
     * TA2: The scroll the listener made is there after a restart with the name, folder and subfolder
     *   choice they gave, and the device keeps nothing else about it (no track list that could go stale).
     * TA3: Preserves I1 (stored keys are exactly id, name, folder, includeSubfolders; no song id or member
     *   list is persisted) and §5.1 (the id is a UUID the caller navigates by).
     */
    @Test
    fun create_writes_exactly_the_four_keys_and_returns_the_rule_it_stored() {
        val result = runBlocking { store.create("Jazz", "/storage/emulated/0/Jazz", includeSubfolders = true) }
        val created = (result as RootedScrollResult.Created).rule
        UUID.fromString(created.id) // throws unless the id is a UUID
        assertEquals(RootedScroll(created.id, "Jazz", "/storage/emulated/0/Jazz", true), created)
        assertEquals(listOf(created), read())

        val stored = JSONArray(raw()!!)
        assertEquals(1, stored.length())
        assertEquals(setOf("id", "name", "folder", "includeSubfolders"), keysOf(stored.getJSONObject(0)))
    }

    /**
     * TA1: Seeds a store holding one good rule beside a wrong-typed object, an object missing `folder`, a
     *   blank id, a string where the boolean belongs, a bare number and a bare string; reads it.
     * TA2: One damaged entry never costs the listener their other scrolls: the readable ones still list.
     * TA3: Preserves I10 (a malformed or unrecognized stored object is skipped on read, alone) and §5.2
     *   (read is per-object tolerant).
     */
    @Test
    fun read_skips_each_unrecognized_object_alone_and_keeps_the_rest() {
        val json = JSONArray()
            .put(JSONObject().put("id", 7).put("name", "NumberId").put("folder", "/m").put("includeSubfolders", true))
            .put(rule("good", "Good"))
            .put(JSONObject().put("id", "nofolder").put("name", "NoFolder").put("includeSubfolders", true))
            .put(rule("  ", "BlankId"))
            .put(JSONObject().put("id", "strbool").put("name", "S").put("folder", "/m").put("includeSubfolders", "true"))
            .put(5)
            .put("stray")
            .toString()
        seed(json)
        assertEquals(listOf(RootedScroll("good", "Good", "/m/a", true)), read())
    }

    /**
     * TA1: Seeds a rule carrying a key this build does not know (a later build's `tint`), then reads it
     *   and renames it, toggles it, and reads the raw object back.
     * TA2: A scroll made or touched by a newer build keeps whatever that build attached to it when this
     *   build renames or toggles it; the listener loses nothing by moving between builds.
     * TA3: Preserves I5/I10 (every write preserves what it did not parse; unknown keys included).
     */
    @Test
    fun an_unknown_key_is_read_past_and_survives_a_rename_and_a_toggle() {
        seed(JSONArray().put(rule("r1", "One").put("tint", "amber")).toString())
        assertEquals(listOf(RootedScroll("r1", "One", "/m/a", true)), read())

        runBlocking {
            assertTrue(store.rename("r1", "Uno") is RootedScrollResult.Updated)
            assertTrue(store.setIncludeSubfolders("r1", false) is RootedScrollResult.Updated)
        }
        val obj = JSONArray(raw()!!).getJSONObject(0)
        assertEquals("amber", obj.getString("tint"))
        assertEquals("Uno", obj.getString("name"))
        assertEquals(false, obj.getBoolean("includeSubfolders"))
        assertEquals("/m/a", obj.getString("folder"))
    }

    /**
     * TA1: Seeds a good rule between a malformed object, a future-shaped foreign object, a bare string and
     *   a bare number; renames the good rule; asserts that each of the others appears in the raw stored text
     *   exactly as its own serialization read before the edit, and in the same position.
     * TA2: Renaming one scroll cannot damage or discard anything else the file held, including entries
     *   this build could not read: the listener's data survives a downgrade-upgrade round trip.
     * TA3: Preserves I5 and I10 (a rename beside a malformed object leaves that object byte-identical:
     *   its exact stored text is asserted present after the edit; a write preserves every other stored
     *   object verbatim) and §5.2 (the raw-array write). Its fixtures are org.json's own canonical text, so
     *   a writer that re-serialized them would pass here too; the literal, character-for-character claim
     *   is discriminated by `an_untouched_foreign_object_is_written_back_character_for_character`.
     */
    @Test
    fun a_rename_beside_a_malformed_object_leaves_that_object_byte_identical() {
        val malformed = JSONObject().put("id", "bad-1").put("name", 7).put("folder", "/m")
        val foreign = JSONObject().put("kind", "future").put("payload", JSONArray().put(1).put(2))
        seed(JSONArray().put(malformed).put(rule("r1", "One")).put(foreign).put("stray").put(5).toString())

        assertTrue(runBlocking { store.rename("r1", "Renamed") } is RootedScrollResult.Updated)

        val after = raw()!!
        assertTrue("malformed object kept as it was read", after.contains(malformed.toString()))
        assertTrue("foreign object kept as it was read", after.contains(foreign.toString()))
        val stored = JSONArray(after)
        assertEquals(5, stored.length())
        assertEquals(malformed.toString(), stored.getJSONObject(0).toString())
        assertEquals("Renamed", stored.getJSONObject(1).getString("name"))
        assertEquals(foreign.toString(), stored.getJSONObject(2).toString())
        assertEquals("stray", stored.get(3))
        assertEquals(5, stored.get(4))
    }

    /**
     * TA1: Seeds an unreadable object bearing a known id beside a readable rule, then renames, toggles
     *   and deletes by that id; asserts NotFound each time and the raw text unchanged.
     * TA2: A scroll the Engine cannot read is not editable by accident: nothing is rewritten under the
     *   listener's feet, and the entry is still there for a build that can read it.
     * TA3: Preserves I10 (unrecognized stored objects are preserved on write) and §5.2 (NotFound is a typed
     *   answer, and it writes nothing).
     */
    @Test
    fun an_unreadable_object_is_never_edited_even_by_its_own_id() {
        seed(JSONArray().put(JSONObject().put("id", "bad-1").put("name", "Bad")).put(rule("r1", "One")).toString())
        val before = raw()
        runBlocking {
            assertEquals(RootedScrollResult.NotFound, store.rename("bad-1", "X"))
            assertEquals(RootedScrollResult.NotFound, store.setIncludeSubfolders("bad-1", false))
            assertEquals(RootedScrollResult.NotFound, store.delete("bad-1"))
        }
        assertEquals(before, raw())
    }

    /**
     * TA1: Seeds three rules, one of them beside a foreign object; deletes the middle one; reads the
     *   raw text.
     * TA2: Deleting a scroll removes that scroll alone, and no file is touched (only the rule goes).
     * TA3: Preserves F4 (delete is the rule's, like any playlist) and I5 (every other stored object
     *   survives a delete verbatim).
     */
    @Test
    fun delete_removes_only_the_named_rule_and_leaves_every_other_object_as_it_was() {
        val foreign = JSONObject().put("kind", "future")
        seed(JSONArray().put(rule("a", "A")).put(rule("b", "B")).put(foreign).put(rule("c", "C")).toString())
        assertEquals(RootedScrollResult.Deleted("b"), runBlocking { store.delete("b") })

        assertEquals(listOf("a", "c"), read().map { it.id })
        val stored = JSONArray(raw()!!)
        assertEquals(3, stored.length())
        assertEquals(foreign.toString(), stored.getJSONObject(1).toString())
    }

    /**
     * TA1: Creates "Jazz", creates "Jazz" again, creates "Blues" and renames it to "Jazz", renames "Jazz" to
     *   its own name; asserts the typed result of each and the stored names.
     * TA2: The listener cannot end with two scrolls of one name (they could not tell them apart), can keep a
     *   scroll's own name when they re-save it, and loses nothing when a name is refused.
     * TA3: Preserves §5.1 (names unique per kind, rejected with a typed result on create AND rename; a
     *   scroll is rejected only against ANOTHER scroll).
     */
    @Test
    fun names_are_unique_among_scrolls_on_create_and_rename() {
        val jazz = (runBlocking { store.create("Jazz", "/m/jazz", true) } as RootedScrollResult.Created).rule
        assertEquals(RootedScrollResult.NameTaken, runBlocking { store.create("Jazz", "/m/other", false) })
        val blues = (runBlocking { store.create("Blues", "/m/blues", true) } as RootedScrollResult.Created).rule

        assertEquals(RootedScrollResult.NameTaken, runBlocking { store.rename(blues.id, "Jazz") })
        assertTrue(runBlocking { store.rename(jazz.id, "Jazz") } is RootedScrollResult.Updated)
        assertEquals(listOf("Jazz", "Blues"), read().map { it.name })
    }

    /**
     * TA1: Launches two creations of one name at the same time and counts the Created answers and the
     *   stored scrolls.
     * TA2: Two quick taps, or two surfaces, cannot slip two scrolls of one name past the uniqueness check.
     * TA3: Preserves §5.1 (names unique) at the store, the single writer: the check and the write share
     *   one DataStore edit (Rooted Scroll §5.2, "one edit each").
     */
    @Test
    fun two_simultaneous_creates_of_one_name_yield_exactly_one_scroll() {
        val results = runBlocking {
            (1..2).map { async(Dispatchers.IO) { store.create("Same", "/m/x", true) } }.awaitAll()
        }
        assertEquals(1, results.count { it is RootedScrollResult.Created })
        assertEquals(1, results.count { it == RootedScrollResult.NameTaken })
        assertEquals(1, read().size)
    }

    /**
     * TA1: Seeds text that is not a JSON array (an object), calls create, rename and setOrder, and asserts
     *   StoreFailed and the stored text byte-for-byte unchanged.
     * TA2: A file this build does not understand is not overwritten with an empty list: the Engine says it
     *   could not write, and what was there is still there for the build that wrote it; and it is read as
     *   unread (null), never as "no scrolls".
     * TA3: Preserves I5/I10 (an edit never loses what it did not parse) and §5.2 (StoreFailed is typed,
     *   never silent).
     */
    @Test
    fun a_stored_value_that_is_not_an_array_is_never_overwritten() {
        val foreign = """{"version":2,"scrolls":[]}"""
        seed(foreign)
        runBlocking {
            assertEquals(RootedScrollResult.StoreFailed, store.create("X", "/m", true))
            assertEquals(RootedScrollResult.StoreFailed, store.rename("any", "Y"))
            assertEquals(RootedScrollResult.StoreFailed, store.setOrder("any", listOf("/m/k.flac")))
        }
        assertEquals(foreign, raw())
        assertNull("unread, not an empty list", readOrNull())
    }

    /**
     * TA1: Runs create, rename, toggle, reorder and delete against a DataStore whose write throws an
     *   IOException; asserts StoreFailed for each.
     * TA2: When the device cannot save (storage full or unwritable) the listener is told, in the one typed
     *   way every surface can show; no edit appears to succeed.
     * TA3: Preserves §5.2 ("An unbound or failed store is never silent"; compare Borne Scroll S6).
     */
    @Test
    fun a_failing_write_is_StoreFailed_for_every_edit() {
        val failing = RootedScrollStore(object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        })
        runBlocking {
            assertEquals(RootedScrollResult.StoreFailed, failing.create("A", "/m", true))
            assertEquals(RootedScrollResult.StoreFailed, failing.rename("a", "B"))
            assertEquals(RootedScrollResult.StoreFailed, failing.setIncludeSubfolders("a", false))
            assertEquals(RootedScrollResult.StoreFailed, failing.setOrder("a", listOf("/m/k.flac")))
            assertEquals(RootedScrollResult.StoreFailed, failing.delete("a"))
        }
    }

    /**
     * TA1: Creates two scrolls over the same folder with the same subfolder choice but different names.
     * TA2: A listener may keep two scrolls over one folder (as they may keep two identical manual
     *   playlists); the Engine does not refuse or merge them.
     * TA3: Preserves §5.1 ("Identical rules are permitted"; only a NAME collision is refused) and gives
     *   each its own id (nothing is keyed by name).
     */
    @Test
    fun identical_rules_under_different_names_are_both_kept_with_distinct_ids() {
        val first = (runBlocking { store.create("One", "/m/x", true) } as RootedScrollResult.Created).rule
        val second = (runBlocking { store.create("Two", "/m/x", true) } as RootedScrollResult.Created).rule
        assertNotEquals(first.id, second.id)
        assertEquals(2, read().size)
    }

    /**
     * TA1: Seeds, as hand-written source text, a foreign object holding a float `1.0`, keys in an order
     *   org.json would change, an escaped `\/`, an escaped quote beside a comma and a bracket, and spacing,
     *   beside a good rule; renames the good rule; asserts the stored text begins with that foreign text
     *   character for character.
     * TA2: A scroll another build keeps in this file survives this build's edits exactly as written, not
     *   merely "equivalent": nothing about it is reformatted, reordered or re-escaped.
     * TA3: Preserves I5 and I10 (every write preserves every other stored object verbatim) and Rooted Scroll
     *   §5.2 ("written back verbatim"), literally: only the edited element is serialized through org.json.
     */
    @Test
    fun an_untouched_foreign_object_is_written_back_character_for_character() {
        val foreign = """{ "z" : 1.0, "a":"x\/y \"q\" ,]", "m":[1,2.50], "k":{"n":null} }"""
        seed("[" + foreign + ", " + rule("r1", "One") + "]")

        assertTrue(runBlocking { store.rename("r1", "Renamed") } is RootedScrollResult.Updated)
        val after = raw()!!
        assertTrue("foreign text kept exactly: $after", after.startsWith("[$foreign,"))
        assertEquals("Renamed", JSONArray(after).getJSONObject(1).getString("name"))

        assertEquals(RootedScrollResult.Deleted("r1"), runBlocking { store.delete("r1") })
        assertEquals("[$foreign]", raw())
    }

    /**
     * TA1: Cuts arrays into top-level element text: nested containers, strings holding commas, brackets,
     *   braces and escaped quotes, and surrounding whitespace; then feeds it malformed arrays (no array,
     *   an empty element, a trailing comma, an unterminated string, unbalanced depth, a stray closer,
     *   trailing text).
     * TA2: The Engine never mistakes the inside of a scroll's text for the end of an entry, and never
     *   rewrites a file it cannot cut cleanly: it says it could not, and leaves what the listener has.
     * TA3: Preserves Rooted Scroll §5.2 (verbatim writes need exact element spans; a stored value that is not
     *   a well-formed array is never overwritten) and I10.
     */
    @Test
    fun the_element_scanner_cuts_exact_spans_and_rejects_malformed_arrays() {
        assertEquals(
            listOf(""""a,]\"b"""", """{"k":"}"}""", "5"),
            topLevelElements(""" [ "a,]\"b" , {"k":"}"} ,5 ] """),
        )
        assertEquals(listOf("[1,2]", "[3]", "{}"), topLevelElements("[[1,2],[3],{}]"))
        assertEquals(emptyList<String>(), topLevelElements("[]"))
        assertEquals(emptyList<String>(), topLevelElements(" [ ] "))
        for (bad in listOf("", "{}", "[1,", "[1,,2]", "[1,]", "[{\"a\":1]", "[1] x", "[\"open]", "[1}]", "5")) {
            assertEquals("`$bad` is not a well-formed array", null, topLevelElements(bad))
        }
    }

    /**
     * TA1: Seeds two readable objects bearing one id (different names) and a third scroll; reads; renames and
     *   then deletes that id; inspects the raw text after each.
     * TA2: A file that somehow holds one scroll twice shows the listener one scroll, edits act on that one,
     *   and the second copy is not destroyed by an edit aimed at the first.
     * TA3: Preserves I10 (a later duplicate is skipped on read and preserved verbatim on write) and the
     *   first-occurrence-wins read of Rooted Scroll §5.2 (the §9 G1-close docket records that deleting the
     *   first promotes the later copy).
     */
    @Test
    fun a_repeated_id_reads_as_the_first_and_the_later_copy_survives_edits_verbatim() {
        val second = rule("d", "Second", "/m/b").toString()
        seed("[" + rule("d", "First") + "," + second + "," + rule("e", "E") + "]")
        assertEquals(listOf("First", "E"), read().map { it.name })

        assertTrue(runBlocking { store.rename("d", "Renamed") } is RootedScrollResult.Updated)
        assertEquals(listOf("Renamed", "E"), read().map { it.name })
        assertTrue(raw()!!.contains(second))

        assertEquals(RootedScrollResult.Deleted("d"), runBlocking { store.delete("d") })
        assertTrue("the second copy was not touched by the first's delete", raw()!!.contains(second))
    }

    /**
     * TA1: Creates "  Jazz  " and reads it back; creates "Jazz" and " Jazz"; creates a blank and a
     *   whitespace-only name; renames a scroll to a padded other name, to a padded fresh name and to a blank.
     * TA2: Stray spaces never make two scrolls look different when they read the same, a name is stored
     *   tidy, and a blank name is refused as a bad name, not reported as a broken device.
     * TA3: Preserves Rooted Scroll §5.1 (names unique per kind, compared as the listener means them) and
     *   §5.2 (typed results: InvalidName is the input's refusal, never StoreFailed).
     */
    @Test
    fun names_are_trimmed_and_a_blank_name_is_InvalidName_never_StoreFailed() {
        val jazz = (runBlocking { store.create("  Jazz  ", "/m/jazz", true) } as RootedScrollResult.Created).rule
        assertEquals("Jazz", jazz.name)
        assertEquals(listOf("Jazz"), read().map { it.name })
        assertEquals(RootedScrollResult.NameTaken, runBlocking { store.create(" Jazz", "/m/x", true) })
        assertEquals(RootedScrollResult.InvalidName, runBlocking { store.create("", "/m/x", true) })
        assertEquals(RootedScrollResult.InvalidName, runBlocking { store.create(" \t ", "/m/x", true) })

        val blues = (runBlocking { store.create("Blues", "/m/blues", true) } as RootedScrollResult.Created).rule
        assertEquals(RootedScrollResult.NameTaken, runBlocking { store.rename(blues.id, "  Jazz ") })
        val before = raw()
        assertEquals(RootedScrollResult.InvalidName, runBlocking { store.rename(blues.id, "   ") })
        assertEquals(before, raw())
        assertTrue(runBlocking { store.rename(blues.id, "  Soul ") } is RootedScrollResult.Updated)
        assertEquals(listOf("Jazz", "Soul"), read().map { it.name })
    }

    private fun song(id: Long, folder: String) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = folder, dateAdded = 0L, fileName = "$id.flac",
    )

    /**
     * TA1: Seeds a foreign object, a rule holding an unknown key and the stored order [a, u1, u2, b], and a plain
     *   rule; calls setOrder on the middle rule with the visible keys [b, a]; cuts the raw text into elements and
     *   compares each.
     * TA2: Dragging a track in a folder playlist changes that playlist's order and nothing else: its name, folder
     *   and switch stay as they were, every other playlist is untouched, and the places of tracks that are away
     *   from the folder are kept where they were.
     * TA3: Preserves section 5.9 B.4 and I5 (a reorder is one edit changing only its own key; every other stored
     *   object is written back verbatim) and the "merge inside the same edit, from the stored text" rule. Catches the
     *   mutation that rewrites any other key or element, or builds the written order from the visible keys alone
     *   (the unseen keys u1 and u2 would be lost).
     */
    @Test
    fun setOrder_changes_only_the_order_key_and_merges_the_unseen_keys_from_the_stored_text() {
        val foreign = """{ "z" : 1.0, "a":"x\/y" }"""
        val target = rule("a", "A").put("future", 1).put("order", JSONArray(listOf("a", "u1", "u2", "b")))
        val untouched = rule("b", "B").toString()
        seed("[" + foreign + "," + target + "," + untouched + "]")

        val result = runBlocking { store.setOrder("a", listOf("b", "a")) }

        assertEquals(listOf("b", "a", "u1", "u2"), (result as RootedScrollResult.Updated).rule.order)
        val elements = topLevelElements(raw()!!)!!
        assertEquals(foreign, elements[0])
        assertEquals(untouched, elements[2])
        val written = JSONObject(elements[1])
        assertEquals(keysOf(target), keysOf(written))
        assertEquals(1, written.getInt("future"))
        assertEquals("A", written.getString("name"))
        assertEquals(true, written.getBoolean("includeSubfolders"))
        assertEquals(listOf("b", "a", "u1", "u2"), (0 until written.getJSONArray("order").length()).map { written.getJSONArray("order").getString(it) })
        assertEquals(listOf("b", "a", "u1", "u2"), read().first { it.id == "a" }.order)
    }

    /**
     * TA1: Creates a scroll, renames it, toggles its subfolders and reads the raw text after each; asserts the
     *   element carries exactly the four keys and that no `order` text appears; asserts the rule reads order null.
     * TA2: A folder playlist the listener never reordered is stored exactly as it was before the listener's order
     *   existed, so an older build reads and keeps it unchanged.
     * TA3: Preserves I13 (a never-reordered scroll is byte-identical to G2 in the store) and I1 (stored keys are
     *   exactly id, name, folder, includeSubfolders until a reorder). Catches the mutation that writes `order: []`
     *   or `order: null` on create or on any other edit.
     */
    @Test
    fun a_never_reordered_scroll_is_stored_with_no_order_key_through_every_other_edit() {
        val created = (runBlocking { store.create("Jazz", "/m/jazz", true) } as RootedScrollResult.Created).rule
        fun assertFourKeysOnly() {
            assertEquals(setOf("id", "name", "folder", "includeSubfolders"), keysOf(JSONArray(raw()!!).getJSONObject(0)))
            assertTrue(!raw()!!.contains("order"))
        }
        assertFourKeysOnly()
        assertTrue(runBlocking { store.rename(created.id, "Blues") } is RootedScrollResult.Updated)
        assertFourKeysOnly()
        assertTrue(runBlocking { store.setIncludeSubfolders(created.id, false) } is RootedScrollResult.Updated)
        assertFourKeysOnly()
        assertNull(read().single().order)
    }

    /**
     * TA1: Seeds three readable rules whose `order` is a string, an array mixing a number, repeated strings and a
     *   null, and a number; reads them; renames each; reads the raw elements again.
     * TA2: A folder playlist whose saved order is damaged still opens, plays and lists like any other; the bad
     *   part is ignored, never costing the listener the playlist, and a rename does not erase what another build
     *   may still understand.
     * TA3: Preserves I10 (a malformed value never skips the rule and is preserved by every other edit) and section 5.9
     *   B.2 (lenient parsing: a non-array reads as null, non-string and duplicate entries are dropped, the first wins).
     *   Catches the mutation that skips the rule on a bad `order`, keeps the junk entries, or drops the key on rename.
     */
    @Test
    fun a_malformed_order_keeps_the_rule_readable_and_is_kept_by_a_rename() {
        val mixed = JSONArray().put(1).put("a").put("a").put(JSONObject.NULL).put("b")
        seed(
            JSONArray()
                .put(rule("r1", "One").put("order", "garbage"))
                .put(rule("r2", "Two").put("order", mixed))
                .put(rule("r3", "Three").put("order", 5))
                .toString(),
        )
        assertEquals(listOf("One", "Two", "Three"), read().map { it.name })
        assertEquals(listOf(null, listOf("a", "b"), null), read().map { it.order })

        for (id in listOf("r1", "r2", "r3")) assertTrue(runBlocking { store.rename(id, "Renamed $id") } is RootedScrollResult.Updated)

        val after = JSONArray(raw()!!)
        assertEquals("garbage", after.getJSONObject(0).get("order"))
        assertEquals(mixed.toString(), after.getJSONObject(1).getJSONArray("order").toString())
        assertEquals(5, after.getJSONObject(2).get("order"))
        assertEquals(listOf(null, listOf("a", "b"), null), read().map { it.order })
    }

    /**
     * TA1: Creates a scroll and calls setOrder with a repeated visible key; asserts the Updated rule carries the
     *   de-duplicated order, that `shownIn` accepts the list read back, and that the read-back rule equals it.
     * TA2: The page that waits for its drag to be saved is released exactly when the saved order is on the list, never
     *   left waiting on an order the store would not read back.
     * TA3: Preserves section 5.9 B.4 ("returns Updated(rule) holding the de-duplicated, parsed form, so shownIn equality
     *   holds") and section 5.2 (an edit returns once the rule list shows it). Catches the mutation that returns the
     *   caller's raw list (the repeat stays, equality fails).
     */
    @Test
    fun setOrder_returns_the_deduplicated_rule_exactly_as_it_reads_back() {
        val id = (runBlocking { store.create("Jazz", "/m/jazz", true) } as RootedScrollResult.Created).rule.id
        val result = runBlocking { store.setOrder(id, listOf("/m/y.flac", "/m/x.flac", "/m/y.flac")) } as RootedScrollResult.Updated
        assertEquals(listOf("/m/y.flac", "/m/x.flac"), result.rule.order)
        assertTrue(result.shownIn(read()))
        assertEquals(result.rule, read().single())
    }

    /**
     * TA1: Seeds two readable rules, one whose stored `order` is the empty array and one with no `order` key; calls
     *   setOrder with no visible keys on each (the merged order is empty); asserts both answers are Updated rules with
     *   order null, that neither raw element carries an `order` key (the empty one's key is removed) and keeps its
     *   four other keys, and that the list read back equals the answers.
     * TA2: A folder playlist whose order came to nothing is stored exactly as one the listener never reordered, so an
     *   older build reads it unchanged, and the page that waited on the save is released at once instead of waiting
     *   on an order the store will not read back.
     * TA3: Preserves I13 and I1 (no `order` key unless the scroll was reordered; the stored keys are exactly id, name,
     *   folder, includeSubfolders) and section 5.9 B.4 (the Updated rule is the form read back, so `shownIn` holds). Catches
     *   the mutation that always writes `JSONArray(written)` (the raw `order` key stays, or appears, as `[]`), and the
     *   mutation that answers `order = written` (an empty list, which reads back as null: the answer is not null).
     */
    @Test
    fun setOrder_with_an_empty_merged_order_writes_no_order_key_and_removes_a_present_one() {
        seed(
            JSONArray()
                .put(rule("empty", "Empty").put("order", JSONArray()))
                .put(rule("bare", "Bare"))
                .toString(),
        )

        val first = runBlocking { store.setOrder("empty", emptyList()) } as RootedScrollResult.Updated
        val second = runBlocking { store.setOrder("bare", emptyList()) } as RootedScrollResult.Updated

        assertNull(first.rule.order)
        assertNull(second.rule.order)
        val stored = JSONArray(raw()!!)
        val fourKeys = setOf("id", "name", "folder", "includeSubfolders")
        assertEquals(fourKeys, keysOf(stored.getJSONObject(0)))
        assertEquals(fourKeys, keysOf(stored.getJSONObject(1)))
        assertTrue(!raw()!!.contains("order"))
        assertEquals(listOf(first.rule, second.rule), read())
    }

    /**
     * TA1: Creates a scroll over /m/Rock with its subfolders on, over four tracks (two in the folder, two in /Sub);
     *   reorders all four; turns subfolders off and checks the order; reorders the two that remain; turns subfolders
     *   on and reads the members through the real derivation.
     * TA2: A listener who arranges a folder playlist, switches its subfolders off, rearranges what is left, and switches
     *   them on again finds the subfolder tracks back next to the track they followed, and nothing out of place.
     * TA3: Preserves I14 (an unseen key keeps its place across reorders and toggles) and section 5.9 B.6 ("restores each
     *   to its place relative to its preceding visible key, as that key now stands"), through the store, the merge and
     *   the derive together. Catches the mutation that drops the unseen keys or appends them at the end (the final
     *   members would not read 1, 4, 2, 3).
     */
    @Test
    fun reorder_then_toggle_off_then_reorder_then_toggle_on_restores_each_unseen_place() {
        val songs = listOf(song(1, "/m/Rock"), song(2, "/m/Rock"), song(3, "/m/Rock/Sub"), song(4, "/m/Rock/Sub"))
        fun keys(vararg ids: Long) = ids.map { id -> RootedScrollOrder.keyOf(songs.first { it.id == id })!! }
        fun members(): List<Long> = RootedScrollViews.derive(read(), songs, settled = true).single().members.map { it.id }
        val id = (runBlocking { store.create("Rock", "/m/Rock", true) } as RootedScrollResult.Created).rule.id
        assertEquals(listOf(1L, 2L, 3L, 4L), members())

        runBlocking { store.setOrder(id, keys(2, 3, 1, 4)) }
        assertEquals(listOf(2L, 3L, 1L, 4L), members())

        runBlocking { store.setIncludeSubfolders(id, false) }
        assertEquals("the subfolder tracks are unseen, the rest keep the listener's order", listOf(2L, 1L), members())

        runBlocking { store.setOrder(id, keys(1, 2)) }
        assertEquals(listOf(1L, 2L), members())
        assertEquals(keys(1, 4, 2, 3), read().single().order)

        runBlocking { store.setIncludeSubfolders(id, true) }
        assertEquals("each returns after the track it followed, as that track now stands", listOf(1L, 4L, 2L, 3L), members())
    }

    /** A rule written the way no `org.json` serializer would (spacing, a float, key order, an escaped slash), so only a verbatim move keeps it. */
    private fun handWritten(id: String, name: String): String =
        """{ "z" : 1.0, "id":"$id", "name":"$name", "folder":"\/m\/$id", "includeSubfolders":true }"""

    /**
     * TA1: Seeds three hand-written rules (odd spacing, a float, an escaped slash, keys in an order `org.json`
     *   would change); calls `reorder` with their ids reversed; compares the stored element texts, and the answer's
     *   order, with the next read.
     * TA2: Dragging a folder playlist's card moves that card and nothing else: the playlists keep their names,
     *   folders and switches, and the Playlists tab shows them in the order the listener left them, now and after a
     *   restart.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("`permute` moves the VERBATIM element texts; nothing is re-serialized")
     *   and I-AS-5 (rooted: nothing is re-serialized; `Applied.order` is the order the next read shows). Catches
     *   the mutation that moves each element through `org.json` (the spacing and the float would change) and the one
     *   that answers the order from before the move (the stored order, not the moved one). A store with no
     *   duplicate cannot tell the answer computed from the named ids from the answer read back; the promotion tests
     *   below own that mutant.
     */
    @Test
    fun reorder_moves_each_scroll_as_its_exact_source_text_and_answers_the_order_it_reads_back() {
        val a = handWritten("a", "A")
        val b = handWritten("b", "B")
        val c = handWritten("c", "C")
        seed("[$a,$b,$c]")

        val result = runBlocking { store.reorder(listOf("c", "b", "a")) }

        assertEquals(ShelfOrderResult.Applied(listOf("c", "b", "a")), result)
        assertEquals(listOf(c, b, a), topLevelElements(raw()!!))
        assertEquals((result as ShelfOrderResult.Applied).order, read().map { it.id })
    }

    /**
     * TA1: Seeds an unreadable object, a bare string, three rules and a LATER copy of the first rule's id (different
     *   name), each as hand-written text; calls `reorder` naming the three readable ids reversed, plus an id the store
     *   lacks and one id twice; compares the stored element texts, slot by slot, and the order read back.
     * TA2: A playlist entry this build cannot read, and a stray copy of a playlist, stay exactly where they were and
     *   exactly as they were while the playlists the listener can see trade places; nothing is lost or invented.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("Every other slot keeps its element: an unknown or unreadable rooted
     *   element, a later duplicate") and I-AS-5 (unnamed elements keep their slots and their bytes). Catches the
     *   mutation that compacts the readable scrolls to the front, drops or moves an unreadable element, or lets a
     *   later duplicate claim the first one's slot.
     */
    @Test
    fun reorder_leaves_an_unreadable_element_and_a_later_duplicate_in_their_slots_with_their_bytes() {
        val foreign = """{ "kind" : "future", "n" : 2.50 }"""
        val stray = "\"stray\""
        val a = handWritten("a", "A")
        val b = handWritten("b", "B")
        val c = handWritten("c", "C")
        val laterA = handWritten("a", "A-later")
        seed("[$foreign,$a,$b,$c,$laterA,$stray]")

        val result = runBlocking { store.reorder(listOf("c", "gone", "b", "a", "c")) }

        assertEquals(ShelfOrderResult.Applied(listOf("c", "b", "a")), result)
        assertEquals(listOf(foreign, c, b, a, laterA, stray), topLevelElements(raw()!!))
        assertEquals(listOf("C", "B", "A"), read().map { it.name })
    }

    /**
     * TA1: Reorders a store never written; then seeds hand-written rules with loose spacing between them and calls
     *   `reorder` with the order they already hold, with one id, with ids the store lacks, and with an empty list;
     *   compares the raw text (and that a never-written key stays absent) after each.
     * TA2: A drag that ends where it began, a card dropped back in its place, changes nothing on disk: the playlists
     *   are not rewritten and the tab does not flicker.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("empty input on either side, or a permutation equal to the current order,
     *   answers unchanged") and I-AS-2 / I-AS-5 (the store is persisted only when the change reports a write). Catches
     *   the mutation that persists whatever the change answers: the loose spacing would be rewritten.
     */
    @Test
    fun reorder_to_the_stored_order_or_over_nothing_is_Unchanged_and_writes_nothing() {
        assertEquals(ShelfOrderResult.Unchanged, runBlocking { store.reorder(listOf("a", "b")) })
        assertNull("a never-written store stays never written", raw())

        val loose = "[ ${handWritten("a", "A")} ,  ${handWritten("b", "B")} ]"
        seed(loose)
        runBlocking {
            assertEquals(ShelfOrderResult.Unchanged, store.reorder(listOf("a", "b")))
            assertEquals(ShelfOrderResult.Unchanged, store.reorder(listOf("b")))
            assertEquals(ShelfOrderResult.Unchanged, store.reorder(listOf("gone", "ghost")))
            assertEquals(ShelfOrderResult.Unchanged, store.reorder(emptyList()))
        }
        assertEquals(loose, raw())
    }

    /**
     * TA1: Seeds text that is not a JSON array (an object), and a damaged array (an empty element); calls `reorder` on
     *   each; asserts Failed and the stored text byte for byte unchanged.
     * TA2: A file this build cannot cut into playlists is never rewritten by a drag: the Engine says it could not save
     *   the order, and the playlists the file holds are still there for the build that wrote them.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("A malformed array is refused (`Failed`, no write), as today") and I-AS-5.
     *   Catches the mutation that answers Unchanged (the failure would go untold) or that writes an empty or repaired
     *   array over the stored text.
     */
    @Test
    fun reorder_over_a_malformed_array_is_Failed_and_writes_nothing() {
        for (bad in listOf("""{"version":2,"scrolls":[]}""", "[${rule("a", "A")},,${rule("b", "B")}]")) {
            seed(bad)
            assertEquals(ShelfOrderResult.Failed, runBlocking { store.reorder(listOf("b", "a")) })
            assertEquals(bad, raw())
        }
    }

    /**
     * TA1: Runs `reorder` against a DataStore whose write throws an IOException; asserts Failed.
     * TA2: When the device cannot save (storage full or unwritable) the listener is told the order was not kept, the
     *   one typed way every surface can show; the drag never appears to have succeeded.
     * TA3: Preserves Arrayed Shelf lock §5.2 / I-AS-3 ("`Failed` closes [the window] ... the failure is said") and the
     *   standing ruling that a failed write is said, never swallowed. Catches the mutation that answers Unchanged or
     *   Applied for a store that threw.
     */
    @Test
    fun reorder_against_a_failing_write_is_Failed() {
        val failing = RootedScrollStore(object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        })
        assertEquals(ShelfOrderResult.Failed, runBlocking { failing.reorder(listOf("b", "a")) })
    }

    /**
     * TA1: Seeds `[A1, A2, B, C]`, where A2 is a LATER copy of A1's id with another name, all hand-written; calls
     *   `reorder([B, C, A])`; compares the answer, the stored element texts slot by slot (every element verbatim) and
     *   the order the next read gives.
     * TA2: A stray copy of a playlist, which only a hand-edited or foreign file can hold, is not touched by a drag, and
     *   the Engine is not told one order while the tab shows another: the tab shows exactly the order the save
     *   reported, even where the drag moved the playlist past its own stray copy (then the card shows the copy).
     * TA3: Preserves Arrayed Shelf lock §5.2 (`Applied` holds the order "as it will be read back"; a later duplicate keeps
     *   its slot and first-wins promotes it) and §5.1.6 as amended at fork G2-F1 (the window targets what the store
     *   saved). Catches the mutation that computes `Applied` from the named ids (`orderedIds.distinct()` filtered to
     *   the owned ones, `[B, C, A]`) or from the settled order, where the store reads back `[B, A, C]`; and the one
     *   that moves the duplicate with its owner or rewrites any element's bytes.
     */
    @Test
    fun reorder_past_a_later_duplicate_answers_the_promoted_order_it_reads_back() {
        val a1 = handWritten("a", "A1")
        val a2 = handWritten("a", "A2-later")
        val b = handWritten("b", "B")
        val c = handWritten("c", "C")
        seed("[$a1,$a2,$b,$c]")

        val result = runBlocking { store.reorder(listOf("b", "c", "a")) }

        assertEquals(ShelfOrderResult.Applied(listOf("b", "a", "c")), result)
        assertEquals(listOf(b, a2, c, a1), topLevelElements(raw()!!))
        assertEquals((result as ShelfOrderResult.Applied).order, read().map { it.id })
    }

    /**
     * TA1: Seeds `[A, A', B]`, where A' is a later copy of A's id (`x`) with another name; calls `reorder([y, x])`
     *   (B first, then the id `x`); compares the answer, the stored element texts, the order read back and the NAME of
     *   the scroll now readable under `x`.
     * TA2: After a drag that moves a playlist past its own stray copy, the tab shows the playlists in the order the
     *   listener left them, and the card for that playlist shows the copy it now stands on (the docketed first-wins
     *   promotion), never a mixture and never an order the save did not report.
     * TA3: Preserves Arrayed Shelf lock §5.2 (`Applied` is the order as read back; the duplicate keeps its slot) and
     *   I-AS-3 (the answer is what the next emission carries). Catches the mutation that moves the duplicate with its
     *   owner (the stored array would be `[B, A, A']` and the readable `x` would be named A) or that rewrites the
     *   duplicate. Here the readable ids coincide with the settled order by design: the NAME assertion is what pins
     *   the promotion, and the answer-from-the-named-ids mutant is the first promotion test's.
     */
    @Test
    fun reorder_past_a_stray_copy_makes_the_copy_the_readable_scroll() {
        val first = handWritten("x", "A")
        val stray = handWritten("x", "A-prime")
        val b = handWritten("y", "B")
        seed("[$first,$stray,$b]")

        val result = runBlocking { store.reorder(listOf("y", "x")) }

        assertEquals(ShelfOrderResult.Applied(listOf("y", "x")), result)
        assertEquals(listOf(b, stray, first), topLevelElements(raw()!!))
        assertEquals(listOf("y", "x"), read().map { it.id })
        assertEquals("A-prime", read().first { it.id == "x" }.name)
    }

    /**
     * TA1: Runs `reorder` against a DataStore whose write raises a `CancellationException`; records what the call
     *   returned and what it raised.
     * TA2: A listener who leaves the tab mid-save cancels the save and the Engine stops it; the cancelled drag is not
     *   reported as a failure to save that nobody is left to read.
     * TA3: Preserves Arrayed Shelf lock §5.2 (a store failure is `Failed`) read with structured concurrency:
     *   cancellation is not a store failure. Catches the mutation that removes the `CancellationException` rethrow
     *   from the shared edit, which swallows the cancellation into `Failed`.
     */
    @Test
    fun reorder_cancelled_inside_the_write_propagates_and_is_not_answered_Failed() {
        val cancelling = RootedScrollStore(object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw CancellationException("the listener left")
        })
        var answered: ShelfOrderResult? = null
        var raised: Throwable? = null
        runBlocking {
            try {
                answered = cancelling.reorder(listOf("b", "a"))
            } catch (e: CancellationException) {
                raised = e
            }
        }
        assertNull("a cancelled reorder must not return an answer", answered)
        assertTrue(raised is CancellationException)
    }
}
