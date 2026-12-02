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

package com.voxmachinaaudio.player.data.saf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FakePersistableUriPermissionProbe] behavior and
 * [PersistableUriPermissionProbe] interface contract.
 *
 * [AndroidPersistableUriPermissionProbe] is intentionally excluded — it wraps
 * `ContentResolver.persistedUriPermissions` and `ContentResolver.query`, both of which
 * cross the Android framework / provider boundary and require Robolectric or a real device.
 * The seam abstraction ([PersistableUriPermissionProbe] / [FakePersistableUriPermissionProbe])
 * is the testable surface. Production wrapper is smoke-tested via androidTest at G5.
 *
 * All tests use raw [String] URI values — [android.net.Uri.parse] is a framework static
 * that silently returns null in JVM unit tests (same silent-degradation class as
 * `DocumentsContract.getTreeDocumentId` excised in G3 fixup2). [FakePersistableUriPermissionProbe]
 * keys on String to remain fully JVM-testable.
 *
 * Rite of the Ephemeral Census — Gate 4 (2026-06-06).
 */
class PersistableUriPermissionProbeTest {

    // =========================================================================
    // URI string constants — plain Strings, no Uri.parse()
    // =========================================================================

    private val uriStringA = "content://com.android.externalstorage.documents/tree/1234-5678%3A"
    private val uriStringB = "content://com.android.externalstorage.documents/tree/ABCD-EF01%3A"
    private val samsungUriString = "content://com.sec.android.app.myfiles.FileProvider/tree/root%3A"

