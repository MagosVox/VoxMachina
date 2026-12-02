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

package com.voxmachinaaudio.player.data.enrichment

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.voxmachinaaudio.player.VoxLog

/**
 * The "Offline — waiting for a connection" status's ONLY live data source.
 *
 * No other mechanism in this codebase reads network reachability: no
 * `ConnectivityManager`/`NetworkCapabilities`/`isOnline`/`UnknownHostException`-style
 * offline classification exists under `data/enrichment`. The "Offline" state
 * cannot be honestly derived from EITHER
 * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor] (which
 * has no network-reachability concept — its halts are device-posture only:
 * thermal/battery/assay) OR the existing fetch-pass failure classification
 * (touching [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]/
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchPass]
 * to add one is not permitted). A minimal, poll-only, read-only
 * [ConnectivityManager] check is therefore the ONLY lawful way to fill this
 * state without violating either boundary — mirrors
 * [com.voxmachinaaudio.player.data.loudness.scan.AndroidScanGovernorInputs]'s
 * own "poll fallback (OEM-variance hedge)" idiom exactly: no listener
 * registration, no callback, a plain synchronous system-service query
 * performed once per poll tick by the caller.
 *
 * **Not a correctness-critical signal.** A `false` reading only ever
 * *adds* the Offline label ahead of Throttled/Identifying in
 * [EnrichmentProgressStatus]'s own derivation order — it never gates any
 * enrichment WORK (observability-only).
 *
 * **This check keys on `NET_CAPABILITY_INTERNET` — a network's declared
 * capability — not `NET_CAPABILITY_VALIDATED`, which Android sets only
 * after its own live validation probe succeeds.** That is a deliberate,
 * fail-open choice (against the derivation-order precedence below), and it
 * carries one known, accepted blind spot: a captive portal or a DNS-dead
 * upstream can leave a network still declaring `INTERNET` while genuinely
 * unreachable. This is not an "OEM quirk" — it is the structurally expected
 * consequence of keying on the declared capability rather than the validated
 * one. In that case this witness reports online, and the resulting stall
 * surfaces honestly through the pipeline's OWN mechanism instead — real
 * request timeouts feeding the AIMD backpressure, which the derivation order
 * already prefers over Offline as "Throttled — pacing requests." Switching to
 * `VALIDATED` would trade this narrow under-detection for the opposite and
 * worse failure: a false-positive Offline label masking a genuine
 * in-flight Throttled countdown behind a claim of no connectivity at all.
 * This check can therefore only ever UNDER-detect offline (fail open),
 * never fabricate a false Offline — the same fidelity-truth posture as the
 * fail-open default below.
 */
public object EnrichmentConnectivityWitness {

    /**
     * `true` iff the device currently reports an active network with the
     * `INTERNET` capability. Conservatively defaults to `true` (network
     * PRESUMED available) on any lookup failure — missing system service,
     * a `SecurityException` on an unusual OEM, or any other `Exception`
     * thrown out of the `ConnectivityManager` call on OEM-variant
     * implementations (e.g. `IllegalStateException` under restricted/VPN/
     * work-profile states) — this witness's sole purpose is to ADD the
     * Offline label when genuinely absent; a fail-open default never
     * fabricates a false Offline claim, only a possible missed one
     * (fidelity-truth: never overstate a NEGATIVE — "the pipeline stalled
     * because you're offline" — on uncertain grounds). The catch is
     * deliberately broad ([Exception], not just [SecurityException]):
     * this call sits inside a caller's `while (true)` poll loop, and an
     * uncaught throw here would permanently kill that loop's progress
     * indicator for the rest of the process.
     */
    public fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        return try {
            val network = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            VoxLog.e("EnrichmentConnectivityWitness", "Connectivity read failed, degrading to true (fail-open — never fabricates a false Offline): ${e.message}", e)
            true
        }
    }
}
