<p align="center">
  <img src="docs/images/hero.webp" alt="Vox Machina: the bronze ring of Luminous Immersion, drawing the signal live" width="320">
</p>

<p align="center"><strong>The premier bit-perfect engine on Android for USB DACs.</strong></p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player"><img src="https://img.shields.io/badge/Google_Play-Get_it-D4A544?style=for-the-badge&labelColor=050505&logo=googleplay&logoColor=D4A544" alt="Get it on Google Play"></a>
  <a href="https://github.com/MagosVox/VoxMachina/releases/latest"><img src="https://img.shields.io/github/v/release/MagosVox/VoxMachina?style=for-the-badge&labelColor=050505&color=5C5752&label=Release" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/Android-10%2B-5C5752?style=for-the-badge&labelColor=050505&logo=android&logoColor=F2E8D8" alt="Android 10 or later">
  <img src="https://img.shields.io/badge/ABI-arm64-5C5752?style=for-the-badge&labelColor=050505" alt="arm64">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-5C5752?style=for-the-badge&labelColor=050505" alt="GPL-3.0"></a>
  <br>
  <sub>The official release. <a href="https://voxmachina.audio">voxmachina.audio</a></sub>
</p>

<p align="center">PCM and DSD (Native, DoP, and DSD Modulated) over its own USB transport, UAC1
and UAC2, USB headphones included, from your local library or your own network.
Android and Bluetooth output remain, for those who would choose convenience.</p>

<p align="center">
  <img src="docs/images/verdicts.png" alt="Three tracks, three verdicts: Bit Perfect, DSD Modulated, Lossless Processing" width="860">
</p>

<p align="center"><sub>Every track wears its truth.</sub></p>

<p align="center"><strong>Nothing is added. Nothing is taken. The Engine does not lie.</strong></p>

## Two camps, and a third way

Music players fall, roughly, into two camps.

The first can reach bit-perfect, but makes of the listener an audio engineer: a
thicket of knobs, each one a chance to get it wrong, and the joy of listening
lost somewhere among them.

The second is polished and effortless, and tells you nothing. The signal goes
down the accursed AudioFlinger path, is mixed and resampled out of sight, and
no surface admits what became of it.

Vox Machina stands apart from both. You do not configure a signal chain; you
choose a doctrine. Select Bit Perfect, and the Engine does the rest: the
transport, the format, the rate, the DAC's own volume. Then it proves the
result.

Beneath it lies an unhealthy obsession with truth. Nothing the Engine tells
you is assumed: what it claims, it has witnessed, and what it cannot verify, it
says it cannot. Every decision is shown, every transformation is named, and
every detail can be opened.

But never as a raw forest. Truth that must be dug for is truth withheld, and
truth thrown at you in a heap is no better. So it is given with taste:
always within reach, and never in the way.

That is the standard.

## At a glance

<table>
<tr>
<td width="33%"><strong><a href="#the-sealed-witness">The Sealed Witness</a></strong><br>Bit-perfect proven, not declared: checksums at the output and at the USB handoff, compared live.</td>
<td width="33%"><strong><a href="#the-passage">The Passage</a></strong><br>The Engine's own USB isochronous transport, UAC1 and UAC2. AudioFlinger never sees the audio.</td>
<td width="33%"><strong><a href="#the-level-and-the-measure">The Level and the Measure</a></strong><br>Hardware volume and loudness normalization that leave the samples untouched.</td>
</tr>
<tr>
<td><strong><a href="#the-aureate-furnace">The Aureate Furnace</a></strong><br>A float64 resampler, about 250 dB of image suppression, four filter philosophies.</td>
<td><strong><a href="#dsd">DSD</a></strong><br>Native DSD to DSD2048, DoP, DST and DSD-in-WavPack; PCM modulated to native DSD.</td>
<td><strong><a href="#the-chambers">The chambers</a></strong><br>Thirty-one-band equalizer, convolver, crossfeed, BassPrint. Entered at your word; absent under Bit Perfect.</td>
</tr>
</table>

