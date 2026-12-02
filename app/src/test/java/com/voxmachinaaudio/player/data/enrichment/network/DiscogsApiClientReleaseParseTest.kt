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

package com.voxmachinaaudio.player.data.enrichment.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [DiscogsApiClient.parseReleasedDate] — Rite of the Full Concordance, Gate 3
 * (`memory/proposed/campaign_rite_of_the_full_concordance.md` §6 G3, §3/§10
 * "`released` is NOT reliably clean ISO"). Live-verified Discogs behavior:
 * `"00"` placeholders for an unknown month/day, and bare year / year-month
 * partials — this parser MUST never fabricate a calendar day.
 */
class DiscogsApiClientReleaseParseTest {

    private val client = DiscogsApiClient(consumerKey = "key", consumerSecret = "secret")

    @Test
    fun `a full YYYY-MM-DD date is accepted verbatim`() {
        assertEquals("1987-07-15", client.parseReleasedDate("1987-07-15"))
    }

    @Test
    fun `a day-00 placeholder is rejected, never fabricated`() {
        assertNull(client.parseReleasedDate("1987-07-00"))
    }

    @Test
    fun `a month-00 placeholder is rejected`() {
        assertNull(client.parseReleasedDate("1987-00-15"))
    }

    @Test
    fun `a bare year is rejected -- not a full date`() {
        assertNull(client.parseReleasedDate("1987"))
    }

    @Test
    fun `a year-month with no day at all is rejected -- not a full date`() {
        assertNull(client.parseReleasedDate("1987-07"))
    }

    @Test
    fun `blank or empty input is rejected`() {
        assertNull(client.parseReleasedDate(""))
        assertNull(client.parseReleasedDate("   "))
    }

    @Test
    fun `an out-of-range month or day is rejected`() {
        assertNull(client.parseReleasedDate("1987-13-01"))
        assertNull(client.parseReleasedDate("1987-01-32"))
    }

    @Test
    fun `leading and trailing whitespace is trimmed before validation`() {
        assertEquals("1987-07-15", client.parseReleasedDate("  1987-07-15  "))
    }

    @Test
    fun `garbage input never crashes, just returns null`() {
        assertNull(client.parseReleasedDate("not-a-date"))
        assertNull(client.parseReleasedDate("1987/07/15"))
    }

    // P2 remediation (Rite of the Full Concordance, Gate 3 review) — the
    // regex-only 1..31 day range let calendrically-impossible dates through
    // uniformly. RELEASED_DATE_FORMATTER's ResolverStyle.STRICT resolve now
    // rejects them.

    @Test
    fun `a calendrically-impossible February 30 is rejected`() {
        assertNull(client.parseReleasedDate("1987-02-30"))
    }

    @Test
    fun `a calendrically-impossible April 31 is rejected`() {
        assertNull(client.parseReleasedDate("1987-04-31"))
    }

    @Test
    fun `February 28 in a non-leap year is accepted`() {
        assertEquals("1987-02-28", client.parseReleasedDate("1987-02-28"))
    }

    @Test
    fun `February 29 in a leap year is accepted`() {
        assertEquals("2024-02-29", client.parseReleasedDate("2024-02-29"))
    }

    @Test
    fun `February 29 in a non-leap year is rejected`() {
        assertNull(client.parseReleasedDate("2023-02-29"))
    }
}
