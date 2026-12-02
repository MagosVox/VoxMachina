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

package com.voxmachinaaudio.player.audio.hvc

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

/**
 * Carries the remembered HVC verdict and the resolved Feature Unit entity ID for a
 * single device identity.
 *
 * [fuId] is null when the stored entry pre-dates the schema extension (legacy
 * decode path) or when [capability] is not usable ([HvcCapability.isUsable] == false).
 *
 * **Fallback-only duty:** the Engine
 * classifies on EVERY attach (witness-first); this entry is consulted ONLY when that
 * attach's interrogation did not complete (transport-level failure —
 * [HvcClassifier.witnessIncomplete]), as last-known-good. It is never consulted to skip a
 * live interrogation. [HvcQuirksStore.saveCapability] still writes this entry on every
 * COMPLETED witness (the read-modify-write preserves the stored
 * `volumeDb` setpoint across every rewrite).
 *
 * Schema origin.
 * (fallback-only duty; superseded the load-first primary-source role).
 */
public data class HvcQuirkEntry(
    val capability: HvcCapability,
    val fuId: Int?,
    val volumeDb: Float? = null,
)

/**
 * DataStore-backed per-DAC persistence for [HvcCapability] classification verdicts
 * and the resolved Feature Unit entity ID.
 *
 * **Witness memory + fallback-only duty:**
 * this store's *primary-source* role is retired. The Engine classifies on EVERY attach;
 * this store is consulted only when that attach's own interrogation fails to complete
 * (transport-level failure), as last-known-good — never to skip a live interrogation. It
 * still serves as durable preference memory: the per-DAC setpoint ([writeVolumeDb]) and
 * granularity ([writeStepN]) duties are unchanged and essential. The
 * framing: "there are no quirks, just shoddy engineering" — the
 * load-first caching this file originally implemented was itself the defect; a
 * `HvcWitnessStore` rename is not executed here.
 *
 * **Distinct file**: uses DataStore file name `"hvc_quirks"` — entirely separate from
 * `playback_state`, `dsd_overrides`, and the Witness identity namespace.
 * No key ever crosses
 * into another DataStore file; no other DataStore file is extended by this store.
 *
 * **Key structure:** `"hvc:VID:PID:bcdDevice"` where VID and PID are decimal integers
 * and bcdDevice is the raw bcdDevice value from the USB device descriptor (decimal).
 * This is Vox-side local-only persistence; the key NEVER flows cross-repo.
 *
 * **Second keyspace — `"hvcstep:VID:PID:bcdDevice"`:**
 * per-DAC volume-step granularity multiple `N`, stored as a plain Int in a DISTINCT key
 * namespace within THIS SAME `hvc_quirks` file. It is fully independent of the `"hvc:"`
 * capability/setpoint entry — never colon-appended to the frozen v2 composite string, and
 * the `"hvc:"` entry is neither read nor rewritten by [loadStepN] / [writeStepN] (
 * HVC setpoint memory untouched). No other DataStore file is involved.
 *
 * **Third keyspace — `"hvcrange:VID:PID:bcdDevice"`:**
 * the DAC's witnessed HVC volume range, stored as an `"r1:min:max:res"` float-bits string in
 * a DISTINCT namespace within the same file. Written via [writeRange] on EVERY completed
 * usable witness (not merely on a first-ever classification), so it survives the
 * witness-incomplete fallback arm that would otherwise leave the range unresolved. Read via
 * [loadRange] (matching mirrors [loadCapability] so the range is available on the same
 * revisions the capability is). Independent of `"hvc:"`/`"hvcstep:"`.
 *
 * **Downgrade-only lookup:** on lookup, the caller supplies [bcdDevice].
 * All stored entries for the VID:PID where `storedRev >= bcdDevice` are candidate
 * matches (a verdict recorded on a newer firmware revision applies to an older or
 * identical device revision — the firmware only got better). Among qualifying
 * candidates, the entry with the LOWEST storedRev is selected (tightest match:
 * closest in revision to the device without going below it). If the supplied
 * [bcdDevice] is strictly newer than every stored revision, no entry applies and
 * the fallback arm defaults conservatively (HVC_ABSENT) — a fresh witness is attempted
 * again on the next attach regardless, per the witness-first discipline. A newly witnessed
 * result is stored under its own key — multiple revision entries can coexist in the store.
 *
 * **bcdDevice == 0 short-circuit:**
 * `0x0000` is a legitimate vendor-shipped `bcdDevice`. Because `storedRev >= 0` is true for
 * every stored revision, a `bcdDevice == 0` lookup would wildcard-match all of them (and two
 * different-silicon units both reporting `0` would collide on one key). A `bcdDevice == 0`
 * lookup therefore returns null immediately — the fallback arm defaults conservatively rather
 * than trusting a wildcard match. The downgrade-only matching and the VID:PID fallback below
 * apply only to `bcdDevice > 0`.
 *
 * **VID:PID fallback (`bcdDevice > 0`):** if no bcdDevice-exact/downgrade entry exists, a
 * VID:PID-only fallback key `"hvc:VID:PID"` is checked. This covers devices where the
 * revision is not meaningful.
 *
 * **Value schema:** stored as a composite string.
 * - **v2 (current WRITE format):**
 *   `"v2:$capabilityName:$fuId:$volumeDbHex"` (e.g. `"v2:HVC_CAPABLE_MASTER:5:c2200000"`).
 *   `volumeDbHex` is the 8-char lowercase zero-padded hex of [Float.toRawBits] for
 *   byte-exact dB round-trip. Either `fuId` or `volumeDb` may be the literal
 *   `"null"` segment when absent.
 * - **v1 (legacy, READ-only):** `"$capabilityName[:$fuId]"` — entries written before
 *   the v2 schema bump. Decode as `HvcQuirkEntry(capability, fuId, volumeDb=null)`.
 *   These remain readable indefinitely; lazy migration rewrites them as v2 on the
 *   next natural write touch.
 * - **v2 is the LAST composite-string WRITE format.** Any v3+ schema requires a
 *   structural change (Proto DataStore or per-entry JSON); colon-delimited
 *   appending is not a forward path. v3+ readers MUST continue to accept v1
 *   and v2 composite-string entries indefinitely under lazy migration.
 *
 * **DI idiom:** primary constructor takes [Context] (production path). For test
 * injection use the internal secondary constructor that accepts a pre-built
 * [DataStore] directly, bypassing the Context-delegate entirely — same pattern as
 * [com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore].
 *
 * Schema origin.
 * (Witness Primacy: primary-source role retired, demoted to fallback-only duty + preference
 * memory).
 */
