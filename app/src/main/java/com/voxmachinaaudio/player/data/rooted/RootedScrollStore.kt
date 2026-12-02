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

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.data.ShelfOrder
import com.voxmachinaaudio.player.data.ShelfOrderResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The scrolls' OWN DataStore file. Never the `playlists` store: that
 * file's parser has no discriminator for a rule object and loses the WHOLE file to one it cannot read, so
 * an older build's first edit would erase every manual playlist. An older build never opens this
 * file. The granted-tree reconcile clears `playlistDataStore` only, so a path-keyed rule survives it.
 */
private val Context.rootedScrollDataStore by preferencesDataStore(name = "rooted_scrolls")

private const val TAG = "RootedScrollStore"

private val KEY_SCROLLS = stringPreferencesKey("rooted_scrolls")

private const val F_ID = "id"
private const val F_NAME = "name"
private const val F_FOLDER = "folder"
private const val F_INCLUDE_SUBFOLDERS = "includeSubfolders"
private const val F_ORDER = "order"

/** The typed answer to every [RootedScrollStore] edit: no write is ever silent. */
sealed interface RootedScrollResult {
    /**
     * A result that PERSISTED a change, and so says what the stored list must show for it. Every other
     * result wrote nothing.
     */
    sealed interface Written : RootedScrollResult {
        /** True when [rules], the list as read back from the store, shows this change. */
        fun shownIn(rules: List<RootedScroll>): Boolean
    }

    /** A new scroll was written; [rule] carries the id the store gave it. */
    data class Created(val rule: RootedScroll) : Written {
        override fun shownIn(rules: List<RootedScroll>) = rule in rules
    }

    /** A rename, a subfolder toggle or a reorder was applied; [rule] is the scroll as it now stands. */
    data class Updated(val rule: RootedScroll) : Written {
        override fun shownIn(rules: List<RootedScroll>) = rule in rules
    }

    /** The rule [id] was deleted (the rule only; no file is touched). */
    data class Deleted(val id: String) : Written {
        override fun shownIn(rules: List<RootedScroll>) = rules.none { it.id == id }
    }

    /** No readable scroll bears the id; nothing was written. */
    data object NotFound : RootedScrollResult

    /** Another scroll already holds the name; nothing was written. */
    data object NameTaken : RootedScrollResult

    /** The name is blank once trimmed; nothing was written. A refusal of the input, not a failure of the store. */
    data object InvalidName : RootedScrollResult

    /** The store could not be read or written, or holds text this build cannot safely edit; nothing was written. */
    data object StoreFailed : RootedScrollResult
}

/**
 * DataStore-backed store of [RootedScroll] rules. One string key holds a
 * JSON array of rule objects, hand-written `org.json` in the manner of
 * [com.voxmachinaaudio.player.data.ServerFolderStore].
 *
 * **Stored shape.** A rule the store writes carries exactly `{id, name, folder, includeSubfolders}` and,
 * once the listener has reordered it, `order`: a list of path keys, never a song id and
 * never a member list. A never-reordered rule carries no `order` key, so its stored JSON is byte-identical to
 * what a build without ordering wrote. `order` is read leniently: a value that is not an array reads as null, a non-string or
 * repeated entry is dropped (the first wins), and a bad `order` never skips the rule; every edit but the
 * reorder keeps the key as it stands.
 *
 * **Read is per-object tolerant.** An element that is not an object, or lacks a string `id`, `name`
 * or `folder` or a boolean `includeSubfolders`, is skipped and logged alone; the other scrolls are read.
 * When two readable objects bear one `id`, the FIRST wins and the later ones are skipped (they stay in the
 * text, see below). A stored value that is not a well-formed JSON array reads as `null`, not as an empty
 * list: it is unread, never "no scrolls" ([scrolls]).
 *
 * **Write preserves what it did not parse, literally.** Every edit runs inside ONE DataStore
 * `edit` (writes are serialized by DataStore). The stored text is cut into its top-level array elements by
 * [topLevelElements], and every element the edit does not target (skipped ones, later duplicates and
 * unknown keys included) is written back as its EXACT source text. Only the targeted or created element is
 * serialized through `org.json`, and the targeted one changes only the one key the edit names. A stored
 * value that is not a well-formed array is never overwritten: the edit answers
 * [RootedScrollResult.StoreFailed] and writes nothing.
 *
 * **Names** are trimmed before they are compared and stored; a name blank after trimming is
 * [RootedScrollResult.InvalidName]. Uniqueness among scrolls is enforced HERE, inside the same `edit` as
 * the write, so a check and its write cannot be split by a concurrent edit: create and rename answer
 * [RootedScrollResult.NameTaken] for a name another scroll holds. A scroll may share a name with a manual
 * playlist; nothing here sees those.
 *
 * **DI idiom:** the public constructor takes a [Context] (production); the internal one takes a
 * [DataStore] directly, so JVM tests run it against a temp file, as `HvcQuirksStore` does.
 */
