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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SafAdmissionPolicy].
 *
 * TA1 (what tested): Calls [SafAdmissionPolicy.isAdmissibleAuthority] and
 * [SafAdmissionPolicy.rejectionReason] with the six seed denylist authorities,
 * four known-good authority shapes (externalstorage primary, SD-card UUID,
 * AOSP-USB UUID, synthetic Samsung MyFiles vendor, synthetic Sony Files
 * vendor), blank/whitespace inputs, and verifies [SafAdmissionPolicy.CLOUD_DENYLIST]
 * entry count.
 *
 * TA2 (user-observable): SAF grants for cloud providers (Drive, Dropbox,
 * OneDrive, Box, MEGA) and MTP are silently excluded from the SAF walker and
 * observer registration. Grants for USB drives routed through vendor
 * DocumentsProviders (Samsung MyFiles, Sony Files, OEM USB providers) are
 * admitted and scanned — the UAPP-refugee multi-SSD cohort can have their
 * libraries indexed by Vox.
 *
 * TA3 (semantics): Preserves gate invariant I-G1-1 of the Rite of the Ephemeral
 * Census: [SafAdmissionPolicy.isAdmissibleAuthority] returns `false` iff
 * `authority.isBlank()` OR `authority in CLOUD_DENYLIST.keys`. No other
 * rejection logic exists at this predicate.
 *
 * Rite of the Ephemeral Census — Gate 1.
 */
class SafAdmissionPolicyTest {

    // =========================================================================
    // CLOUD_DENYLIST — each entry rejects with correct RejectReason
    // =========================================================================

