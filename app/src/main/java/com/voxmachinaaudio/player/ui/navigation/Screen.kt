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

package com.voxmachinaaudio.player.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Top-level navigation tabs. Each tab owns its own NavController. The shell keys each tab's
 * SaveableStateHolder entry by the tab's [name] (`tabStateKey` in MainActivity.kt),
 * never by the constant itself: `Enum.hashCode()` is a per-process identity hash,
 * and a key above saveable state must hash by value.
 *
 * Adding new values is safe. Reordering is safe (the key is the name, not the
 * ordinal). Renaming or removing a value orphans any saved state filed under the
 * old name, and requires coordinated migration of any persisted state referencing
 * that tab.
 */
public enum class NavTab { Library, Settings, Playlists }

/**
 * Shell-level overlay state for surfaces that float above all tabs.
 * NowPlaying and Dsp are not NavController destinations; they live as branches of this sealed class, rendered via AnimatedContent.
 */
public sealed class ShellOverlay : java.io.Serializable {
    public data object None : ShellOverlay()
    public data object NowPlaying : ShellOverlay()
    public data object Dsp : ShellOverlay()
}

/**
 * Navigation destinations. 5-tab bottom bar.
 */
sealed class Screen(
    val route: String,
    val label: String,
    val icon: ImageVector,
    val enabled: Boolean = true,
) {
    data object Library : Screen("library", "Library", Icons.Filled.LibraryMusic)
    data object NowPlaying : Screen("now_playing", "Player", Icons.Filled.MusicNote)
    data object Playlists : Screen("playlists", "Playlists", Icons.Filled.PlaylistPlay)
    data object PlaylistDetail : Screen("playlist_detail/{id}", "Playlist", Icons.Filled.PlaylistPlay)

    /**
     * A folder playlist's detail page: `rooted_detail/{id}`, `{id}` the rule's
     * id. A destination of the Playlists NavHost only, like [PlaylistDetail] and the Augury detail.
     */
    data object RootedDetail : Screen("rooted_detail/{id}", "Playlist", Icons.Filled.PlaylistPlay)
    data object Dsp : Screen("dsp", "DSP", Icons.Filled.Equalizer)
    data object Settings : Screen("settings", "Settings", Icons.Filled.Settings)
    data object AdvancedDiagnostics : Screen("diagnostics", "Diagnostics", Icons.Filled.Settings)

    /**
     * The Artificer's Annex — power-user tinkering bench promoted from the
     * RITES OF THE FORGE section of Advanced Diagnostics.
     */
    data object ArtificersAnnex : Screen("artificers_annex", "The Artificer's Annex", Icons.Filled.Settings)
    data object Licenses : Screen("licenses", "Licenses", Icons.Filled.Settings)
    data object PrivacyPolicy : Screen("privacy_policy", "Privacy Policy", Icons.Filled.Settings)
    data object Permissions : Screen("permissions", "Permissions", Icons.Filled.Settings)
    data object Codex : Screen("codex", "Codex", Icons.Filled.Settings)

    /**
     * Codex Heretika — the second, earned codex. Always reachable from Settings ABOUT
     * (the dais door is always findable); content is gated by [HeretikaGates] at render time.
     */
    data object Heretika : Screen("heretika", "Codex Heretika", Icons.Filled.Settings)

    // Sub-screen — icon is constructor-required placeholder; never displayed
    // (sub-screens are not bottom-nav items).
    data object ForgeConnect : Screen("forge_connect", "Connect with the Forge", Icons.Filled.Settings)

    /**
     * Sanctum Anamnesium — hidden interior surface, unlocked via 10-tap rite
     * on the Vox logo in Settings.
     *
     * Optional nav argument `showWelcome` (Boolean, default false):
     * - `true`  — navigated from the unlock path (tap-10 first-time); the
     *   welcome AlertDialog fades in ~400ms after the Sanctum composes.
     * - `false` — subsequent silent entries; no dialog, no ceremony.
     *
     * Route: `"sanctum"` (no arg) or `"sanctum?showWelcome=true"`.
     */
    data object Sanctum : Screen("sanctum?showWelcome={showWelcome}", "Sanctum Anamnesium", Icons.Filled.Settings) {
        /** Route base used for silent re-entry (no dialog). */
        const val ROUTE_SILENT: String = "sanctum"
        /** Route used on the unlock path — triggers welcome dialog. */
        const val ROUTE_WELCOME: String = "sanctum?showWelcome=true"
        /** Argument name referenced by NavHost composable declaration. */
        const val ARG_SHOW_WELCOME: String = "showWelcome"
    }
    /**
     * Augury card detail screen — tap-through from the SMART tab.
     *
     * Route arguments:
     *  - [ARG_SLUG]: the card slug (from [com.voxmachinaaudio.player.data.rediscovery.AuguryShelfSlugs]).
     *  - [ARG_DAY_KEY]: the ISO-8601 date string of the materialization (e.g. "2026-05-31").
     */
    data object AuguryDetail : Screen(
        "augury_detail/{slug}/{dayKey}?title={title}",
        "Augury",
        Icons.Filled.PlaylistPlay,
    ) {
        const val ARG_SLUG: String = "slug"
        const val ARG_DAY_KEY: String = "dayKey"
        const val ARG_TITLE: String = "title"

        /**
         * Build a navigation route for the given slug, dayKey, and optional resolved title.
         *
         * The title is the shelf-VM-resolved string (e.g. "Late Night Lo-Fi" rather than the
         * slug-formatted "Chunk Vibe"). Passed via optional query param so detail VM receives
         * the same string the shelf VM emitted, sidestepping nav-arg-only title-reconstruction
         * which fell back to slug.replace("_", " ").titleCase() and lost vibe-derived names.
         * The detail VM still re-resolves from the materialization row when available; this
         * arg is the fallback so debug stub-cards (no materialization) still match.
         */
        fun route(slug: String, dayKey: String, title: String? = null): String {
            val base = "augury_detail/$slug/$dayKey"
            return if (title.isNullOrBlank()) {
                base
            } else {
                val encoded = java.net.URLEncoder.encode(title, "UTF-8")
                "$base?title=$encoded"
            }
        }
    }

    /**
     * Artist detail screen — facet-parameterized:
     * optional `facet` query arg (default `"artist"`) selects the raw-artist vs
     * album-artist drill-in predicate; see [ARG_FACET] and `ArtistDetailRoute` in
     * `MainActivity.kt`, per the `AuguryDetail` optional-nav-arg precedent above.
     */
    data object ArtistDetail : Screen("artist_detail/{artistName}?facet={facet}", "Artist", Icons.Filled.LibraryMusic) {
        const val ARG_FACET: String = "facet"
    }
    data object AlbumDetail : Screen("album_detail/{albumId}", "Album", Icons.Filled.LibraryMusic)
    data object ManageDuplicates : Screen("manage_duplicates", "Manage Duplicates", Icons.Filled.LibraryMusic)
    data object LibraryRoots : Screen("library_roots", "Library Roots", Icons.Filled.Folder)
    data object Legal : Screen("legal", "Legal", Icons.Filled.Settings)
    data object LibraryManagement : Screen("library_management", "Library Management", Icons.Filled.Settings)

    /**
     * The Text Contrast accessibility
     * subpage. Mirrors the [LibraryManagement] two-hop nav pattern: Settings →
     * DISPLAY → Text Contrast ›. Hosts the 5-stop contrast slider + the
     * tier exemplar. Presentation-layer only; OS-decoupled.
     */
    data object TextContrast : Screen("text_contrast", "Text Contrast", Icons.Filled.Settings)

    /**
     * The enrichment review queue page. Mirrors the [LibraryManagement] two-hop nav pattern:
     * Settings → LIBRARY → [MetadataArtwork] (hosts the
     * consent/enable placeholder + [RecentUpdates]) → [ReviewQueue] ›.
     */
    data object MetadataArtwork : Screen("metadata_artwork", "Metadata & Artwork", Icons.Filled.Settings)

    /**
     * The "hub refactor." [MetadataArtwork] is a HUB with two source-option spokes:
     * [AcoustIdSettings] and [DiscogsSettings].
     */
    data object AcoustIdSettings : Screen("acoustid_settings", "AcoustID", Icons.Filled.Settings)

    /** The Discogs spoke. Mirrors
     *  [AcoustIdSettings]'s own one-hop-below-the-hub nav shape. */
    data object DiscogsSettings : Screen("discogs_settings", "Discogs", Icons.Filled.Settings)

    /** The Discogs review queue,
     *  reached from [DiscogsSettings]'s own entry row. Separate from
     *  [ReviewQueue] (AcoustID's own).
     *   */
    data object DiscogsReviewQueue : Screen(
        "discogs_review_queue",
        com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.REVIEW_QUEUE_ENTRY_TITLE,
        Icons.Filled.Settings,
    )

    /** The Discogs
     *  folder-scope picker, reached from [DiscogsSettings]'s own entry row.
     *  Mirrors [FingerprintScope]'s own one-hop-below-its-spoke nav shape;
     *  a SEPARATE route since it is backed by a separate exclusion table
     *  (`excluded_discogs_folders`, never `excluded_fingerprint_folders`). */
    data object DiscogsFolderScope : Screen(
        "discogs_folder_scope",
        com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.FOLDER_SCOPE_ENTRY_ROW_TITLE,
        Icons.Filled.Folder,
    )

    /**
     * Full-parity build — [DiscogsReviewQueue]'s own master→detail drill-in,
     * mirroring [ReviewQueueDetail]'s route shape exactly (a separate route since it is
     * backed by a separate ViewModel/table family). **A two-pane
     * tablet variant IS built** — `MainActivity.kt`'s
     * `DiscogsReviewDetailRoute` re-checks the window width and, on a
     * two-pane-qualifying width, adopts this song into the shared VM
     * selection and pops back to `DiscogsReviewQueue`'s own pane host rather
     * than pushing this destination, mirroring `ReviewQueueDetailRoute`'s
     * own rotation-adopt shape exactly.
     */
    data object DiscogsReviewDetail : Screen(
        "discogs_review_detail/{songId}",
        com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.REVIEW_QUEUE_ENTRY_TITLE,
        Icons.Filled.Settings,
    ) {
        const val ARG_SONG_ID: String = "songId"
        fun route(songId: Long): String = "discogs_review_detail/$songId"
    }

    /**
     * The dedicated home for the library-wide loudness machinery (acquisition, coverage,
     * full-speed, backup/restore/export), split out of [LibraryManagement].
     * Mirrors the [MetadataArtwork] two-hop nav pattern: Settings → LIBRARY →
     * Library Management → [LoudnessManagement].
     */
    data object LoudnessManagement : Screen("loudness_management", "Loudness Measurement", Icons.Filled.Settings)
    // References the canonical copy constant
    // (com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.ENTRY_ROW_TITLE)
    // rather than a duplicate "Review song info" literal drifting from it.
    data object ReviewQueue : Screen(
        "enrichment_review_queue",
        com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.ENTRY_ROW_TITLE,
        Icons.Filled.Settings,
    )

    /**
     * Verdict Detail (per-song review) — Takes
     * the song id as a path arg; [route] builds a concrete destination.
     */
    data object ReviewQueueDetail : Screen(
        "enrichment_review_detail/{songId}",
        // Canonical copy constant, not a duplicate literal (mirrors [ReviewQueue]).
        com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.ENTRY_ROW_TITLE,
        Icons.Filled.Settings,
    ) {
        const val ARG_SONG_ID: String = "songId"
        fun route(songId: Long): String = "enrichment_review_detail/$songId"
    }
    data object RecentUpdates : Screen("enrichment_recent_updates", "Recent Updates", Icons.Filled.Settings)

    /**
     * Fingerprint folder-scope picker.
     * Mirrors the [MetadataArtwork] two-hop nav pattern: Settings → LIBRARY →
     * Metadata & Artwork → [FingerprintScope] ›, one level below the
     * fingerprint (local compute) toggle it refines.
     */
    data object FingerprintScope : Screen("fingerprint_scope", "Choose which folders", Icons.Filled.Folder)

    /**
     * The "Contribute to AcoustID"
     * surface. Mirrors the [MetadataArtwork] two-hop nav pattern: Settings →
     * LIBRARY → Metadata & Artwork → [AcoustIdSubmission] ›, reachable only
     * while `submissionConsentEnabled` (OS-INV-2) is on.
     */
    data object AcoustIdSubmission : Screen(
        "acoustid_submission",
        com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionCopy.CONTRIBUTE_ENTRY_ROW_TITLE,
        Icons.Filled.Settings,
    )

    /**
     * ContentDirectory browse screen — entered from the Library's Streaming sub-tab.
     * NOT in [bottomNavItems]; navigated INTO via NavController.
     * Route args: serverId (String), containerId (String).
     *
     * Route: "content_directory_browse/{serverId}/{containerId}"
     * The Library tab highlight guard in VoxBottomBar includes this prefix: the user is still
     * "inside Library" when browsing a network server.
     */
    data object ContentDirectoryBrowse : Screen(
        "content_directory_browse/{serverId}/{containerId}",
        "Network Browse",
        Icons.Filled.LibraryMusic,
    )

    companion object {
        val bottomNavItems = listOf(Library, Dsp, NowPlaying, Playlists, Settings)
    }
}
