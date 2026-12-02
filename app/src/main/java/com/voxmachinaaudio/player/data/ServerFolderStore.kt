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

package com.voxmachinaaudio.player.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.serverFolderDataStore by preferencesDataStore(name = "server_folders")

private const val TAG = "ServerFolderStore"

/**
 * DataStore-backed sidecar that maps a `sourceServerId` UUID to a stable user-visible
 * folder name under `Music/Vox Downloads/`.
 *
 * **Why this exists:** The friendly-folder name for a server's download directory
 * is derived from the server's UPnP `friendlyName` — a human-readable label like
 * "MinimServer 2". Multiple distinct servers can present the same `friendlyName`. To
 * prevent two servers from writing into the same subfolder (corrupting each other's
 * file namespace), this store performs collision-suffix mitigation at first-download time
 * for each server UUID:
 * - First server to register a given friendly-name: `MinimServer_2/`
 * - Second server with the same friendly-name: `MinimServer_2_a3f9/`
 *   (where `a3f9` is the first 4 hex chars of the second server's UUID, after the raw
 *   `"MinimServer_2 [a3f9]"` suffix string is re-sanitised through [sanitiseFolderName]
 *   — space→`_`, `[`→`_`, `]`→`_`, runs collapsed)
 *
 * **Persistence guarantee:** Once a `(sourceServerId → friendlyFolder)` mapping is
 * written, it is immutable. If the server's `friendlyName` changes (e.g. user renames
 * the server), *new* files for that server use the new name, but the stored
 * `friendlyFolder` for that UUID never changes — existing cached files remain under
 * their original folder. This keeps the cache layout stable across server reboots and
 * configuration changes.
 *
 * **DataStore serialization:** The mapping is stored as a single JSON string under
 * the key `"server_folder_store"`. Format:
 * ```json
 * [
 *   { "id": "<uuid>", "folder": "<friendlyFolder>", "name": "<lastSeenFriendlyName>" },
 *   ...
 * ]
 * ```
 *
 * Follows the [PlaylistRepository] pattern: same `org.json` serialisation approach,
 * same DataStore preferences layer. No `kotlinx.serialization` dependency introduced.
 */
/**
 * Behaviour contract for [ServerFolderStore]. Extracted as an interface to allow
 * in-memory fakes in unit tests without requiring a live DataStore or Android Context.
 *
 * Production implementation: [ServerFolderStore].
 * Test implementation: `InMemoryServerFolderStore` in test sources.
 */
interface ServerFolderLookup {
    suspend fun getFolder(sourceServerId: String): String?
    suspend fun recordFolderForFirstDownload(sourceServerId: String, candidateFriendlyName: String): String
    fun observeAll(): Flow<Map<String, ServerFolderEntry>>
}

open class ServerFolderStore(private val context: Context) : ServerFolderLookup {

    private val KEY_STORE = stringPreferencesKey("server_folder_store")

    /**
     * Returns the stable folder name for [sourceServerId], or null if this server has
     * never initiated a download (i.e., has no mapping recorded).
     *
     * O(n) scan over recorded entries; n is bounded by the number of distinct servers
     * ever seen — typically ≤ 10 in real deployments.
     *
     * Uses the DataStore read API ([dataStore.data.first()]) rather than
     * the write API ([dataStore.edit]). Opening a write transaction for a read-only
     * operation holds the write lock unnecessarily, blocking concurrent writers.
     */
    override suspend fun getFolder(sourceServerId: String): String? {
        val prefs = context.serverFolderDataStore.data.first()
        val entries = parseEntries(prefs[KEY_STORE] ?: "[]")
        return entries.firstOrNull { it.sourceServerId == sourceServerId }?.friendlyFolder
    }

    /**
     * Records a `(sourceServerId → friendlyFolder)` mapping for a server's first download.
     *
     * If [sourceServerId] already has a mapping, the existing folder name is returned
     * immediately without any write (stable-mapping invariant).
     *
     * If no mapping exists for [sourceServerId], this function:
     * 1. Checks whether any *other* UUID already owns the candidate folder name derived
     *    from [candidateFriendlyName] (after sanitisation).
     * 2. If no collision: records `candidateFriendlyName` → `<sanitised>`.
     * 3. If collision: constructs `"$sanitised [$shortHex]"` and re-sanitises through
     *    [sanitiseFolderName] (brackets/spaces outside whitelist → `_`, collapsed).
     *    Example: `"MinimServer_2_a3f9"` for a second server with the same friendly-name.
     *
     * @param sourceServerId The authoritative UUID of the server.
     * @param candidateFriendlyName The raw UPnP `friendlyName` string (unsanitised).
     * @return The final stable folder name for [sourceServerId] (possibly with a collision
     *   suffix). This is the value to use as the `friendlyFolder` component of
     *   `RELATIVE_PATH = "Music/Vox Downloads/<friendlyFolder>/"` in MediaStore.
     */
    override suspend fun recordFolderForFirstDownload(
        sourceServerId: String,
        candidateFriendlyName: String,
    ): String {
        var resultFolder: String = sanitiseFolderName(candidateFriendlyName)
        context.serverFolderDataStore.edit { prefs ->
            val entries = parseEntries(prefs[KEY_STORE] ?: "[]").toMutableList()

            // Stable-mapping invariant: if already recorded, return existing and do not mutate.
            val existing = entries.firstOrNull { it.sourceServerId == sourceServerId }
            if (existing != null) {
                resultFolder = existing.friendlyFolder
                return@edit
            }

            // Collision check: does another UUID already own this sanitised folder name?
            val sanitised = sanitiseFolderName(candidateFriendlyName)
            val collision = entries.any { it.friendlyFolder == sanitised }
            val finalFolder = if (collision) {
                // Append first 4 hex chars of the UUID (strip hyphens first) as a
                // disambiguation suffix. The raw suffix string contains spaces and brackets
                // that are outside the folder-name whitelist, so the entire suffixed string
                // is re-sanitised: space→`_`, `[`→`_`, `]`→`_` after collapse.
                // Example: "MinimServer_2_a3f9" (spaces and brackets replaced, underscores collapsed).
                val shortHex = sourceServerId.replace("-", "").take(4)
                val rawSuffixed = "$sanitised [$shortHex]"
                sanitiseFolderName(rawSuffixed)
            } else {
                sanitised
            }

            entries.add(
                ServerFolderEntry(
                    sourceServerId = sourceServerId,
                    friendlyFolder = finalFolder,
                    lastSeenFriendlyName = candidateFriendlyName,
                ),
            )
            prefs[KEY_STORE] = serializeEntries(entries)
            resultFolder = finalFolder
        }
        return resultFolder
    }

