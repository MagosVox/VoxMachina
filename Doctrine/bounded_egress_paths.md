# Bounded Egress Paths — Application-Layer Network Doctrine

**Law tier:** Open to amendment, except clauses marked Foundational

**Scope:** Every application-layer network egress path in the Vox Machina codebase. This entry is law for any code that transmits data from the device to an external endpoint. Deviating from it requires an explicit amendment. Silent addition of an unratified egress path is doctrinal violation.

---

## I. The Permitted Paths

Vox Machina carries exactly six application-layer egress paths. All are listener-initiated. All are narrowly scoped. None is surveillance.

### Path I — The Scrobble Tithe (opt-in) (Foundational)

**What it transmits:** Track metadata — title, artist, album — to a listener-configured third-party service (Last.fm or ListenBrainz). Transmitted as the track is played.

**What it does not transmit:** Device identity, listener account credential, listener fingerprint, location, or any data outside the track metadata payload. Vox Machina does not receive the submission or retain it after dispatch.

**Listener authorization:** Requires explicit account configuration in Settings. Disabled by default. The listener activates the path by connecting their account; the path is dormant until that act.

**Implementation:** `ListenBrainzApiClient.kt` / `LastFmApiClient.kt` / `ScrobbleSubmissionWorker.kt`.

---

### Path II — The Witnessing (opt-in) (Foundational)

**What it transmits:** The DAC's device name as the Engine names it; its USB vendor ID and product ID (numerical hardware identity); the silicon descriptor the Engine has scanned — interfaces, sample rates, bit depths, sync types, format classes — as public alternate-setting slices; and a per-delivery ephemeral nonce (UUIDv4, no identifying value, 7-day TTL). Wire format is versioned (`"v": 1`).

**What it does not transmit:** Listener identity, IP address (not stored or correlated at application layer), account credentials, listening history, device fingerprint beyond the DAC's own hardware descriptor, any iSerial / serial-number-class string, and **nothing about the host phone or Android device the DAC is connected to** — no host model, no Android version, no manufacturer, no fingerprint of the device that holds Vox Machina. The descriptor is silicon truth: it identifies the hardware at the other end of the USB cable, not the listener and not the device that runs Vox.

**Listener authorization:** Triggered exclusively by the listener tapping the warm-white pulsing ◈ glyph on the Settings Output device row, then confirming with "Attest" in the dialog. The attestation executes once per DAC identity; the glyph withdraws after successful commit. No implicit transmission occurs.

**Implementation:** `WitnessViewModel.kt` / `WitnessWorker.kt` / `WitnessedModelsStore.kt` → `voxmachina.audio/functions/witness.ts` → Cloudflare D1 `vox_concordance`.

---

### Path III — The Attested Identity (opt-in, consent-gated) (Foundational)

**What it transmits:** (1) A Chromaprint acoustic fingerprint of a track's AUDIO — a hash, not the audio itself — to AcoustID's lookup endpoint, to identify the recording. (2) Recording/release metadata queries to MusicBrainz, keyed by the identifiers AcoustID returns. (3) Album-art image requests to the Cover Art Archive, which 307-redirects the actual image bytes to the Internet Archive's CDN.

