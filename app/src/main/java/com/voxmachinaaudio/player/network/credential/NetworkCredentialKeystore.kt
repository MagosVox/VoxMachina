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

package com.voxmachinaaudio.player.network.credential

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-server encrypted credential store — the per-row generalization of the
 * single-service Keystore pattern
 * ([com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore],
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore])
 * this codebase already ships, keyed by `serverId` instead of one fixed
 * service.
 * Android [Context] required — this is the "edge" layer per charter
 * I.6, same posture as every sibling Keystore object.
 *
 * **In-memory session cache — "no MasterKey rebuild on the stream path"
 * (load-bearing).** [EncryptedSharedPreferences.create]
 * rebuilds a [MasterKey] and re-derives the AES-256-GCM key material on
 * every call — cheap once, NOT cheap on a hot path that opens/seeks/
 * reconnects a stream repeatedly (`currentHeaders()`
 * is consulted at open + seek + every reconnect attempt). [load] therefore
 * checks [sessionCache] before ever touching [prefs]; the underlying
 * decrypt only runs once per `serverId` per process lifetime (or since the
 * last [store]/[delete] for that `serverId`, both of which refresh the
 * cache entry directly rather than invalidating it). [loadViaCache] is
 * factored out as the seam a JVM unit test can exercise without a real
 * [Context] — see [NetworkCredentialKeystoreTest][com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystoreTest].
 *
 * **Credentials never appear in logs.** Neither this object nor
 * [NetworkCredential] ever logs a raw secret; [NetworkCredential]'s own
 * redacted `toString()` overrides are the enforcement point (that class's
 * own KDoc).
 *
 * **Storage shape.** Three plain-string preference keys per `serverId`
 * (`kind`/`username`/`secret`) rather than one delimited blob — avoids
 * ever having to escape a delimiter character that might legitimately
 * appear inside a username or password. [NetworkCredential.Token] leaves
 * the `username` key absent (cleared on [store] in case a prior
 * [NetworkCredential.UsernamePassword] occupied this `serverId`).
 */
object NetworkCredentialKeystore {

    private const val PREFS_NAME = "network_credential_secure_prefs"
    private const val KIND_USERNAME_PASSWORD = "up"
    private const val KIND_TOKEN = "tok"
    /** [NetworkCredential.TokenWithUsername] — the
     *  Jellyfin Quick-Connect shape. Reuses [userKey]/[secretKey] exactly as
     *  [KIND_USERNAME_PASSWORD] does (username + secret, no third pref key
     *  needed) — only [kindKey]'s stored value distinguishes which
     *  [NetworkCredential] variant [decodeFromPrefs] reconstructs. */
    private const val KIND_TOKEN_WITH_USERNAME = "tok-user"
    private const val KIND_SUFFIX = "::kind"

    private class CacheEntry(val credential: NetworkCredential?)

    /** `ConcurrentHashMap` forbids null values, hence [CacheEntry] — a
     *  present map entry whose [CacheEntry.credential] is null means "we
     *  already checked, this `serverId` has no stored credential", exactly
     *  as durable a cache hit as a present credential (avoids re-decrypting
     *  on every call for a `serverId` that was never enrolled, or was just
     *  [delete]d). */
    private val sessionCache = ConcurrentHashMap<String, CacheEntry>()

    /** Persists [credential] for [serverId], REPLACING whatever was stored
     *  before (never appends/merges). Refreshes [sessionCache] directly —
     *  the very next [load] call for this `serverId` hits the cache, no
     *  decrypt round-trip. */
    fun store(context: Context, serverId: String, credential: NetworkCredential) {
        val editor = prefs(context).edit()
        when (credential) {
            is NetworkCredential.UsernamePassword -> {
                editor.putString(kindKey(serverId), KIND_USERNAME_PASSWORD)
                editor.putString(userKey(serverId), credential.username)
                editor.putString(secretKey(serverId), credential.password)
            }
            is NetworkCredential.Token -> {
                editor.putString(kindKey(serverId), KIND_TOKEN)
                editor.remove(userKey(serverId))
                editor.putString(secretKey(serverId), credential.token)
            }
            is NetworkCredential.TokenWithUsername -> {
                editor.putString(kindKey(serverId), KIND_TOKEN_WITH_USERNAME)
                editor.putString(userKey(serverId), credential.username)
                editor.putString(secretKey(serverId), credential.token)
            }
        }
        editor.apply()
        sessionCache[serverId] = CacheEntry(credential)
    }

