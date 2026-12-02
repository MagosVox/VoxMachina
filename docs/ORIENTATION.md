# Orientation

A short account of how Vox Machina is put together, for a reader new to the
code. It is a map, not law. The law is in [`Doctrine/`](../Doctrine/); where
this page and the law differ, the law governs, and this page is the one to
correct.

## What the Engine does

Vox Machina plays music files through an external USB DAC on Android. It decodes
the file itself and drives the DAC over its own USB isochronous transport, so
the Android mixer never touches the audio. Before a track plays, the Engine
decides from the file, the DAC and the listener's chosen policy exactly what
will reach the wire, and it shows that decision on screen.

## One track, from file to DAC

```
 file ──► decoder ──► ring buffer ──► [resampler, DSP] ──► payload assembler ──► USB transport ──► DAC
          (producer thread)            (float domain only)   (pacing thread)       (native)
```

1. **The policy fork.** `PlaybackService` owns the Engine. Four fidelity
   policies belong to the USB engine: Wide, Source Matching, Bit Perfect and
   DSD Modulated. Two more (`HERETICAL`, `PENITENT`) play through Android's own
   audio path instead; they fork at the service, before the Engine is invoked,
   and live in the `heretical/` package.
2. **The DAC is read.** `DescriptorScanner` parses the DAC's USB Audio Class
   descriptors (UAC1 and UAC2) into profiles: the rates, depths and DSD
   alternates the device declares.
3. **The track is classified.** `RegimeClassifier` is a pure function of the
   DAC's profiles, the source format and the policy. It settles the output
   format and the signal domain for the track, or refuses the track with a
   typed error. `DsdRegimeRouter` does the same for DSD sources. Live DSP state
   is not an input to the classifier.
4. **A session is built.** `SessionCreationDispatcher` routes to one builder
   per domain, and one installer publishes the result. One session runs at a
   time. A policy change takes effect at the next track.
5. **The pipeline runs.** A producer thread decodes into a ring buffer. The
   pacing loop in `PacedStreamingSession` drains it, assembles packets and
   hands them to `NativeUsbByteSink`, which crosses JNI into
   `usb_iso_transport.cpp`.
6. **The next track joins.** About two seconds before the end of a local track
   (eight for a network one), the next track is prepared in advance (prewarm).
   At the boundary its source is swapped in beneath the running stream (the
   drain-swap). The USB endpoint stays open and the pacing loop never stops;
   that is how gapless playback works.
7. **The Engine reports.** A fidelity tier is computed for what is actually
   playing and shown on every track. On eligible sessions the Sealed Witness
   hashes the bytes at the assembler and again just before they are handed to
   the kernel, and compares the two.

## The five signal domains

A session runs in exactly one domain, chosen at step 3.

| Domain | What travels | Used when |
|---|---|---|
| Integer passthrough | The file's PCM bytes, untouched | Bit-perfect PCM. With digital volume off there is no float conversion and no arithmetic. |
| Float32 | Float samples between stages | Anything that computes: the resampler, EQ, convolver, and DSD converted to PCM. |
| DSD Native | Raw DSD bytes | The DAC has a native DSD alternate. |
| DoP | DSD carried inside PCM frames | Source Matching, when the DAC has no native DSD alternate or the listener prefers DoP. |
| DSD Modulated | Native DSD made by the Engine from PCM | The DSD Modulated policy. |

## Threads

- The pacing loop and the native transport worker run at priority -19. They
  meet the USB deadline.
- Producers (decoders filling ring buffers) run at -18.
- Everything else runs at the default priority.

## Where the code lives

Kotlin, under `app/src/main/java/com/voxmachinaaudio/player/`:

| Package | Holds |
|---|---|
| `engine/` | The Engine: `PlaybackEngine`, and beneath it `coordinator/`, `session/`, `queue/`, `regime/`, `policy/`, `dsp/`, `gain/`, `usb/`, `workflow/`. |
| `audio/` | Stream formats, packers and unpackers, the descriptor scanner, and the Kotlin side of the native bridges. |
| `heretical/` | Playback through Android's audio path, for the two policies that choose it. |
| `service/` | `PlaybackService`, the media session and the foreground-service plumbing. |
| `data/` | The library: scanning, tag decoders, albums, artists, folders. |
| `network/` | Plex, Jellyfin and Subsonic clients, discovery, and streaming. |
| `ui/` | Every screen. |

Native code, under `app/src/main/cpp/`:

| File | Holds |
|---|---|
| `usb_iso_transport.cpp` | The USB isochronous transport. |
| `resampler_*.cpp` | The resampler. |
| `dsd_decimator.cpp`, `dsd_modulator.cpp` | DSD to PCM, and PCM to DSD. |
| `eq_processor.cpp`, `convolver.cpp` | The equalizer and the convolver. |
| `*_jni.cpp` | The JNI bridge for the file of the same name. |

## Names you will meet

| Name | Meaning |
|---|---|
| The Passage | The USB isochronous transport. |
| The Aureate Furnace, the Furnace | The resampler. |
| The Sovereign Decimator | The DSD-to-PCM converter. |
| The creed | The DSD Modulated policy (`MODULATED_DSD`). |
| The heretical path, the wayward pair | Playback through Android's mixer (`HERETICAL`, `PENITENT`). |
| DVC | The Engine's own digital volume, for a DAC with no hardware volume control. |
| Prewarm, drain-swap | Preparing the next track early; swapping it in at the boundary. |
| The pipeline card | The on-screen statement of what the current session is doing to the signal. |
| The Sealed Witness | The byte-for-byte integrity check of step 7. |
| `T14`, `B3`, `charter.PE1`, `arch.DSP.1` | Law citations. Look them up in [`laws_compendium.md`](../Doctrine/laws_compendium.md). |

## What to read next

1. [`charter.md`](../Doctrine/charter.md): what the Engine is and what it
   refuses. Short.
2. This page.
3. The section of [`architecture.md`](../Doctrine/architecture.md) for the part
   you mean to touch. It is a specification, written to be checked against the
   code clause by clause; read it by section, not front to back.
4. The charter of the layer:

| Touching | Read |
|---|---|
| Ring buffers, producers, seek | [`BUFFER_INGRESS_CHARTER.md`](../Doctrine/BUFFER_INGRESS_CHARTER.md) |
| Track transitions, prewarm | [`TRANSITION_CHARTER.md`](../Doctrine/TRANSITION_CHARTER.md), [`queue_charter.md`](../Doctrine/queue_charter.md) |
| Threads | [`threading_charter.md`](../Doctrine/threading_charter.md) |
| File descriptors across JNI | [`jni_fd_ownership_charter.md`](../Doctrine/jni_fd_ownership_charter.md) |
| Diagnostics and what the Engine shows of itself | [`diagnostic_surface_charter.md`](../Doctrine/diagnostic_surface_charter.md) |
| The library | [`library_charter.md`](../Doctrine/library_charter.md) |
| Any screen | [`geometric_canon.md`](../Doctrine/geometric_canon.md), [`ui_canonical_registry.md`](../Doctrine/ui_canonical_registry.md) |
| Tests | [`test_attestation_charter.md`](../Doctrine/test_attestation_charter.md) |
