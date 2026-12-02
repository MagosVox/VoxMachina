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

import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure [serverRowStatusOf] mapping coverage — Native Tongues G1 Gate C
 * ("The Opened Door"), R-G1-10/R-NT-3 re-prompt surfacing.
 */
class ServerRowStatusTest {

    private fun rowOf(needsCredentials: Boolean, credentialRejected: Boolean) = ServerEnrollmentEntity(
        serverId = "s1",
        lane = ServerLane.SUBSONIC,
        hostAuthority = "https://music.example.com",
        friendlyName = "Home Server",
        createdAt = 0L,
        needsCredentials = needsCredentials,
        credentialRejected = credentialRejected,
    )

    @Test
    fun `neither flag set is OK`() {
        assertEquals(ServerRowStatus.OK, serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = false)))
    }

    @Test
    fun `needsCredentials alone maps to NEEDS_CREDENTIALS`() {
        assertEquals(
            ServerRowStatus.NEEDS_CREDENTIALS,
            serverRowStatusOf(rowOf(needsCredentials = true, credentialRejected = false)),
        )
    }

    @Test
    fun `credentialRejected alone maps to CREDENTIAL_REJECTED`() {
        assertEquals(
            ServerRowStatus.CREDENTIAL_REJECTED,
            serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = true)),
        )
    }

    @Test
    fun `both flags set prefers CREDENTIAL_REJECTED`() {
        // Defensive case — the facade's own state machine never sets both
        // simultaneously in practice, but the mapping must still resolve
        // deterministically rather than leaving the row status ambiguous.
        assertEquals(
            ServerRowStatus.CREDENTIAL_REJECTED,
            serverRowStatusOf(rowOf(needsCredentials = true, credentialRejected = true)),
        )
    }

    // ---- serverRowStatusOf(row, trustChanged) — G2 Gate C wave 2c, deliverable 3 ----

    @Test
    fun `trustChanged true takes priority over OK`() {
        assertEquals(
            ServerRowStatus.TRUST_CHANGED,
            serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = false), trustChanged = true),
        )
    }

    @Test
    fun `trustChanged true takes priority over NEEDS_CREDENTIALS`() {
        assertEquals(
            ServerRowStatus.TRUST_CHANGED,
            serverRowStatusOf(rowOf(needsCredentials = true, credentialRejected = false), trustChanged = true),
        )
    }

    @Test
    fun `trustChanged true takes priority over CREDENTIAL_REJECTED`() {
        assertEquals(
            ServerRowStatus.TRUST_CHANGED,
            serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = true), trustChanged = true),
        )
    }

    @Test
    fun `trustChanged false falls through to the DAO-backed mapping unchanged`() {
        assertEquals(
            ServerRowStatus.CREDENTIAL_REJECTED,
            serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = true), trustChanged = false),
        )
        assertEquals(
            ServerRowStatus.OK,
            serverRowStatusOf(rowOf(needsCredentials = false, credentialRejected = false), trustChanged = false),
        )
    }

    // ---- isPlainHttpAuthority — G2 Gate C deliverable 5 -----------------

    @Test
    fun `https authority is not plain HTTP`() {
        assertEquals(false, isPlainHttpAuthority("https://music.example.com:4040"))
    }

    @Test
    fun `http authority is plain HTTP`() {
        assertEquals(true, isPlainHttpAuthority("http://192.168.1.5:8096"))
    }

    @Test
    fun `http scheme match is case-insensitive`() {
        assertEquals(true, isPlainHttpAuthority("HTTP://192.168.1.5:8096"))
    }

    @Test
    fun `leading whitespace is tolerated`() {
        assertEquals(true, isPlainHttpAuthority("  http://192.168.1.5:8096"))
    }

    @Test
    fun `blank address is not plain HTTP`() {
        assertEquals(false, isPlainHttpAuthority(""))
    }

    @Test
    fun `host merely containing http is not a false positive`() {
        // e.g. a (contrived) hostname like https://httpbin.example.com must
        // never trip on a naive substring search — only a literal scheme
        // prefix counts.
        assertEquals(false, isPlainHttpAuthority("https://httpbin.example.com"))
    }
}