    @Test
    fun `Google Drive authority is rejected as CLOUD_PROVIDER`() {
        val authority = "com.google.android.apps.docs.storage"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `Dropbox authority is rejected as CLOUD_PROVIDER`() {
        val authority = "com.dropbox.product.android.dbapp.document_provider.LocalStorage"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `OneDrive authority is rejected as CLOUD_PROVIDER`() {
        val authority = "com.microsoft.skydrive.content.StorageAccessProvider"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `Box authority is rejected as CLOUD_PROVIDER`() {
        val authority = "com.box.android.documentsprovider.BoxDocumentsProvider"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `MEGA authority is rejected as CLOUD_PROVIDER`() {
        val authority = "mega.privacy.android.app.providers.FileProvider"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `MTP authority is rejected as FD_PATH_UNRELIABLE`() {
        val authority = "com.android.mtp.documents"
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertEquals(
            SafAdmissionPolicy.RejectReason.FD_PATH_UNRELIABLE,
            SafAdmissionPolicy.rejectionReason(authority),
        )
    }

    @Test
    fun `CLOUD_DENYLIST contains exactly six seed entries`() {
        assertEquals(
            "CLOUD_DENYLIST must carry exactly the six seed authorities from the rite spec",
            6,
            SafAdmissionPolicy.CLOUD_DENYLIST.size,
        )
    }

    // =========================================================================
    // Known-good authorities — all admitted, rejectionReason returns null
    // =========================================================================

    @Test
    fun `externalstorage primary authority is admitted`() {
        val authority = "com.android.externalstorage.documents"
        assertTrue(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertNull(SafAdmissionPolicy.rejectionReason(authority))
    }

    @Test
    fun `externalstorage SD-card UUID-shaped authority is admitted`() {
        // AOSP externalstorage authority is the same regardless of volume UUID;
        // the UUID lives in the docId, not the authority string.
        val authority = "com.android.externalstorage.documents"
        assertTrue(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertNull(SafAdmissionPolicy.rejectionReason(authority))
    }

    @Test
    fun `externalstorage AOSP-USB-UUID authority is admitted`() {
        // USB drives routed through AOSP ExternalStorageProvider share the same
        // authority as SD cards — admission is unconditional for this authority.
        val authority = "com.android.externalstorage.documents"
        assertTrue(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertNull(SafAdmissionPolicy.rejectionReason(authority))
    }

    @Test
    fun `synthetic Samsung MyFiles vendor authority is admitted`() {
        // Samsung MyFiles USB DocumentsProvider authority shape observed in field.
        // Must admit so the UAPP-refugee multi-SSD cohort can scan USB drives.
        val authority = "com.sec.android.app.myfiles.FileProvider"
        assertTrue(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertNull(SafAdmissionPolicy.rejectionReason(authority))
    }

    @Test
    fun `synthetic Sony Files vendor authority is admitted`() {
        // Sony Files USB DocumentsProvider authority shape (synthetic — unverified
        // exact string but representative vendor shape). Must admit per rite scope.
        val authority = "com.sonymobile.files.provider"
        assertTrue(SafAdmissionPolicy.isAdmissibleAuthority(authority))
        assertNull(SafAdmissionPolicy.rejectionReason(authority))
    }

    // =========================================================================
    // Blank / whitespace authority — rejected as BLANK_AUTHORITY
    // =========================================================================

    @Test
    fun `empty authority is rejected as BLANK_AUTHORITY`() {
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(""))
        assertEquals(
            SafAdmissionPolicy.RejectReason.BLANK_AUTHORITY,
            SafAdmissionPolicy.rejectionReason(""),
        )
    }

    @Test
    fun `whitespace-only authority is rejected as BLANK_AUTHORITY`() {
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority("   "))
        assertEquals(
            SafAdmissionPolicy.RejectReason.BLANK_AUTHORITY,
            SafAdmissionPolicy.rejectionReason("   "),
        )
    }

    @Test
    fun `tab whitespace authority is rejected as BLANK_AUTHORITY`() {
        assertFalse(SafAdmissionPolicy.isAdmissibleAuthority("\t"))
        assertEquals(
            SafAdmissionPolicy.RejectReason.BLANK_AUTHORITY,
            SafAdmissionPolicy.rejectionReason("\t"),
        )
    }

    // =========================================================================
    // BLANK_AUTHORITY categorical distinction — not CLOUD_PROVIDER
    // =========================================================================

    @Test
    fun `blank authority reason is BLANK_AUTHORITY not CLOUD_PROVIDER`() {
        // Regression guard: downstream toast mappers must not accidentally map
        // BLANK_AUTHORITY to a "cloud provider not supported" message.
        val reason = SafAdmissionPolicy.rejectionReason("")
        assertNotNull(reason)
        assertEquals(SafAdmissionPolicy.RejectReason.BLANK_AUTHORITY, reason)
        assertFalse(
            "BLANK_AUTHORITY must not equal CLOUD_PROVIDER — categorical mixing guard",
            reason == SafAdmissionPolicy.RejectReason.CLOUD_PROVIDER,
        )
    }

    // =========================================================================
    // isAdmissibleAuthority / rejectionReason symmetry
    // =========================================================================

    @Test
    fun `rejectionReason returns null for any admitted authority`() {
        val admittedAuthorities = listOf(
            "com.android.externalstorage.documents",
            "com.sec.android.app.myfiles.FileProvider",
            "com.sonymobile.files.provider",
            "com.oem.custom.usb.documents",
        )
        for (authority in admittedAuthorities) {
            assertTrue(
                "isAdmissibleAuthority must be true for $authority",
                SafAdmissionPolicy.isAdmissibleAuthority(authority),
            )
            assertNull(
                "rejectionReason must be null for admitted authority $authority",
                SafAdmissionPolicy.rejectionReason(authority),
            )
        }
    }

    @Test
    fun `rejectionReason is non-null for all denylist entries`() {
        for ((authority, _) in SafAdmissionPolicy.CLOUD_DENYLIST) {
            assertFalse(SafAdmissionPolicy.isAdmissibleAuthority(authority))
            assertNotNull(SafAdmissionPolicy.rejectionReason(authority))
        }
    }
}
