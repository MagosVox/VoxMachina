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

package com.voxmachinaaudio.player.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [CanonicalLocationSynthesizer.canonicalPrefixForTreeUri].
 *
 * Rite of the Scoped Census — Gate 1. The synth helper extracted from
 * `fromSaf` is the single source of truth for "what filesystem prefix does
 * this granted tree imply." Behavior under non-externalstorage authorities,
 * empty/malformed inputs, and the volume-mapping convention is covered here.
 *
 * Rite of the Ephemeral Census — Gate 1 regression guard tests added
 * ([vendorUsbAuthority_returnsNull_cleavagePreservation],
 * [cloudProviderAuthority_returnsNull_cleavagePreservation]):
 * `canonicalPrefixForTreeUri` must still return null for non-externalstorage
 * authorities after the two-predicate cleavage — body unchanged; SAF-leg
 * admission moved to SafAdmissionPolicy but MS-leg prefix logic is unchanged.
 */
class CanonicalLocationSynthesizerTest {

    private val EXT = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY

    @Test
    fun primaryRoot_mapsTo_emulatedZero() {
        assertEquals(
            "/storage/emulated/0",
            CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(EXT, "primary:"),
        )
    }

    @Test
    fun primarySubPath_mapsUnderEmulatedZero() {
        assertEquals(
            "/storage/emulated/0/Music",
            CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(EXT, "primary:Music"),
        )
    }

    @Test
    fun primaryNestedSubPath_collapsesSlashes() {
        assertEquals(
            "/storage/emulated/0/Music/Sub",
            CanonicalLocationSynthesizer
                .canonicalPrefixForTreeUri(EXT, "primary:Music//Sub/"),
        )
    }

    @Test
    fun nonPrimaryVolume_mapsUnderSlashStorage() {
        assertEquals(
            "/storage/1234-5678/Music",
            CanonicalLocationSynthesizer
                .canonicalPrefixForTreeUri(EXT, "1234-5678:Music"),
        )
    }

    @Test
    fun nonExternalstorageAuthority_returnsNull() {
        assertNull(
            CanonicalLocationSynthesizer
                .canonicalPrefixForTreeUri("com.thirdparty.documents", "primary:Music"),
        )
        assertNull(
            CanonicalLocationSynthesizer
                .canonicalPrefixForTreeUri("com.google.android.apps.docs.storage", "abc:Music"),
        )
    }

    @Test
    fun blankInputs_returnNull() {
        assertNull(CanonicalLocationSynthesizer.canonicalPrefixForTreeUri("", "primary:"))
        assertNull(CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(EXT, ""))
        assertNull(CanonicalLocationSynthesizer.canonicalPrefixForTreeUri("   ", "primary:"))
        assertNull(CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(EXT, "   "))
    }

    @Test
    fun fromSaf_stillReturnsSamePathForExternalstorage() {
        // Regression guard: extracting the helper did not change fromSaf's
        // externalstorage-path output.
        assertEquals(
            "/storage/emulated/0/Music",
            CanonicalLocationSynthesizer.fromSaf(EXT, "primary:Music"),
        )
    }

    @Test
    fun fromSaf_opaqueAuthority_returnsSafSentinel_notNull() {
        // The helper is null-for-opaque; fromSaf must still emit the saf:
        // sentinel for opaque authorities so per-document MS-side identity
        // never collides with SAF-side identity.
        assertEquals(
            "saf:com.thirdparty.documents:abc",
            CanonicalLocationSynthesizer.fromSaf("com.thirdparty.documents", "abc"),
        )
    }

    // =========================================================================
    // Rite of the Ephemeral Census — Gate 1: two-predicate cleavage preservation
    //
    // TA1 (what tested): Calls canonicalPrefixForTreeUri with vendor-USB
    //   authority shapes (Samsung MyFiles, Sony Files) and a cloud-provider
    //   authority (Google Drive) that are admitted by SafAdmissionPolicy but
    //   are NOT externalstorage-authority. Asserts null is returned for all.
    //
    // TA2 (user-observable): Vendor-USB grants admitted by SafAdmissionPolicy
    //   contribute zero MS-leg scope prefix — no filesystem-shaped scope leak
    //   from vendor-authority docIds into the MS predicate. Cloud-provider rows
    //   are denied at admission; even if they somehow passed, they would still
    //   produce no MS-leg prefix.
    //
    // TA3 (semantics): Preserves gate invariant I-G1-2 of the Rite of the
    //   Ephemeral Census: canonicalPrefixForTreeUri body is byte-identical to
    //   pre-rite; vendor authorities still return null for MS-leg prefix.
    // =========================================================================

    @Test
    fun vendorUsbAuthority_returnsNull_cleavagePreservation() {
        // Samsung MyFiles USB DocumentsProvider — admitted by SafAdmissionPolicy
        // but must still produce null MS-leg prefix. Cleavage guard.
        assertNull(
            CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(
                "com.sec.android.app.myfiles.FileProvider",
                "1234-5678:Music",
            ),
        )
        // Sony Files vendor authority shape.
        assertNull(
            CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(
                "com.sonymobile.files.provider",
                "storage:5678-1234:Albums",
            ),
        )
    }

    @Test
    fun cloudProviderAuthority_returnsNull_cleavagePreservation() {
        // Google Drive — denied by SafAdmissionPolicy; must also produce null
        // MS-leg prefix (belt-and-suspenders; the denial guard is upstream).
        assertNull(
            CanonicalLocationSynthesizer.canonicalPrefixForTreeUri(
                "com.google.android.apps.docs.storage",
                "abc:Music",
            ),
        )
    }
}
