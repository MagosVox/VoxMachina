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

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.enrollment.userVisibleCopy
import com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryProbe
import com.voxmachinaaudio.player.network.jellyfin.JellyfinQuickConnectInitiation
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Authored user-visible copy owned by this settings section. Centralized per the
 * house idiom set by
 * [com.voxmachinaaudio.player.network.trust.TlsTrustCopy]: named
 * constants, teaching register, pinned VERBATIM by `ServersSectionCopyTest`
 * so an editorial pass cannot drift silently.
 */
internal object ServersSectionCopy {

    /** Plain-HTTP indicator, dialog-side note: truthful, never alarmist.
     *  LAN-only plain HTTP is a legitimate,
     *  doctrine-declared posture. */
    const val PLAIN_HTTP_NOTE: String =
        "This address uses plain HTTP, so the connection is not encrypted. That is " +
            "a sound arrangement on a home network you trust; avoid it across the " +
            "open internet."

    /** Advisory degrade — shown in the Password fields after ANY
     *  Quick Connect failure (initiate failure or poll give-up); the same
     *  line at both sites by design, never an error modal. */
    const val QUICK_CONNECT_UNAVAILABLE: String =
        "Quick Connect isn't available on this server right now. " +
            "Sign in with a username and password instead."

    /** Edit-dialog teaching note for a Quick-Connect-originated row. */
    const val QUICK_CONNECT_ORIGINATED_NOTE: String =
        "This server was set up with Quick Connect."

    /**
     * The Plex lane's account-dependency teaching paragraph, rendered by
     * [PlexCredentialFields] above BOTH credential vessels. Combines three
     * facts into ONE cohesive teaching
     * paragraph rather than three fragmented strings (these always render
     * together, in this order, at exactly one call
     * site): the account dependency itself, the honest availability caveat
     * (Plex Media Server reachability rides Plex Inc.'s own service, never
     * phrased as affiliation/endorsement), and the renewal
     * disclosure (plex.tv sign-in renews periodically, so this lane can
     * need occasional internet reachability even for LAN streaming).
     */
    /**
     * Shared between
     * [JellyfinDiscoveryArea] and [PlexDiscoveryArea]'s own
     * [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.CouldNotSearch]
     * branch: the search itself never reached the network from this device
     * (a local fault — no WiFi, permission denial), distinct from
     * [com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome.NoneAnswered]'s
     * "left the device, nothing replied" — manual entry remains the
     * answer in either case, stated plainly, fact-first. Both lanes also
     * co-render a "Search again" button beneath this text:
     * unconditionally on the Jellyfin lane
     * (this text carries no `pinState`), CONDITIONALLY on the Plex lane
     * (suppressed while [PlexCredentialFields]
     * already renders its own fault-scoped retry).
     */
    const val DISCOVERY_COULD_NOT_SEARCH: String =
        "The search could not reach your network from this device. Enter the " +
            "server's address directly."

    /**
     * The Subsonic lane renders no discovery area (unlike Jellyfin's LAN
     * broadcast and Plex's GDM, the Subsonic protocol has no announcement
     * counterpart); this static line occupies the same vertical slot the
     * sibling lanes give their discovery areas so the lane's silence reads
     * as a stated fact, not an absence.
     */
    const val SUBSONIC_NO_DISCOVERY: String =
        "Subsonic servers do not announce themselves on the network. Enter " +
            "the server's address directly."

    const val PLEX_ACCOUNT_TEACHING_NOTE: String =
        "Plex requires a plex.tv account. This device links to it directly, or " +
            "with a token if you already have one — Plex Media Server availability " +
            "here is subject to Plex Inc.'s own service. Signing in through plex.tv " +
            "renews periodically, so continued use of Plex can require occasional " +
            "internet reachability even for LAN streaming."

    /**
     * The Plex lane's own
     * [ServerRowStatus.CREDENTIAL_REJECTED] line (re-prompt surfacing
     * site, [ServerRow]). No detection machinery distinguishes "credentials
     * are genuinely wrong" from "this PMS declined the sign-in method
     * itself" (no persisted reason column exists, and in-memory state would
     * lie after a process restart), so the line hedges
     * truthfully, covering BOTH causes without singling
     * out the listener's credentials as the sole explanation.
     */
    const val PLEX_CREDENTIAL_REJECTED_LINE: String =
        "The server declined this sign-in. It may not accept this sign-in method — " +
            "sign in again, or paste a fresh token if you signed in with one."
}

/**
 * Native-tongue server enrollment settings section.
 *
 * Functional floor only: enrolled servers render as a flat list with a minimal lane tag.
 *
 * Structural template reuse: mirrors [ScrobblingSectionSettings]'s
 * `CollapsibleSection`-per-affordance shape, `FilterChip` action idiom, and
 * `AlertDialog` + [auramiteBorder] + [VoxDialogTitle] destructive-confirm
 * pattern — Subsonic enrollment is the user+password flavor of the SAME
 * archetype Last.fm/ListenBrainz already ship, and Jellyfin's password
 * archetype is the identical flavor a second time.
 *
 * **TOFU surfaces:**
 * [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector]
 * (glass-to-pin, `network/trust/`) + [ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact]
 * (the facade translation) supply the first-contact explicit-fingerprint-
 * accept prompt; [ServerEnrollmentFacade.reConfirmPin]/[ServerEnrollmentFacade.confirmReConfirmedPin] +
 * [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry] supply
 * the pin-change re-confirm affordance on the server card. See
 * [TlsFirstContactDialog]/[ServerRow]'s own KDoc for the render side.
 */