    /** Returns the stored credential for [serverId], or null if none is
     *  stored. Session-cached — see class KDoc. */
    fun load(context: Context, serverId: String): NetworkCredential? =
        loadViaCache(serverId) { decodeFromPrefs(context, serverId) }

    /**
     * Every `serverId` with a stored credential
     * startup orphan sweep
     * ([com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.runStartupOrphanSweep]),
     * the ONLY production caller that needs to enumerate this store rather
     * than address it by an already-known `serverId`. [store] always writes
     * [kindKey] alongside [secretKey] (and [userKey] for the
     * [NetworkCredential.UsernamePassword] shape) — deriving membership from
     * the `::kind` suffix alone avoids double-counting a `serverId` whose
     * `username`/`secret` keys are also present.
     */
    fun storedServerIds(context: Context): Set<String> =
        prefs(context).all.keys
            .mapNotNull { key -> key.takeIf { it.endsWith(KIND_SUFFIX) }?.removeSuffix(KIND_SUFFIX) }
            .toSet()

    /**
     * Purges the stored credential for [serverId]. Callers deleting a
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity] row
     * are expected to call this in the same user action (class KDoc on
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao.unenroll]).
     */
    fun delete(context: Context, serverId: String) {
        prefs(context).edit()
            .remove(kindKey(serverId))
            .remove(userKey(serverId))
            .remove(secretKey(serverId))
            .apply()
        sessionCache[serverId] = CacheEntry(null)
    }

    /**
     * The cache-check seam. Returns the cached credential (positive or
     * negative) for [serverId] if present; otherwise runs [decrypt] exactly
     * once, caches the result (including a negative/null result), and
     * returns it. Package-visible-for-testing so a JVM unit test can prove
     * "second read hits cache" (a call-counting fake [decrypt]) without
     * standing up a real [Context]/[EncryptedSharedPreferences].
     */
    @VisibleForTesting
    internal fun loadViaCache(serverId: String, decrypt: () -> NetworkCredential?): NetworkCredential? {
        sessionCache[serverId]?.let { return it.credential }
        val decrypted = decrypt()
        sessionCache[serverId] = CacheEntry(decrypted)
        return decrypted
    }

    /** Test-only teardown — clears the process-wide cache so one test class's
     *  writes cannot leak into the next (same class of gap
     *  [com.voxmachinaaudio.player.data.db.AppDatabase.resetForTest]'s own
     *  KDoc documents for that sibling process-lifetime singleton). */
    @VisibleForTesting
    internal fun resetCacheForTest() {
        sessionCache.clear()
    }

    private fun decodeFromPrefs(context: Context, serverId: String): NetworkCredential? {
        val p = prefs(context)
        return when (p.getString(kindKey(serverId), null)) {
            KIND_USERNAME_PASSWORD -> {
                val username = p.getString(userKey(serverId), null) ?: return null
                val password = p.getString(secretKey(serverId), null) ?: return null
                NetworkCredential.UsernamePassword(username, password)
            }
            KIND_TOKEN -> {
                val token = p.getString(secretKey(serverId), null) ?: return null
                NetworkCredential.Token(token)
            }
            KIND_TOKEN_WITH_USERNAME -> {
                val username = p.getString(userKey(serverId), null) ?: return null
                val token = p.getString(secretKey(serverId), null) ?: return null
                NetworkCredential.TokenWithUsername(token = token, username = username)
            }
            else -> null
        }
    }

    private fun kindKey(serverId: String) = "$serverId$KIND_SUFFIX"
    private fun userKey(serverId: String) = "$serverId::username"
    private fun secretKey(serverId: String) = "$serverId::secret"

    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}