## Testament

<table>
<tr>
<td width="33%" valign="top"><em>“VOX is spectacular! It sounds like it's the only true bit-perfect Android music player. It's so clean. Maybe better than WASAPI exclusive from my PC. Also, there are no audio hiccups while opening or using other apps.”</em><br><br><sub>— Head-Fi</sub></td>
<td width="33%" valign="top"><em>“For me it is the cleanest sounding bit-perfect mode… very natural, even organic and very transparent. It also has a classy UI. Scanning is very fast, UI is fast.”</em><br><br><sub>— Head-Fi</sub></td>
<td width="33%" valign="top"><em>“When I actually tried switching between UAPP and Vox Machina on the same device, it wasn't difficult to notice which one was actually better.”</em><br><br><sub>— Head-Fi</sub></td>
</tr>
<tr>
<td width="33%" valign="top"><em>“I have USB Audio Player Pro, Neutron Audio Player, NePlayer, Onkyo, and JRiver installed — bought all of them, and they're all great. But this one, via cable, blows them all away. Bit-perfect is especially something special.”</em><br><br><sub>— Play Store reviewer</sub></td>
<td width="33%" valign="top"><em>“Sound has proper dynamic heft — not lean, very open and 3D. Transparency is grain-free, so it doesn't mess with timbre.”</em><br><br><sub>— Play Store reviewer</sub></td>
<td width="33%" valign="top"><em>“A very good, clean-sheet USB DAC music player. It shows details of your USB DAC and audio path that you can't find anywhere else. Honestly and transparently. No secrets here.”</em><br><br><sub>— Play Store reviewer</sub></td>
</tr>
<tr>
<td width="33%" valign="top"><em>“All my music files showing — 36,806 tracks. Scan and load time is way way faster than the only music player I use that can load more than 30k files.”</em><br><br><sub>— Audio Science Review forum</sub></td>
<td width="33%" valign="top"><em>“The first music player app with worldbuilding and major creativity behind it. All other music players just play your music — Vox Machina has a story to tell.”</em><br><br><sub>— Play Store reviewer</sub></td>
<td width="33%" valign="top"><em>“One can feel the care and labor poured into its creation through every detail. The Engine endures.”</em><br><br><sub>— Play Store reviewer</sub></td>
</tr>
</table>

<p align="center"><sub>Lightly edited for clarity. Head-Fi, in <a href="https://www.head-fi.org/threads/vox-machina-best-android-usb-audio-music-player.980218/">Vox Machina</a> and <a href="https://www.head-fi.org/threads/what-is-the-best-android-music-app-for-sound-quality.980070/">the best Android music app for sound quality</a>. More at <a href="https://voxmachina.audio/#testament">voxmachina.audio</a>.</sub></p>

<p align="center"><img src="docs/images/divider.png" alt="" width="420"></p>

## The doctrines

Four fidelity doctrines govern the Engine. The listener selects, and the Engine
answers:

- **Wide**: one output format, set by you or chosen by the Engine; every track
  conforms to it, with customizable crossfade.
- **Source Matching**: native sample rates preferred above all else.
- **Bit Perfect**: integer PCM to the wire without float conversion, without
  DSP, without headroom adjustment. Native DSD to DSD2048 on a dedicated
  transport. Nothing is added. Nothing is taken.
- **DSD Modulated**: the Engine's own delta-sigma modulator turns each PCM track
  into native DSD, DSD64 through DSD1024, on its own transport. No DoP.

Every track wears its truth: BIT PERFECT, LOSSLESS PROCESSING, DSP ACTIVE, or
DSD MODULATED.

<p align="center">
  <img src="docs/images/paths.png" alt="Fidelity Paths and the Bit Perfect Playlist" width="590">
</p>

## The Sealed Witness