@Composable
internal fun ServersSectionSettings(
    servers: List<ServerEnrollmentEntity>,
    onAddServer: suspend (
        baseUrl: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        friendlyName: String,
        /** The operator's explicit
         *  first-contact accept, re-invoking with the SAME form contents
         *  after [ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact].
         *  `null` on every ordinary submit. */
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onEditCredentials: suspend (
        serverId: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** Jellyfin lane twin of [onAddServer]. Both
     *  Jellyfin credential shapes go through the SAME entry point;
     *  the dialog itself decides which [ServerEnrollmentFacade.JellyfinEnrollCredentials]
     *  subtype to hand in. */
    onAddServerJellyfin: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.JellyfinEnrollCredentials,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** Jellyfin lane twin of [onEditCredentials]. */
    onEditCredentialsJellyfin: suspend (
        serverId: String,
        credentials: ServerEnrollmentFacade.JellyfinEnrollCredentials,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** `/QuickConnect/Initiate`. Returns `null` on ANY failure (the
     *  dialog degrades to password entry silently, with an advisory-only
     *  posture — never surfaced as an error). */
    onQuickConnectInitiate: suspend (baseUrl: String) -> JellyfinQuickConnectInitiation?,
    /** ONE `/QuickConnect/Connect?secret=` poll — the dialog owns the bounded
     *  poll loop (the UI layer owns the poll loop). */
    onQuickConnectPoll: suspend (
        baseUrl: String,
        secret: String,
    ) -> JellyfinAuthNegotiator.QuickConnectPollOutcome,
    onUnenroll: (serverId: String) -> Unit,
    /**
     * Edit-dialog defaults loader.
     * Called once per Edit tap, BEFORE the dialog opens, so
     * the Advanced auth-scheme picker and username field never render a
     * misleading "Auto"/blank starting state for a row whose dossier
     * already carries a negotiated scheme/credential username. Mirrors
     * [ServerEnrollmentFacade.editDefaultsFor]'s own KDoc for the
     * `(username, initialAuthScheme)` contract. Subsonic rows only — see
     * [onLoadEditDefaultsJellyfin] for the Jellyfin twin.
     */
    onLoadEditDefaults: suspend (serverId: String) -> Pair<String, SubsonicAuthScheme?>,
    /** Jellyfin lane twin of [onLoadEditDefaults] — returns the stored
     *  credential's username half AND its shape ([JellyfinEditDefaults]):
     *  a Quick-Connect-originated row re-opens the
     *  Edit dialog in Quick Connect mode instead of a blank Password form.
     *  `JellyfinEditDefaults("", false)` for a missing/
     *  [ServerEnrollmentEntity.needsCredentials] row. */
    onLoadEditDefaultsJellyfin: suspend (serverId: String) -> JellyfinEditDefaults,
    // ---- Plex lane -------
    /** Plex lane twin of [onAddServer]/[onAddServerJellyfin], same idiom
     *  (compile-time overload resolution on [ServerEnrollmentFacade.PlexEnrollCredentials]'s
     *  own subtype), threaded through [ServerEnrollmentFacade.withPlexProvisionalAdmission]
     *  by the caller (mirrors [onAddServer]'s own facade-boundary shape — no
     *  `confirmedSpkiSha256`/TLS-first-contact leg on this lane: Plex-family
     *  hosts carry real publicly-CA-signed certificates, so the first-contact rung
     *  simply never applies here). */
    onAddServerPlex: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.PlexEnrollCredentials,
        friendlyName: String,
        // The discovery area's own tri-source
        // candidate list (raw addresses, unfiltered), the ladder's own raw-IP
        // rung fallback material. Filtered to lawful RAW_IP_LITERAL +
        // private-space shape at the facade, never trusted here.
        fallbackAddresses: List<String>,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** Plex lane twin of [onEditCredentials]/[onEditCredentialsJellyfin]. */
    onEditCredentialsPlex: suspend (
        serverId: String,
        credentials: ServerEnrollmentFacade.PlexEnrollCredentials,
        fallbackAddresses: List<String>,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    /** `POST clients.plex.tv/api/v2/pins` — mints a fresh device keypair +
     *  PIN, returning the 4-char code to show the operator. `null` on ANY
     *  failure (mirrors [onQuickConnectInitiate]'s own advisory-degrade
     *  posture — the dialog's own [PlexPinUiState] renders the failure as
     *  [PlexPinUiState.InitiateFailed], never a crash or error modal). */
    onPlexPinInitiate: suspend () -> PlexPinInitiation?,
    /** The caller's OWN bounded poll loop ([PlexPinFlow.pollUntilApprovedOrTimeout])
     *  — ONE suspend call spanning the WHOLE
     *  wait for user approval (re-signing the device assertion mid-flight
     *  past its 4-minute margin, per that function's own KDoc). Returns the
     *  approved auth token, or `null` on timeout — an expected, non-error
     *  steady state (the listener simply never approved in time). */
    onPlexPinAwaitApproval: suspend (initiation: PlexPinInitiation) -> String?,
    /** GDM (LAN multicast) discovery — unauthenticated, available from
     *  the dialog's first frame with no account link required. Typed outcome distinguishes network
     *  silence ([DiscoveryPrefillOutcome.NoneAnswered] — GDM silence ≠
     *  absence) from a search that never reached the device
     *  ([DiscoveryPrefillOutcome.CouldNotSearch]); manual entry is always
     *  co-presented regardless of either. */
    onPlexDiscoverGdm: suspend () -> DiscoveryPrefillOutcome<PlexAddressCandidate>,
    /** Jellyfin lane twin of [onPlexDiscoverGdm] (an injection seam mirroring the Plex lane's own
     *  shape, so a UI-boundary proof can inject deterministic outcomes
     *  instead of [ServerEnrollDialog] calling [JellyfinDiscoveryProbe.probe]
     *  directly). Available from the dialog's first frame with no account
     *  link required, same co-presentation contract — this param only replaces WHERE the call is made, not
     *  when or how often. */
    onJellyfinDiscover: suspend () -> DiscoveryPrefillOutcome<JellyfinDiscoveryHint>,
    /** `GET /api/v2/resources` — queried once a PIN/token has
     *  actually authenticated (never gated on GDM's own silence). Empty list
     *  on failure or a genuine zero-server account. */
    onPlexResourcesLookup: suspend (token: String) -> List<PlexAddressCandidate>,
    /** The server card's re-confirm
     *  affordance, first half (captures a fresh fingerprint or clears the
     *  flag directly on [ServerEnrollmentFacade.ReConfirmOutcome.NowSystemTrusted]). */
    onReConfirmPin: suspend (serverId: String) -> ServerEnrollmentFacade.ReConfirmOutcome,
    /** [onReConfirmPin]'s completion half — the operator's explicit accept
     *  of the newly captured fingerprint. */
    onConfirmReConfirmedPin: suspend (serverId: String, spkiSha256: String) -> Unit,
    /** Live [ServerRowStatus.TRUST_CHANGED] membership — a caller-collected
     *  snapshot of [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry.flagged]
     *  (this Compose-free registry stays out of this file's own import
     *  surface, mirroring [ServerRowStatus]'s own Compose-free discipline). */
    trustChangedServerIds: Set<String>,
) {
    val voxDims = LocalVoxDimensions.current
    val coroutineScope = rememberCoroutineScope()
    // rememberSaveable: the Add dialog must survive
    // a configuration change for its own saveable state (notably the
    // in-flight Quick Connect code) to matter.
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingServer by remember { mutableStateOf<ServerEnrollmentEntity?>(null) }
    var editInitialUsername by remember { mutableStateOf("") }
    var editInitialAuthScheme by remember { mutableStateOf<SubsonicAuthScheme?>(null) }
    // Whether the row being edited stores a
    // Quick-Connect-originated credential (Jellyfin lane only).
    var editInitialJellyfinQuickConnect by remember { mutableStateOf(false) }
    var unenrollTarget by remember { mutableStateOf<ServerEnrollmentEntity?>(null) }
    // The row whose re-confirm affordance was
    // tapped; null means no re-confirm dialog is showing.
    var reConfirmTarget by remember { mutableStateOf<ServerEnrollmentEntity?>(null) }
    // The Edit chip re-entry guard: while
    // a given row's defaults are loading, its own chip disables (no
    // double-tap racing two loads into editingServer) without blocking the
    // other rows.
    var loadingEditServerId by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (servers.isEmpty()) {
            Text(
                "No server has been enrolled. Add one below to browse and play a Subsonic, Jellyfin or Plex library.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerSm))
        } else {
            servers.forEach { row ->
                ServerRow(
                    row = row,
                    trustChanged = row.serverId in trustChangedServerIds,
                    editLoading = loadingEditServerId == row.serverId,
                    onReConfirmClick = { reConfirmTarget = row },
                    onEditClick = {
                        if (loadingEditServerId == null) {
                            loadingEditServerId = row.serverId
                            coroutineScope.launch {
                                // Defensive catch: both defaults loaders
                                // ultimately read the credential store (a
                                // DB hiccup must degrade to Auto/blank
                                // defaults, never crash the dialog open).
                                //
                                // An exhaustive three-lane `when`; the Plex arm skips the load
                                // entirely (PlexCredentialFields consumes neither
                                // editInitialUsername nor AuthScheme, so a load would be wasted).
                                when (row.lane) {
                                    ServerLane.JELLYFIN -> {
                                        val defaults = runCatching {
                                            onLoadEditDefaultsJellyfin(row.serverId)
                                        }.getOrDefault(JellyfinEditDefaults("", quickConnectOriginated = false))
                                        editInitialUsername = defaults.username
                                        editInitialJellyfinQuickConnect = defaults.quickConnectOriginated
                                        editInitialAuthScheme = null
                                    }
                                    ServerLane.SUBSONIC -> {
                                        val (username, authScheme) = runCatching {
                                            onLoadEditDefaults(row.serverId)
                                        }.getOrDefault("" to null)
                                        editInitialUsername = username
                                        editInitialAuthScheme = authScheme
                                        editInitialJellyfinQuickConnect = false
                                    }
                                    ServerLane.PLEX -> {
                                        // PlexCredentialFields consumes none
                                        // of editInitialUsername/AuthScheme/
                                        // JellyfinQuickConnect; a fresh PIN link is
                                        // always the correct Edit default, so there are
                                        // no defaults to load.
                                        editInitialUsername = ""
                                        editInitialAuthScheme = null
                                        editInitialJellyfinQuickConnect = false
                                    }
                                }
                                editingServer = row
                                loadingEditServerId = null
                            }
                        }
                    },
                    onUnenrollClick = { unenrollTarget = row },
                )
                Spacer(Modifier.height(voxDims.spacerXs))
            }
            Spacer(Modifier.height(voxDims.spacerSm))
        }

        FilterChip(
            selected = false,
            onClick = { showAddDialog = true },
            enabled = true,
            colors = FilterChipDefaults.filterChipColors(),
            border = FilterChipDefaults.filterChipBorder(enabled = true, selected = false),
            label = {
                Text(
                    "Add Server",
                    style = MaterialTheme.typography.bodySmall,
                    color = WarmWhiteAccent,
                )
            },
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
    }

    if (showAddDialog) {
        ServerEnrollDialog(
            title = "Add Server",
            showFriendlyNameField = true,
            showBaseUrlField = true,
            laneSelectable = true,
            initialLane = ServerLane.SUBSONIC,
            onDismiss = { showAddDialog = false },
            onSubmitSubsonic = { baseUrl, username, password, scheme, friendlyName, confirmedSpkiSha256 ->
                onAddServer(baseUrl, username, password, scheme, friendlyName, confirmedSpkiSha256)
            },
            onSubmitJellyfin = { baseUrl, credentials, friendlyName, confirmedSpkiSha256 ->
                onAddServerJellyfin(baseUrl, credentials, friendlyName, confirmedSpkiSha256)
            },
            onQuickConnectInitiate = onQuickConnectInitiate,
            onQuickConnectPoll = onQuickConnectPoll,
            onSubmitPlex = { baseUrl, credentials, friendlyName, fallbackAddresses ->
                onAddServerPlex(baseUrl, credentials, friendlyName, fallbackAddresses)
            },
            onPlexPinInitiate = onPlexPinInitiate,
            onPlexPinAwaitApproval = onPlexPinAwaitApproval,
            onPlexDiscoverGdm = onPlexDiscoverGdm,
            onJellyfinDiscover = onJellyfinDiscover,
            onPlexResourcesLookup = onPlexResourcesLookup,
            onSuccess = { showAddDialog = false },
        )
    }

    editingServer?.let { row ->
        ServerEnrollDialog(
            title = "Edit Credentials — ${row.friendlyName.ifBlank { row.hostAuthority }}",
            showFriendlyNameField = false,
            showBaseUrlField = false,
            laneSelectable = false,
            initialLane = row.lane,
            // Quick Connect in Edit mode needs the
            // enrolled address even though the field is hidden (the initiate/
            // poll round trips take a base URL; hostAuthority is already
            // scheme://host[:port]-canonical, a valid base URL).
            initialBaseUrl = row.hostAuthority,
            initialUsername = editInitialUsername,
            initialAuthScheme = editInitialAuthScheme,
            initialJellyfinQuickConnectOriginated = editInitialJellyfinQuickConnect,
            onDismiss = { editingServer = null },
            onSubmitSubsonic = { _, username, password, scheme, _, confirmedSpkiSha256 ->
                onEditCredentials(row.serverId, username, password, scheme, confirmedSpkiSha256)
            },
            onSubmitJellyfin = { _, credentials, _, confirmedSpkiSha256 ->
                onEditCredentialsJellyfin(row.serverId, credentials, confirmedSpkiSha256)
            },
            onQuickConnectInitiate = onQuickConnectInitiate,
            onQuickConnectPoll = onQuickConnectPoll,
            onSubmitPlex = { _, credentials, _, fallbackAddresses ->
                onEditCredentialsPlex(row.serverId, credentials, fallbackAddresses)
            },
            onPlexPinInitiate = onPlexPinInitiate,
            onPlexPinAwaitApproval = onPlexPinAwaitApproval,
            onPlexDiscoverGdm = onPlexDiscoverGdm,
            onJellyfinDiscover = onJellyfinDiscover,
            onPlexResourcesLookup = onPlexResourcesLookup,
            onSuccess = { editingServer = null },
        )
    }

    reConfirmTarget?.let { row ->
        ReConfirmPinDialog(
            row = row,
            onDismiss = { reConfirmTarget = null },
            onReConfirmPin = onReConfirmPin,
            onConfirmReConfirmedPin = onConfirmReConfirmedPin,
        )
    }

    unenrollTarget?.let { row ->
        AlertDialog(
            onDismissRequest = { unenrollTarget = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Remove ${row.friendlyName.ifBlank { row.hostAuthority }}") },
            text = {
                Text(
                    "This removes the server and its stored credentials from this device. " +
                        "You can enroll it again at any time.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onUnenroll(row.serverId)
                    unenrollTarget = null
                }) {
                    Text("Remove", color = WarmWhiteAccent)
                }
            },
            dismissButton = {
                TextButton(onClick = { unenrollTarget = null }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }
}

/**
 * One enrolled-server row — `[name/host pill]` `[Edit pill]` `[Remove pill]`,
 * plus a status sub-row when [serverRowStatusOf] is not
 * [ServerRowStatus.OK] (re-prompt surfacing: no modal interruption,
 * no notification — the row itself carries the state, discoverable on the
 * next visit to Settings — "power discoverable, labor unseen").
 *
 * **Plain-HTTP indicator.** A quiet, TRUTHFUL
 * (not alarmist) `· Plain HTTP` suffix appears on
 * the identity pill when [isPlainHttpAuthority] reports true for this row's
 * [ServerEnrollmentEntity.hostAuthority] — LAN-only per doctrine, never a
 * warning color, never a dialog.
 */
/**
 * This row's identity-pill annotated label, kept in ONE named place so the row's
 * annotation composition is not fragmented inside the composable body.
 * Only the identity half ([row.friendlyName]/[row.lane])
 * takes the status color; the `· Plain HTTP` suffix stays neutral REGARDLESS
 * of row status, per [isPlainHttpAuthority]'s own never-a-warning contract
 * (truthful, not alarmist).
 */
private fun serverRowIdentityLabel(row: ServerEnrollmentEntity, status: ServerRowStatus): androidx.compose.ui.text.AnnotatedString =
    buildAnnotatedString {
        val laneLabel = row.lane.name.lowercase().replaceFirstChar { it.uppercase() }
        withStyle(
            SpanStyle(color = if (status == ServerRowStatus.OK) WarmWhiteAccent else WarningAmber),
        ) {
            append("${row.friendlyName.ifBlank { row.hostAuthority }} · $laneLabel")
        }
        if (isPlainHttpAuthority(row.hostAuthority)) {
            withStyle(SpanStyle(color = WarmWhiteAccent)) {
                append(" · Plain HTTP")
            }
        }
    }

@Composable
private fun ServerRow(
    row: ServerEnrollmentEntity,
    onEditClick: () -> Unit,
    onUnenrollClick: () -> Unit,
    // Disables the Edit chip while this
    // row's defaults load, guarding against a double-tap racing two loads.
    editLoading: Boolean = false,
    /** This row's live [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]
     *  membership, threaded down from [ServersSectionSettings]'s own caller-
     *  collected snapshot. */
    trustChanged: Boolean = false,
    onReConfirmClick: () -> Unit = {},
) {
    val voxDims = LocalVoxDimensions.current
    val status = serverRowStatusOf(row, trustChanged)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = false,
                onClick = {},
                enabled = false, // identity pill — not actionable
                label = {
                    Text(
                        serverRowIdentityLabel(row, status),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(voxDims.spacerSm))
            FilterChip(
                selected = false,
                onClick = onEditClick,
                enabled = !editLoading,
                label = {
                    Text("Edit", style = MaterialTheme.typography.bodySmall, color = DimWhite)
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
            Spacer(Modifier.width(voxDims.spacerSm))
            FilterChip(
                selected = false,
                onClick = onUnenrollClick,
                label = {
                    Text("Remove", style = MaterialTheme.typography.bodySmall, color = DimWhite)
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
        when (status) {
            ServerRowStatus.NEEDS_CREDENTIALS ->
                ServerStatusRow("Credentials needed. Tap Edit to sign in again.")
            ServerRowStatus.CREDENTIAL_REJECTED ->
                // The Plex lane gets its
                // own hedged line (no detection machinery for WHICH cause
                // applies; the line itself covers both, truthfully).
                ServerStatusRow(
                    if (row.lane == ServerLane.PLEX) {
                        ServersSectionCopy.PLEX_CREDENTIAL_REJECTED_LINE
                    } else {
                        "The server rejected these credentials. Tap Edit to update them."
                    },
                )
            ServerRowStatus.TRUST_CHANGED -> {
                ServerStatusRow(com.voxmachinaaudio.player.network.trust.TlsTrustCopy.TRUST_CHANGED_CARD_LINE)
                Spacer(Modifier.height(voxDims.spacerXs))
                Row(modifier = Modifier.padding(start = voxDims.spacerSm)) {
                    FilterChip(
                        selected = false,
                        onClick = onReConfirmClick,
                        label = {
                            Text("Re-confirm", style = MaterialTheme.typography.bodySmall, color = WarmWhiteAccent)
                        },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    )
                }
            }
            ServerRowStatus.OK -> Unit
        }
    }
}

/**
 * Status sub-row shared by both [ServerRowStatus.NEEDS_CREDENTIALS] and
 * [ServerRowStatus.CREDENTIAL_REJECTED] — same warning-glyph + text idiom as
 * the shipped scrobble-service `ErrorRow` (`ScrobblingSectionSettings.kt`,
 * `registry.C` semantic warning category), reimplemented here rather than
 * shared cross-file because that helper is file-`private`.
 */
@Composable
private fun ServerStatusRow(message: String) {
    val voxDims = LocalVoxDimensions.current
    Spacer(Modifier.height(voxDims.spacerSm))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = voxDims.spacerSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null, // decorative — message Text is the semantic label
            tint = WarningAmber,
            modifier = Modifier.size(voxDims.glyphSm),
        )
        Spacer(Modifier.width(voxDims.spacerSm))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = WarningAmber,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .basicMarquee(iterations = Int.MAX_VALUE),
        )
    }
}

/** A quiet, non-warning-colored inline line — the plain-HTTP dialog-side
 *  twin of [ServerRow]'s card-side suffix. Never
 *  [WarningAmber] — this indicator is truthful,
 *  not alarmist (LAN-only use is a legitimate, common, doctrine-declared
 *  posture, not a mistake to flag red). */
@Composable
private fun PlainHttpNote() {
    val voxDims = LocalVoxDimensions.current
    Spacer(Modifier.height(voxDims.spacerXs))
    Text(
        ServersSectionCopy.PLAIN_HTTP_NOTE,
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
}

/** Quick Connect's own dialog-local state. [AwaitingApproval] carries the poll loop's own start instant so
 *  the bounded-window check ([decideQuickConnectPoll]) is a pure function of
 *  elapsed time, never a mutable counter threaded through recomposition. */
private sealed interface QuickConnectUiState {
    data object Idle : QuickConnectUiState
    data object Initiating : QuickConnectUiState
    data class AwaitingApproval(val code: String, val secret: String, val startedAtMs: Long) : QuickConnectUiState
}

/** Bounded Quick Connect poll window — comfortably inside Jellyfin's own
 *  server-side Quick Connect code expiry (5 minutes); the poll of `/QuickConnect/Connect?secret=` is bounded. */
private const val QUICK_CONNECT_WINDOW_MS = 5 * 60 * 1000L
private const val QUICK_CONNECT_POLL_INTERVAL_MS = 2_000L

/**
 * Saver for [QuickConnectUiState].
 * A configuration change mid-poll must not silently lose the in-flight code
 * the operator may already be typing into Jellyfin. [QuickConnectUiState.AwaitingApproval]
 * saves its three primitives and rebuilds exactly (the poll `LaunchedEffect`
 * keys on the restored `secret` and resumes the bounded window from the
 * original `startedAtMs`); [QuickConnectUiState.Initiating] restores to
 * [QuickConnectUiState.Idle] — its initiate coroutine died with the old
 * composition, and the dialog's own mode-scoped effect gracefully re-requests
 * a code from Idle rather than showing a spinner that never resolves.
 */
private val QuickConnectUiStateSaver = listSaver<QuickConnectUiState, Any>(
    save = { state ->
        when (state) {
            is QuickConnectUiState.AwaitingApproval -> listOf(state.code, state.secret, state.startedAtMs)
            else -> emptyList()
        }
    },
    restore = { saved ->
        if (saved.size == 3) {
            QuickConnectUiState.AwaitingApproval(
                code = saved[0] as String,
                secret = saved[1] as String,
                startedAtMs = saved[2] as Long,
            )
        } else {
            QuickConnectUiState.Idle
        }
    },
)

/**
 * Add-server / edit-credentials form — a canonical [AlertDialog] +
 * [auramiteBorder] + [VoxDialogTitle], per registry idiom. Fields: server
 * address, credential fields for whichever [ServerLane] is selected, an
 * optional display name (Add only), and lane-specific teaching copy.
 *
 * **Lane selection.** [laneSelectable] gates
 * whether the FilterChip pair "Subsonic"/"Jellyfin" renders at all — `true`
 * only for the Add flow ([ServersSectionSettings]'s own `showAddDialog`
 * branch); the Edit flow's lane is fixed to the enrolled row's own
 * [ServerLane] and never offers the picker (a row cannot change lanes —
 * there is no "convert this Subsonic enrollment to Jellyfin" operation).
 *
 * **Subsonic** keeps the shipped Advanced auth-scheme override
 * ([CollapsibleSection], collapsed by default — Auto is the only path most
 * listeners ever see) and the Funkwhale onboarding teaching line.
 *
 * **Jellyfin** renders username+password
 * fields with a "Sign in with Quick Connect" alternative inside the SAME
 * dialog (never a separate flow surface), plus a co-presented
 * discovery area rendered from this composable's
 * FIRST FRAME whenever the Jellyfin lane is active in Add mode — never a
 * spinner-then-reveal.
 */
@Composable
private fun ServerEnrollDialog(
    title: String,
    showFriendlyNameField: Boolean,
    /**
     * `false` in Edit-Credentials mode:
     * the server address is fixed at enroll time and cannot be changed from
     * this dialog, so the field is not rendered and Submit-gating excludes
     * it (see [canSubmitServerForm]'s `requireBaseUrl`).
     */
    showBaseUrlField: Boolean,
    laneSelectable: Boolean,
    initialLane: ServerLane,
    onDismiss: () -> Unit,
    onSubmitSubsonic: suspend (
        baseUrl: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onSubmitJellyfin: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.JellyfinEnrollCredentials,
        friendlyName: String,
        confirmedSpkiSha256: String?,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onQuickConnectInitiate: suspend (baseUrl: String) -> JellyfinQuickConnectInitiation?,
    onQuickConnectPoll: suspend (
        baseUrl: String,
        secret: String,
    ) -> JellyfinAuthNegotiator.QuickConnectPollOutcome,
    onSubmitPlex: suspend (
        baseUrl: String,
        credentials: ServerEnrollmentFacade.PlexEnrollCredentials,
        friendlyName: String,
        fallbackAddresses: List<String>,
    ) -> ServerEnrollmentFacade.EnrollOutcome?,
    onPlexPinInitiate: suspend () -> PlexPinInitiation?,
    onPlexPinAwaitApproval: suspend (initiation: PlexPinInitiation) -> String?,
    onPlexDiscoverGdm: suspend () -> DiscoveryPrefillOutcome<PlexAddressCandidate>,
    /** Jellyfin lane twin of [onPlexDiscoverGdm]. An injection seam in place of a direct
     *  [JellyfinDiscoveryProbe.probe] call, so a UI-boundary proof can
     *  inject a deterministic [DiscoveryPrefillOutcome] instead of standing
     *  up real socket I/O. */
    onJellyfinDiscover: suspend () -> DiscoveryPrefillOutcome<JellyfinDiscoveryHint>,
    onPlexResourcesLookup: suspend (token: String) -> List<PlexAddressCandidate>,
    onSuccess: () -> Unit,
    /**
     * Edit-only initial state — the Add flow always uses the defaults (`""`/`null`,
     * "Auto"). Never carries a password (a password never round-trips
     * to glass). [initialUsername] doubles as the Jellyfin Password-shape
     * prefill (see [ServersSectionSettings]'s own `onLoadEditDefaultsJellyfin`
     * KDoc) — Jellyfin has no auth-scheme concept, so [initialAuthScheme]
     * is Subsonic-only and stays `null` on that lane.
     */
    initialUsername: String = "",
    initialAuthScheme: SubsonicAuthScheme? = null,
    /**
     * Edit-only: the enrolled row's canonical
     * `hostAuthority`, seeding the (hidden) address state so Quick Connect's
     * initiate/poll round trips have a real base URL in Edit mode. Add mode
     * leaves it `""` and the operator types the address.
     */
    initialBaseUrl: String = "",
    /**
     * Edit-only: `true` when the
     * row being edited stores a Quick-Connect-originated credential: the
     * dialog then opens straight into Quick Connect mode (see
     * [initialJellyfinCredentialMode]) with a one-line teaching note, never
     * a blank Password form that misrepresents how the server was enrolled.
     */
    initialJellyfinQuickConnectOriginated: Boolean = false,
) {
    val voxDims = LocalVoxDimensions.current
    val coroutineScope = rememberCoroutineScope()
    // Text/lane state is rememberSaveable so a
    // configuration change mid-flow keeps the form. Deliberately NOT saved:
    // the password (never written to the instance-state Bundle;
    // the operator retypes it after a rotation).
    var lane by rememberSaveable { mutableStateOf(initialLane) }
    var baseUrl by rememberSaveable { mutableStateOf(initialBaseUrl) }
    var username by rememberSaveable { mutableStateOf(initialUsername) }
    var password by remember { mutableStateOf("") }
    var friendlyName by rememberSaveable { mutableStateOf("") }
    var authScheme by remember { mutableStateOf(initialAuthScheme) }
    var submitting by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    // First-contact accept.
    // pendingAcceptAction is bound to whichever submit* function produced
    // the outcome, so the dialog can re-invoke the SAME form contents with
    // the operator's confirmed fingerprint on Accept.
    var pendingTlsFirstContact by remember {
        mutableStateOf<ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact?>(null)
    }
    var pendingAcceptAction by remember { mutableStateOf<((String) -> Unit)?>(null) }

    // ---- Jellyfin-only state --------------------------------
    // Both saveable: a rotation mid-Quick-Connect
    // restores mode + the in-flight code/secret; the poll LaunchedEffect
    // below re-keys on the restored secret and resumes.
    var jellyfinMode by rememberSaveable {
        mutableStateOf(initialJellyfinCredentialMode(initialJellyfinQuickConnectOriginated))
    }
    var quickConnectState by rememberSaveable(stateSaver = QuickConnectUiStateSaver) {
        mutableStateOf<QuickConnectUiState>(QuickConnectUiState.Idle)
    }
    var quickConnectNote by remember { mutableStateOf<String?>(null) }
    // In-flight /QuickConnect/Initiate round trip: cancelled on any
    // switch away from Quick Connect mode
    // so a late completion cannot overwrite state behind the Password form.
    // Plain remember (not saveable): a Job cannot outlive its composition,
    // and after recreation the mode-scoped auto-request effect re-requests.
    val quickConnectInitiateJob = remember { mutableStateOf<Job?>(null) }
    // Typed outcome; NoneAnswered is the correct pre-probe default (no
    // search has run yet, [JellyfinDiscoveryArea]'s own `searching = !discoveryRan`
    // argument at the call site below gates its "Searching…" text ahead of
    // this default ever rendering). The area is composed
    // under exactly this effect's own gate, so "no outcome yet" already IS
    // "a search is in flight or about to be", with no separate flag needed.
    // `discoveryRan`'s OWN declaration below is
    // this rationale's one canonical home; sibling sites carry a one-line
    // pointer back here.
    var discoveryOutcome by remember {
        mutableStateOf<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>(DiscoveryPrefillOutcome.NoneAnswered)
    }
    var discoveryRan by remember { mutableStateOf(false) }

    // ---- Plex-only state ------------------------------------
    // PIN primary, token-paste fallback. Deliberately PLAIN remember
    // (never rememberSaveable) for [plexMode]/[plexPinState]/[plexToken] —
    // the in-flight state carries a raw device-keypair private half
    // ([PlexPinInitiation.keyPair]) and a pasted bearer token, the same
    // posture [password] above already keeps out of the
    // instance-state Bundle. A configuration change mid-flow restarts the
    // PIN flow (a fresh code/keypair) rather than resurrecting sensitive
    // material from disk — a deliberate, documented divergence from Quick
    // Connect's own saveable-secret precedent (that secret is a short-lived
    // server-side PIN token, not a durable device identity).
    var plexMode by remember { mutableStateOf(initialPlexCredentialMode()) }
    var plexPinState by remember { mutableStateOf<PlexPinUiState>(PlexPinUiState.Idle) }
    var plexPinInitiation by remember { mutableStateOf<PlexPinInitiation?>(null) }
    val plexPinJob = remember { mutableStateOf<Job?>(null) }
    // The discovery probes'
    // own job holders, same idiom as [plexPinJob] immediately above; see
    // [beginJellyfinDiscovery]/[beginPlexGdmDiscovery] below for the shape
    // these back.
    val jellyfinDiscoveryJob = remember { mutableStateOf<Job?>(null) }
    val plexGdmDiscoveryJob = remember { mutableStateOf<Job?>(null) }
    var plexToken by remember { mutableStateOf("") }
    // Typed outcome (same discipline as [discoveryOutcome] above).
    var plexGdmOutcome by remember {
        mutableStateOf<DiscoveryPrefillOutcome<PlexAddressCandidate>>(DiscoveryPrefillOutcome.NoneAnswered)
    }
    // Derived from [plexGdmOutcome] — Submit's fallback-address computation
    // (below) needs the raw candidate list regardless of outcome shape;
    // empty for both NoneAnswered and CouldNotSearch.
    val plexGdmCandidates = (plexGdmOutcome as? DiscoveryPrefillOutcome.Found)?.candidates ?: emptyList()
    var plexGdmRan by remember { mutableStateOf(false) }
    var plexAccountCandidates by remember { mutableStateOf<List<PlexAddressCandidate>>(emptyList()) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = SoftWhite,
        unfocusedTextColor = SoftWhite,
        cursorColor = WarmWhiteAccent,
        focusedBorderColor = WarmWhiteAccent,
        unfocusedBorderColor = DimWhite.copy(alpha = 0.3f),
        focusedLabelColor = WarmWhiteAccent,
        unfocusedLabelColor = DimWhite,
    )

    fun resetJellyfinCredState() {
        // Kill any in-flight initiate FIRST — leaving Quick Connect
        // mode must never let a late completion resurrect its state.
        quickConnectInitiateJob.value?.cancel()
        quickConnectInitiateJob.value = null
        jellyfinMode = JellyfinCredentialMode.PASSWORD
        quickConnectState = QuickConnectUiState.Idle
    }

    // Kills any in-flight PIN initiate/poll FIRST (same discipline as
    // resetJellyfinCredState's own ordering) — switching to the token-paste
    // vessel must never let a late PIN approval resurrect state behind it.
    // Does NOT clear plexAccountCandidates — a listener who already reached
    // an authenticated /resources lookup keeps those candidates available
    // even after switching modes and back (the auto-begin effect below only
    // re-requests a PIN, it never re-wipes discovery).
    fun resetPlexPinState() {
        plexPinJob.value?.cancel()
        plexPinJob.value = null
        plexPinState = PlexPinUiState.Idle
        plexPinInitiation = null
    }

    // The lane-away variant: a tap
    // on the Subsonic/Jellyfin chip must not silently destroy an ALREADY-
    // approved PIN (the token + discovery candidates the listener already
    // earned by approving at plex.tv/link). Only the genuinely in-flight
    // states (Initiating/AwaitingApproval) are worth cancelling here — an
    // Approved state has no live job to cancel by definition, and Idle/
    // InitiateFailed/ApprovalExpired/PollInterrupted have nothing worth
    // preserving either.
    // The vessel-mode switch
    // (PIN -> TOKEN_PASTE, WITHIN the Plex lane) is also routed through
    // this Approval-preserving reset (same harm class as the lane-away
    // case above: a toggle excursion must not silently destroy an
    // already-approved PIN either).
    fun resetPlexPinStatePreservingApproval() {
        if (plexPinState is PlexPinUiState.Approved) return
        resetPlexPinState()
    }

    // Discovery job lifecycle (LOAD-BEARING): (a) the ran-latch below
    // latches `true` only after an outcome lands under the job that minted
    // it (the `if (!isActive) return@launch` guard inside each begin-
    // function below); (b) a lane-away WHILE that job is still in flight
    // must cancel it so the latch stays `false` and a return to the lane
    // re-probes. Each probe runs in a named function launched on
    // [coroutineScope] (mirroring `beginPlexPin`/`plexPinJob`) so the SAME
    // function serves both the auto-run guard and the "Search again"
    // control's onClick, but that loses the keyed effect's own FREE
    // lane-scoped cancellation (a keyed effect's coroutine is cancelled on a
    // lane switch automatically; a named function's job is not).
    // These two functions restore clause (b) EXPLICITLY: called from the
    // lane FilterChips' own onClick further below, at exactly the sites
    // where `resetJellyfinCredState`/`resetPlexPinStatePreservingApproval`
    // already cancel THEIR lanes' own in-flight work on a lane-away tap.
    // Only the job is cancelled here, never the latch directly — a
    // cancelled job's begin-function never reaches its own `…Ran = true`
    // write, so the latch is already false by construction; writing it
    // again would be redundant, not corrective.
    fun cancelJellyfinDiscoveryJob() {
        jellyfinDiscoveryJob.value?.cancel()
    }
    fun cancelPlexGdmDiscoveryJob() {
        plexGdmDiscoveryJob.value?.cancel()
    }

    // Discovery co-presentation — foreground
    // user-action-scoped: dismissal cancels [coroutineScope] itself (same
    // dismiss coverage `plexPinJob` already relies on above), releasing
    // whichever discovery job is in flight via JellyfinDiscoveryProbe's own
    // NonCancellable-teardown pattern. Add mode + Jellyfin lane only — never
    // in Edit mode (the address is already fixed) and never gates
    // enrollment.
    //
    // The probe itself lives in [beginJellyfinDiscovery] (mirrors [beginPlexPin]
    // verbatim); this LaunchedEffect only auto-triggers it once per lane entry.
    fun beginJellyfinDiscovery() {
        jellyfinDiscoveryJob.value?.cancel()
        // Deliberate divergence from [beginPlexPin]'s own placement: the
        // ran-latch reset is written SYNCHRONOUSLY here,
        // before `coroutineScope.launch`, NOT as the launched block's first
        // statement — deliberately UNLIKE beginPlexPin (whose first state
        // write, `Initiating`, sits INSIDE the launch). Reason:
        // the discovery area must render "Searching…" the SAME FRAME the tap
        // (or the auto-run guard below) fires, before the probe ever gets a
        // chance to suspend.
        discoveryRan = false
        jellyfinDiscoveryJob.value = coroutineScope.launch {
            // Routed through the
            // injected [onJellyfinDiscover] rather than calling
            // JellyfinDiscoveryProbe.probe() directly, so a UI-boundary test
            // can supply a deterministic outcome. onJellyfinDiscover never
            // throws (its production wiring is JellyfinDiscoveryProbe.probe,
            // itself never-throws per class KDoc) — a local fault is
            // reported as DiscoveryPrefillOutcome.CouldNotSearch, not an
            // exception, so no runCatching wrapper is needed here.
            val outcome = onJellyfinDiscover()
            // Late-completion discipline (rationale at `discoveryRan`'s
            // declaration above): a job
            // superseded by a lane-away tap (`cancelJellyfinDiscoveryJob`
            // above) or a fresh "Search again" tap (this function's own
            // leading `cancel()`) never lands its outcome or latch: `isActive`
            // reads false for a job already cancelled by the time this
            // suspend point resumes or this line runs.
            if (!isActive) return@launch
            discoveryOutcome = outcome
            discoveryRan = true
        }
    }

    LaunchedEffect(lane, showBaseUrlField) {
        if (lane == ServerLane.JELLYFIN && showBaseUrlField && !discoveryRan) {
            beginJellyfinDiscovery()
        }
    }

    // Plex GDM discovery — the tri-source list's unauthenticated LAN
    // half, co-presented from first frame exactly like Jellyfin's own
    // discovery area above. Add mode + Plex lane only, same "never gates
    // enrollment" contract.
    //
    // Same shape as
    // [beginJellyfinDiscovery] immediately above, mirrored for the Plex
    // GDM probe; see that function's own comment for the shared
    // rationale (not re-narrated per lane).
    fun beginPlexGdmDiscovery() {
        plexGdmDiscoveryJob.value?.cancel()
        plexGdmRan = false
        plexGdmDiscoveryJob.value = coroutineScope.launch {
            // onPlexDiscoverGdm never throws (converts GdmClient's throw into
            // CouldNotSearch itself — MainActivity.kt) — no runCatching needed.
            // GdmClient.discover()
            // binds an ephemeral source port, so a rapid re-entry's
            // successor probe does not wait on anything before its own
            // probe window starts; `searching = !plexGdmRan` (the call site
            // below) still covers the probe window itself truthfully, since
            // the latch does not flip until `onPlexDiscoverGdm()` actually
            // returns. A debounce on lane
            // switches is NOT the cure for this wait: it would regress H2
            // (a lane switch away and back must still re-probe on return; a
            // debounce would instead suppress or delay that re-probe,
            // trading a truthful bounded wait for a frozen or stale readout).
            val outcome = onPlexDiscoverGdm()
            if (!isActive) return@launch
            plexGdmOutcome = outcome
            plexGdmRan = true
        }
    }

    LaunchedEffect(lane, showBaseUrlField) {
        if (lane == ServerLane.PLEX && showBaseUrlField && !plexGdmRan) {
            beginPlexGdmDiscovery()
        }
    }

    // Quick Connect bounded poll loop — lives only while
    // quickConnectState is AwaitingApproval for THIS secret; switching lane/
    // mode/dismissing the dialog changes the key and cancels the prior loop.
    val awaiting = quickConnectState as? QuickConnectUiState.AwaitingApproval
    LaunchedEffect(awaiting?.secret) {
        val state = awaiting ?: return@LaunchedEffect
        while (true) {
            delay(QUICK_CONNECT_POLL_INTERVAL_MS)
            val elapsed = System.currentTimeMillis() - state.startedAtMs
            val outcome = runCatching { onQuickConnectPoll(baseUrl.trim(), state.secret) }
                .getOrDefault(JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed)
            when (decideQuickConnectPoll(outcome, elapsed, QUICK_CONNECT_WINDOW_MS)) {
                QuickConnectPollDecision.KEEP_POLLING -> Unit
                QuickConnectPollDecision.APPROVED -> {
                    // Mode re-check AT WRITE TIME: if the operator
                    // left Quick Connect mode while this tick was in flight,
                    // DISCARD the approval — never silently submit Quick
                    // Connect credentials behind the Password form. (The
                    // mode switch also forces state Idle, which re-keys and
                    // cancels this effect — this guard covers the same-tick
                    // race the cancellation cannot.)
                    if (!shouldApplyQuickConnectResult(jellyfinMode)) return@LaunchedEffect
                    submitting = true
                    errorText = null
                    val result = onSubmitJellyfin(
                        baseUrl.trim(),
                        ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret(state.secret),
                        friendlyName.trim().ifBlank { baseUrl.trim() },
                        null,
                    )
                    submitting = false
                    when (result) {
                        null -> errorText = "The Engine is still starting. Wait a moment and try again."
                        is ServerEnrollmentFacade.EnrollOutcome.Success -> onSuccess()
                        is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact -> {
                            pendingTlsFirstContact = result
                            pendingAcceptAction = { confirmedSpkiSha256 ->
                                coroutineScope.launch {
                                    submitting = true
                                    val retried = onSubmitJellyfin(
                                        baseUrl.trim(),
                                        ServerEnrollmentFacade.JellyfinEnrollCredentials.QuickConnectSecret(state.secret),
                                        friendlyName.trim().ifBlank { baseUrl.trim() },
                                        confirmedSpkiSha256,
                                    )
                                    submitting = false
                                    when (retried) {
                                        null -> errorText = "The Engine is still starting. Wait a moment and try again."
                                        is ServerEnrollmentFacade.EnrollOutcome.Success -> onSuccess()
                                        is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact ->
                                            errorText = "The server's identity changed again — try re-confirming."
                                        else -> errorText = retried.userVisibleCopy()
                                    }
                                }
                            }
                        }
                        else -> errorText = result.userVisibleCopy()
                    }
                    return@LaunchedEffect
                }
                QuickConnectPollDecision.GIVE_UP -> {
                    // ANY Quick Connect failure degrades SILENTLY to
                    // password entry — never an error modal.
                    quickConnectNote = ServersSectionCopy.QUICK_CONNECT_UNAVAILABLE
                    resetJellyfinCredState()
                    return@LaunchedEffect
                }
            }
        }
    }

    fun submitSubsonic(confirmedSpkiSha256: String? = null) {
        submitting = true
        errorText = null
        coroutineScope.launch {
            val outcome = onSubmitSubsonic(
                baseUrl.trim(),
                // ApiKey has no username (authQueryParams(ApiKey) never reads it).
                // Submit a blank one rather than a value a prior scheme's typing
                // left behind in the (now-hidden) username field — keeps the
                // stored credential clean AND keeps the truthful-failure posture:
                // a stale username must not silently rescue an "API key" pick via
                // the TokenSalt fall-through on a server that never attested the
                // key extension. The field STATE is retained (not cleared), so
                // switching back to another scheme restores the typed username —
                // this only governs what is SENT, not what is held.
                if (authScheme == SubsonicAuthScheme.ApiKey) "" else username.trim(),
                password,
                authScheme,
                friendlyName.trim().ifBlank { baseUrl.trim() },
                confirmedSpkiSha256,
            )
            submitting = false
            when (outcome) {
                null -> errorText = "The Engine is still starting. Wait a moment and try again."
                is ServerEnrollmentFacade.EnrollOutcome.Success -> onSuccess()
                is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact -> {
                    pendingTlsFirstContact = outcome
                    pendingAcceptAction = { fp -> submitSubsonic(fp) }
                }
                else -> errorText = outcome.userVisibleCopy()
            }
        }
    }

    fun submitJellyfinPassword(confirmedSpkiSha256: String? = null) {
        submitting = true
        errorText = null
        coroutineScope.launch {
            val outcome = onSubmitJellyfin(
                baseUrl.trim(),
                ServerEnrollmentFacade.JellyfinEnrollCredentials.Password(username.trim(), password),
                friendlyName.trim().ifBlank { baseUrl.trim() },
                confirmedSpkiSha256,
            )
            submitting = false
            when (outcome) {
                null -> errorText = "The Engine is still starting. Wait a moment and try again."
                is ServerEnrollmentFacade.EnrollOutcome.Success -> onSuccess()
                is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact -> {
                    pendingTlsFirstContact = outcome
                    pendingAcceptAction = { fp -> submitJellyfinPassword(fp) }
                }
                else -> errorText = outcome.userVisibleCopy()
            }
        }
    }

    fun beginQuickConnect() {
        errorText = null
        quickConnectNote = null
        quickConnectState = QuickConnectUiState.Initiating
        quickConnectInitiateJob.value?.cancel()
        quickConnectInitiateJob.value = coroutineScope.launch {
            val initiation = runCatching { onQuickConnectInitiate(baseUrl.trim()) }.getOrNull()
            // Mode re-check AT WRITE TIME: the operator may have tapped
            // "Use password instead" while
            // the round trip was in flight — the CURRENT jellyfinMode state
            // decides, never the mode captured at launch. Belt to the job-
            // cancellation braces above: a cancel can race this completion,
            // but this read of restored/live truth cannot be stale.
            if (!shouldApplyQuickConnectResult(jellyfinMode)) return@launch
            if (initiation != null) {
                quickConnectState = QuickConnectUiState.AwaitingApproval(
                    code = initiation.code,
                    secret = initiation.secret,
                    startedAtMs = System.currentTimeMillis(),
                )
            } else {
                // Advisory probe/initiate failure — degrade silently to the
                // password fields, where the note actually renders.
                quickConnectNote = ServersSectionCopy.QUICK_CONNECT_UNAVAILABLE
                resetJellyfinCredState()
            }
        }
    }

    // Quick Connect auto-request: whenever the
    // Jellyfin lane is in Quick Connect mode with no code in flight, request
    // one. This single effect covers (a) the operator tapping "Sign in with
    // Quick Connect", (b) an Edit dialog opening directly in Quick Connect
    // mode for a Quick-Connect-originated row, and (c) a configuration
    // change that restored a mid-Initiating state to Idle — all re-request
    // gracefully instead of stalling on a spinner that never resolves.
    LaunchedEffect(lane, jellyfinMode) {
        if (lane == ServerLane.JELLYFIN &&
            jellyfinMode == JellyfinCredentialMode.QUICK_CONNECT &&
            quickConnectState == QuickConnectUiState.Idle
        ) {
            beginQuickConnect()
        }
    }

    // Plex PIN flow, PIN primary: mints a code, then awaits
    // approval via ONE suspend call to onPlexPinAwaitApproval (unlike Quick
    // Connect's own per-tick LaunchedEffect loop above, PlexPinFlow already
    // owns its own bounded/re-sign timing internally — this composable only
    // needs to await the single call and render whichever PlexPinUiState
    // results). On approval, immediately runs the /resources lookup
    // (queried whenever an account link exists) so the
    // discovery area gains the account-resolved candidates before the
    // operator picks an address to submit against.
    fun beginPlexPin() {
        plexPinJob.value?.cancel()
        plexPinJob.value = coroutineScope.launch {
            plexPinState = PlexPinUiState.Initiating
            // mirrors the poll phase's own identical guard below verbatim.
            // The initiate boundary (MainActivity.onPlexPinInitiate) rethrows
            // CancellationException rather than swallowing it with
            // `runCatching{…}.getOrNull()` (a swallowed one would return
            // null, so THIS arm would never see one), and this arm
            // is its downstream half: together they make a mid-initiate
            // cancellation (screen dismissed while createPin is in flight)
            // propagate as cancellation rather than fall through to
            // `initiation == null` -> InitiateFailed (a false failure). The
            // `isActive` guard just below still independently returns
            // without writing InitiateFailed on an ordinary cancellation;
            // this pair is what makes a cancellation that lands ON this arm
            // (rather than losing the race to the guard) resolve the same way.
            val initiation = try {
                onPlexPinInitiate()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (!isActive) return@launch
            if (initiation == null) {
                // createPin never landed; no code was ever shown.
                plexPinState = PlexPinUiState.InitiateFailed
                return@launch
            }
            plexPinInitiation = initiation
            plexPinState = PlexPinUiState.AwaitingApproval(initiation.code)
            // Classify a mid-poll network fault (a poll attempt
            // itself threw) distinctly from a loop that simply completed
            // its bounded window without approval (true expiry, `null`)
            // BEFORE collapsing anything else into the generic catch-all —
            // the network-fault case must never render as "that code
            // expired" (false self-blame on the listener).
            val token = try {
                onPlexPinAwaitApproval(initiation)
            } catch (e: com.voxmachinaaudio.player.network.plex.PlexPinFlow.PlexPinNetworkFaultException) {
                if (!isActive) return@launch
                plexPinState = PlexPinUiState.PollInterrupted
                return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Mirrors PlexPinFlow's own
                // identical guard — a cancelled parent coroutine (screen dismissed
                // mid-poll) must propagate as CancellationException so structured
                // concurrency recognises it as cancellation, robust-by-construction
                // rather than relying solely on the downstream `isActive` check
                // below (which only catches a cancellation that already lost the
                // race against a broad `catch (e: Exception)`).
                throw e
            } catch (e: Exception) {
                null
            }
            if (!isActive) return@launch
            if (token == null) {
                // A code WAS shown; the bounded approval window elapsed.
                plexPinState = PlexPinUiState.ApprovalExpired
                return@launch
            }
            plexPinState = PlexPinUiState.Approved(token)
            plexAccountCandidates = runCatching { onPlexResourcesLookup(token) }.getOrDefault(emptyList())
        }
    }

    // Auto-request (mirrors Jellyfin's own mode-scoped auto-request effect
    // above): whenever the Plex lane is in PIN mode with no flow in flight,
    // begin one — covers the dialog opening straight into PIN mode (the
    // default) and a switch back from token-paste.
    LaunchedEffect(lane, plexMode) {
        if (lane == ServerLane.PLEX &&
            plexMode == PlexCredentialMode.PIN &&
            plexPinState == PlexPinUiState.Idle
        ) {
            beginPlexPin()
        }
    }

    fun submitPlex(mode: PlexCredentialMode, pinState: PlexPinUiState) {
        submitting = true
        errorText = null
        coroutineScope.launch {
            val credentials = when (mode) {
                PlexCredentialMode.PIN -> {
                    val approved = pinState as? PlexPinUiState.Approved
                    val initiation = plexPinInitiation
                    if (approved == null || initiation == null) {
                        submitting = false
                        return@launch
                    }
                    ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted(approved.token, initiation.keyPair)
                }
                PlexCredentialMode.TOKEN_PASTE -> ServerEnrollmentFacade.PlexEnrollCredentials.TokenPaste(plexToken.trim())
            }
            // The discovery area's own tri-source
            // candidate addresses, unfiltered raw strings (lawfulness/private-
            // space filtering happens at the facade, never trusted here).
            val fallbackAddresses = (plexGdmCandidates + plexAccountCandidates).map { it.address }
            val outcome = onSubmitPlex(baseUrl.trim(), credentials, friendlyName.trim().ifBlank { baseUrl.trim() }, fallbackAddresses)
            submitting = false
            when (outcome) {
                null -> errorText = "The Engine is still starting. Wait a moment and try again."
                is ServerEnrollmentFacade.EnrollOutcome.Success -> onSuccess()
                else -> errorText = outcome.userVisibleCopy(ServerLane.PLEX)
            }
        }
    }

    fun submit() {
        when (lane) {
            ServerLane.SUBSONIC -> if (canSubmitSubsonicForm(baseUrl, username, password, authScheme, requireBaseUrl = showBaseUrlField) && !submitting) submitSubsonic()
            ServerLane.JELLYFIN -> if (canSubmitJellyfinPasswordForm(baseUrl, username, password, requireBaseUrl = showBaseUrlField) && !submitting) submitJellyfinPassword()
            ServerLane.PLEX -> {
                val plexCanSubmit = when (plexMode) {
                    PlexCredentialMode.PIN -> canSubmitPlexPinForm(baseUrl, plexPinState, requireBaseUrl = showBaseUrlField)
                    PlexCredentialMode.TOKEN_PASTE -> canSubmitPlexTokenPasteForm(baseUrl, plexToken, requireBaseUrl = showBaseUrlField)
                }
                if (plexCanSubmit && !submitting) submitPlex(plexMode, plexPinState)
            }
        }
    }

    val canSubmit = !submitting && when (lane) {
        ServerLane.SUBSONIC -> canSubmitSubsonicForm(baseUrl, username, password, authScheme, requireBaseUrl = showBaseUrlField)
        ServerLane.JELLYFIN -> jellyfinMode == JellyfinCredentialMode.PASSWORD &&
            canSubmitJellyfinPasswordForm(baseUrl, username, password, requireBaseUrl = showBaseUrlField)
        ServerLane.PLEX -> when (plexMode) {
            PlexCredentialMode.PIN -> canSubmitPlexPinForm(baseUrl, plexPinState, requireBaseUrl = showBaseUrlField)
            PlexCredentialMode.TOKEN_PASTE -> canSubmitPlexTokenPasteForm(baseUrl, plexToken, requireBaseUrl = showBaseUrlField)
        }
    }

    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(title) },
        text = {
            // verticalScroll: the
            // Jellyfin lane's content (discovery area + credential fields +
            // teaching copy) exceeds a Compact-Short viewport with the IME
            // open — the text slot scrolls rather than truncating.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (laneSelectable) {
                    // registry.L2's
                    // own "Filter chip row" canon: LazyRow with natural-width
                    // chips, never a bare Row (a bare
                    // Row soft-wraps a chip's label onto multiple lines rather
                    // than scrolling, the exact mismatched-height failure a
                    // Compact 320dp width + 1.3 font-scale reproduces here with
                    // three lane chips).
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs)) {
                        item {
                        // A lane
                        // switch clears typed credentials — the username/
                        // password entered for one server lane must never
                        // silently carry into the other's submit.
                        FilterChip(
                            selected = lane == ServerLane.SUBSONIC,
                            enabled = !submitting,
                            onClick = {
                                if (lane != ServerLane.SUBSONIC) {
                                    username = ""
                                    password = ""
                                }
                                lane = ServerLane.SUBSONIC
                                resetJellyfinCredState()
                                resetPlexPinStatePreservingApproval()
                                // Leaving BOTH other lanes cancels their own
                                // in-flight discovery job (see
                                // `cancelJellyfinDiscoveryJob`/
                                // `cancelPlexGdmDiscoveryJob` above).
                                cancelJellyfinDiscoveryJob()
                                cancelPlexGdmDiscoveryJob()
                            },
                            label = {
                                Text(
                                    "Subsonic",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (lane == ServerLane.SUBSONIC) WarmWhiteAccent else DimWhite,
                                )
                            },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                        }
                        item {
                        FilterChip(
                            selected = lane == ServerLane.JELLYFIN,
                            enabled = !submitting,
                            onClick = {
                                if (lane != ServerLane.JELLYFIN) {
                                    username = ""
                                    password = ""
                                }
                                lane = ServerLane.JELLYFIN
                                resetPlexPinStatePreservingApproval()
                                // Leaving Plex cancels its own in-flight GDM
                                // discovery job.
                                cancelPlexGdmDiscoveryJob()
                            },
                            label = {
                                Text(
                                    "Jellyfin",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (lane == ServerLane.JELLYFIN) WarmWhiteAccent else DimWhite,
                                )
                            },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                        }
                        item {
                        // The lane-away discipline extended to
                        // the Plex lane — a switch away cancels any in-flight
                        // PIN poll (resetPlexPinState's own ordering) so a
                        // late approval can never write behind another lane's
                        // form.
                        FilterChip(
                            selected = lane == ServerLane.PLEX,
                            enabled = !submitting,
                            onClick = {
                                if (lane != ServerLane.PLEX) {
                                    username = ""
                                    password = ""
                                }
                                lane = ServerLane.PLEX
                                resetJellyfinCredState()
                                // Leaving Jellyfin cancels its own in-flight
                                // discovery job.
                                cancelJellyfinDiscoveryJob()
                            },
                            label = {
                                Text(
                                    "Plex",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (lane == ServerLane.PLEX) WarmWhiteAccent else DimWhite,
                                )
                            },
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        )
                        }
                    }
                    Spacer(Modifier.height(voxDims.spacerSm))
                }

                if (showBaseUrlField) {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Server address", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                        singleLine = true,
                        enabled = !submitting,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isPlainHttpAuthority(baseUrl.trim())) {
                        PlainHttpNote()
                    }
                    Spacer(Modifier.height(voxDims.spacerSm))
                }

                // Discovery co-presentation — Jellyfin, Add mode only
                // Rendered from first frame alongside the
                // manual address field above, never gating it.
                if (lane == ServerLane.JELLYFIN && showBaseUrlField) {
                    JellyfinDiscoveryArea(
                        searching = !discoveryRan,
                        outcome = discoveryOutcome,
                        enabled = !submitting,
                        selectedAddress = baseUrl.trim(),
                        onSelect = { hint -> baseUrl = hint.address },
                        onSearchAgain = ::beginJellyfinDiscovery,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                }

                // Subsonic renders NO discovery area (the protocol has no
                // LAN-broadcast counterpart), so it gets a static line in the
                // SAME vertical slot the sibling lanes render their discovery
                // areas — parallel to the Jellyfin/Plex `if` blocks above,
                // after the address field, before the credential fields.
                if (lane == ServerLane.SUBSONIC && showBaseUrlField) {
                    Text(
                        ServersSectionCopy.SUBSONIC_NO_DISCOVERY,
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                }

                // Plex tri-source discovery: GDM candidates render from first frame; account
                // candidates join the SAME list once a PIN/token has actually
                // authenticated (plexAccountCandidates starts empty and is
                // never gated on GDM's own silence — the two sources are
                // independent, not sequential).
                if (lane == ServerLane.PLEX && showBaseUrlField) {
                    PlexDiscoveryArea(
                        searching = !plexGdmRan,
                        gdmOutcome = plexGdmOutcome,
                        accountCandidates = plexAccountCandidates,
                        enabled = !submitting,
                        selectedAddress = baseUrl.trim(),
                        onSelect = { candidate -> baseUrl = candidate.address },
                        pinState = plexPinState,
                        onSearchAgain = ::beginPlexGdmDiscovery,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                }

                when (lane) {
                    ServerLane.SUBSONIC -> SubsonicCredentialFields(
                        username = username,
                        onUsernameChange = { username = it },
                        password = password,
                        onPasswordChange = { password = it },
                        submitting = submitting,
                        showFriendlyNameField = showFriendlyNameField,
                        friendlyName = friendlyName,
                        onFriendlyNameChange = { friendlyName = it },
                        authScheme = authScheme,
                        onAuthSchemeChange = { authScheme = it },
                        initialAuthScheme = initialAuthScheme,
                        fieldColors = fieldColors,
                        onSubmit = ::submit,
                    )
                    ServerLane.JELLYFIN -> JellyfinCredentialFields(
                        mode = jellyfinMode,
                        quickConnectOriginated = initialJellyfinQuickConnectOriginated,
                        onModeChange = { newMode ->
                            jellyfinMode = newMode
                            quickConnectNote = null
                            // Switching INTO Quick Connect is handled by the
                            // mode-scoped auto-request LaunchedEffect above —
                            // no direct beginQuickConnect
                            // call here, so restore and tap share one path.
                            // Switching AWAY cancels the in-flight initiate
                            // and resets state through the ONE reset path
                            // (a late completion must never write
                            // behind the Password form).
                            if (newMode == JellyfinCredentialMode.PASSWORD) {
                                resetJellyfinCredState()
                            }
                        },
                        username = username,
                        onUsernameChange = { username = it },
                        password = password,
                        onPasswordChange = { password = it },
                        submitting = submitting,
                        showFriendlyNameField = showFriendlyNameField,
                        friendlyName = friendlyName,
                        onFriendlyNameChange = { friendlyName = it },
                        fieldColors = fieldColors,
                        quickConnectState = quickConnectState,
                        quickConnectNote = quickConnectNote,
                        onSubmit = ::submit,
                    )
                    ServerLane.PLEX -> PlexCredentialFields(
                        mode = plexMode,
                        onModeChange = { newMode ->
                            plexMode = newMode
                            // Mirrors JellyfinCredentialFields' own onModeChange
                            // contract (line ~1645 above): switching INTO PIN
                            // is handled by the mode-scoped auto-request effect;
                            // switching AWAY cancels the in-flight poll through
                            // the ONE reset path. Uses the Approval-PRESERVING
                            // reset, not the full reset: an already-Approved
                            // PIN (the token + discovery candidates the
                            // listener already earned) must survive a toggle
                            // excursion into token-paste and back, same as it
                            // already survives a lane-away tap. Only
                            // genuinely in-flight states are cancelled here.
                            if (newMode == PlexCredentialMode.TOKEN_PASTE) {
                                resetPlexPinStatePreservingApproval()
                            }
                        },
                        pinState = plexPinState,
                        token = plexToken,
                        onTokenChange = { plexToken = it },
                        submitting = submitting,
                        showFriendlyNameField = showFriendlyNameField,
                        friendlyName = friendlyName,
                        onFriendlyNameChange = { friendlyName = it },
                        fieldColors = fieldColors,
                        onSubmit = ::submit,
                        onRetryPin = ::beginPlexPin,
                    )
                }

                if (submitting) {
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        "Signing in…",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                }
                errorText?.let { message ->
                    Spacer(Modifier.height(voxDims.spacerSm))
                    ServerStatusRow(message)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canSubmit, onClick = { submit() }) {
                Text("Sign In", color = if (canSubmit) WarmWhiteAccent else DimWhite.copy(alpha = 0.4f))
            }
        },
        dismissButton = {
            TextButton(enabled = !submitting, onClick = onDismiss) {
                Text("Cancel", color = DimWhite)
            }
        },
    )

    // First-contact accept, a
    // nested dialog ON TOP of the enroll form (never in place of it — decline
    // returns to the form exactly as it was).
    pendingTlsFirstContact?.let { firstContact ->
        TlsFirstContactDialog(
            spkiSha256 = firstContact.spkiSha256,
            onAccept = {
                val action = pendingAcceptAction
                pendingTlsFirstContact = null
                pendingAcceptAction = null
                action?.invoke(firstContact.spkiSha256)
            },
            onDecline = {
                pendingTlsFirstContact = null
                pendingAcceptAction = null
            },
        )
    }
}

/**
 * First-contact explicit-accept dialog. Shows
 * [spkiSha256] in [TlsFingerprint.spkiSha256]'s own grouped-hex form (already
 * colon-separated), monospace, alongside [TlsTrustCopy.FIRST_CONTACT_EXPLANATION]'s
 * authored teaching line. Never the openssl `-fingerprint` cross-check
 * phrasing (that class's own KDoc correction). Nested on top of the enroll
 * form — Cancel/Decline returns to it unchanged, never a dead end.
 */
@Composable
private fun TlsFirstContactDialog(
    spkiSha256: String,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    AlertDialog(
        onDismissRequest = onDecline,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Confirm this server's identity") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    com.voxmachinaaudio.player.network.trust.TlsTrustCopy.FIRST_CONTACT_EXPLANATION,
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
                Spacer(Modifier.height(voxDims.spacerSm))
                Text(
                    spkiSha256,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = WarmWhiteAccent,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept) {
                Text("Trust this server", color = WarmWhiteAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline) {
                Text("Cancel", color = DimWhite)
            }
        },
    )
}

/**
 * Settings-only re-confirm dialog.
 * Runs [onReConfirmPin] the instant it opens (a fresh capture every time —
 * never a stale/reused fingerprint), then renders whichever [ServerEnrollmentFacade.ReConfirmOutcome]
 * comes back: [ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept] shows the
 * new fingerprint for explicit accept (same grouped-hex monospace render as
 * [TlsFirstContactDialog]); [ServerEnrollmentFacade.ReConfirmOutcome.NowSystemTrusted]/
 * [ServerEnrollmentFacade.ReConfirmOutcome.OpsFailure] show their own
 * authored line with only a Close affordance. Reached exclusively from the
 * server card's re-confirm chip — settings-only, never a hot-path
 * prompt.
 */
@Composable
private fun ReConfirmPinDialog(
    row: ServerEnrollmentEntity,
    onDismiss: () -> Unit,
    onReConfirmPin: suspend (serverId: String) -> ServerEnrollmentFacade.ReConfirmOutcome,
    onConfirmReConfirmedPin: suspend (serverId: String, spkiSha256: String) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val coroutineScope = rememberCoroutineScope()
    var outcome by remember { mutableStateOf<ServerEnrollmentFacade.ReConfirmOutcome?>(null) }
    var confirming by remember { mutableStateOf(false) }

    LaunchedEffect(row.serverId) {
        outcome = onReConfirmPin(row.serverId)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle("Re-confirm ${row.friendlyName.ifBlank { row.hostAuthority }}") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                when (val current = outcome) {
                    null -> Text(
                        "Checking the server's certificate…",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    is ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept -> {
                        Text(
                            com.voxmachinaaudio.player.network.trust.TlsTrustCopy.TRUST_CHANGED_EXPLANATION,
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite,
                        )
                        Spacer(Modifier.height(voxDims.spacerSm))
                        Text(
                            current.spkiSha256,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = WarmWhiteAccent,
                        )
                    }
                    ServerEnrollmentFacade.ReConfirmOutcome.NowSystemTrusted -> Text(
                        com.voxmachinaaudio.player.network.trust.TlsTrustCopy.TRUST_CHANGED_NOW_SYSTEM_TRUSTED,
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    ServerEnrollmentFacade.ReConfirmOutcome.OpsFailure -> Text(
                        com.voxmachinaaudio.player.network.trust.TlsTrustCopy.TRUST_CHANGED_OPS_FAILURE,
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    ServerEnrollmentFacade.ReConfirmOutcome.NotEnrolled -> Text(
                        "This server is no longer enrolled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                }
            }
        },
        confirmButton = {
            val needsAccept = outcome as? ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept
            if (needsAccept != null) {
                TextButton(
                    enabled = !confirming,
                    onClick = {
                        confirming = true
                        coroutineScope.launch {
                            onConfirmReConfirmedPin(row.serverId, needsAccept.spkiSha256)
                            confirming = false
                            onDismiss()
                        }
                    },
                ) {
                    Text("Trust this server", color = WarmWhiteAccent)
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Close", color = WarmWhiteAccent)
                }
            }
        },
        dismissButton = {
            if (outcome is ServerEnrollmentFacade.ReConfirmOutcome.NeedsAccept) {
                TextButton(enabled = !confirming, onClick = onDismiss) {
                    Text("Cancel", color = DimWhite)
                }
            }
        },
    )
}

@Composable
private fun SubsonicCredentialFields(
    username: String,
    onUsernameChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    submitting: Boolean,
    showFriendlyNameField: Boolean,
    friendlyName: String,
    onFriendlyNameChange: (String) -> Unit,
    authScheme: SubsonicAuthScheme?,
    onAuthSchemeChange: (SubsonicAuthScheme?) -> Unit,
    initialAuthScheme: SubsonicAuthScheme?,
    fieldColors: androidx.compose.material3.TextFieldColors,
    onSubmit: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    // Scheme-adaptive credential fields.
    // The ApiKey scheme authenticates with a SINGLE opaque
    // key and no username — SubsonicCredentialProvider.authQueryParams maps
    // ApiKey -> {"apiKey": secret}: the username is part of the TokenSalt and
    // LegacyPassword params, but never of the ApiKey ones. So when ApiKey is chosen the username
    // field is suppressed and the secret field is relabelled to name what it
    // actually holds. Only the ApiKey arm diverges; TokenSalt / LegacyPassword
    // / Auto keep the username+password shape verbatim. This mirrors the
    // Plex/Jellyfin mode-conditional field-subset idiom (PlexCredentialFields,
    // JellyfinCredentialFields — both show a different field set per mode inside
    // this same dialog body), NOT a new mechanism.
    // The picker that drives [authScheme] lives in the Advanced
    // section below these fields; a change there recomposes them reactively.
    val isApiKey = authScheme == SubsonicAuthScheme.ApiKey
    if (!isApiKey) {
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChange,
            label = { Text("Username", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
            singleLine = true,
            enabled = !submitting,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(voxDims.spacerSm))
    }
    OutlinedTextField(
        value = password,
        onValueChange = onPasswordChange,
        // "API key" under the ApiKey scheme (the field carries the opaque key,
        // not a password); "Password" for every other scheme.
        label = {
            Text(
                if (isApiKey) "API key" else "Password",
                color = DimWhite,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
        singleLine = true,
        enabled = !submitting,
        // A key is a secret too — obscured exactly as the Plex token-paste
        // field is (parity with the sibling opaque-secret vessel).
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(imeAction = if (showFriendlyNameField) ImeAction.Next else ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() }),
        colors = fieldColors,
        modifier = Modifier.fillMaxWidth(),
    )
    if (showFriendlyNameField) {
        Spacer(Modifier.height(voxDims.spacerSm))
        OutlinedTextField(
            value = friendlyName,
            onValueChange = onFriendlyNameChange,
            label = { Text("Display name (optional)", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
            singleLine = true,
            enabled = !submitting,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    Spacer(Modifier.height(voxDims.spacerSm))
    Text(
        // The teaching line follows the chosen scheme: the Funkwhale note is
        // password-scheme advice and would mislead under ApiKey, where the
        // credential is a single server-issued key with no username at all.
        if (isApiKey) {
            "An API key is a single credential the server issues in place of a " +
                "username and password. Paste the key the server generated for you; " +
                "the Engine sends it verbatim, with no username."
        } else {
            "Funkwhale, and some other servers, issue a separate Subsonic password, " +
                "distinct from the one used to sign in on the web. Generate or use " +
                "that password here."
        },
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )

    Spacer(Modifier.height(voxDims.spacerSm))
    CollapsibleSection(
        title = "Advanced",
        interactable = !submitting,
        // A row re-opened with a forced initial scheme (Legacy password or
        // ApiKey; editDefaultsFor seeds both) must show the picker it was
        // seeded into without an extra tap, otherwise the pre-selection is
        // invisible and looks identical to the Auto default.
        forceExpanded = initialAuthScheme != null,
        // Surface the active NON-Auto scheme in the
        // collapsed "Advanced" header so a returning operator sees what is in
        // force without re-expanding. Auto (null) announces nothing — it is the
        // default, and a summary for it would be noise. Shares its label with
        // the picker options via subsonicAuthSchemeLabel so the two never drift.
        trailingHeaderContent = authScheme?.let { scheme ->
            {
                Text(
                    subsonicAuthSchemeLabel(scheme),
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
        },
    ) {
        Text(
            "Sign-in method",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        Spacer(Modifier.height(voxDims.spacerXs))
        // Vertical peer-option picker (registry.L2): a fixed 4-option
        // single-choice set whose widest
        // label ("Legacy password") cannot survive an equal-width horizontal
        // strip on the Compact bucket without collapsing to one glyph per line.
        // Stacked full-width radio rows keep every label whole. Affordance
        // mirrors PolicyOption (SettingsPlaybackSection.kt) — the app's shipped
        // vertical single-choice idiom.
        Column(modifier = Modifier.fillMaxWidth()) {
            AuthSchemeOption(subsonicAuthSchemeLabel(null), selected = authScheme == null, enabled = !submitting) {
                onAuthSchemeChange(null)
            }
            AuthSchemeOption(subsonicAuthSchemeLabel(SubsonicAuthScheme.ApiKey), selected = authScheme == SubsonicAuthScheme.ApiKey, enabled = !submitting) {
                onAuthSchemeChange(SubsonicAuthScheme.ApiKey)
            }
            AuthSchemeOption(subsonicAuthSchemeLabel(SubsonicAuthScheme.TokenSalt), selected = authScheme == SubsonicAuthScheme.TokenSalt, enabled = !submitting) {
                onAuthSchemeChange(SubsonicAuthScheme.TokenSalt)
            }
            AuthSchemeOption(subsonicAuthSchemeLabel(SubsonicAuthScheme.LegacyPassword), selected = authScheme == SubsonicAuthScheme.LegacyPassword, enabled = !submitting) {
                onAuthSchemeChange(SubsonicAuthScheme.LegacyPassword)
            }
        }
    }
}

/**
 * The operator-facing label for a Subsonic sign-in scheme — the single source
 * of the picker's four option names, reused by the
 * collapsed-"Advanced" header summary so the picker and the summary can
 * never drift. `null` is "Auto" (the ladder default).
 */
private fun subsonicAuthSchemeLabel(scheme: SubsonicAuthScheme?): String = when (scheme) {
    null -> "Auto"
    SubsonicAuthScheme.ApiKey -> "API key"
    SubsonicAuthScheme.TokenSalt -> "Token"
    SubsonicAuthScheme.LegacyPassword -> "Legacy password"
}

/**
 * Jellyfin's own credential archetype. [mode] toggles between the
 * password fields and the Quick Connect alternative, both inside this same
 * dialog body (never a separate flow surface). The mode toggle itself is a
 * [FilterChip] pair mirroring the lane picker's own visual idiom.
 */
@Composable
private fun JellyfinCredentialFields(
    mode: JellyfinCredentialMode,
    onModeChange: (JellyfinCredentialMode) -> Unit,
    /** Edit-only teaching note: `true` when the
     *  row being edited was enrolled through Quick Connect, so the dialog
     *  says so instead of presenting an unexplained mode choice. */
    quickConnectOriginated: Boolean,
    username: String,
    onUsernameChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    submitting: Boolean,
    showFriendlyNameField: Boolean,
    friendlyName: String,
    onFriendlyNameChange: (String) -> Unit,
    fieldColors: androidx.compose.material3.TextFieldColors,
    quickConnectState: QuickConnectUiState,
    quickConnectNote: String?,
    onSubmit: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current

    Text(
        "Jellyfin media servers — sign in with a username and password, or use Quick " +
            "Connect to approve this device from one that is already signed in.",
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    Spacer(Modifier.height(voxDims.spacerSm))
    if (quickConnectOriginated) {
        Text(
            ServersSectionCopy.QUICK_CONNECT_ORIGINATED_NOTE,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        Spacer(Modifier.height(voxDims.spacerSm))
    }

    when (mode) {
        JellyfinCredentialMode.PASSWORD -> {
            OutlinedTextField(
                value = username,
                onValueChange = onUsernameChange,
                label = { Text("Username", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                singleLine = true,
                enabled = !submitting,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(voxDims.spacerSm))
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text("Password", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                singleLine = true,
                enabled = !submitting,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(imeAction = if (showFriendlyNameField) ImeAction.Next else ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            if (showFriendlyNameField) {
                Spacer(Modifier.height(voxDims.spacerSm))
                OutlinedTextField(
                    value = friendlyName,
                    onValueChange = onFriendlyNameChange,
                    label = { Text("Display name (optional)", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            quickConnectNote?.let { note ->
                Spacer(Modifier.height(voxDims.spacerSm))
                Text(note, style = MaterialTheme.typography.bodySmall, color = DimWhite)
            }
            Spacer(Modifier.height(voxDims.spacerSm))
            FilterChip(
                selected = false,
                enabled = !submitting,
                onClick = { onModeChange(JellyfinCredentialMode.QUICK_CONNECT) },
                label = {
                    Text(
                        "Sign in with Quick Connect",
                        style = MaterialTheme.typography.bodySmall,
                        color = WarmWhiteAccent,
                    )
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
        JellyfinCredentialMode.QUICK_CONNECT -> {
            when (quickConnectState) {
                is QuickConnectUiState.Initiating -> Text(
                    "Requesting a Quick Connect code…",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
                is QuickConnectUiState.AwaitingApproval -> {
                    Text(
                        "Enter this code in Jellyfin, under your account's Quick Connect " +
                            "settings, to approve this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        quickConnectState.code,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 4.sp,
                        ),
                        color = WarmWhiteAccent,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        "Waiting for approval…",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                }
                QuickConnectUiState.Idle -> Text(
                    "Requesting a Quick Connect code…",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
            Spacer(Modifier.height(voxDims.spacerSm))
            FilterChip(
                selected = false,
                enabled = true,
                onClick = { onModeChange(JellyfinCredentialMode.PASSWORD) },
                label = {
                    Text(
                        "Use password instead",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
    }
}

/**
 * Co-presented discovery area — always rendered alongside the
 * manual address field for the Jellyfin lane's Add flow, never a
 * spinner-then-reveal. [outcome]'s [DiscoveryPrefillOutcome.Found] candidates
 * are PREFILL ONLY: tapping a row only writes the address into
 * the field via [onSelect]; the confirm round-trip against
 * `/System/Info/Public` and the real ladder negotiation still runs at Submit
 * time exactly as manual entry does — this area never enrolls anything
 * itself.
 *
 * **Third branch.**
 * [DiscoveryPrefillOutcome.CouldNotSearch] renders
 * [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] — the search never reached
 * the network from this device, distinct from [DiscoveryPrefillOutcome.NoneAnswered]'s
 * "left the device, nothing replied" copy below. Manual entry is never
 * blocked by either. This arm also co-renders its own "Search again"
 * button beneath the text — UNCONDITIONALLY: this lane carries
 * no `pinState` and no sibling
 * composable owns a competing fault-scoped retry here, so the collision
 * exclusion that [PlexDiscoveryArea]'s own `CouldNotSearch`
 * arm uses does not apply to this one.
 */
@Composable
private fun JellyfinDiscoveryArea(
    /** `true` while no outcome has landed for this lane yet — derived at the
     *  call site as `!discoveryRan`. See the rationale at
     *  `discoveryRan`'s own declaration in the caller above. */
    searching: Boolean,
    outcome: DiscoveryPrefillOutcome<JellyfinDiscoveryHint>,
    enabled: Boolean,
    /** The address field's current (trimmed) contents — a hint chip renders
     *  `selected` exactly while the field carries ITS address, so tapping a
     *  hint gives visible acknowledgment instead of only silently rewriting
     *  the field. Editing the
     *  field away from the hint's address deselects it truthfully. */
    selectedAddress: String,
    onSelect: (JellyfinDiscoveryHint) -> Unit,
    // A cancel-and-relaunch of [beginJellyfinDiscovery] wired at the call
    // site, same semantics as the Plex PIN lane's own [onRetryPin]. Never
    // invoked while [searching] or on [DiscoveryPrefillOutcome.Found] — see
    // the two render sites below.
    onSearchAgain: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    when {
        searching -> Text(
            "Searching your network for Jellyfin servers…",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        outcome is DiscoveryPrefillOutcome.Found -> Column {
            outcome.candidates.forEach { hint ->
                val chosen = selectedAddress == hint.address
                FilterChip(
                    selected = chosen,
                    enabled = enabled,
                    onClick = { onSelect(hint) },
                    label = {
                        Text(
                            hint.name?.let { "$it — ${hint.address}" } ?: hint.address,
                            style = MaterialTheme.typography.bodySmall,
                            color = WarmWhiteAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize(),
                )
                Spacer(Modifier.height(voxDims.spacerXs))
            }
        }
        outcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {
            Text(
                ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerXs))
            TextButton(onClick = onSearchAgain, enabled = enabled) {
                Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
            }
        }
        else -> Column {
            Text(
                "Servers in some container setups do not announce themselves on the " +
                    "network. Enter the server's address directly.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerXs))
            TextButton(onClick = onSearchAgain, enabled = enabled) {
                Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * One row of the vertical Sign-in method picker (registry.L2 vertical
 * peer-option zone). A trimmed adapt of
 * [com.voxmachinaaudio.player.ui.screens.settings.PolicyOption] — the app's
 * shipped vertical single-choice idiom — minus the two-line description subtitle
 * these options do not carry. The [RadioButton] carries the selection cue (so
 * the label colour is constant, not selection-dependent); the 48dp [Box] pins
 * the tap-target floor (Geometric Canon §5) independent of the RadioButton's
 * enabled-dependent intrinsic size, exactly as PolicyOption does.
 *
 * Note: PolicyOption / CrossfeedSubSection / ArtificersAnnex /
 * this are four independent reinventions of the same shape (a candidate for one
 * shared composable).
 */
@Composable
private fun AuthSchemeOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val view = LocalView.current
    val contentAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onClick()
            }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            RadioButton(
                selected = selected,
                onClick = if (enabled) onClick else null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = WarmWhiteAccent,
                    unselectedColor = DimWhite,
                    disabledSelectedColor = WarmWhiteAccent.copy(alpha = 0.4f),
                    disabledUnselectedColor = DimWhite.copy(alpha = 0.4f),
                ),
            )
        }
        Text(
            // bodyLarge, not bodySmall: in the adopted PolicyOption idiom this
            // label plays the primary *name* role (no description subtitle
            // beside it), so it takes the name register, not the subtitle one.
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = SoftWhite.copy(alpha = contentAlpha),
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

/**
 * Plex's own credential archetype (both vessels, PIN primary).
 * Structural sibling of [JellyfinCredentialFields]
 * (mode toggle as a [FilterChip] pair inside the SAME dialog body, never a
 * separate flow surface), inverted primary: [PlexCredentialMode.PIN] is the
 * mode this composable's caller opens into by default
 * ([initialPlexCredentialMode]), never [PlexCredentialMode.TOKEN_PASTE].
 *
 * **Copy (truthful, elevated register, nominative
 * trademark use only).** States the account dependency plainly
 * ("Plex requires a plex.tv account") and the honest caveat that this lane's
 * availability rides Plex Inc.'s own service, never phrased as an
 * affiliation or endorsement claim.
 */
@Composable
private fun PlexCredentialFields(
    mode: PlexCredentialMode,
    onModeChange: (PlexCredentialMode) -> Unit,
    pinState: PlexPinUiState,
    token: String,
    onTokenChange: (String) -> Unit,
    submitting: Boolean,
    showFriendlyNameField: Boolean,
    friendlyName: String,
    onFriendlyNameChange: (String) -> Unit,
    fieldColors: androidx.compose.material3.TextFieldColors,
    onSubmit: () -> Unit,
    // Re-runs beginPlexPin() in
    // place on the failed arm, PIN mode, no vessel detour.
    onRetryPin: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current

    Text(
        ServersSectionCopy.PLEX_ACCOUNT_TEACHING_NOTE,
        style = MaterialTheme.typography.bodySmall,
        color = DimWhite,
    )
    Spacer(Modifier.height(voxDims.spacerSm))

    when (mode) {
        PlexCredentialMode.PIN -> {
            when (pinState) {
                is PlexPinUiState.Idle, PlexPinUiState.Initiating -> Text(
                    "Requesting a code…",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
                is PlexPinUiState.AwaitingApproval -> {
                    Text(
                        "Enter this code at plex.tv/link, signed in with your Plex " +
                            "account, to approve this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        pinState.code,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 4.sp,
                        ),
                        color = WarmWhiteAccent,
                    )
                    Spacer(Modifier.height(voxDims.spacerSm))
                    Text(
                        "Waiting for approval…",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                }
                // Two truthful, distinct states (not a single conflated TimedOut):
                // an initiate that never landed
                // (network framing, no self-blame) vs a code that expired
                // unapproved (listener-timing framing).
                PlexPinUiState.InitiateFailed -> {
                    ServerStatusRow(
                        "The Engine could not reach plex.tv to request a code. " +
                            "Check your connection, or paste a token instead.",
                    )
                    Spacer(Modifier.height(voxDims.spacerXs))
                    TextButton(onClick = onRetryPin) {
                        Text("Try again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
                    }
                }
                PlexPinUiState.ApprovalExpired -> {
                    ServerStatusRow(
                        "That code expired before it was approved. Paste a token instead, " +
                            "or request a fresh code below.",
                    )
                    Spacer(Modifier.height(voxDims.spacerXs))
                    TextButton(onClick = onRetryPin) {
                        Text("Get a new code", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
                    }
                }
                // A THIRD truthful case: a code WAS shown but a
                // network fault interrupted the wait mid-poll (never framed
                // as "that code expired" — the listener may still be
                // mid-approval when the connection dropped).
                PlexPinUiState.PollInterrupted -> {
                    ServerStatusRow(
                        "The Engine lost its connection while waiting for approval. " +
                            "Check your connection, then request a fresh code, or paste a token instead.",
                    )
                    Spacer(Modifier.height(voxDims.spacerXs))
                    TextButton(onClick = onRetryPin) {
                        Text("Get a new code", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
                    }
                }
                is PlexPinUiState.Approved -> Text(
                    "Approved. Choose an address below, then Sign In.",
                    style = MaterialTheme.typography.bodySmall,
                    color = DimWhite,
                )
            }
            Spacer(Modifier.height(voxDims.spacerSm))
            FilterChip(
                selected = false,
                enabled = true,
                onClick = { onModeChange(PlexCredentialMode.TOKEN_PASTE) },
                label = {
                    Text(
                        "Paste a token instead",
                        style = MaterialTheme.typography.bodySmall,
                        color = DimWhite,
                    )
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
        PlexCredentialMode.TOKEN_PASTE -> {
            OutlinedTextField(
                value = token,
                onValueChange = onTokenChange,
                label = { Text("Plex token", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                singleLine = true,
                enabled = !submitting,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(imeAction = if (showFriendlyNameField) ImeAction.Next else ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            if (showFriendlyNameField) {
                Spacer(Modifier.height(voxDims.spacerSm))
                OutlinedTextField(
                    value = friendlyName,
                    onValueChange = onFriendlyNameChange,
                    label = { Text("Display name (optional)", color = DimWhite, style = MaterialTheme.typography.bodySmall) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = SoftWhite),
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(voxDims.spacerSm))
            FilterChip(
                selected = false,
                enabled = !submitting,
                onClick = { onModeChange(PlexCredentialMode.PIN) },
                label = {
                    Text(
                        "Connect with a code instead",
                        style = MaterialTheme.typography.bodySmall,
                        color = WarmWhiteAccent,
                    )
                },
                modifier = Modifier.minimumInteractiveComponentSize(),
            )
        }
    }
}

/**
 * Co-presented tri-source discovery area: [gdmOutcome]'s
 * [DiscoveryPrefillOutcome.Found] candidates and
 * [accountCandidates] render in the SAME list, ACCOUNT-FIRST (server-owned
 * `/resources`-resolved candidates are a stronger signal than an LAN
 * broadcast reply), never gated on one another (`/resources` is
 * never gated on GDM's own silence). Manual entry is the address field this
 * area renders alongside (never in place of) — discovery never
 * gates enrollment. [onSelect] is PREFILL ONLY, mirroring
 * [JellyfinDiscoveryArea]'s own contract exactly.
 *
 * **Empty-state copy branches on [searching],
 * [gdmOutcome], and [pinState] alone.** [DiscoveryPrefillOutcome.CouldNotSearch]
 * takes priority over every
 * PIN-state line below it — a local fault that kept GDM off the wire is
 * true regardless of PIN state, so it is checked first. Approved-but-zero-
 * candidates says the account itself returned nothing reachable (manual
 * entry remains the answer, not "wait for the code") and is checked next —
 * a listener who already approved a code and then switched to the
 * [PlexCredentialMode.TOKEN_PASTE] vessel still sees the true "your account
 * offers nothing" verdict, not a generic pointer-free line: the caller preserves
 * an [PlexPinUiState.Approved] state across that switch, and a switch to
 * [PlexCredentialMode.TOKEN_PASTE] resets every non-Approved state to
 * [PlexPinUiState.Idle] (the caller's `resetPlexPinStatePreservingApproval`),
 * so under token-paste [pinState] is always either [PlexPinUiState.Idle] or
 * [PlexPinUiState.Approved].
 * **"Approve the code below" renders ONLY when [pinState] is
 * [PlexPinUiState.AwaitingApproval]** — a code is on screen AT ALL only in
 * that one substate, since [PlexCredentialFields] (composed further down
 * the same Column) renders [PlexPinUiState.AwaitingApproval.code] and
 * nothing else for any other [PlexPinUiState] ("below", not "above"). The
 * ONLY-when-AwaitingApproval gate exists because an `else` arm
 * would render this same line, falsely, in five of six
 * [PlexPinUiState] substates that reach it: [PlexPinUiState.Idle],
 * [PlexPinUiState.Initiating], [PlexPinUiState.InitiateFailed],
 * [PlexPinUiState.ApprovalExpired], [PlexPinUiState.PollInterrupted]).
 * Every case with no code on screen to point to — those same five
 * substates, of which only [PlexPinUiState.Idle] is reachable under
 * [PlexCredentialMode.TOKEN_PASTE] (the reset traced above) — falls to
 * the one remaining pointer-free "enter the server's address directly"
 * arm, a single shared string literal.
 */
@Composable
private fun PlexDiscoveryArea(
    /** `true` while no outcome has landed for this lane yet — derived at the
     *  call site as `!plexGdmRan`, same discipline as [JellyfinDiscoveryArea]'s
     *  own `searching` parameter. See the rationale at
     *  `discoveryRan`'s own declaration in the caller above. */
    searching: Boolean,
    gdmOutcome: DiscoveryPrefillOutcome<PlexAddressCandidate>,
    accountCandidates: List<PlexAddressCandidate>,
    enabled: Boolean,
    selectedAddress: String,
    onSelect: (PlexAddressCandidate) -> Unit,
    pinState: PlexPinUiState,
    // A cancel-and-relaunch of [beginPlexGdmDiscovery] (GDM only, never the
    // PIN flow) wired at the call site. Rendered on the account-zero
    // [PlexPinUiState.Approved] arm, [PlexPinUiState.AwaitingApproval], the
    // pointer-free arm's `Idle`/`Initiating` half, AND [CouldNotSearch] —
    // but on [CouldNotSearch] ONLY CONDITIONALLY: unlike the other
    // three arms above, [CouldNotSearch]'s
    // own [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] text is
    // UNCONDITIONAL (a local fault that kept GDM off the wire is true
    // regardless of `pinState`), but this button on that arm obeys the SAME
    // exclusion as the pointer-free arm's own split below. The
    // retry-exclusion rule (read across BOTH arms) excludes
    // `InitiateFailed`/`ApprovalExpired`/`PollInterrupted`, where
    // [PlexCredentialFields] (composed further down the same Column) already
    // renders its own fault-scoped `onRetryPin` — two retry controls
    // answering the same fault would collide.
    onSearchAgain: () -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    // Account candidates first (server-owned, /resources-resolved — a
    // stronger signal than an LAN broadcast reply) then GDM, de-duplicated by
    // address so a server visible on both never renders twice.
    val gdmCandidates = (gdmOutcome as? DiscoveryPrefillOutcome.Found)?.candidates ?: emptyList()
    val seen = mutableSetOf<String>()
    val candidates = (accountCandidates + gdmCandidates).filter { seen.add(it.address) }
    when {
        candidates.isNotEmpty() -> Column {
            candidates.forEach { candidate ->
                val chosen = selectedAddress == candidate.address
                FilterChip(
                    selected = chosen,
                    enabled = enabled,
                    onClick = { onSelect(candidate) },
                    label = {
                        // Badge text: plain terms (no protocol acronym) naming which discovery
                        // source named this candidate (GDM's LAN broadcast vs the
                        // account's /resources answer), and the badge is
                        // a FIXED trailing element outside the ellipsis-
                        // truncated span — it must never be the first
                        // casualty of truncation on a long label/address.
                        val sourceBadge = when (candidate.source) {
                            PlexAddressCandidateSource.GDM -> " (local network)"
                            PlexAddressCandidateSource.ACCOUNT -> " (Plex account)"
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${candidate.label} — ${candidate.address}",
                                style = MaterialTheme.typography.bodySmall,
                                color = WarmWhiteAccent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                sourceBadge,
                                style = MaterialTheme.typography.bodySmall,
                                color = WarmWhiteAccent,
                                maxLines = 1,
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize(),
                )
                Spacer(Modifier.height(voxDims.spacerXs))
            }
        }
        searching -> Text(
            "Searching your network for Plex Media Servers…",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
        // A local fault that kept
        // GDM off the wire; true regardless of PIN state, so it is checked
        // ahead of every PIN-state-dependent branch below. The text
        // above stays unconditional (the local GDM fault is true regardless
        // of pinState), but the "Search again" BUTTON below obeys the
        // SAME pinState exclusion the split else/Idle||Initiating arms
        // further down this Column already use: PlexCredentialFields
        // (composed further down this same Column) already renders its own
        // fault-scoped onRetryPin under InitiateFailed/ApprovalExpired/
        // PollInterrupted — a second accent retry control here would answer
        // the same fault and collide with it, exactly the two-control
        // collision to prevent. Under every other pinState
        // (Idle/Initiating/Approved/AwaitingApproval) the button renders.
        gdmOutcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {
            Text(
                ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH,
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            if (pinState != PlexPinUiState.InitiateFailed &&
                pinState != PlexPinUiState.ApprovalExpired &&
                pinState != PlexPinUiState.PollInterrupted
            ) {
                Spacer(Modifier.height(voxDims.spacerXs))
                TextButton(onClick = onSearchAgain, enabled = enabled) {
                    Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        // The account itself answered but named nothing reachable;
        // waiting is not the remedy here, manual entry is. Checked ahead of
        // the PIN-substate branches below.
        // An Approved pinState survives a switch to
        // TOKEN_PASTE, and this true verdict must survive with it
        // rather than being masked by the pointer-free line below.
        // "Search again" here re-runs GDM only (the account
        // already answered; nothing to retry on the PIN side).
        pinState is PlexPinUiState.Approved -> Column {
            Text(
                "Your Plex account offers no server this app can reach. Enter the " +
                    "server's address directly.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerXs))
            TextButton(onClick = onSearchAgain, enabled = enabled) {
                Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
            }
        }
        // A code IS actually on screen only in this one substate
        // ([PlexCredentialFields], composed further down this Column, renders
        // [PlexPinUiState.AwaitingApproval.code] and nothing else) -- the
        // pointer line is lawful ONLY here (an `else` arm would render this
        // same line,
        // falsely, in five of six substates that reach it -- see the class
        // KDoc above for the full substate enumeration).
        // "Search again" re-runs GDM here too; the code above still awaits
        // its own approval independently, untouched by a GDM re-probe.
        pinState is PlexPinUiState.AwaitingApproval -> Column {
            Text(
                "Nothing on your network has answered. Approve the code below to check your Plex " +
                    "account, or enter the server's address directly.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerXs))
            TextButton(onClick = onSearchAgain, enabled = enabled) {
                Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
            }
        }
        // The five pre-approval PIN substates split on whether
        // [PlexCredentialFields] (further
        // down this Column) already renders its OWN fault-scoped `onRetryPin`
        // for that substate. `InitiateFailed`/`ApprovalExpired`/
        // `PollInterrupted` do -- rendering "Search again" here too would put
        // two retry controls answering the same fault side by side, so this
        // line stays BARE for those three. `Idle`/
        // `Initiating` carry no such retry below (nothing has failed yet --
        // a code mint is either about to start or already in flight), so
        // "Search again" belongs here instead, re-running GDM discovery. A
        // listener under token-paste reaches the `Idle`/`Initiating` half
        // only as `Idle` (a switch to that vessel resets every non-Approved
        // state).
        pinState == PlexPinUiState.Idle || pinState == PlexPinUiState.Initiating -> Column {
            Text(
                "Nothing on your network has answered. Enter the server's address directly.",
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
            Spacer(Modifier.height(voxDims.spacerXs))
            TextButton(onClick = onSearchAgain, enabled = enabled) {
                Text("Search again", color = WarmWhiteAccent, style = MaterialTheme.typography.bodySmall)
            }
        }
        // The three fault substates this arm's KDoc names above --
        // `InitiateFailed`/`ApprovalExpired`/`PollInterrupted` -- render the
        // pointer-free line BARE; [PlexCredentialFields]'s own `onRetryPin`
        // is the one retry control for these.
        else -> Text(
            "Nothing on your network has answered. Enter the server's address directly.",
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }
}
