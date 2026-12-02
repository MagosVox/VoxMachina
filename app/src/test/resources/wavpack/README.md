# WavPack-DSD reference fixtures

**The `.wv` files are NOT committed — regenerate them with `make_fixtures.py`.** `*.wv` is
ignored at `.gitignore:44`, and this repo deliberately tracks no audio fixtures (the existing
`app/src/test/resources/dsd/` corpus is local-only too). A deterministic generator is the better
artifact anyway: it is a few KB instead of 7 MB, and it regenerates byte-identical files.

**Run this before `WavpackHeaderProbeReferenceFixtureTest`.** That JVM test
(`app/src/test/java/com/voxmachinaaudio/player/audio/wavpack/WavpackHeaderProbeReferenceFixtureTest.kt`)
is `WavpackHeaderProbe`'s R2 proof — it consumes `mc51_5p1.wv` through
`WavpackHeaderProbe.parseFromStream` and asserts `channelCount == 6`,
`compressionType == "WVDSD"`, and a plausible duration. Without a locally regenerated
`mc51_5p1.wv` it `Assume`-skips (not fails). Run `python make_fixtures.py --wavpack
/path/to/wavpack` here first if you want that test to actually exercise real
reference-encoder bytes.

Produced by the **WavPack 5.9.0 reference encoder** (BSD-3-Clause, `wavpack.exe` from the
author's own release), never hand-assembled. Standing rule **R2** of the Rite of the Named
Ceiling requires this: a fixture built from the same clean-room understanding as the decoder
reading it would be self-confirming and prove nothing.

The DSD *sources* are synthesised (a DSF is a thin container over raw 1-bit DSD), which is
deliberate and does not weaken R2 — the format under test is **WavPack**, and every block
header, group flag and sub-block in these files came from the reference encoder. Synthesising
the source is what makes per-channel content exactly known, so a channel transposition is
provable at the byte level instead of argued by ear.

## Bit order — read this before comparing bytes

The sources are DSF with `bitsPerSample = 1`, which is **LSB-first**. The engine emits
**MSB-first** (`WavpackHeaderProbe.kt` declares `DsdBitOrder.MSB_FIRST` for this path).
**Engine output is therefore the bit reversal of the source bytes below.** `0x69` decodes to
`0x96`, `0x6a` to `0x56`, `0x6b` to `0xd6`.

This is a documented convention, not corruption. It was misread as a decoder value-defect once
during G2 and nearly cost an unnecessary change to `WvDsdDecoder`. Do not repeat that.

## The fixtures

### `mc51_5p1.wv` — 5.1 multichannel, G3's headline proof
Six channels, 24 blocks each, `blockSizePerChannel = 4096`, DSD64.

**Ground truth:** channel `c` (0–5), block `b` (0–23) is the constant byte `(0x10*(c+1) + b) & 0xFF`
for the whole 4096-byte block. So channel 0 block 0 is `0x10`, channel 5 block 0 is `0x60`,
channel 0 block 1 is `0x11`. Compare against the **bit reversal** of these.

Its group structure, as the reference encoder actually emits it:

| block | INITIAL | FINAL | MONO | channels |
|---|---|---|---|---|
| 0 | yes | no | no | 2 |
| 1 | no | no | yes | 1 |
| 2 | no | no | yes | 1 |
| 3 | no | yes | no | 2 |

Four members shaped **(2, 1, 1, 2)**, summing to **6**. Members *replicate* `block_index`; they do
not partition it. Middle members carry neither flag. This is why I-G3.1 insists channel count is
`Σ ExtractChannels(member.flags)` and never member count.

### `false_stereo_identical.wv` — G2's proof
Stereo, L and R byte-identical, so the encoder sets `FALSE_STEREO` (bit 30) on **every** block.
Payload is mono-shaped at exactly half the width of the equivalent distinct-channel file.
Block `b` is the constant byte `(0x69 + b) & 0xFF` in both channels.

Before G2 this file decoded to `0x55` — DSD idle, i.e. **silence** — end to end.

### `dsd_beyond_2p32.wv` — G1's 40-bit proof
Mono DSD512. 6.8 MB standing in for a 4.3 GB source, because constant-pattern DSD compresses to
nearly nothing. Its header genuinely crosses 2³²: `total_samples = 4,295,786,497` and, in the final
blocks, `block_index = 4,295,739,648`. Both high bytes observed as `0x01` while their own low words
wrapped — which is how byte 10 (`block_index` high) and byte 11 (`total_samples` high) were told
apart. Exercises header and index arithmetic only; the payload is uniform by design.

**Note:** for DSD, WavPack counts `total_samples` in **packed bytes** (samples ÷ 8), not DSD
samples. That is why the 2³² boundary is reached by roughly 50 minutes of DSD256 or 25 of DSD512 —
ordinary album length, not a contrived file.

## Regenerating

`make_fixtures.py` rebuilds all three deterministically. It needs the WavPack 5.9.0 CLI on `PATH`
or passed via `--wavpack`. Running the encoder is not a clean-room breach; reading its source
would be, and was not done to derive any of this.
