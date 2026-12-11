---
name: Library Layer Sub-Charter
description: Governing doctrine for Library-layer concerns — playlist persistence, Library view dedup, and the resolver fallthrough register. Carves Library concerns from engine concerns. Houses laws L1 (Playlist Entries Are User-Authored Facts), L2 (Identity-Key Composite Delimiters) and L3 (Albums group by what the tags witness).
type: project
---

## SUB-CHARTER — The Library Layer of Vox Machina Secundus
### Governing Doctrine for Library Persistence, View Dedup, and Resolver Fallthrough

**Law tier:** Open to amendment, except clauses marked Foundational

### PREAMBLE

The engine charter (`charter.md`) governs the audio path — ingress, policy,
transformation, transport, sessions, coordinators, workflows, the platform
edge. The diagnostic surface charter (`diagnostic_surface_charter.md`)
governs observability of engine state. The queue charter (`queue_charter.md`)
governs the ordering layer between user intent and engine sessions.

**This sub-charter governs everything between the Listener's stored data
and the queue.** It binds three registers:

1. **Library view** — what the Listener sees when browsing songs, albums,
   artists, folders, and search.
2. **Playback resolver fallthrough** — how a playlist entry pointing at a
   physically-deleted file is rescued without rewriting the playlist.
3. **Playlist persistence** — the storage and modification of the
   Listener's authored playlist data, which is sacred.

Library-layer doctrine names what the engine charter cannot, because the
engine never owns the Listener's playlists. The Listener owns those.

---

### I. PURPOSE

- **Carve Library concerns from engine concerns.** Engine charter laws
  (`charter.A1`–`charter.G3`, `charter.PE1`) bind the audio path; engine
  doctrine does not extend to playlist-persistence semantics or Library
  view dedup. This sub-charter prevents Library concerns from leaking
  into engine charter amendments.
- **Codify the three-register design.** View dedup, resolver fallthrough,
  and playlist persistence are independent doctrines with independent
  invariants, and this sub-charter keeps them from being conflated.
- **House Library-layer laws** with their own namespace prefix `library`
  to avoid namespace collision with `queue.L1`–`queue.L3` in the queue
  charter.

### II. DOCTRINAL FOUNDATION — THE THREE REGISTERS

The Library layer treats logical-song groupings, playback dispatch, and
playlist storage in **three distinct registers**, each with its own
permission to mutate user-visible state.

#### II.1 — Library View

**Deduplicated by default once the dedup pass has run.** The Listener
sees one row per logical song across every Library-derived surface (main
list, albums, artists, folder tree, search, detail screens). A toggle
reveals the underlying physical copies for power users.

The view register may aggressively present the *canonical* copy of a
logical group — this is presentation, not persistence; no user data is
mutated.

#### II.2 — Playback Resolver Fallthrough

**The resolver gracefully falls through on dead-file playback.** If a
playlist entry points at a physical file that has been deleted but the
logical group has a surviving copy, the surviving copy plays.

**Silent fallthrough is permitted here because it preserves the
Listener's *intent* (play this song) over the byte-identical reference,
AND the substitution is surfaced in the diagnostic export — `diag.X1`
makes it observable, which is what makes it lawful.** A substitution
that the diagnostic export did not surface would be silent rewriting and
would violate `library.L1`.

#### II.3 — Playlist Persistence

**The Engine never silently rewrites the Listener's playlists.**
Existing entries are sacrosanct. Duplicates already in playlists persist
unless the user explicitly removes them. New duplicates are prevented at
add-time via explicit prompt with three actions
(Skip Duplicates / Add All Anyway / Cancel; default Cancel). Manual
per-playlist cleanup is offered with preview via the playlist's top-right
dropdown — user explicitly drives, user sees what will change, user must
tap Apply.

This register is governed by **`library.L1`** below.

**A folder-rooted playlist keeps its rule as the Listener's data; its tracks
are a view.** A folder-rooted playlist stores
only its rule: the folder, the subfolder choice, the name and, once the
Listener has reordered it, the order, held as path keys. The rule is the
Listener's playlist data in this register, and the Engine never silently
removes or rewrites it. Its tracks are a derived physical view, read from
the physical library and never persisted as membership, as the folder
browser shows physical files.

`library.L1`
does not reach the rule by its letter, since neither the rule nor its order
is a `Playlist.entries` entry; a rename, the subfolder toggle and a delete
are direct Listener actions on the rule and need no preview. The Engine
writes the order only on the Listener's own drag, the "direct consequence
of the user's own ... reorder action" of `library.L1`(b). A track newly in
the folder joins at the end, and the place of a track that has left is
remembered, so no key is ever silently reordered or removed. A copy kept
from a folder-rooted playlist is an ordinary playlist, and `library.L1`
applies to it in full: the add-time dedupe prompt, then `importPlaylist`.

