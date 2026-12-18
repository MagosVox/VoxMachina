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

package com.voxmachinaaudio.player.network.library

import android.util.Log
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession
import com.voxmachinaaudio.player.network.trust.TlsRefusalClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What [ViewCheckRunner.readOrProbe] concluded about one capability of the server; [P] is the probe's own answer. */
internal sealed interface Verdict<out P> {
    /** The server has the capability. */
    data object Capable : Verdict<Nothing>

    /** The server does not have it. */
    data object NotCapable : Verdict<Nothing>

    /** The check could not conclude; nothing is recorded. [probe] is the check's answer. */
    class Undecided<P>(val probe: P) : Verdict<P>

    /** The check got no answer (no dossier, or a plain transport or server fault); nothing is recorded. */
    data object Unanswered : Verdict<Nothing>
}

/**
 * One view whose offer waits on a capability row: [view] turns [ViewOffer.Live] at [liveRootId]
 * when the row [endpointClass] says capable, and is greyed with [notCapableReason] when it
 * says not, or with [undecidedReason] when [probe] could not conclude; a `null` [undecidedReason]
 * leaves the view live then. [probe] returns capable, not capable, or `null` (undecided); [C] is the
 * credential it is given.
 */
internal class ViewCheck<C>(
    val view: LibraryViewMode,
    val endpointClass: String,
    val liveRootId: String,
    val notCapableReason: GreyedReason,
    val undecidedReason: GreyedReason?,
    val probe: suspend (C) -> Boolean?,
) {
    val lock = Any()
    var job: Job? = null

    /** The offer this check's view shows once its row says [capable] or not. */
    fun offerFor(capable: Boolean): ViewOffer =
        if (capable) ViewOffer.Live(liveRootId) else ViewOffer.Greyed(notCapableReason)
}

/** Whether [e] (or a cause) is a pin mismatch or a certificate or TLS refusal. */
internal fun isTrustFault(e: Throwable): Boolean =
    TlsRefusalClassifier.pinMismatch(e) != null ||
        generateSequence(e) { it.cause }.take(TRUST_CAUSE_DEPTH).any {
            it is java.security.cert.CertificateException || it is javax.net.ssl.SSLException
        }

private const val TRUST_CAUSE_DEPTH: Int = 12

/**
 * The read-or-probe of a server's capability rows and the view offers settled from them, shared by the
 * lanes that probe a view before offering it. A lane gives its own [lane] and [serverId] (the dossier row
 * key), the [probeScope] the checks run in (on [Dispatchers.IO], so none runs on the caller's thread or
 * outlives a browse collector), the [offers] flow it publishes, and how its own faults read:
 * [isAuthFault] says a credential rejection (not a fault of the check, so it propagates to the caller),
 * and [onFailure] runs a failure that propagated out of a view check through the lane's own
 * failure mapping, for its triggers. [C] is the lane's credential. Without a [dossierDao] no check can run
 * or be recorded.
 */
