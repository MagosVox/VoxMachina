Congregants of the Forge,

The cycle since 1.5 has been long. Much of it was spent in the quieter chambers — the Engine learning to survive the user's reseating of grants, the Library learning to scan drives the Forge had not before reached, the Sanctum's inner machinery quietly hardened against its own edge cases. These are the unseen rites, and they make the Engine more resilient and easier to live with.

But the cycle's true announcement is louder, and it sits ahead of the rites. The Forge now has a domain to its name:

> **voxmachina.audio**

A small piece of ground, plainly held — a place from which the Engine can correspond under its own roof, and from which, in time, the Forge may shine a small beacon for other signal-keepers who would join the fold. With that ground claimed, two rites become possible that were not possible before. The following were performed, sealed, and sanctified:

**The Domain and what stands upon it**

*The Threefold Petition.* The Engine's support correspondence — long routed through a single shared inbox — was split into three named channels: *privacy*, *legal*, and *forge*, each at the new domain, each routed to the matter it serves. The Settings surface names them plainly.

*The Rite of the Witnessing.* The Engine has, since its first days, known more about every DAC it has ever sung through than the listener could easily see. The handshake at the moment a USB DAC is seated reveals — in the device's own descriptors — exactly which sample rates, bit depths, channel counts, sync modes, and formats the silicon will actually accept. This truth has, until now, lived only inside one listener's Advanced Diagnostics on one listener's phone, witnessed and forgotten.

No longer. The Engine now hosts the *Concordance of the Witnessed,* a public archive at [voxmachina.audio/dossiers/](https://voxmachina.audio/dossiers/) that lists every DAC ever submitted to it. Two purposes, twined. The first is to build, slowly and over time, a public ledger of every DAC the Engine has ever sung through — a record of communion. The second is more pointed: to hold each DAC's marketing claims against the silicon truth its own descriptors declare, and to publish the comparison.

An instructive early case sits in the new site's FAQ. The JadeAudio JA11 is publicly listed as "supports decoding of PCM384kHz/32bit and DSD128," yet the device descriptor visible in the Engine's Advanced Diagnostics declares only PCM alt settings at 16-, 24-, and 32-bit; no native DSD alt is present at all. The Witness exists so that this kind of quiet asymmetry — between what a DAC *says* it is and what its silicon *agrees to do* — can be seen, recorded, and reckoned with. The case lives at [voxmachina.audio/faq#hardware](https://voxmachina.audio/faq#hardware), and others will join it as they accumulate.

The work of joining them will be done by hand. As submissions accumulate, the Fabricator-Primus will, over time, sit with each in turn — parse the descriptors against the manufacturer's declared capabilities, weigh the difference between what was promised and what the silicon will actually permit, and render judgment. The Concordance is not an automated scraper; it is an editorial labor with a binding methodology, and each dossier will bear the verdict of one Magos who has read both the marketing copy and the truth beneath it. We shall see whose boasts survive the silicon.

Participation is entirely voluntary, and the Forge holds the listener's data with the utmost sanctity. When a USB DAC is connected, a small pulsing glyph appears in **Settings → Output**; tapping it lets the listener submit that DAC's descriptors to the Concordance, and that act is the only act by which descriptors ever leave the device. No personal data is collected, transmitted, or correlated by this rite — not the listener's library, not the listener's history, not the listener's identity, not the listener's location, not anything. The only fields the Engine sends, in full, are these:

| Field | Type | Purpose |
|---|---|---|
| `v` | literal `1` | Schema version |
| `model` | string (1–256 chars) | DAC's USB-descriptor display name (e.g. "Snowsky Tiny A") |
| `vid` | uint16 or null | USB Vendor ID |
| `pid` | uint16 or null | USB Product ID |
| `nonce` | UUIDv4 | Per-witness-event idempotency key (client-generated) |
| `profiles[]` | array (max 16) | Descriptor alt-setting profiles |

Each entry in `profiles[]` carries eleven fields describing one alt-setting the silicon declared at handshake — interface number (`if`), alt-setting index (`alt`), sync mode (`sync`: async / adaptive / sync), channel count (`channels`), bytes per audio frame (`subslot`), wire bit depth (`bits`), supported sample rates (`rates[]`), continuous rate range if applicable (`range`), sample format (`fmt`: pcm / dsd_raw), USB speed (`speed`: full / high / super), and USB Audio Class version (`uac`: 1 or 2). That is the whole of it. There is no identifier of the listener anywhere in the payload, and there is no further channel by which the Engine could attach one. A new charter, *Bounded Egress Paths,* was written and made law to govern this and every future channel the Engine speaks through: enumerated, parity-verified, and never widened on a whim.

**Library**

- *The Rite of the Ephemeral Census.* The Engine now scans music libraries held on external drives attached through hubs — HDDs, SSDs, sticks, whatever the listener cares to seat. Where such a drive's underlying volume disappears (unplugged, removed, swapped) the Engine knows it, names it, and does not silently pretend the grant is still valid. When the drive returns, the grant is re-resolved at sync time against the live system.

- *The Organized Weed Whacker.* The Manage Duplicates surface — long the dustiest corner of the reliquary — gained sort, search, a proper scrollbar, and the lux divider it had been missing. The work of pruning is no faster, but it is finally readable.

**Now Playing**

- *The Rite of the Unfurled Legend.* A long track title at the top of Now Playing now drag-scrolls under the finger, with an edge-fade marking where the title continues out of view. Titles that fit are unchanged.

- *The Listener's Ledger.* Tapping the track title on Now Playing now opens the Add-to-Playlist picker — a perfect mirror of the long-standing artist tap, finally granted to the title row.

**Outward channels**

- *The Lesser Witness.* A small home-screen widget joined the Engine — the current track and a play/pause control, rendered through RemoteViews. Quiet, unembellished.

**Fidelity rites**

- *The Rite of the Promised Arm.* A small edge case in the DSD canon — one container shape whose identity was being misread by certain devices — was brought under the same Bit Perfect contract as the rest. The cohort is narrow; the principle is not.

**Polish and Housekeeping**

The Sanctum's internal archive machinery was meaningfully hardened — restores are now transactional, augury unlocks announce themselves precisely, and many small races long latent in that quiet chamber were stilled. Pager rebinds across track changes were widened to end a class of stale-page shade. The Now Playing video plinth's texture lifecycle was closed out properly. Count strings across seven library and playlist surfaces now pluralize honestly. The aphorism that closes the share card learned to shrink to one line rather than wrap. The library's broadest projections were narrowed to the columns actually read. Inquisitors were dispatched across the Sanctum, the Library admission seams, and unseen chambers besides. Further unwitnessed scaffolding was retired.

The Forge continues to hunt for a tablet-device so that proper adaptations to the UI's scaling issues can begin in earnest.

Access the Engine: https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player
Visit the new ground: https://voxmachina.audio

Thought of the Day: *"A DAC is what its silicon agrees to do, and nothing more."*

The Great Work continues.