**Host surface (the complete egress set for this path):**
- The AcoustID lookup host (`api.acoustid.org`) — **`/v2/lookup` for THIS path.** This read-only enrichment path never constructs `/v2/submit`; the enrichment-lookup consent alone never reaches a write endpoint. `/v2/submit` (and `/v2/submission_status`) are the separately-consented public-contribution surface of **Path IV** below — submit writes a permanent, public, account-attributed fingerprint↔MBID record and is a materially different privacy/legal act than a read, gated by its own contribution consent. *(The prior absolute prohibition here — "`/v2/submit` MUST NOT be constructed under any code path," with a named test asserting it — is superseded by Path IV's ratification, 2026-08-07. The named test `AcoustIdNoSubmitSourceGrepTest` was NARROWED, not repealed: it now asserts the `network` package stays submit-free and that `/v2/submit` is confined to the `data/enrichment/submission/` package — the package-isolation invariant that survives under Path IV.)*
- The MusicBrainz host (`musicbrainz.org`) — MB-compliant User-Agent, strict min-interval rate limiting.
- The Cover Art Archive / Internet Archive family — `coverartarchive.org` plus the redirect target family `archive.org` and **any `*.archive.org` subdomain** (broadened from the prior `*.us.archive.org`-only enumeration, which failed closed on the regional datanode family `dn*****.ca.archive.org` the IA CDN began redirecting to in the field). This redirect leg is **redirect-only, GET-only, no credentials or cookies forwarded**. The client disables automatic redirect-following and allowlist-checks the `Location` header of **every hop** against this host family — the IA CDN now uses a **multi-hop chain** (`coverartarchive.org` 307 → `archive.org/download/...` 302 → `dn*****.ca.archive.org` 200), followed to a bounded hop ceiling — and `Content-Type` on the terminal response MUST be `image/*` or the fetch fails closed (never cached as art). The image-Content-Type fail-closed plus the GET-only/no-credentials posture, not the per-shard host enumeration, are the load-bearing protection.

**What it does not transmit:** Listener identity, device identifier, account credential, IP-correlatable identity at the application layer, listening history, or any data beyond the audio fingerprint / metadata query / art fetch described above. The fingerprint identifies the RECORDING, not the listener.

**Listener authorization:** Disabled by DEFAULT-DENY. Two independent gates, both required: (a) a persisted local compute toggle (`enrichment-enabled`) gating the on-device fingerprint computation itself; (b) a persisted network-egress consent flag, written true only by explicit onboarding consent or an equivalent settings toggle — never bundled with any other consent. No `ENRICHMENT_FETCH` work (fingerprint upload, lookup, MB query, art fetch) is admitted while the network-egress flag is false, including the single-track manual "tap-to-enrich" entry point, which routes through the same admission gate rather than firing egress or silently no-op'ing.

**Rate-limiting discipline:** Per-host limits are honored as a single process-wide serialization primitive — one monotonic-clock gate per host that all concurrently-admitted workers funnel through — so that album-cluster fan-out cannot self-inflict a 503 storm against a host observing a stricter per-request budget. **The per-host `minIntervalMs` is a FLOOR, not the whole spacing story:** on each 429/503/`Retry-After` AND on each non-429 *transient* failure — 5xx≠503, connection/read timeout, IOException, RuntimeException (via `recordTransientDistress`; 4xx content-negatives excluded) — the effective steady-state interval widens multiplicatively (AIMD, ×2 per distress, capped ≪ the pass wall-clock budget) and decays back to the floor over a minutes-scale half-life once contention clears. Only the 429/503 leg also writes the hard `suspendedUntilMs` deadline; the non-429 transient leg widens pacing only — an uncoordinated fair-share governor that paces below the boundary, never a terminal. The single-monotonic-gate-per-host claim above is unchanged; only the enforced interval is now adaptive above the floor.

**Implementation:** `AcoustIdApiClient` / `MusicBrainzApiClient` / `CoverArtArchiveClient` (host-surface clients), `EnrichmentFetchWorker` (WorkManager shell) → `EnrichmentFetchPass` (producer core), gated by `EnrichmentFetchAdmission` (the default-deny consent choke-point, ¶ "Listener authorization"), paced by `EnrichmentBackoff` (the self-widening per-row retry backoff; its former attempt/age *ceiling* was removed — operational failures now retry indefinitely while consent is alive, never manufacturing a false terminal), and `EnrichmentHostRateLimiter` + `EnrichmentFetchCache` (the process-wide per-host serialization + album-cluster dedup, ¶ "Rate-limiting discipline"). Admission is additionally subordinate to the shared `ScanGovernor` (`ScanWorkClass.ENRICHMENT_FETCH`) for thermal and assay-in-flight deferral, unconditionally and identically to every other scan work-class. **Battery deferral is the one deliberate divergence: `ENRICHMENT_FETCH` is EXEMPT from Battery-Saver / low-battery halt** — a fetch pass is a handful of lightweight HTTP metadata lookups (bounded by `EnrichmentHostRateLimiter`), not the whole-file audio decode that the battery gate exists to defer; deferring cheap egress under Battery Saver bought nothing but a stalled, slow-to-converge library. Thermal-ceiling and assay-in-flight deferral remain unconditional for fetch (a hot device is still protected). This carve-out is scoped to `ENRICHMENT_FETCH` alone; `BACKFILL`, `QUEUE_SCAN`, and `ENRICHMENT_FINGERPRINT` remain fully battery-governed.

---

### Path IV — The Offered Signature (opt-in, consent-gated, public contribution) (Foundational)

*The path is shipped and consent-gated: contribution consent defaults to DENY, and nothing is transmitted without it.*

**What it transmits:** To AcoustID's `/v2/submit` endpoint, for each fingerprint the listener explicitly elects to contribute: (1) the Chromaprint acoustic fingerprint of the track's AUDIO and its duration — the same hash computed for the Path III lookup, not the audio itself; (2) the track's title, artist, and album, when present in its tags; (3) the listener's OWN AcoustID API key (the `user` parameter), which attributes the contribution to the listener's own AcoustID account; (4) the application's registered client key (the `client` parameter), which AcoustID's two-key protocol requires to identify the submitting application — and the application version string (`clientversion`), an OPTIONAL field AcoustID does not require, sent as a good-citizen courtesy for their contributor statistics. To AcoustID's `/v2/submission_status` endpoint: the submission identifiers `/v2/submit` returns, polled to resolve each contribution's status (`pending` → `imported`).

**Host surface (the complete egress set for this path):**
- The AcoustID host (`api.acoustid.org`) — **`/v2/submit`** (POST, the contribution write) and **`/v2/submission_status`** (GET, status resolution). These are IN ADDITION to Path III's `/v2/lookup`, on the same host, funnelled through the same process-wide per-host rate limiter.

**How this path differs from every path above — and why it is a materially different act:** Paths I–III carry no listener identity. **Path IV deliberately does.** It transmits the listener's own AcoustID account key and writes a PERMANENT, PUBLIC record: the contributed fingerprint↔recording association enters AcoustID's public open-data corpus under a Creative Commons Attribution-ShareAlike license, attributed to the listener's account, published in AcoustID's daily open-data releases, and **cannot be recalled**. This is a public attribution the listener has explicitly and knowingly chosen — never anonymous telemetry, never the developer's identity for attribution, and never a read.

**What it does not transmit:** No device identifier, no host-device fingerprint, no listening history, no location, and no data beyond the fingerprint / duration / tag strings / the listener's own account key enumerated above. Vox Machina, the developer, receives none of it.

**Listener authorization:** Disabled by DEFAULT-DENY. Beyond Path III's two enrichment gates, this path has three distinct required gates: (a) a SEPARATE explicit contribution-consent toggle — never bundled with the enrichment-lookup consent, persisted default-false; (b) the listener entering their own AcoustID API key, stored only on-device; and (c) a PER-BATCH attestation act — the listener's explicit "Contribute" tap over a chosen set, which stamps each selected candidate as attested. Gate (a) is a standing session-level toggle; the true per-batch authorization is (c) — each contribution act is its own attestation, not a standing grant. No submit request is constructed while contribution consent is false or the user key is absent, and the worker submits ONLY rows the listener has attested (the attested-only firewall — every `/v2/submit` payload derives solely from attested candidates).

**Rate-limiting discipline:** Shares Path III's single process-wide per-host serialization primitive for `api.acoustid.org` — one monotonic-clock gate all AcoustID workers (lookup and contribution alike) funnel through — so contribution fan-out cannot self-inflict a 503 storm against the shared host. Honors `Retry-After`/503 suspension before a request is attempted.

**Implementation:** `AcoustIdSubmissionClient` (host-surface client, `/v2/submit` + `/v2/submission_status`) → `ContributionPass` (drain + batched status-resolve core) → `ContributionWorker` (WorkManager shell), gated by the contribution-consent choke-point (`submissionConsentEnabled`, default-false) and the attested-only firewall, bounded by `EnrichmentBackoff`, sharing `EnrichmentHostRateLimiter` (`Host.ACOUSTID`) with Path III, and subordinate to `ScanGovernor` identically to every other scan work-class.

---

### Path V — The Concordant Ledger (opt-in, consent-gated) (Foundational)

*The default mode (application key and secret) is shipped. The listener OAuth mode is unbuilt.*

**What it transmits:** (1) The track's EXISTING text tags — artist, album, and where useful track title and year — to Discogs' search endpoint, to match the recording against a Discogs release. (2) Resource queries (release / master / artist) to Discogs, keyed by the identifiers search returns. (3) Album-art for EMBED/WRITE is NOT a new surface — cover art continues to flow through **Path III's** Cover Art Archive / Internet Archive leg, and Discogs' own images are NEVER embedded into a file or persisted to the art cache (quality: Discogs art is capped at 600×600; license: Discogs images are Restricted Data, non-transferable). **Amended 2026-08-08 (R-ART-PREVIEW):** a Discogs release **thumbnail** MAY be fetched as a **transient, display-only, NON-CACHED review preview** — solely to let the listener visually distinguish candidate releases while picking an edition. The thumbnail URL is the `thumb`/`cover_image` already returned by the existing `/database/search` response (no extra API call); the image bytes are fetched on demand through a governed, host-allowlisted OkHttp leg (mirroring the Cover Art Archive client's discipline), held only for the current view, **never written to `EnrichmentArtCache`, never embedded, never persisted to disk.** (4) Authentication material: in the DEFAULT mode, the application's Discogs Consumer Key and Secret sent directly via an `Authorization` header — **no request signing** (APPLICATION identity, no listener identity); in the OPT-IN OAuth mode, additionally the listener's own Discogs OAuth access token, plus a **PLAINTEXT** `oauth_signature` (`consumer_secret&[token_secret]` — the secret material itself, carried over HTTPS, NOT a cryptographic hash; Discogs' own recommended method), so queries act as the listener's own Discogs account.

**What it does NOT transmit — the defining differentiator:** **No audio, and no acoustic fingerprint of any kind.** This is the categorical line between Path V and Paths III/IV: the Concordant Ledger derives identity from the tags the listener already holds, never from the sound. It also transmits no device identifier, no host-device fingerprint, no listening history, and no location. In the default mode it carries **no listener identity at all**; in the OAuth mode it carries the listener's OWN Discogs identity, and only because the listener explicitly connected their account.

**Host surface (the complete egress set for this path):**
- The Discogs API host (`api.discogs.com`) — `/database/search` (GET, requires authentication) and the read-only resource endpoints `/releases/*`, `/masters/*`, `/artists/*` (GET). In the OAuth mode, additionally the handshake endpoints `/oauth/request_token` and `/oauth/access_token`, and `/oauth/identity` (GET, to resolve the connected listener's Discogs username for the "Connected as ⟨username⟩" state — mirrors Path I's Last.fm `getSession` username resolution).
- The Discogs web host (`www.discogs.com`) — the `/oauth/authorize` page, opened in the listener's OWN browser (an external Custom Tab), where the listener authenticates directly with Discogs. Their Discogs credentials are entered into Discogs' page, never into or through Vox Machina.
- The Discogs image CDN host (`i.discogs.com`, as returned in the search response's `thumb`/`cover_image` fields; allowlist-checked at fetch time, mirroring the CAA client's IA-host allowlist) — GET-only, no credentials/cookies forwarded, content-type validated `image/*` fail-closed, for the transient non-cached review-preview thumbnail only (R-ART-PREVIEW; see the amended clause (3) above). Never followed to any non-allowlisted host.
- The Cover Art Archive / Internet Archive family — **inherited unchanged from Path III**, not a new surface.

**Two auth modes, two identity postures:**
- **Default (Consumer Key + Secret):** the app authenticates as itself; **a per-source-IP 60/min budget** (Discogs throttles by source IP — 60/min authenticated, 25/min unauthenticated — over a moving 60-second window that resets after a 60s idle gap; the Consumer Key unlocks the *higher tier*, it is NOT the metering key); no listener identity ever reaches Discogs. This is the no-account experience and ships as the default. **AMENDED 2026-08-16: the prior wording "a shared, fleet-wide 60/min budget" was factually inverted** — verified against Discogs' own developer documentation (*"Requests are throttled by the server by source IP to 60 per minute for authenticated requests"*). The budget is NOT a single fleet-wide pool contended by all installs of a shared Consumer Key; it is **per egress IP**. The relevant contention topology is therefore **IP-sharing (mobile-carrier CGNAT pools)**, not install-count. Discogs also serves `X-Discogs-Ratelimit-Remaining` for proactive throttling.
- **Opt-in OAuth 1.0a ("Connect Discogs"):** the listener connects their own Discogs account; queries then carry the listener's Discogs identity — a materially more identifying act, and therefore its own explicit connect step, analogous to Path IV's identity posture but WITHOUT any public write (Discogs enrichment is read-only; nothing is published or contributed). (Note: the per-account budget's practical value over the per-IP default is the *identity/attribution* posture and freedom from CGNAT-neighbour contention, not escaping a fleet-wide pool that — per the amendment above — never existed.)

**Fidelity-truth boundary:** values Discogs returns may only FILL-EMPTY or be listener-ratified — they NEVER silently overwrite a witnessed tag, and their provenance stays visible in the unified revert ledger (badged "Discogs").

**Listener authorization:** Disabled by DEFAULT-DENY. A dedicated network-egress consent flag for the Discogs path, never bundled with the Path III/IV enrichment consents — no `/database/search` or resource request is admitted while it is false, including any single-track manual entry point, which routes through the same admission gate. The OAuth "Connect Discogs" act is a further, separate opt-in on top of the egress consent.

**Rate-limiting discipline:** Every Discogs request funnels through the same process-wide per-host serialization primitive (`EnrichmentHostRateLimiter`, a new `Host.DISCOGS`), honoring Discogs' `429`/`X-Discogs-Ratelimit-Remaining` signals; a suspended host is not attempted (the row is deferred to the next pass), and a rejected request is never retried in-loop (empirically, Discogs counts rejected requests against the budget). Discogs' 60/min is a moving-average window (reset after any 60s idle gap); the primitive models it conservatively as a strict ~1010ms min-interval — a conservative, empirically-safe subset of the bucket (the exact 60/61-request boundary behavior is unconfirmed, so the margin, not a proof, is what protects).

**Implementation (the default mode is shipped; the OAuth parts, `DiscogsAuthHelper` and `DiscogsKeystore`, are unbuilt):** `DiscogsApiClient` (host-surface client) + `DiscogsAuthHelper` (OAuth handshake, reusing the Last.fm deep-link flow skeleton; PLAINTEXT `oauth_signature` is inline string concatenation — no signer component) + `DiscogsKeystore` (listener OAuth session at rest) → a Discogs enrichment worker, gated by the Discogs egress-consent choke-point, bounded by the shared backoff, sharing `EnrichmentHostRateLimiter` (`Host.DISCOGS`), and subordinate to `ScanGovernor` identically to every other scan work-class.

---

### Path VI — The Listener's Own Library (media-server browse & streaming) (Foundational)

*Ratified 2026-08-27 (charter Amendment §XI seals). This entry regularizes the already-merged UPnP/DLNA browse/stream surface and ratifies AHEAD of implementation the native Subsonic-family / Jellyfin / Plex lanes (those lanes are UNBUILT as of ratification).*

**What it transmits:** Library browse requests (folder/album/artist/track
listings, search queries the listener types, playlist and favorites reads),
media stream requests (the byte fetches of the listener's own audio files and
their cover art), play-reporting the server expects (now-playing / progress /
played submissions to the LISTENER'S OWN server), and — for authenticated
lanes — the per-server credential material the listener entered for that
server (Subsonic username + token/salt or API key; Jellyfin access token;
Plex JWT). Credentials travel ONLY to the enrolled server they belong to
(Plex-lane exception below).

**What it does not transmit:** No data to the developer — Vox Machina receives
nothing from this path. No device fingerprint beyond ordinary HTTP client
identity headers, no location, no listening history to any party other than
the listener's own server (whose whole purpose is to know it), no credential
to any host other than its own enrolled server, and no credential in any log,
diagnostic, or error surface (charter §XI discipline).

**Host surface (the complete egress set for this path):**
- Discovery-derived UPnP/DLNA servers — private address space only
  (RFC 1918 + loopback), unchanged from the standing WL-10 wall. No
  credentials exist on this lane.
- ENROLLED media servers — hosts the listener explicitly registered (typed
  URL or account-linked resource), wherever they resolve; admission is by
  URL-authority match against the enrollment store (charter §XI egress
  posture), non-interactive on every network hot path. [the wayward pair's (HERETICAL/PENITENT) platform-decoder network open lies outside this wall; charter.md, Policy-axis rider.]
- Plex lane only: `plex.tv` / `clients.plex.tv` (account link, server
  resource list, JWT issuance/refresh — the listener's OWN Plex account
  identity travels to Plex Inc., a corporate service; this is the lane's
  materially-identity-carrying act, named per the Path IV precedent and
  disclosed in-app) and the per-server `*.plex.direct` connection hostnames.
- Discovery-rendezvous probe families (LAN-bounded, socket-level datagrams —
  no OkHttp, no credentials, no listener data beyond each probe's fixed
  phrase): **SSDP multicast** (DLNA, shipped); **the Jellyfin broadcast
  probe** — a UDP broadcast to port 7359 carrying the literal discovery
  phrase, whose unicast replies serve as prefill hints for the enrollment
  dialog ONLY; **the Plex GDM multicast probe** (shipped). Probe replies are never trusted as identity, never enter the
  server list as reachable entries, and never authorize egress: a native
  server is admitted ONLY after the listener-confirmed enrollment
  round-trip (Jellyfin: `/System/Info/Public` verification), keyed on the
  hostAuthority of that confirmed exchange, never on the probe payload.
  *(Named per §II ahead of implementation.)*

**Listener authorization:** The DLNA lane activates only when the listener
opens the Streaming surface (session-scoped discovery, H6). Native lanes are
DORMANT until the listener enrolls a server — enrollment is the explicit
authorizing act, per server, revocable by removing the server. The Plex lane
additionally requires the listener's own plex.tv sign-in (PIN-link flow, in
their own browser-class surface; credentials are entered with Plex, never
into or through Vox Machina beyond the returned token). Credentials are user-entered only, Keystore-held at rest.

**Fidelity boundary (condition of admission, charter §XI):** every native
lane uses the server's untranscoded fetch and byte-witnesses what arrives;
a server that will not yield original bytes is refused typed, never accepted
silently degraded.

**Implementation:** DLNA lane — `network/discovery/*`, `network/content/*`,
`network/library/*`, `network/stream/NetworkInputStream` (merged). Native
lanes (to be built, DORMANT until then): per-lane API clients on the
LastFm/Discogs thin-client idiom, `EgressPolicy` (the §XI admission object),
per-server credential keystore.

---

## II. The Bounding Contract (Foundational)

These six paths are the complete application-layer egress surface of Vox Machina. Any future change, feature, or telemetry mechanism that would transmit application-layer data from the device to an external endpoint requires amendment to this entry before implementation may proceed. The amendment process is a doctrinal act; it must be named, scoped, and reviewed. It does not happen silently in a fabrication pass.

---

## III. Approximation Sources for the Witness Counter

The `witnessed_devices.count` field in D1 is a witness tally, not a census. The following sources introduce approximation. They are named here so future operators may read the dataset with clear eyes.

1. **Reinstall path.** DataStore is wiped on uninstall. A listener who reinstalls and re-witnesses their DAC produces a second delivery for the same hardware. This is intentional: reinstall is a legitimate reset of local attestation state.

2. **OEM USB string fragmentation.** Devices without valid vendor ID / product ID fall back to a normalized device-name key. The same DAC reported under different OEM strings across Android versions or OEM builds produces multiple `witnessed_devices` rows. Descriptor deduplication via `(vid, pid, profile_hash)` mitigates this for VID/PID-bearing devices; name-keyed devices remain susceptible.

3. **Per-delivery idempotency edge case.** The nonce TTL is 7 days. A listener who witnesses, goes offline for more than 7 days, and then retries — the original nonce has expired from `processed_nonces`; the retry arrives as a new delivery, incrementing the counter a second time.

4. **WorkManager retry inflation.** Under specific timing windows, a WorkManager retry that arrives while a prior attempt's D1 write is in-flight may be processed concurrently. The conditional `WHERE EXISTS` guard mitigates double-increment for same-nonce duplicates; inter-attempt timing windows remain an edge.

5. **Adversarial inflation.** The endpoint is unauthenticated by design (no listener credential exists to authenticate against). A hostile actor may submit arbitrary payloads. This source is unmitigated at the application layer. Bot Fight Mode at the Cloudflare zone level is the operative mitigation. Worker-level rate limiting and payload-bound nonce enforcement remain available as Concordance-time hardening.

6. **WorkManager enqueue failure.** If WorkManager fails to enqueue the work item (extreme edge: harness uninitialized), the DataStore write has already committed — a local entry exists with no Forge delivery. The count is never incremented; the local attestation is phantom. Logged at WARN with `witness_enqueue_failure_v1`.

7. **Fast-witness empty-profile race.** If the listener attests before the Engine has completed its descriptor scan for the connected DAC, `device.dacCapabilities?.descriptorProfiles` is null or empty. The witness delivery proceeds with `profiles: []`; no `device_profiles` row is written for this delivery. The hardware is counted; the silicon descriptor is absent for this observation.

8. **Dataset poisoning.** Because the endpoint is unauthenticated (see #5), the dataset may contain fabricated rows that Bot Fight Mode did not intercept. The git-committed archive at `archive/` in the `voxmachina.audio` repo carries permanent forensic history; the pre-poisoning state is recoverable to any point within the archive cadence. The dataset is an approximation of voluntary attestation, not a census — poisoned rows degrade signal fidelity but do not compromise listener privacy.

---

## IV. Forward Watches

**Wire format is additive-only.** Future wire-format additions (new top-level keys, new profile fields) are permitted without amendment. Adding a value to the closed value set of an existing field (for example a new `sync` value) is additive. The Function must accept it before any client ships it, as for `"v": 2`. The sole authorized non-additive vector is incrementing the `"v"` field from `1` to `2`. A `"v": 2` delivery is a doctrinal act requiring amendment to this entry; the Function must be updated to accept the new version before any client ships it.

**Nonce-binding declination.** The nonce is pure-random (no binding to listener identity or session state). This posture holds because the endpoint does not receive application-layer listener identity — the non-IP privacy claim is clean. If any future change surfaces Cloudflare zone-level metadata (IP address, User-Agent, TLS SNI) to the application layer for any purpose, the foundation for pure-random nonce declination evaporates. That declination must be re-litigated explicitly before the nonce binding decision is inherited by the new change.

**Public surface vs. private forensic backup.** The canonical public surface of silicon-truth data is the rendered FAQ list at `voxmachina.audio/faq` and the dossier pages at `voxmachina.audio/dossiers/*`, served from Cloudflare D1 at request time via edge-cached read-only Pages Functions (`functions/api/devices.ts`, `functions/api/profile/[vid]/[pid].ts`). The public surface reads D1 directly; freshness is bounded by the edge-cache TTL, not by an archive cadence.

**Archive cadence as forensic obligation.** Cloudflare D1 Time Travel (30-day point-in-time recovery, free, automatic) is the operational-accident defense within the recovery window. The weekly GitHub Actions cron (`voxmachina-archive-bot`, schedule `0 4 * * 0`) writing gzipped NDJSON to `archive/` in the operator's private `voxmachina.audio` repo is the beyond-30-day, account-loss-resilient, and forensic-audit defense. The archive is the operator's private forensic backup — not a public-facing surface and carrying no public-disclosure obligation. If `voxmachina-archive-bot` skips runs, the public surface is unaffected; only the operator's forensic redundancy degrades. Archive cadence is an operator concern, not a doctrinal one.

---

## V. Transport-Layer Footnote

This entry governs application-layer data. At the transport layer, IP address and TLS SNI are unavoidably present in the connection and retained in Cloudflare zone-level logs under Cloudflare's own data handling. The Vox Machina application does not store, log, or correlate IP addresses at the application layer. The Witness Function emits no IP field in its structured logs; the `witnessed_devices` table carries no network-origin column.