    // =========================================================================
    // FakePersistableUriPermissionProbe — empty map (all return false)
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe] constructed with default
     *   empty map; asserts [FakePersistableUriPermissionProbe.probe] returns false for
     *   any URI string.
     * TA2 (user-observable): A sync-time permission probe with no configured grants
     *   correctly reports "permission not held" — the re-grant toast path fires rather
     *   than attempting a silent URI refresh against a revoked grant.
     * TA3 (semantics): Preserves Ephemeral Census I-G4-4 — failure of either probe arm
     *   must return false; empty-map fake models "all grants revoked."
     */
    @Test
    fun `FakePersistableUriPermissionProbe returns false for any URI when map is empty`() {
        val probe = FakePersistableUriPermissionProbe()
        assertFalse(
            "Empty map must return false for any URI",
            probe.probe(uriStringA, "1234-5678"),
        )
        assertFalse(
            "Empty map must return false for Samsung URI too",
            probe.probe(samsungUriString, "root"),
        )
    }

    // =========================================================================
    // FakePersistableUriPermissionProbe — single URI mapped to true
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe] constructed with a single
     *   URI string mapped to true; asserts [probe] returns true for that URI string.
     * TA2 (user-observable): A drive with a valid cached permission returns "held" —
     *   the sync-time reconcile proceeds to the silent URI-refresh branch rather than
     *   firing a spurious re-grant toast.
     * TA3 (semantics): Preserves Ephemeral Census I-G4-4 — both probes must pass. Fake
     *   models the "both arms succeed" case; the fake's response map is the authoritative
     *   combined result.
     */
    @Test
    fun `FakePersistableUriPermissionProbe returns true for a configured URI`() {
        val probe = FakePersistableUriPermissionProbe(mapOf(uriStringA to true))
        assertTrue(
            "Configured URI must return true",
            probe.probe(uriStringA, "1234-5678"),
        )
    }

    // =========================================================================
    // FakePersistableUriPermissionProbe — response map keyed on persistedTreeUriString
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe] constructed with
     *   uriStringA → true; asserts [probe] returns true for uriStringA but false for
     *   uriStringB (not in map). Verifies the response map is keyed on
     *   [persistedTreeUriString] (first argument as String).
     * TA2 (user-observable): The permission probe discriminates between two drives by
     *   their tree URI strings; a grant for one drive does not falsely admit a different drive.
     * TA3 (semantics): Preserves Logis cycle-6 P2 key-spec — [FakePersistableUriPermissionProbe]
     *   keyed on `persistedTreeUriString` (caller-visible String), not on internally-derived
     *   rootDocUri (Ephemeral Census rev6 response-map key spec; String variant chosen to
     *   remain JVM-testable without Uri.parse()).
     */
    @Test
    fun `FakePersistableUriPermissionProbe key is persistedTreeUriString not derived rootDocUri`() {
        val probe = FakePersistableUriPermissionProbe(mapOf(uriStringA to true))
        assertTrue("uriStringA key must match", probe.probe(uriStringA, "1234-5678"))
        assertFalse("uriStringB not in map must return false", probe.probe(uriStringB, "ABCD-EF01"))
    }

    // =========================================================================
    // FakePersistableUriPermissionProbe — explicit false entry
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe] constructed with
     *   uriStringA → false; asserts [probe] returns false for uriStringA.
     * TA2 (user-observable): A revoked permission (Samsung MyFiles stale-cache scenario)
     *   is correctly modelled as "denied" — the re-grant toast fires, no silent URI
     *   refresh occurs.
     * TA3 (semantics): Preserves Ephemeral Census I-G4-4 — permission probe failure
     *   (either arm false) surfaces the re-grant toast. Explicit false entry models the
     *   Samsung MyFiles USB hub re-enumeration stale-cache scenario.
     */
    @Test
    fun `FakePersistableUriPermissionProbe returns false for explicit false entry`() {
        val probe = FakePersistableUriPermissionProbe(mapOf(uriStringA to false))
        assertFalse(
            "Explicit false entry must return false",
            probe.probe(uriStringA, "1234-5678"),
        )
    }

    // =========================================================================
    // FakePersistableUriPermissionProbe — multi-entry map
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe] constructed with two URI
     *   strings: uriStringA → true, uriStringB → false. Asserts [probe] returns the
     *   correct value for each.
     * TA2 (user-observable): Multiple drives in a library, one with a valid grant and
     *   one with a revoked grant, are correctly discriminated at sync time — only the
     *   revoked drive fires the re-grant toast.
     * TA3 (semantics): Preserves Ephemeral Census G4 per-root reconcile discipline — the
     *   probe is called per-root and must return independent results. Multi-entry map
     *   validates per-root independence.
     */
    @Test
    fun `FakePersistableUriPermissionProbe handles multi-entry map correctly`() {
        val probe = FakePersistableUriPermissionProbe(
            mapOf(uriStringA to true, uriStringB to false),
        )
        assertTrue("uriStringA must return true", probe.probe(uriStringA, "1234-5678"))
        assertFalse("uriStringB must return false", probe.probe(uriStringB, "ABCD-EF01"))
    }

    // =========================================================================
    // probeCalls invocation recorder — Rite of the Kept Covenant, Gate 1 (2026-07-20)
    // =========================================================================

    /**
     * TA1 (what tested): [FakePersistableUriPermissionProbe.probeCalls] records every
     *   [FakePersistableUriPermissionProbe.probe] invocation, in call order, carrying
     *   BOTH arguments (`persistedTreeUriString` and `rootDocId`) — not just the first.
     * TA2 (user-observable): Tests exercising [LibrarySyncManager.reconcileVolumeUuids]
     *   can assert the D1 cure directly: that the probe received the FULL tree docId,
     *   not the bare volume segment the pre-rite defect passed. Without this recorder
     *   the fake was "structurally blind at exactly the wrong parameter" (campaign §3,
     *   "Why the escape was never witnessed") — the response map alone cannot
     *   distinguish a probe called with the right vs. wrong `rootDocId`.
     * TA3 (semantics): Additive — [FakePersistableUriPermissionProbe.probe]'s return
     *   value (keyed on `persistedTreeUriString` only) is unaffected by recording.
     */
    @Test
    fun `FakePersistableUriPermissionProbe records both probe call arguments in order`() {
        val probe = FakePersistableUriPermissionProbe(mapOf(uriStringA to true))

        probe.probe(uriStringA, "1234-5678:Music")
        probe.probe(uriStringB, "ABCD-EF01:")

        assertEquals(
            "probeCalls must record exactly two invocations",
            2,
            probe.probeCalls.size,
        )
        assertEquals(
            "First call must record both arguments",
            FakePersistableUriPermissionProbe.ProbeCall(uriStringA, "1234-5678:Music"),
            probe.probeCalls[0],
        )
        assertEquals(
            "Second call must record both arguments, independent of the first",
            FakePersistableUriPermissionProbe.ProbeCall(uriStringB, "ABCD-EF01:"),
            probe.probeCalls[1],
        )
    }
}
