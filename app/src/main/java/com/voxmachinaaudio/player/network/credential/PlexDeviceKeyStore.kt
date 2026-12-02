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
 * One persisted Plex device Ed25519 keypair.
 * Mirrors
 * [NetworkCredentialKeystore]'s own EncryptedSharedPreferences pattern
 * EXACTLY (own prefs file, own session cache, same store/load/delete shape)
 * rather than folding a THIRD secret shape into [NetworkCredential]'s own
 * sealed hierarchy — the private key is not itself a bearer credential
 * [CredentialProvider.currentHeaders] ever carries (the rotated JWT, stored
 * separately via [NetworkCredentialKeystore] as a plain
 * [NetworkCredential.Token], is), it is the SIGNING material that MINTS
 * fresh bearer credentials — a structurally distinct secret with its own
 * lifecycle (persisted once at enroll, read at every rotation, never
 * rotated itself), warranting its own store rather than a conflated
 * `NetworkCredential` variant.
 *
 * **`serverId`-keyed, EXACTLY like [NetworkCredentialKeystore]** — this
 * store's `serverId` key does not exist until the enroll flow mints
 * one; pre-enroll (during the PIN-poll window, before a
 * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity] row
 * exists), the freshly-generated [com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair]
 * rides the in-flight enroll-flow object in memory (the enroll flow's own scope, not
 * built here) — [store]'s first call happens at enroll COMPLETION, mirroring
 * [NetworkCredentialKeystore.store]'s own "persist once identity is known"
 * posture.
 *
 * **Live callers.** [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * `RealPlexKeyStore` is the live caller: [store] on Plex enroll (a `PinCompleted`
 * credential), [load] via [PlexCredentialProvider]'s wired `keyPairProvider`,
 * [delete] on unenroll, and the stored-id enumeration + [delete] in the startup
 * orphan sweep.
 *
 * **The private key never appears in logs.** [PlexDeviceKeyRecord]'s
 * own redacted `toString()` is the enforcement point; this object never logs
 * a raw key either.
 */
object PlexDeviceKeyStore {

    private const val PREFS_NAME = "plex_device_key_secure_prefs"
    private const val PRIV_SUFFIX = "::plex_priv"
    private const val PUB_SUFFIX = "::plex_pub"
    private const val KID_SUFFIX = "::plex_kid"

    private class CacheEntry(val record: PlexDeviceKeyRecord?)

    private val sessionCache = ConcurrentHashMap<String, CacheEntry>()

    /** Persists [record] for [serverId], REPLACING whatever was stored
     *  before — mirrors [NetworkCredentialKeystore.store]'s own "never
     *  appends/merges" discipline. */
    fun store(context: Context, serverId: String, record: PlexDeviceKeyRecord) {
        prefs(context).edit()
            .putString(privKey(serverId), record.privateKeySeedBase64)
            .putString(pubKey(serverId), record.publicKeyBase64)
            .putString(kidKey(serverId), record.kid)
            .apply()
        sessionCache[serverId] = CacheEntry(record)
    }

    /** Returns the stored keypair for [serverId], or null if none is
     *  stored. Session-cached, same "no MasterKey rebuild on a hot path"
     *  rationale [NetworkCredentialKeystore.load]'s own KDoc documents — a
     *  rotation call site consults this on every renewal attempt, not just
     *  once at enroll. */
    fun load(context: Context, serverId: String): PlexDeviceKeyRecord? =
        loadViaCache(serverId) { decodeFromPrefs(context, serverId) }

    /**
     * Every `serverId` with a stored keypair — for the
     * startup orphan sweep, mirroring [NetworkCredentialKeystore.storedServerIds]'s
     * exact idiom: [KID_SUFFIX] alone marks membership (every [store] call
     * always writes all three suffixed keys together, so any one suffix is a
     * faithful membership signal).
     */
    fun storedServerIds(context: Context): Set<String> =
        prefs(context).all.keys
            .mapNotNull { key -> key.takeIf { it.endsWith(KID_SUFFIX) }?.removeSuffix(KID_SUFFIX) }
            .toSet()

    /** Purges the stored keypair for [serverId] — paired with
     *  [NetworkCredentialKeystore.delete] at unenroll.
     */
    fun delete(context: Context, serverId: String) {
        prefs(context).edit()
            .remove(privKey(serverId))
            .remove(pubKey(serverId))
            .remove(kidKey(serverId))
            .apply()
        sessionCache[serverId] = CacheEntry(null)
    }

    /** Mirrors [NetworkCredentialKeystore.loadViaCache]'s own cache-check
     *  seam, package-visible-for-testing for the identical reason. */
    @VisibleForTesting
    internal fun loadViaCache(serverId: String, decrypt: () -> PlexDeviceKeyRecord?): PlexDeviceKeyRecord? {
        sessionCache[serverId]?.let { return it.record }
        val decrypted = decrypt()
        sessionCache[serverId] = CacheEntry(decrypted)
        return decrypted
    }

    /** Test-only teardown — mirrors [NetworkCredentialKeystore.resetCacheForTest]. */
    @VisibleForTesting
    internal fun resetCacheForTest() {
        sessionCache.clear()
    }

    private fun decodeFromPrefs(context: Context, serverId: String): PlexDeviceKeyRecord? {
        val p = prefs(context)
        val priv = p.getString(privKey(serverId), null) ?: return null
        val pub = p.getString(pubKey(serverId), null) ?: return null
        val kid = p.getString(kidKey(serverId), null) ?: return null
        return PlexDeviceKeyRecord(privateKeySeedBase64 = priv, publicKeyBase64 = pub, kid = kid)
    }

    private fun privKey(serverId: String) = "$serverId$PRIV_SUFFIX"
    private fun pubKey(serverId: String) = "$serverId$PUB_SUFFIX"
    private fun kidKey(serverId: String) = "$serverId$KID_SUFFIX"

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

/**
 * Base64-encoded persisted form of one Plex device Ed25519 keypair — the
 * [PlexDeviceKeyStore] wire shape. Kept as plain base64 strings (not raw
 * [ByteArray]s) because [android.content.SharedPreferences] only stores
 * strings; [com.voxmachinaaudio.player.network.plex.PlexEd25519.base64UrlDecode]/
 * [com.voxmachinaaudio.player.network.plex.PlexEd25519.fromRawBytes] are
 * this record's own round-trip pair back to a live
 * [com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair].
 */
data class PlexDeviceKeyRecord(val privateKeySeedBase64: String, val publicKeyBase64: String, val kid: String) {
    override fun toString(): String = "PlexDeviceKeyRecord(kid=$kid, publicKeyBase64=$publicKeyBase64, privateKeySeedBase64=<redacted>)"
}