**Bit-perfect is not merely declared; it is proven.** CRC32 checksums are taken
at two points: on the Engine's formatted output, and on the same bytes at the
moment they are handed to USB, the last the Engine touches. The two are
compared in real time, per chunk.
Match, and the signal crossed the Engine untouched; diverge, and the Engine
names the cause. The verdict is shown live: VERIFIED, ALTERED, MISMATCH, or
UNVERIFIABLE.

<p align="center">
  <img src="docs/images/witness.png" alt="The Pipeline Card for each verdict: integrity verified, PCM modulated to DSD256, and 44.1 kHz resampled to 384 kHz" width="860">
</p>

<p align="center"><sub>The Pipeline Card: the path each signal took, stated in full.</sub></p>

## The Passage

The Engine carries the signal to the wire itself. AudioFlinger does not see the
audio path. A native worker at urgent-audio priority writes USB isochronous
packets directly to the DAC, UAC1 and UAC2. Same-format track transitions cross
with zero gap. Per-DAC descriptors are read and shown; nothing about the device
is guessed.

## The Level and the Measure

Volume is where a bit-perfect claim is most quietly surrendered. The Engine
moves the arithmetic off the samples entirely.

- **Hardware volume.** Where a DAC exposes a Feature Unit, the Engine commands
  it directly, in steps down to a tenth of a decibel where the device allows.
  The DAC adjusts in silicon; the wire stays bit-perfect.
- **Bit-perfect loudness normalization.** ReplayGain from the tag, or the
  Witnessed Measure: each track measured by ITU-R BS.1770, the ground beneath
  EBU R128, never touching your files. The correction rides the hardware
  volume, so the samples pay nothing and the Sealed Witness still reads
  VERIFIED. Loudness matched and bit-perfect kept, both at once.
- **Native DSD, leveled without being lessened.** The prevailing practice is to
  decimate DSD to PCM in order to level it. The Engine refuses the trade: the
  figure is derived from a reading taken to one side, and the one-bit stream
  that reaches the DAC is never touched.

## The Aureate Furnace

The Engine's own resampler, forged from first principles. Images and aliases
suppressed by about 250 dB, computed in float64, the same result bit for bit on
every phone. Four filter philosophies: Mathematical, Minimum Phase, Apodizing,
Brickwall.

Measured against libsoxr at its Very High Quality setting across 272 rate
pairs: level with or ahead of it in all but six, and in those six behind by
under 0.0002 dB. The
bench that produced those figures is in `tools/resampler_bench/`.

It engages only when the source rate does not match the DAC's. When they match,
the resampler does not exist in the chain.

## DSD

- Native DSD for DACs that declare it, DSD64 through DSD2048, and DoP.
- DSD-in-WavPack and DST-compressed DSDIFF, decoded natively.
- **The Sovereign Decimator** carries DSD to PCM when DSP or digital volume is
  active, at parity or better with the leading open-source converter on every
  measure the Engine tests.
- **DSD Modulated**: PCM made native DSD by the Engine's own modulator.

## The chambers

A full DSP suite in float64, entered only at the listener's word. Under Bit
Perfect, all DSP is absent; the processors never run.

<p align="center">
  <img src="docs/images/chambers.png" alt="The equalizer, BassPrint and the resampler" width="860">
</p>

- **Equalizer**: thirty-one bands, parametric or graphic, per-band bypass, and
  an AutoEQ library of thousands of measured headphone profiles.
- **Convolver**: partitioned, for HRTF, room correction or speaker correction.
  It holds impulse responses of up to 131,072 taps, and a room's decay plays
  out whole at the end of a track.
- **Crossfeed** and per-channel **balance**.
- **BassPrint**: an equalizer lays one curve on every track; BassPrint reads
  each track and carries it toward the depth of low bass you choose, lifting
  only as far as it falls short. Where a recording never held the bass,
  Quadrature Sub-Octave Synthesis makes it. No limiter, and none needed.