public class HvcQuirksStore private constructor(
    private val contextRef: Context?,
    private val injectedDataStore: DataStore<Preferences>?,
) {

    /**
     * Primary constructor — production path. Takes [Context] and uses the
     * application-context property-delegate to obtain the DataStore.
     */
    public constructor(context: Context) : this(
        contextRef = context.applicationContext,
        injectedDataStore = null,
    )

    /**
     * Secondary constructor for test injection — accepts a [DataStore] directly,
     * bypassing the Context property-delegate entirely. No Android [Context] is
     * required on this path; the supplied [testStore] drives all reads and writes.
     *
     */
    @VisibleForTesting
    internal constructor(testStore: DataStore<Preferences>) : this(
        contextRef = null,
        injectedDataStore = testStore,
    )

    private val effectiveDataStore: DataStore<Preferences>
        get() = injectedDataStore ?: contextRef!!.hvcQuirksStore

    private companion object {
        private const val TAG = "HvcQuirksStore"

        private fun keyForExact(vendorId: Int, productId: Int, bcdDevice: Int) =
            stringPreferencesKey("hvc:$vendorId:$productId:$bcdDevice")

        private fun keyForVidPid(vendorId: Int, productId: Int) =
            stringPreferencesKey("hvc:$vendorId:$productId")

        // Per-DAC granularity multiple `N` lives in a
        // DISTINCT key namespace ("hvcstep:") within THIS SAME hvc_quirks DataStore file.
        // It never touches the frozen "hvc:" v2 composite-string entry (no colon-append —
        // that forward path is closed) and never crosses into another DataStore file
        // Stored as a plain Int, not a composite string.
        private fun stepKeyForExact(vendorId: Int, productId: Int, bcdDevice: Int) =
            intPreferencesKey("hvcstep:$vendorId:$productId:$bcdDevice")

        // The DAC's declared HVC volume
        // range {usableMinDb, maxDb, resDb} is a STABLE Feature-Unit property, witnessed on
        // EVERY completed classify (not merely a first-ever attach) and persisted here so the
        // witness-incomplete fallback arm can restore it as last-known-good
        // Persisting it here — in a DISTINCT "hvcrange:" key
        // namespace within the same hvc_quirks file, never touching the frozen "hvc:" v2
        // entry — makes it durable across the fallback arm, exactly as the setpoint already is.
        private fun rangeKeyForExact(vendorId: Int, productId: Int, bcdDevice: Int) =
            stringPreferencesKey("hvcrange:$vendorId:$productId:$bcdDevice")

        private fun rangeKeyForVidPid(vendorId: Int, productId: Int) =
            stringPreferencesKey("hvcrange:$vendorId:$productId")
    }

    /**
     * Look up a remembered [HvcQuirkEntry] (capability + fuId + optional volumeDb under
     * the v2 composite schema) for the specified
     * device identity.
     *
     * **Fallback-only duty:** the caller
     * ([DescriptorScanner]) classifies live on every attach FIRST; this method is consulted
     * only when that attach's own interrogation did not complete (transport-level
     * failure — [HvcClassifier.witnessIncomplete]). Returns null if no applicable stored
     * entry exists → caller falls back to a conservative default (HVC_ABSENT), NOT to a
     * live re-classification attempt from within this method (the live attempt already
     * happened and already failed to complete on this attach).
     *
     * **bcdDevice == 0 short-circuit:**
     * `0x0000` is a legitimate vendor-shipped `bcdDevice`, not only a short-descriptor
     * artifact. Under the downgrade-only filter below, `storedRev >= 0` is true for EVERY
     * stored revision of this VID:PID, so a `bcdDevice == 0` lookup would match all of them
     * and `minByOrNull` would adopt the OLDEST classified verdict; worse, two different-silicon
     * units both reporting `0` would collide on one key. To avoid inheriting another
     * revision's (or another unit's) verdict by wildcard collision, a `bcdDevice == 0`
     * lookup returns null immediately. (This also withholds the per-DAC remembered `volumeDb`
     * for the `bcdDevice == 0` cohort — correct: an ambiguous identity must not inherit
     * another unit's stored setpoint either.) The matching logic below applies only to
     * `bcdDevice > 0`.
     *
     * **Downgrade-only matching logic (bcdDevice > 0):**
     * 1. Enumerate stored keys of the form `"hvc:VID:PID:rev"` for this VID:PID.
     * 2. Filter to entries where `storedRev >= bcdDevice` (verdict recorded on a firmware
     *    revision at least as new as the device currently reports — firmware only gets
     *    better; a newer verdict applies to an older or equal device revision).
     *    Among qualifying entries, select the one with the LOWEST storedRev (tightest
     *    match: closest in revision to the device without going below it).
     * 3. If no qualifying revision entry exists, try the VID:PID-only fallback key.
     * 4. Returns null if no applicable stored entry exists → caller defaults conservatively.
     *
     * **Legacy-decode (forward-compat):** stored values written before the schema
     * extension contain only `"HvcCapability.name"` (no colon). These decode to
     * `HvcQuirkEntry(capability, fuId = null)`. Callers must handle null fuId gracefully.
     *
     * @param vendorId   USB VID from [android.hardware.usb.UsbDevice.vendorId]
     * @param productId  USB PID from [android.hardware.usb.UsbDevice.productId]
     * @param bcdDevice  Device revision from USB device descriptor bcdDevice field
     */
    public suspend fun loadCapability(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
    ): HvcQuirkEntry? {
        // bcdDevice == 0 is a legitimate
        // vendor-shipped value; trusting the downgrade-only memory (storedRev >= 0 matches all)
        // would adopt the oldest verdict and let two different-silicon units collide on one
        // key. Return null rather than a revision-collided verdict — the caller (fallback-only
        // duty) defaults conservatively instead of inheriting
        // an ambiguous match.
        if (bcdDevice == 0) {
            Log.i(TAG, "loadCapability: bcdDevice=0 (ambiguous identity) for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} — " +
                "withholding rather than trusting a wildcard match (I-NO-WILDCARD-VERDICT)")
            return null
        }
        return try {
            val prefs = effectiveDataStore.data.first()

            // Collect all stored entries for this VID:PID across all bcdDevice revisions
            // by scanning keys matching "hvc:VID:PID:*"
            val prefix = "hvc:$vendorId:$productId:"
            val revisionEntries = prefs.asMap()
                .filterKeys { key -> key.name.startsWith(prefix) }
                .mapNotNull { (key, value) ->
                    val revStr = key.name.removePrefix(prefix)
                    val rev = revStr.toIntOrNull() ?: return@mapNotNull null
                    val entry = decodeEntry(value as? String) ?: return@mapNotNull null
                    rev to entry
                }

            // Downgrade-only: only entries where storedRev >= bcdDevice apply
            // (a stored entry for a NEWER firmware applies to the CURRENT device,
            // because older firmware getting a verdict recorded on newer = safe).
            // Among applicable entries, take the lowest storedRev (tightest match).
            val match = revisionEntries
                .filter { (storedRev, _) -> storedRev >= bcdDevice }
                .minByOrNull { (storedRev, _) -> storedRev }
                ?.second

            if (match != null) {
                Log.i(TAG, "loadCapability: exact-revision match for " +
                    "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                    "bcdDevice=0x${bcdDevice.toString(16)} → ${match.capability} fuId=${match.fuId}")
                return match
            }

            // VID:PID-only fallback
            val fallbackKey = keyForVidPid(vendorId, productId)
            val fallbackValue = prefs[fallbackKey]
            if (fallbackValue != null) {
                val fallback = decodeEntry(fallbackValue)
                Log.i(TAG, "loadCapability: VID:PID fallback for " +
                    "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} → $fallback")
                return fallback
            }

            Log.i(TAG, "loadCapability: no stored entry for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                "bcdDevice=0x${bcdDevice.toString(16)}")
            null
        } catch (e: Exception) {
            Log.e(TAG, "loadCapability: error — ${e.message}")
            null
        }
    }

    /**
     * Persist the [HvcCapability] verdict and the resolved Feature Unit entity ID for a
     * specific device identity.
     *
     * Stored under the `"hvc:VID:PID:bcdDevice"` composite key. A separate
     * VID:PID-only fallback entry is NOT automatically written here.
     *
     * **Value format (v2):** `"v2:$capabilityName:$fuIdSegment:$volumeDbSegment"`
     * via [encodeV2]. `fuIdSegment` is decimal-int or literal `"null"`;
     * `volumeDbSegment` is 8-char lowercase hex of [Float.toRawBits] or `"null"`.
     * Example: `"v2:HVC_CAPABLE_MASTER:5:c2200000"` for a -40 dB v2 entry.
     *
     * **Side-contract — preserves existing volumeDb at the same key.** When the
     * key already carries a v2 entry with a non-null volumeDb (set by a prior
     * [writeVolumeDb] call), the read-modify-write here carries that volumeDb
     * forward into the rewritten v2 value. A capability re-classification thus
     * does NOT silently drop the per-DAC remembered setpoint. Pinned by
     * `HvcQuirksStoreSaveCapabilityPreservesVolumeTest`.
     *
     * **Called on every completed witness**
     * [DescriptorScanner] calls this on EVERY attach whose interrogation
     * completes (any verdict, including ABSENT/DEGENERATE) — not only on a "new"
     * classification. The read-modify-write side-contract above is what makes
     * witness-per-attach safe: it cannot silently wipe the setpoint memory.
     *
     * **bcdDevice=0 matching semantics:** when [bcdDevice]
     * is 0 the saved key is `"hvc:VID:PID:0"`, written as today (this method is unchanged).
     * `0x0000` is a legitimate vendor-shipped `bcdDevice` — a device may report it in a
     * full, well-formed descriptor, so it is NOT merely a short-descriptor artifact. Because
     * of that, [loadCapability] SHORT-CIRCUITS a `bcdDevice == 0` lookup and returns null
     * rather than trusting the downgrade-only memory: `storedRev >= 0` is true
     * for every stored entry of this VID:PID, so a wildcard match would adopt the oldest
     * classified verdict, and two different-silicon units both reporting `0` would collide
     * on one key. See [loadCapability]'s "bcdDevice == 0 short-circuit".
     *
     * @param vendorId    USB VID
     * @param productId   USB PID
     * @param bcdDevice   bcdDevice from USB device descriptor
     * @param capability  Classification verdict to persist
     * @param fuId        Resolved Feature Unit entity ID; null when [capability] is not
     *                    usable or the FU id is unknown
     */
    public suspend fun saveCapability(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
        capability: HvcCapability,
        fuId: Int? = null,
    ) {
        try {
            val key = keyForExact(vendorId, productId, bcdDevice)
            effectiveDataStore.edit { prefs ->
                // preserve any existing volumeDb at this
                // exact key so a capability re-classification does not silently drop
                // the per-DAC remembered setpoint.
                val existingVolumeDb = decodeEntry(prefs[key])?.volumeDb
                prefs[key] = encodeV2(capability, fuId, existingVolumeDb)
            }
            Log.i(TAG, "saveCapability: stored $capability fuId=$fuId for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                "bcdDevice=0x${bcdDevice.toString(16)}")
        } catch (e: Exception) {
            Log.e(TAG, "saveCapability: error — ${e.message}")
        }
    }

    /**
     * Persist the per-DAC remembered HVC volume dB setpoint at the EXACT
     * `(vendorId, productId, bcdDevice)` key, preserving any existing capability +
     * fuId at that key.
     *
     * **Firmware-bump cohort.** If no entry exists at the exact key (typical on
     * FIRST attach AFTER a firmware update bumped bcdDevice), the writer scans
     * the VID:PID prefix space for any prior `HvcQuirkEntry` and carries its
     * capability + fuId forward into the new v2 entry. This is a SEPARATE scan
     * from [loadCapability] (which is downgrade-only, `storedRev >= bcdDevice` —
     * the opposite direction): here we want the carry-forward to work when
     * firmware bumped UPWARD, where the stored revision is BELOW the current
     * device's bcdDevice. Selection: prefer the highest `storedRev <= bcdDevice`
     * (closest below-or-equal); if none exists below, fall back to the
     * lowest `storedRev > bcdDevice`; failing both, fall back to the VID:PID
     * wildcard entry. Only when no prior entry exists for this VID:PID at ANY
     * revision does the writer fabricate `capability = HVC_ABSENT, fuId = null`.
     *
     * This prevents the store from accumulating a phantom `HVC_ABSENT` entry at the new key
     * that a subsequent witness-incomplete fallback arm would then silently inherit,
     * regressing capability classification indefinitely (the fallback arm consults this
     * entry only when a live attach fails to complete).
     *
     * Caller is responsible for passing the REAL descriptor-derived bcdDevice
     * (via `engine.bcdDevice`). NaN inputs are encoded as the "no volume"
     * sentinel and decode back to `volumeDb = null` — symmetric with v1 reads.
     *
     */
    public suspend fun writeVolumeDb(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
        db: Float,
    ) {
        try {
            val key = keyForExact(vendorId, productId, bcdDevice)
            // Pre-scan for any prior entry for this VID:PID OUTSIDE the edit
            // transaction — nested DataStore reads would deadlock. The scan
            // returns a "best snapshot" at this moment; the in-transaction
            // `decodeEntry(prefs[key])` below takes precedence over the snapshot
            // (the exact-key entry, if any, wins).
            val carryForward: HvcQuirkEntry? = scanCapabilityForCarryForward(
                vendorId, productId, bcdDevice,
            )
            effectiveDataStore.edit { prefs ->
                val existing = decodeEntry(prefs[key])
                val capability = existing?.capability
                    ?: carryForward?.capability
                    ?: HvcCapability.HVC_ABSENT
                val fuId = existing?.fuId ?: carryForward?.fuId
                prefs[key] = encodeV2(capability, fuId, db)
            }
            Log.i(TAG, "writeVolumeDb: stored volumeDb=$db for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                "bcdDevice=0x${bcdDevice.toString(16)}")
        } catch (e: Exception) {
            Log.e(TAG, "writeVolumeDb: error — ${e.message}")
        }
    }

    /**
     * Load the per-DAC remembered volume-step granularity multiple `N`, or null when no
     * preference has been stored for this identity (caller resolves to
     * [HvcStepGranularity.defaultN]).
     *
     * Stored in the DISTINCT `"hvcstep:"` key namespace
     * within the same `hvc_quirks` file; the frozen `"hvc:"` v2 setpoint entry is never
     * read or touched here.
     *
     * **bcdDevice == 0 short-circuit:** `0x0000` is a legitimate
     * vendor-shipped `bcdDevice`, and two different-silicon units both reporting `0` would
     * collide on one key. A `bcdDevice == 0` lookup returns null → the caller falls to the
     * DAC's default granularity rather than inheriting another unit's stored `N`. Mirrors
     * [loadCapability]'s short-circuit.
     *
     * **Exact-key only:** unlike [loadCapability] (which downgrade-matches a hardware
     * verdict across firmware revisions), `N` is a user preference read only at the exact
     * `(vid, pid, bcdDevice)` key. A firmware `bcdDevice` bump falls back to the DAC's
     * default `N` (self-heals when the listener next adjusts the slider) — an accepted
     * minor, kept simple to preserve the audit boundary.
     */
    public suspend fun loadStepN(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
    ): Int? {
        if (bcdDevice == 0) {
            Log.i(TAG, "loadStepN: bcdDevice=0 (ambiguous identity) for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} — " +
                "using default granularity rather than a wildcard cache hit (I-NO-WILDCARD-VERDICT)")
            return null
        }
        return try {
            val prefs = effectiveDataStore.data.first()
            prefs[stepKeyForExact(vendorId, productId, bcdDevice)]
        } catch (e: Exception) {
            Log.e(TAG, "loadStepN: error — ${e.message}")
            null
        }
    }

    /**
     * Persist the per-DAC volume-step granularity multiple `N` at the exact
     * `(vendorId, productId, bcdDevice)` key.
     *
     * Writes ONLY the `"hvcstep:"` key; the `"hvc:"` v2
     * setpoint/capability entry at the same identity is neither read nor rewritten (
     * HVC memory is untouched). [n] is coerced to `>= 1` defensively; callers should pass a
     * value already resolved through [HvcStepGranularity].
     *
     * A `bcdDevice == 0` write stores under `"hvcstep:VID:PID:0"` as-is (symmetric with the
     * write path of [writeVolumeDb]); the ambiguity is handled on the read side.
     */
    public suspend fun writeStepN(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
        n: Int,
    ) {
        try {
            val key = stepKeyForExact(vendorId, productId, bcdDevice)
            effectiveDataStore.edit { prefs ->
                prefs[key] = n.coerceAtLeast(1)
            }
            Log.i(TAG, "writeStepN: stored N=$n for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                "bcdDevice=0x${bcdDevice.toString(16)}")
        } catch (e: Exception) {
            Log.e(TAG, "writeStepN: error — ${e.message}")
        }
    }

    /**
     * Load the per-DAC witnessed HVC volume range, or null when none was persisted
     * (caller falls back to the conservative envelope).
     *
     * Stored in the DISTINCT `"hvcrange:"` key namespace; the `"hvc:"` setpoint/capability
     * entry and the `"hvcstep:"` granularity entry are never read or touched here.
     *
     * **Matching mirrors [loadCapability]** (bcdDevice == 0 short-circuit; downgrade-only
     * `storedRev >= bcdDevice` with the lowest qualifying revision; VID:PID fallback) so the
     * range is available on EXACTLY the same fallback-arm revisions the capability is — no
     * capability-but-null-range gap remains on the witness-incomplete arm.
     */
    public suspend fun loadRange(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
    ): HvcVolumeRange? {
        if (bcdDevice == 0) {
            return null  // Mirror loadCapability's ambiguous-identity guard.
        }
        return try {
            val prefs = effectiveDataStore.data.first()
            val prefix = "hvcrange:$vendorId:$productId:"
            val match = prefs.asMap()
                .filterKeys { it.name.startsWith(prefix) }
                .mapNotNull { (key, value) ->
                    val rev = key.name.removePrefix(prefix).toIntOrNull() ?: return@mapNotNull null
                    val range = decodeRange(value as? String) ?: return@mapNotNull null
                    rev to range
                }
                .filter { (storedRev, _) -> storedRev >= bcdDevice }
                .minByOrNull { (storedRev, _) -> storedRev }
                ?.second
            if (match != null) return match
            decodeRange(prefs[rangeKeyForVidPid(vendorId, productId)])
        } catch (e: Exception) {
            Log.e(TAG, "loadRange: error — ${e.message}")
            null
        }
    }

    /**
     * Persist the per-DAC witnessed HVC volume [range] at the exact
     * `(vendorId, productId, bcdDevice)` key.
     *
     * Called on the witness-completed arm (every attach whose HVC interrogation completes
     * usable), alongside [saveCapability], so the `"hvcrange:"` keyspace accumulates
     * entries at the same revisions as the `"hvc:"` capability entries. Writes ONLY the
     * `"hvcrange:"` key — the `"hvc:"` and `"hvcstep:"` entries are untouched.
     */
    public suspend fun writeRange(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
        range: HvcVolumeRange,
    ) {
        try {
            val key = rangeKeyForExact(vendorId, productId, bcdDevice)
            effectiveDataStore.edit { prefs ->
                prefs[key] = encodeRange(range)
            }
            Log.i(TAG, "writeRange: stored $range for " +
                "vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                "bcdDevice=0x${bcdDevice.toString(16)}")
        } catch (e: Exception) {
            Log.e(TAG, "writeRange: error — ${e.message}")
        }
    }

    /**
     * Encode an [HvcVolumeRange] as `"r1:$minHex:$maxHex:$resHex"` where each segment is the
     * 8-char lowercase hex of [Float.toRawBits] for byte-exact round-trip.
     */
    @VisibleForTesting
    internal fun encodeRange(range: HvcVolumeRange): String {
        fun hex(f: Float) = "%08x".format(f.toRawBits())
        return "r1:${hex(range.usableMinDb)}:${hex(range.maxDb)}:${hex(range.resDb)}"
    }

    /**
     * Decode an `"r1:..."` range entry, or null on a missing/malformed/non-finite value.
     */
    private fun decodeRange(raw: String?): HvcVolumeRange? {
        if (raw == null || !raw.startsWith("r1:")) return null
        val segments = raw.split(':')
        if (segments.size != 4) return null
        fun parse(seg: String): Float? {
            val bits = seg.toLongOrNull(radix = 16) ?: return null
            val f = Float.fromBits(bits.toInt())
            return if (f.isFinite()) f else null
        }
        val min = parse(segments[1]) ?: return null
        val max = parse(segments[2]) ?: return null
        val res = parse(segments[3]) ?: return null
        // Defensive: a persisted range must still satisfy the FU-usability shape (res > 0,
        // min < max, at least one full step). Reject otherwise → caller re-witnesses.
        if (res <= 0f || max - min < res) return null
        return HvcVolumeRange(usableMinDb = min, maxDb = max, resDb = res)
    }

    /**
     * Scan the VID:PID prefix space for any prior capability entry, regardless of
     * stored bcdDevice direction. Used by [writeVolumeDb] to carry capability +
     * fuId forward across firmware updates. Distinct from [loadCapability], which
     * is downgrade-only (matches `storedRev >= bcdDevice`); this scan also accepts
     * `storedRev < bcdDevice` (firmware-bumped-upward cohort).
     *
     * Selection priority:
     *  1. Highest `storedRev <= bcdDevice` (closest below-or-equal — best match
     *     for a device whose firmware bumped upward).
     *  2. Else lowest `storedRev > bcdDevice` (tightest above; safety net for
     *     firmware-downgrade attach).
     *  3. Else the VID:PID-wildcard entry.
     *  4. Else null.
     *
     * Returns null on any error; the caller treats that as "no carry-forward
     * available" and fabricates HVC_ABSENT.
     */
    private suspend fun scanCapabilityForCarryForward(
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
    ): HvcQuirkEntry? = try {
        val prefs = effectiveDataStore.data.first()
        val prefix = "hvc:$vendorId:$productId:"
        val revisionEntries = prefs.asMap()
            .filterKeys { it.name.startsWith(prefix) }
            .mapNotNull { (k, v) ->
                val revStr = k.name.removePrefix(prefix)
                val rev = revStr.toIntOrNull() ?: return@mapNotNull null
                val entry = decodeEntry(v as? String) ?: return@mapNotNull null
                rev to entry
            }
        val belowOrEqual = revisionEntries
            .filter { (rev, _) -> rev <= bcdDevice }
            .maxByOrNull { it.first }
        val above = revisionEntries
            .filter { (rev, _) -> rev > bcdDevice }
            .minByOrNull { it.first }
        belowOrEqual?.second
            ?: above?.second
            ?: decodeEntry(prefs[keyForVidPid(vendorId, productId)])
    } catch (e: Exception) {
        Log.w(TAG, "scanCapabilityForCarryForward: error — ${e.message}")
        null
    }

    /**
     * Encode a v2 composite-string entry.
     *
     * Format: `"v2:$capabilityName:$fuIdSegment:$volumeDbSegment"`.
     * - `fuIdSegment`     = decimal int, or literal `"null"` when [fuId] is null.
     * - `volumeDbSegment` = 8-char lowercase zero-padded hex of [Float.toRawBits],
     *                      or literal `"null"` when [volumeDb] is null OR NaN.
     *                      NaN is treated as "no volume" so round-trip stays
     *                      symmetric with v1 reads (which always return null).
     */
    @VisibleForTesting
    internal fun encodeV2(capability: HvcCapability, fuId: Int?, volumeDb: Float?): String {
        val fuIdSegment = fuId?.toString() ?: "null"
        val volumeDbSegment = if (volumeDb == null || volumeDb.isNaN()) {
            "null"
        } else {
            "%08x".format(volumeDb.toRawBits())
        }
        return "v2:${capability.name}:$fuIdSegment:$volumeDbSegment"
    }

    /**
     * Decode a stored composite-string entry into an [HvcQuirkEntry], or null on
     * unknown capability names or malformed v2 (forward-compat: a name from a
     * future enum variant is unknown today → re-classify; malformed v2 → drop
     * silently rather than throw).
     *
     * **Schema dispatch:**
     * - `"v2:..."` → 4 colon-delimited segments: `v2`, capability, fuId-or-"null",
     *   volumeDbHex-or-"null". `volumeDb` decodes to null on the "null" sentinel
     *   OR on a successfully-parsed bit pattern that yields [Float.isNaN].
     * - v1 (no `v2:` prefix): `"HvcCapability.name[:fuId]"` — `volumeDb` is null.
     *   - `"HVC_CAPABLE_MASTER:5"` → `HvcQuirkEntry(HVC_CAPABLE_MASTER, 5, null)`
     *   - `"HVC_CAPABLE_MASTER"`   → `HvcQuirkEntry(HVC_CAPABLE_MASTER, null, null)`
     */
    private fun decodeEntry(raw: String?): HvcQuirkEntry? {
        if (raw == null) return null
        if (raw.startsWith("v2:")) {
            val segments = raw.split(':')
            if (segments.size != 4) {
                Log.w(TAG, "decodeEntry: malformed v2 entry (segment count=${segments.size}) — null")
                return null
            }
            val capability = decodeCapabilityName(segments[1]) ?: return null
            val fuId = if (segments[2] == "null") null else segments[2].toIntOrNull()
            val volumeDb = if (segments[3] == "null") {
                null
            } else {
                val bits = segments[3].toLongOrNull(radix = 16)
                if (bits == null) {
                    Log.w(TAG, "decodeEntry: malformed v2 volumeDbHex='${segments[3]}' — null")
                    return null
                }
                val decoded = Float.fromBits(bits.toInt())
                if (decoded.isNaN()) null else decoded
            }
            return HvcQuirkEntry(capability, fuId, volumeDb)
        }
        // v1 legacy
        val colonIndex = raw.indexOf(':')
        return if (colonIndex < 0) {
            val capability = decodeCapabilityName(raw) ?: return null
            HvcQuirkEntry(capability, fuId = null, volumeDb = null)
        } else {
            val capName = raw.substring(0, colonIndex)
            val fuIdStr = raw.substring(colonIndex + 1)
            val capability = decodeCapabilityName(capName) ?: return null
            val fuId = fuIdStr.toIntOrNull()
            HvcQuirkEntry(capability, fuId, volumeDb = null)
        }
    }

    /**
     * Parse a capability name string to [HvcCapability], or null on unknown names.
     */
    private fun decodeCapabilityName(name: String): HvcCapability? {
        return try {
            HvcCapability.valueOf(name)
        } catch (_: IllegalArgumentException) {
            Log.w(TAG, "decodeCapabilityName: unknown capability name '$name' — returning null")
            null
        }
    }
}

// DataStore file — DISTINCT from playback_state, dsd_overrides, and witness namespaces.
// Extension property is file-private; only HvcQuirksStore accesses it.
private val Context.hvcQuirksStore: DataStore<Preferences> by preferencesDataStore(
    name = "hvc_quirks",
)