The order of the Listener's playlist cards, the manual and the folder-rooted
alike, is written like track order only on the Listener's own drag, never
of the Engine's own accord.

### III. LAWS

- **`library.L1` — Playlist Entries Are User-Authored Facts (Foundational).** The Engine
  may not silently remove, replace, reorder, or rewrite any user-authored
  playlist entry. Any operation that modifies a playlist entry must be
  either:

  **(a)** explicitly initiated by the user at the time of modification
  with a preview of the change AND explicit consent (a prompt-then-proceed
  flow where the user taps an Add/Apply/Confirm action), OR

  **(b)** a direct consequence of the user's own remove/reorder action
  via the UI.

  **The prompt-then-proceed pattern (e.g., the add-time
  dedupe prompt) is explicitly lawful under (a)** — a user who taps "Add
  Anyway" or "Skip Duplicates" has consented to the resulting persisted
  state.

  Graceful-fallback resolver substitution at playback time (per §II.2) is
  **NOT** a playlist modification — the persisted entry is unchanged;
  only the physical file dispatched to the engine differs, and the
  substitution is recorded in the diagnostic export.

  This clause binds the playlist persistence layer (§II.3); it does not
  govern the Library view (§II.1), the playback resolver (§II.2), or the
  diagnostic surface (governed by `diagnostic_surface_charter.md`).

  **Enforcement:** structural — every persistence write of a
  `Playlist.entries` mutation must originate from a user-driven UI action
  whose surface presented either (a) a preview-then-Apply flow or (b) a
  direct remove/reorder gesture. A grep pattern enforces no future code
  path bypasses the gated entry points (`addSongsToPlaylistWithDedupePrompt`
  and `importPlaylist` are the only authorized writers of additions; M3U import is
  out-of-scope of the dedupe prompt by declared exception, with imported duplicates surfaced only via per-playlist
  Clean Up Duplicates). This clause binds `PlaylistRepository.addSongs` / equivalent: every direct caller outside `addSongsToPlaylistWithDedupePrompt` and `importPlaylist` is a forbidden silent rewrite. The direct remove and reorder gestures of (b), and a rename, are lawful direct calls of `removeSong` / `reorderEntries` / `moveResolvedAtomic` / `renamePlaylist` / equivalent.

- **`library.L2` — Identity-Key Composite Delimiters.** Composite identity
  keys (e.g. album/artist pairs; analogous composites as future changes
  introduce them) use **U+001F (ASCII Unit Separator)** as the inter-field
  delimiter. Rationale: no codec-path string survives trim with U+001F
  embedded; printable-space delimiters are boundary-ambiguous and MUST
  NOT be used for identity keys.

- **`library.L3` — Albums group by what the tags witness.** A blank tag is the absence of a witness, and the Engine does not invent one. An album's discriminator is the track's own first non-blank of album MusicBrainz id, barcode, media, version and catalog number, otherwise empty; there is no blank-fill and no cohort-wide fold, and a fully untagged album still groups whole because every track is equally empty. If inconsistent tagging fractures a listener's album, that is a tag problem and not the Engine's. Grouping by title alone and falling back to the parent folder when the album artist is blank are both refused, as inference on identity.

### IV. ACCEPTANCE CRITERIA

A change is library-layer-compliant when:

1. **Three-register separation honored.** No code path conflates view
   dedup, resolver fallthrough, and playlist persistence. In particular:
   the canonical-copy projection is a presentation operation on
   `librarySongsLogical`; the resolver substitution is a dispatch
   operation on `OneFilePlaybackRequest`; playlist mutations only happen
   under (a)/(b) of `library.L1`.
2. **`library.L1` (a)/(b) coverage.** Every persistence write to
   `Playlist.entries` is traced to either a preview-then-Apply gesture or
   a direct user remove/reorder. M3U import is the declared exception
   surfaced only via per-playlist cleanup.
3. **Resolver substitution observable.** Every playback-time substitution
   appears in the `[LIBRARY]` section of the diagnostic export per
   `diag.X1`. No silent fallthrough.
4. **Library view ≠ playlist persistence.** Toggling Show/Hide Duplicates
   in the Library does NOT mutate any playlist. Per-playlist Clean Up
   Duplicates is the only path that rewrites a playlist, and it ALWAYS
   shows a preview before Apply.

### V. EVOLUTION

Future Library-layer laws may join `library.L1`, `library.L2` and `library.L3` here.
Numerals are assigned at the time a law is codified, not reserved by
speculation. Examples currently under no active change:

- A future law governing M3U import dedup-at-import-time (currently
  out-of-scope) would belong here.
- A future law binding the Listener's "Recently Played" history (if
  ever implemented) to the same `library.L1` consent pattern would
  belong here.

Charter amendments to this sub-charter follow the same protocol as
`diagnostic_surface_charter.md`: scope-justified, citation-pinned,
laws_compendium.md indexed.