The equalizer and convolver are measured closer to the exact design than two
open-source processors and a scientific reference library, on every benchmark.
On the USB paths, retune either one and the music never cuts.

## The library

The Engine reads every file the same way it will play it: with the same
decoder, the same witness. It surfaces complete catalogs where MediaStore
returns fragments, with their CUE sheets, playlists and folder artwork, at
speed.

<p align="center">
  <img src="docs/images/library.png" alt="The track list and the album view, each album marked with its format" width="590">
</p>

- **The Gilded Census**, the truth of measure: sample rate, bit depth, format,
  duration.
- **The Gilded Lineage**, the truth of identity: title, artist, album, drawn
  from ID3, Vorbis, MP4 atoms, native FLAC and the rest into one coherent
  library.

<table>
<tr><td><strong>Lossless</strong></td><td>FLAC (also inside Ogg, MP4 and Matroska), ALAC, WAV (integer and float), AIFF, WavPack, Monkey's Audio, TTA, TAK, WMA Lossless, TrueHD, MLP and DTS-HD Master Audio.</td></tr>
<tr><td><strong>DSD</strong></td><td>DSF, DFF (DST included), DSD-in-WavPack.</td></tr>
<tr><td><strong>Lossy</strong></td><td>MP3, AAC, Ogg Vorbis, Opus, WMA, Musepack, AC-3, E-AC-3 and DTS. Each is named by its true codec, in any container.</td></tr>
<tr><td><strong>Companions</strong></td><td>CUE sheets, M3U and M3U8 playlists (import and export), folder-level artwork, hub-mounted drives.</td></tr>
</table>

No format left behind. No folder unreached. No companion lost. No name invented.

## The Attested Identity

Opt-in. Where the Gilded Lineage reads what a file says of itself, the Attested
Identity listens: a track is identified by its acoustic fingerprint through
AcoustID, MusicBrainz and Discogs. Nothing is written to your tags until you approve it,
and any change can be undone.

<p align="center">
  <img src="docs/images/identity.png" alt="The AcoustID settings, the review of identified tracks, and choosing between editions of an album" width="860">
</p>

## The network

Your library across your own network: Subsonic, Jellyfin, Plex, and UPnP/DLNA.
Decoding stays home. A stream that would arrive transcoded is refused and
named, never silently downgraded.

## And the rest

Gapless playback. Lyrics from your own files. Luminous Immersion, where the
whole screen draws the Engine's signal as light. Sixteen animated ambients. The
Bit Perfect Playlist, which admits only what reaches the wire unprocessed on
the DAC you have connected. Smart playlists drawn from your own listening, on
your device alone. A home-screen widget. The Codex Machina, the Engine's
doctrine, inside the app.

<p align="center">
  <img src="docs/images/ambients.webp" alt="Four ambients behind the same track: Vesper Smoke, Noospherica, Aetheric Motes and Topographic" width="860">
</p>

No tracker. No profile. No third party. No data leaves.

<p align="center"><img src="docs/images/divider.png" alt="" width="420"></p>

## Limits, declared

- Mono and stereo only. A multichannel TrueHD or MLP plays the stereo
  presentation the file itself carries.
- Android 10 or later, arm64 only.
- The Engine's own transport needs a USB DAC or USB headphones. Without one,
  Android and Bluetooth output remain, and say what they are.
- Native DSD and hardware volume are offered only where the DAC itself
  declares them.

## Privacy

