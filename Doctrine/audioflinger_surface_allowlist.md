# AudioFlinger Surface Allowlist

**Law tier:** Open to amendment, except clauses marked Foundational

> **Document type:** Doctrinal allowlist — grandfathered AudioFlinger-adjacent imports
> **Status:** Canonical (2026-04-27). Declared frozen.
> **Governing law:** `charter.PE1` (Doctrine/charter.md §IX)

## Purpose

Charter `PE1` confines AudioFlinger output touchpoints to two packages: `service/scheduler/`,
where `BoundMaledictionDaemon` is the Engine-side instantiator of `android.media.AudioTrack`,
and `heretical/session/`, which holds the sanctioned heretical-pipeline sinks (below). Seven
other files import adjacent platform types (`AudioAttributes`, `AudioFormat`,
`AudioFocusRequest`) for focus negotiation, media-session integration, decoder metadata,
readout labels and haptics only. None of them constructs an output. They are enumerated
below, and the list grows only as the Growth Prohibition allows.

This document is the authoritative enumeration of the grandfathered surface.

---

## Verified Allowlist

The rows below are audited against the code.

| File (relative to `app/src/main/java/com/voxmachinaaudio/player/`) | Permitted imports | Purpose | `AudioTrack` instantiation? |
|---|---|---|---|
| `service/AudioFocusAdapter.kt` | `AudioAttributes`, `AudioFocusRequest`, `AudioManager` | Audio focus negotiation surface — requests and abandons focus on behalf of the playback session | No |
| `service/MediaSessionManager.kt` | `AudioAttributes`, `MediaSession`, `MediaSessionCompat` | Media-session integration for lockscreen controls and notification surface | No |
| `engine/workflow/AndroidPlaybackSourceResolver.kt` | `AudioFormat` | Decoder metadata query only — reads `AudioFormat` constants to interpret `MediaFormat` output; never constructs an AudioTrack | No |
| `heretical/source/MediaExtractorPcmSource.kt` | `AudioFormat` | Decoder output encoding: reads `AudioFormat.ENCODING_*` constants from `MediaCodec` output | No |
| `ui/components/RenderPipelineCard.kt` | `AudioFormat` | Readout labels: maps `AudioFormat.ENCODING_*` constants to the card's text | No |
| `ui/screens/AdvancedDiagnosticsScreen.kt` | `AudioFormat` | Readout labels: maps stored `AudioFormat.ENCODING_*` values to the diagnostic text | No |
| `ui/screens/studio/StudioHaptics.kt` | `AudioAttributes` | Haptics: the usage attributes passed with a vibration | No |

---

## Growth Prohibition (Foundational)

The allowlist does not grow beyond the two permitted packages enumerated below.

- **New imports of `AudioTrack`** outside the two permitted packages (`service/scheduler/`
  AND `heretical/session/`) are flat-forbidden. Any such import is a `charter.PE1` violation
  and will fail the `AudioFlingerOutputConfinementDetector` Lint rule (`:lint-checks` module,
  ship-blocking). The authoritative permitted-package enumeration lives in
  `AudioFlingerOutputConfinementDetector.PERMITTED_PACKAGES`; this document must stay in sync.
- **New imports of `AudioAttributes` / `AudioFormat` / `AudioFocusRequest`** outside the
  enumerated files must be justified at PR review. If justified, this document
  must be updated before the PR merges — the update itself requires a doctrinal review
  pass (citing which new grandfathered use is being admitted and why it does not
  constitute an AudioFlinger output touchpoint).
- **ExoPlayer / androidx.media3 transitive dependencies** that internally construct
  `AudioTrack` are also forbidden; the Lint rule additionally flags imports of
  `androidx.media3.exoplayer.audio.*` anywhere in the codebase. The daemon does not
  use ExoPlayer; adding ExoPlayer as a dependency requires an explicit charter amendment.

---

## Daemon Confinement (Foundational)

The daemon `AudioTrack` instantiation site is:

| File | Role |
|---|---|
| `service/scheduler/BoundMaledictionDaemon.kt` | Engine-side permitted importer and instantiator of `android.media.AudioTrack`. All writes dispatched through `SilentBufferProducer` (zero-buffers only). |

Companion files in `service/scheduler/` (`SilentBufferProducer.kt`, `RouteAuditingWriter.kt`,
`DaemonAudioAttributes.kt`, `BufferWriter.kt`) are part of the daemon source set and are
covered by the same confinement. They do not themselves import `AudioTrack`; they are
the daemon's internal collaborators.

---

## Heretical Pipeline — Sanctioned Sinks (Foundational)

Charter PE1 sanctions three heretical-pipeline sinks by explicit enumeration: the first two since its amendment of 2026-06-18, `HereticalDsdAudioTrackSink` since 2026-12-11. No further heretical-pipeline sinks may be admitted without a maintainer ruling + charter amendment + update of this document.

| File (relative to `app/src/main/java/com/voxmachinaaudio/player/`) | Role | `AudioTrack` instantiation? |
|---|---|---|
| `heretical/session/HereticalAudioTrackSink.kt` | Listener-elected Resigned (HERETICAL policy) playback path; instantiates `android.media.AudioTrack` for shared-mode mixing output. Formerly suppressed via `@file:Suppress("AudioFlingerOutputConfinement")`; suppression removed atomically with this amendment. | Yes |
| `heretical/session/HereticalDsdAudioTrackSink.kt` | Listener-elected Resigned (HERETICAL policy) DSD playback path; instantiates `android.media.AudioTrack` for the platform DSD output. | Yes |
| `heretical/session/HereticalAAudioSink.kt` | Listener-elected Penitent (PENITENT policy) playback path; wraps the native AAudio petition via JNI (`aaudio_sink_jni.cpp`). The native open is a sequenced two-tier [EXCLUSIVE, SHARED] petition: it tries EXCLUSIVE (native rate + provable mixer-bypass MMAP NOIRQ where the firmware grants it) first, then falls to SHARED (native rate, firmware-carried) at the same source rate/format. Does NOT instantiate `android.media.AudioTrack` directly — it is the sanctioned AAudio output site in the `heretical/session/` package. | No (AAudio only) |
| `heretical/session/HereticalNativeDsdProbe.kt` | Static capability probe for `AudioFormat.ENCODING_DSD`. Calls `AudioTrack.getMinBufferSize(...)` as a read-only HAL query — instantiates no AudioTrack, writes no samples. Package-permitted (`heretical/session/` is a `PERMITTED_PACKAGE`). | No (static probe only) |

The `AudioFlingerOutputConfinementDetector` Lint rule is updated atomically to
admit both `service/scheduler/` AND `heretical/session/` as `PERMITTED_PACKAGES`.

---

*Future AudioFlinger surface additions require: (1) maintainer ruling, (2) charter amendment, (3) update of this document.*