    /**
     * Reactive view of all recorded entries, keyed by `sourceServerId`.
     *
     * Intended for diagnostic surfaces and Library-side cross-reference. Do not
     * use the emitted map for folder-name resolution in the download path; use
     * [recordFolderForFirstDownload] instead to preserve the stable-mapping invariant.
     */
    override fun observeAll(): Flow<Map<String, ServerFolderEntry>> =
        context.serverFolderDataStore.data.map { prefs ->
            val json = prefs[KEY_STORE] ?: "[]"
            parseEntries(json).associateBy { it.sourceServerId }
        }
}


/**
 * A single entry in the [ServerFolderStore] mapping.
 *
 * @param sourceServerId Authoritative UPnP server UUID.
 * @param friendlyFolder User-visible folder name under `Music/Vox Downloads/`.
 *   Immutable once recorded — collision-suffix applied at first-record time.
 * @param lastSeenFriendlyName Raw UPnP `friendlyName` at recording time.
 *   Informational only; not used for folder-resolution logic.
 */
data class ServerFolderEntry(
    val sourceServerId: String,
    val friendlyFolder: String,
    val lastSeenFriendlyName: String,
)


/**
 * Sanitises a UPnP `friendlyName` string into a filesystem-safe folder name.
 *
 * Rules (same approach as filename sanitisation, applied to folder names):
 * 1. Whitelist `[A-Za-z0-9._-]` plus `_` — every other character becomes `_`.
 *    `_` is explicitly in the whitelist, matching the
 *    [CacheDirectoryManager.sanitiseFilename] whitelist (parity).
 * 2. Collapse runs of `_` into a single `_` (cosmetic; avoids `MinimServer___2`).
 * 3. Strip leading/trailing `_` (cosmetic; avoids `_MinimServer_`).
 * 4. Truncate to 64 characters.
 * 5. If empty after sanitisation: fallback to `"Server"`.
 *
 * **Folder names are never URL-decoded** — UPnP `friendlyName` values are plain text,
 * not URL-encoded. Contrast with [CacheDirectoryManager.sanitiseFilename] which always
 * URL-decodes the URI last-path-segment first.
 */
internal fun sanitiseFolderName(friendlyName: String): String {
    // `_` is in the whitelist — parity with CacheDirectoryManager.sanitiseFilename.
    val whitelisted = friendlyName.map { c ->
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '.' || c == '-' || c == '_') c else '_'
    }.joinToString("")

    val collapsed = whitelisted.replace(Regex("_+"), "_").trim('_')

    val truncated = collapsed.take(64)
    if (truncated.isEmpty()) {
        Log.w(TAG, "sanitiseFolderName: empty result for friendlyName='$friendlyName', using fallback")
        return "Server"
    }
    return truncated
}


/**
 * Deserialise a JSON array string into a list of [ServerFolderEntry].
 *
 * Unknown fields are tolerated (forward-compat). Malformed objects are skipped
 * with a log warning rather than crashing the entire load (same discipline as
 * [parsePlaylistsJsonStatic]).
 */
internal fun parseServerFolderEntries(json: String): List<ServerFolderEntry> {
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            try {
                val obj = arr.getJSONObject(i)
                ServerFolderEntry(
                    sourceServerId = obj.getString("id"),
                    friendlyFolder = obj.getString("folder"),
                    lastSeenFriendlyName = obj.optString("name", ""),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Skipping malformed server folder entry at index $i: ${e.message}")
                null
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to parse server folder store JSON: ${e.message}")
        emptyList()
    }
}

/**
 * Serialise a list of [ServerFolderEntry] to a JSON array string.
 */
internal fun serializeServerFolderEntries(entries: List<ServerFolderEntry>): String {
    val arr = JSONArray()
    entries.forEach { entry ->
        val obj = JSONObject()
        obj.put("id", entry.sourceServerId)
        obj.put("folder", entry.friendlyFolder)
        obj.put("name", entry.lastSeenFriendlyName)
        arr.put(obj)
    }
    return arr.toString()
}


private fun parseEntries(json: String) = parseServerFolderEntries(json)
private fun serializeEntries(entries: List<ServerFolderEntry>) = serializeServerFolderEntries(entries)