No data collected. No data shared.
What leaves the device leaves only at your word: the opt-in lookups and the
services you switch on yourself.
The [privacy policy](https://voxmachina.audio/privacy) says so in full.

## The makers

Vox Machina was written with machine intelligences. We say so plainly: an
engine that will not lie about its signal should not lie about its making.

Never haphazardly. The law was written first, and the code answers to it: a
charter for every organ of the Engine, a closed list of every place the code
may touch the Android audio path, a charter for what a test must prove before
its word is taken. Nothing is accepted on a maker's word, machine or man. The
hand that builds does not judge its own work; another judges it against the
law, and another walks the seams where two works meet. The figures on this
page are held to measurement, and the rigs are in `tools/`.

Structured, obsessive, impossibly thorough. The proof is in the
[doctrine](Doctrine/), and the account of how it came to be is
[On the Binding of the Makers](https://voxmachina.audio/scriptorium/on-the-binding-of-the-makers/).

<p align="center"><img src="docs/images/divider.png" alt="" width="420"></p>

## Finding your way

The Engine is governed by written law, and the law is published with the code.
Start with the charter; it is short.

### The law (`Doctrine/`)

| Read | For |
|---|---|
| [`charter.md`](Doctrine/charter.md) | What the Engine is, what it refuses, and the laws everything else answers to. Start here. |
| [`architecture.md`](Doctrine/architecture.md) | How the Engine is built: the pipeline domains, the sessions, the transport, the DSP chain. |
| [`laws_compendium.md`](Doctrine/laws_compendium.md) | Every law of every charter, gathered in one place. |
| [`geometric_canon.md`](Doctrine/geometric_canon.md) and [`ui_canonical_registry.md`](Doctrine/ui_canonical_registry.md) | The visual canon: how every surface is measured, scaled and worded. |
| [`library_charter.md`](Doctrine/library_charter.md), [`queue_charter.md`](Doctrine/queue_charter.md), [`threading_charter.md`](Doctrine/threading_charter.md) | The charters of the library, the queue and the threads. |
| [`diagnostic_surface_charter.md`](Doctrine/diagnostic_surface_charter.md) | What the Engine must show of itself, and how. |
| [`audioflinger_surface_allowlist.md`](Doctrine/audioflinger_surface_allowlist.md) and [`bounded_egress_paths.md`](Doctrine/bounded_egress_paths.md) | Every place the code may touch the Android audio path, and every place it may touch the network. Nothing else may. |
| [`test_attestation_charter.md`](Doctrine/test_attestation_charter.md) | What a test must prove before its word is taken. |

Each law file states its tier under its title. [`CONTRIBUTING.md`](.github/CONTRIBUTING.md) says what the
tiers mean and how a change to the law is proposed.

### The map (`docs/`)

| Read | For |
|---|---|
| [`ORIENTATION.md`](docs/ORIENTATION.md) | How the Engine is put together, in one page: a track's path from file to DAC, and where the code lives. |
| [`patch_notes/`](docs/patch_notes/) | What changed, release by release. |

### The code

| Look in | For |
|---|---|
| `app/src/main/cpp/usb_iso_transport.cpp` | The Passage: the USB isochronous transport. |
| `app/src/main/cpp/resampler_*.cpp` | The Aureate Furnace. |
| `app/src/main/cpp/dsd_decimator.cpp`, `dsd_modulator.cpp` | The Sovereign Decimator and the DSD modulator. |
| `app/src/main/cpp/convolver.cpp`, `eq_processor.cpp` | The chambers. |
| `app/src/main/java/com/voxmachinaaudio/player/engine/` | The Engine proper: policy, regime, sessions, queue, USB. |
| `app/src/main/java/com/voxmachinaaudio/player/ui/` | Every surface the listener sees. |

### The proof (`tools/`)

| Look in | For |
|---|---|
| `tools/resampler_bench/` | The resampler and decimator benches, their frozen records, and the peers they are measured against. |
| `tools/tempered_bench/` | The DSP benches and the open-source peers they are measured against. |
| `tools/native_measure/` | The loudness meter's equality rig. |

Read them; hold us to them.

## Building a debug APK

You need:

- A JDK for Gradle. The build asks for a version 21 toolchain
  (`gradle/gradle-daemon-jvm.properties`); Android Studio's bundled runtime works.
  The Gradle wrapper in the repository fetches Gradle 9.3.1.
- The Android SDK with platform 36 (`compileSdk` 36, minor API level 1;
  `minSdk` 29; `targetSdk` 36), as `app/build.gradle.kts` states.
- The Android NDK, version `28.2.13676358`, pinned in `app/build.gradle.kts`.
- CMake 3.22.1 or later (`app/src/main/cpp/CMakeLists.txt`).

On Windows, some file names in the repository are longer than the default path
limit. Set `git config --global core.longpaths true` before you clone.

Then, from the repository root:

```
./gradlew assembleDebug
```

The APK is written under `app/build/outputs/apk/debug/`. Only the `arm64-v8a`
ABI is built.

Notes:

- `local.properties` is optional. The build reads service keys and signing
  settings from it when it is present and uses empty values when it is absent.
  Gradle still has to know where the Android SDK is, through `sdk.dir` in that
  file or the `ANDROID_HOME` environment variable.
- **A debug build runs. A release build you sign yourself stops at start-up, by
  design.** This is the True Seal. The app checks the certificate it was signed
  with against the project's own release certificates
  (`app/src/main/cpp/seal_check.cpp`), and a release build signed with any
  other key does not pass that check. It guards the official release against
  re-signed copies. To ship a release of your own, put the SHA-256 fingerprint
  of your certificate in `app/src/full/cpp/seal_fingerprints.h`, and ship it
  under your own name: `TRADEMARKS.md` gives the rule for builds signed with
  another key.
- The screenshot-test reference images under
  `app/src/screenshotTestDebug/reference/` depend on the machine that renders
  them. A screenshot validation run on a different Java runtime can report
  differences that are not defects.

## Contributing

See [`CONTRIBUTING.md`](.github/CONTRIBUTING.md).

<p align="center"><img src="docs/images/divider.png" alt="" width="420"></p>

## Open here, official on Play

The source is free software under the GNU General Public
License, version 3 only, with the additional terms in `ADDITIONAL-TERMS.md`.
The official release is the one on
[Google Play](https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player).

You may build, run and modify the code. What you may not do is ship it under
this name. From `TRADEMARKS.md`, "The rule: your key, your name": builds
"signed with MagosVox's release key are **Vox Machina**. A build signed with
any other key and distributed to others is a different app and needs its own
name, logo and icon." Read `TRADEMARKS.md` itself; it is the rule, and this
paragraph is not.

## License

From `NOTICE`: "Vox Machina is licensed under the GNU General Public License,
version 3 only (see LICENSE), with the additional terms and the additional
permission in ADDITIONAL-TERMS.md." and "Third-party components are not covered
by those terms. They keep their own licenses, stated with each component or in
the list of third-party licenses that comes with Vox Machina." and "No rights
under trademark law are granted in the names, marks, logos or icons of Vox
Machina. See TRADEMARKS.md." Read the four files themselves: `LICENSE`,
`ADDITIONAL-TERMS.md`, `NOTICE` and `TRADEMARKS.md`. They are the terms; this
paragraph is not.

## Beyond this page

- [voxmachina.audio](https://voxmachina.audio): the Engine, declared in full.
- [Dossiers](https://voxmachina.audio/dossiers/): DACs the Engine has witnessed.
- [Dispatches](https://voxmachina.audio/dispatches): what changed, release by
  release. The same notes are in [`docs/patch_notes/`](docs/patch_notes/).
- [FAQ](https://voxmachina.audio/faq) and
  [Lexicon](https://voxmachina.audio/lexicon): questions answered, terms named.
- [Discord](https://discord.gg/kRG9QtxJeW) and the
  [Facebook group](https://www.facebook.com/groups/2384790932042256): where
  listeners gather.

## Support

Vox Machina asks nothing of its listeners. For those who would give anyway,
there is [Ko-fi](https://ko-fi.com/magosvox). Donations
pay for the services, tools and hosting that keep Vox Machina running, and for
time spent on it.

<p align="center">
  <img src="https://voxmachina.audio/vox-mark.jpg" alt="The Vox Machina sigil" width="140">
</p>