internal class ViewCheckRunner<C>(
    private val serverId: String,
    private val lane: ServerLane,
    private val dossierDao: ServerEndpointDossierDao?,
    private val probeScope: CoroutineScope,
    private val browseSession: NetworkBrowseSession?,
    private val offers: MutableStateFlow<Map<LibraryViewMode, ViewOffer>>,
    private val tag: String,
    private val isAuthFault: (Exception) -> Boolean,
    private val onFailure: suspend (Exception, C) -> Unit,
) {

    /**
     * The one read-or-probe of a capability row: the stored verdict of the dossier row
     * [endpointClass] or, when the row is absent, the verdict of one [probe] run, recorded as
     * `true` or `false` when [capableOf] decides it. An undecided probe (`null`) records nothing,
     * so the next visit asks again. Only a plain transport or server fault (or a missing dossier)
     * is [Verdict.Unanswered]. A credential rejection ([isAuthFault]) and a trust fault
     * (a pin mismatch, or a certificate or TLS refusal) are not faults of the check and
     * propagate to the caller, which routes them through its own failure mapping, as for
     * every other browse call.
     */
    suspend fun <P> readOrProbe(
        endpointClass: String,
        probe: suspend () -> P,
        capableOf: (P) -> Boolean?,
    ): Verdict<P> {
        val dao = dossierDao ?: return Verdict.Unanswered
        return try {
            dao.byKey(serverId, endpointClass)?.rangeSupported?.let {
                return if (it) Verdict.Capable else Verdict.NotCapable
            }
            val answer = withTransferWork { probe() }
            val capable = capableOf(answer) ?: return Verdict.Undecided(answer)
            dao.recordWitness(
                serverId = serverId,
                lane = lane,
                endpointClass = endpointClass,
                serverVersionOrBuild = null,
                rangeSupported = capable,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = System.currentTimeMillis(),
            )
            if (capable) Verdict.Capable else Verdict.NotCapable
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isAuthFault(e) || isTrustFault(e)) throw e
            Log.w(tag, "check fault for server=$serverId endpoint=$endpointClass, verdict left absent", e)
            Verdict.Unanswered
        }
    }

    private suspend fun <T> withTransferWork(block: suspend () -> T): T =
        browseSession?.withTransferWork(block) ?: block()

    /** Publishes [offer] as [view]'s offer. */
    fun setOffer(view: LibraryViewMode, offer: ViewOffer) {
        offers.update { it + (view to offer) }
    }

    /**
     * Lets each recorded row decide its view's offer, in [probeScope]; an absent row leaves the offer as it
     * is, for a visit's check to settle. Does nothing without a dossier.
     */
    fun applyRecordedVerdicts(checks: List<ViewCheck<C>>) {
        val dao = dossierDao ?: return
        probeScope.launch(Dispatchers.IO) {
            checks.forEach { check ->
                try {
                    dao.byKey(serverId, check.endpointClass)?.rangeSupported?.let { capable ->
                        setOffer(check.view, check.offerFor(capable))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(tag, "row read fault for server=$serverId endpoint=${check.endpointClass}, offer left checking", e)
                }
            }
        }
    }

    /**
     * Settles [check]'s view offer from its row in [probeScope], off the caller's thread, one
     * check of the view at a time. A recorded row decides the offer at once; with the row absent
     * the offer shows [ViewOffer.Checking] while the probe runs and then turns [ViewOffer.Live] or
     * [ViewOffer.Greyed]. An undecided or unanswered check records nothing; an undecided one greys
     * the view with its undecided reason (or leaves it live, where that is null) and an unanswered
     * one with [GreyedReason.UNANSWERED], unless it was already live, which it stays; the next root
     * opening asks again. A credential rejection or a trust fault goes through [onFailure] for its
     * triggers, as in any browse; it restores a live or greyed offer, and on a first check (still
     * checking) greys the view [GreyedReason.UNANSWERED]; the root collection of the same visit shows
     * the failure. Never started without a dossier: the offer then stays as the lane first set it.
     */
    fun launchViewCheck(check: ViewCheck<C>, credential: C) {
        if (dossierDao == null) return
        synchronized(check.lock) {
            if (check.job?.isActive == true) return
            check.job = probeScope.launch(Dispatchers.IO) { settleOffer(check, credential) }
        }
    }

    private suspend fun settleOffer(check: ViewCheck<C>, credential: C) {
        val before = offers.value[check.view] ?: ViewOffer.Checking
        val verdict = try {
            readOrProbe(
                endpointClass = check.endpointClass,
                probe = {
                    // A view already live stays live while it is asked again.
                    if (before !is ViewOffer.Live) setOffer(check.view, ViewOffer.Checking)
                    check.probe(credential)
                },
                capableOf = { it },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A credential rejection or trust fault: its triggers fire. A live or greyed offer is
            // as it was; a first check (still checking) is greyed unanswered, never left checking.
            onFailure(e, credential)
            setOffer(check.view, if (before is ViewOffer.Checking) ViewOffer.Greyed(GreyedReason.UNANSWERED) else before)
            return
        }
        // Once live in this instance, an undecided or unanswered check leaves it live; only a
        // recorded not-capable verdict greys it.
        val wasLive = before is ViewOffer.Live
        setOffer(
            check.view,
            when (verdict) {
                Verdict.Capable -> check.offerFor(true)
                Verdict.NotCapable -> check.offerFor(false)
                // Nothing is recorded for either; the next root opening asks again.
                is Verdict.Undecided ->
                    if (wasLive) before else check.undecidedReason?.let { ViewOffer.Greyed(it) } ?: ViewOffer.Live(check.liveRootId)
                Verdict.Unanswered -> if (wasLive) before else ViewOffer.Greyed(GreyedReason.UNANSWERED)
            },
        )
    }
}