class RootedScrollStore internal constructor(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.rootedScrollDataStore)

    /**
     * Every readable scroll, in stored order, reactive; `null` for a stored value that is not a
     * well-formed JSON array (unread, to be treated exactly like a flow that cannot be read).
     */
    val scrolls: Flow<List<RootedScroll>?> = dataStore.data.map { parseRootedScrolls(it[KEY_SCROLLS] ?: "[]") }

    /**
     * Writes a new scroll. [RootedScrollResult.InvalidName] when [name] is blank once trimmed;
     * [RootedScrollResult.NameTaken] when another scroll holds it.
     */
    suspend fun create(name: String, folder: String, includeSubfolders: Boolean): RootedScrollResult {
        val clean = name.trim()
        if (clean.isEmpty()) return RootedScrollResult.InvalidName
        return edit { elements ->
            if (readableScrolls(elements).any { it.rule.name.trim() == clean }) return@edit RootedScrollResult.NameTaken
            val rule = RootedScroll(UUID.randomUUID().toString(), clean, folder, includeSubfolders)
            elements += rule.toJson().toString()
            RootedScrollResult.Created(rule)
        }
    }

    /** Renames the scroll [id]. [RootedScrollResult.NameTaken] when ANOTHER scroll holds the trimmed [newName]. */
    suspend fun rename(id: String, newName: String): RootedScrollResult {
        val clean = newName.trim()
        if (clean.isEmpty()) return RootedScrollResult.InvalidName
        return edit { elements ->
            val scrolls = readableScrolls(elements)
            val target = scrolls.firstOrNull { it.rule.id == id } ?: return@edit RootedScrollResult.NotFound
            if (scrolls.any { it.rule.id != id && it.rule.name.trim() == clean }) return@edit RootedScrollResult.NameTaken
            elements[target.index] = JSONObject(elements[target.index]).put(F_NAME, clean).toString()
            RootedScrollResult.Updated(target.rule.copy(name = clean))
        }
    }

    /** Sets whether the scroll [id] includes its folder's subfolders. */
    suspend fun setIncludeSubfolders(id: String, includeSubfolders: Boolean): RootedScrollResult =
        edit { elements ->
            val target = readableScrolls(elements).firstOrNull { it.rule.id == id }
                ?: return@edit RootedScrollResult.NotFound
            elements[target.index] =
                JSONObject(elements[target.index]).put(F_INCLUDE_SUBFOLDERS, includeSubfolders).toString()
            RootedScrollResult.Updated(target.rule.copy(includeSubfolders = includeSubfolders))
        }

    /**
     * Stores the listener's order for the scroll [id] after a settled drag. [visibleKeys] are the
     * path keys of the members the listener saw, in the order they left them. The merge with the keys the
     * listener did not see (those with no present member) is built HERE, inside the same `edit`, from the
     * stored text and never from a caller's snapshot ([RootedScrollOrder.writtenOrder]). Changes exactly one
     * JSON key, `order`. Answers [RootedScrollResult.Updated] holding the de-duplicated order as it will be
     * read back, so [RootedScrollResult.Written.shownIn] holds once the rule list shows it. A merged order that
     * is EMPTY writes no `order` key (a present one is removed) and reads back as null: "no order key unless
     * reordered".
     */
    suspend fun setOrder(id: String, visibleKeys: List<String>): RootedScrollResult =
        edit { elements ->
            val target = readableScrolls(elements).firstOrNull { it.rule.id == id }
                ?: return@edit RootedScrollResult.NotFound
            val written = RootedScrollOrder.writtenOrder(target.rule.order.orEmpty(), visibleKeys)
            val json = JSONObject(elements[target.index])
            if (written.isEmpty()) json.remove(F_ORDER) else json.put(F_ORDER, JSONArray(written))
            elements[target.index] = json.toString()
            RootedScrollResult.Updated(target.rule.copy(order = written.takeIf { it.isNotEmpty() }))
        }

    /** Deletes the rule [id] and nothing else: no file is touched. */
    suspend fun delete(id: String): RootedScrollResult =
        edit { elements ->
            val target = readableScrolls(elements).firstOrNull { it.rule.id == id }
                ?: return@edit RootedScrollResult.NotFound
            elements.removeAt(target.index)
            RootedScrollResult.Deleted(id)
        }

    /**
     * Puts the listener's settled order of the folder cards into the slots those scrolls already occupy.
     * [orderedIds] are scroll ids in the order the listener left them.
     * [ShelfOrder.permute] decides the move over the readable scrolls (an unreadable element and a later duplicate
     * of an id name no slot, so they keep theirs; a scroll the settled order did not name, a concurrently created
     * one among them, holds its slot and keeps it), and the elements are moved as their exact source text: nothing
     * is re-serialized, no key of any rule changes, and only the array order does. [ShelfOrderResult.Applied] holds the full readable id order as it will be read
     * back. When a later duplicate's kept slot now precedes its owner's new slot, first-wins promotes the
     * duplicate to the readable scroll.
     * The order is true of the
     * ids, not of the content: the card keyed by that id then shows the stray copy's name, folder and switch.
     * [ShelfOrderResult.Unchanged] writes nothing (the order was already the stored order, or named nothing
     * movable). A stored value that is not a well-formed array is [ShelfOrderResult.Failed] and is never
     * overwritten, as for every other edit.
     */
    suspend fun reorder(orderedIds: List<String>): ShelfOrderResult =
        editAs(failed = ShelfOrderResult.Failed, wrote = { it is ShelfOrderResult.Applied }) { elements ->
            val slotIds = arrayOfNulls<String>(elements.size)
            readableScrolls(elements).forEach { slotIds[it.index] = it.rule.id }
            val sources = ShelfOrder.permute(slotIds.asList(), orderedIds)
                ?: return@editAs ShelfOrderResult.Unchanged
            val moved = sources.map { elements[it] }
            moved.forEachIndexed { slot, text -> elements[slot] = text }
            ShelfOrderResult.Applied(readableScrolls(elements).map { it.rule.id })
        }

    /** [editAs] for the rule edits: [RootedScrollResult.StoreFailed] on any failure, a write iff the change answered [RootedScrollResult.Written]. */
    private suspend fun edit(change: (MutableList<String>) -> RootedScrollResult): RootedScrollResult =
        editAs(failed = RootedScrollResult.StoreFailed, wrote = { it is RootedScrollResult.Written }, change = change)

    /**
     * Runs [change] over the stored top-level elements (their source text, in order) inside one DataStore
     * `edit` and persists them iff [wrote] says its answer reports a write (the generalization of
     * this edit over its result type, so a reorder answers [ShelfOrderResult] and no member joins
     * [RootedScrollResult]). A stored value that is not a well-formed array, or any failure of the read or the
     * write, answers [failed] and writes nothing.
     */
    private suspend fun <R> editAs(failed: R, wrote: (R) -> Boolean, change: (MutableList<String>) -> R): R =
        try {
            var result: R = failed
            dataStore.edit { prefs ->
                val elements = topLevelElements(prefs[KEY_SCROLLS] ?: "[]")?.toMutableList()
                if (elements == null) {
                    Log.e(TAG, "Stored scrolls are not a well-formed JSON array; refusing to overwrite them")
                    return@edit
                }
                result = change(elements)
                if (wrote(result)) {
                    prefs[KEY_SCROLLS] = elements.joinToString(separator = ",", prefix = "[", postfix = "]")
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Rooted scroll edit failed: ${e.message}")
            failed
        }
}

/** A readable scroll with the index of its element in the stored element list. */
private class IndexedScroll(val index: Int, val rule: RootedScroll)

/**
 * The readable scrolls among [elements], each with its index. An unrecognized element is skipped and
 * logged; of several readable elements bearing one `id`, the first wins and the later ones are skipped.
 */
private fun readableScrolls(elements: List<String>): List<IndexedScroll> {
    val seen = HashSet<String>()
    return elements.mapIndexedNotNull { i, text ->
        val rule = parseRootedScroll(text, i) ?: return@mapIndexedNotNull null
        if (seen.add(rule.id)) {
            IndexedScroll(i, rule)
        } else {
            Log.w(TAG, "Skipping rooted scroll entry at index $i: its id repeats an earlier one")
            null
        }
    }
}

private fun RootedScroll.toJson(): JSONObject = JSONObject()
    .put(F_ID, id)
    .put(F_NAME, name)
    .put(F_FOLDER, folder)
    .put(F_INCLUDE_SUBFOLDERS, includeSubfolders)
    .also { json -> order?.let { json.put(F_ORDER, JSONArray(it)) } } // written only when non-null

/**
 * One stored element's source text as a [RootedScroll], or null (logged) when it is not one this build
 * recognizes. Strict on type: a number where a string belongs is unrecognized, not coerced.
 */
private fun parseRootedScroll(text: String, index: Int): RootedScroll? {
    val obj = try {
        JSONObject(text)
    } catch (e: Exception) {
        null
    }
    val id = obj?.opt(F_ID) as? String
    val name = obj?.opt(F_NAME) as? String
    val folder = obj?.opt(F_FOLDER) as? String
    val include = obj?.opt(F_INCLUDE_SUBFOLDERS) as? Boolean
    if (id.isNullOrBlank() || name == null || folder == null || include == null) {
        Log.w(TAG, "Skipping unrecognized rooted scroll entry at index $index")
        return null
    }
    return RootedScroll(id, name, folder, include, parseOrder(obj, index))
}

/**
 * The stored `order` of [obj], leniently: no key, or a value that is not an array, is null (a non-array
 * is logged); an array keeps its string entries, the first occurrence of each, and drops the rest (logged).
 * A bad `order` is never a reason to skip the rule.
 */
private fun parseOrder(obj: JSONObject?, index: Int): List<String>? {
    if (obj == null || !obj.has(F_ORDER)) return null
    val raw = obj.opt(F_ORDER) as? JSONArray
    if (raw == null) {
        Log.w(TAG, "Ignoring a non-array order on rooted scroll entry at index $index")
        return null
    }
    val keys = LinkedHashSet<String>()
    var dropped = 0
    for (i in 0 until raw.length()) {
        val entry = raw.opt(i)
        if (entry !is String || !keys.add(entry)) dropped++
    }
    if (dropped > 0) Log.w(TAG, "Dropped $dropped non-string or repeated order entries on rooted scroll entry at index $index")
    return keys.toList()
}

/**
 * Deserialises the stored JSON array into rules, per object: an unrecognized element is skipped and
 * logged alone. A stored value that is not a well-formed array is `null`: unread, never an empty list
 * (the write side never replaces it either, see [RootedScrollStore]). Package-internal for unit testing.
 */
internal fun parseRootedScrolls(json: String): List<RootedScroll>? {
    val elements = topLevelElements(json)
    if (elements == null) {
        Log.e(TAG, "Rooted scrolls text is not a well-formed JSON array")
        return null
    }
    return readableScrolls(elements).map { it.rule }
}

/**
 * Cuts [text], a JSON array, into the exact source text of its top-level elements, in order; null when
 * [text] is not a well-formed array of such spans. This is what lets a write copy an element it did not
 * parse back byte for byte instead of re-serializing it (which could reorder keys, reformat a number or
 * change an escape).
 *
 * The scan tracks only what delimits a span: string literals (a `,` `]` `}` inside quotes delimit
 * nothing, and a backslash skips the character after it, so an escaped quote does not end the string)
 * and `{`/`[` depth (a `,` or `]` inside a nested value delimits nothing). The array's own closing `]` is
 * the first one met at depth 0. Surrounding whitespace is not part of an element. The scan does not
 * validate an element's contents: a span `org.json` then rejects is a skipped element, kept as it is.
 * Null for: no opening `[`, an empty element (`[1,,2]`), an unterminated string, unbalanced depth,
 * a missing closing `]`, or anything but whitespace after it. Package-internal for unit testing.
 */
internal fun topLevelElements(text: String): List<String>? {
    val n = text.length
    fun skipWhitespace(from: Int): Int {
        var i = from
        while (i < n && text[i].isWhitespace()) i++
        return i
    }

    var i = skipWhitespace(0)
    if (i >= n || text[i] != '[') return null
    i = skipWhitespace(i + 1)
    val elements = mutableListOf<String>()
    if (i < n && text[i] == ']') return if (skipWhitespace(i + 1) == n) elements else null

    while (true) {
        i = skipWhitespace(i)
        val start = i
        var depth = 0
        var inString = false
        scan@ while (i < n) {
            val c = text[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}' -> if (depth == 0) return null else depth--
                    ']' -> if (depth == 0) break@scan else depth--
                    ',' -> if (depth == 0) break@scan
                }
            }
            i++
        }
        if (i >= n || inString || depth != 0) return null
        val element = text.substring(start, i).trimEnd()
        if (element.isEmpty()) return null
        elements += element
        if (text[i] == ']') return if (skipWhitespace(i + 1) == n) elements else null
        i++ // past the ','
    }
}
