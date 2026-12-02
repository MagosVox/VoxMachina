Keepers of the Reliquary,

This has been a large and arduous turning, and it has ended in success. The Forge has remade the Fidelity Policy called Wide, and rebuilt and refined two of the Engine's conversion stages from first principles: the resampler, which now bears the name of the Aureate Furnace, and the Sovereign Decimator, which carries DSD to PCM. It also cures, amongst many others, a fault of loudness that could be heard. If Wide was your Fidelity Policy, read the first section below: the Engine moves the default policy to Source Matching. The following rites were performed, sealed, and sanctified:

**The Chosen Measure**
- Wide now holds a single output format for each DAC, chosen automatically or set by you: a rate and a bit depth, in Settings → Fidelity Paths, beneath the Wide row once Wide is chosen. All tracks, DSD included, and regardless of sample rate or bit depth, are reshaped to conform to that choice.
- As a result of holding a single, constant output, Crossfade is now offered under Wide alone. *Transition length* (up to 12 s) blends the close of each track into the opening of the next; *Skip length* (up to 3 s) blends a skip into the track you skip to. Advanced Diagnostics shows a Crossfade line reading Mixing while the two sound together. Codex Machina Entry XII gives the full account.
- Source Matching is now the default Fidelity Policy, for a new installation and for an old. Because Wide's meaning has changed, a policy of Wide set before this version is moved once to Source Matching; Wide waits for you to choose it again.
- The output format settings once fixed in the Artificer's Annex are retired. If you had set any, a notice names them once; the one format of your choosing now lives beneath Wide.

**The Aureate Furnace**
- This is the resampling stage that brings PCM to the rate your DAC is set to, and it has been remade and refined in the Engine's own design. Where the DAC takes a track at the track's own rate, the Furnace does not run.
- It is built to one principle: that conversion should leave nothing behind that could reach your DAC. It is designed to suppress what conversion leaves behind, its images and aliases, by about 250 dB, and what remains lies below the floor of a 24-bit word.
- It is measured against the leading industry-standard resampler across 272 rate pairs, in all four filter modes, on every count of quality the Engine tests. In all but six of those comparisons it comes closer to the ideal than that resampler, or stands level with it. The six lie in the Minimum Phase mode, at four rate pairs, and in none does the Furnace fall short by more than 0.0002 dB.
- Its passband holds true across all 272 rate pairs: up to 20 kHz at 44.1 kHz, and in proportion at every other rate, it is flat to within one ten-billionth of a decibel in the Mathematical and Brickwall modes, and to within 0.00003 dB in Minimum Phase and Apodizing. Its −3 dB point lies at 97.6 per cent of the lower rate's Nyquist frequency in the Mathematical and Minimum Phase modes, at 98.7 per cent in Brickwall, and at 94.3 per cent in Apodizing.
- Its own arithmetic leaves noise about 257 dB below full scale, at the limit of what the Engine's measurement can read, at all 272 rate pairs and in all four filter modes. At its worst rate pair, that resampler's noise rises to about 192 dB below.
- It computes in double precision (float64), and is built to be deterministic: it returns the same result, bit for bit, on every phone.
- The readout now names the filter mode that is actually running, no longer merely the one last chosen.

**The Sovereign Decimator**
- This is the specialized stage that converts DSD to PCM, and it too has been remade and refined. It is a fixed cascade of two to four filter stages for each decimation ratio, designed beforehand and only read as the music plays.
- From DSD64 up to DSD2048, it measures at parity or better against the leading industry-standard open-source converter on every count of quality the Engine tests. It falls behind on none of them.
- Throughout that span it yields no ground: aliases are held at least 204 dB down and the stopband at least 188 dB down, the passband is flat to within about one billionth of a decibel from 0 to 20 kHz, and the −3 dB point lies at 95.2 per cent of the output's Nyquist frequency.
- On a 1 kHz test tone encoded to DSD, noise and distortion from 20 Hz to 20 kHz lie 140 dB below the tone at DSD64, and about 154 dB below it from DSD128 upward: lower than that converter at every rate.
- The loudness of every DSD track measured before this version is measured again automatically with the new stage.
- Codex Machina Entry VII gives the full account.

**Housekeeping**
- *The Abiding Level.* A fault you could hear is cured. On a gapless advance, the incoming track could lose its measured loudness and play from start to end as though it had never been measured: at its tagged gain where the file carried one, otherwise at a fallback set 5 dB down. Skipping back to the same track restored it, which is how it hid. Every gapless advance now keeps the incoming track's measured level.
- *The Concordant Postures.* The six Fidelity Policies were laid side by side, concern by concern, to find where they had drifted apart. Where two treated one case differently without cause, they now share one rule. What that changes for you:
  - Under Bit Perfect, on a stereo DAC, a mono track that follows another mono track is now prepared in advance and joins it without a gap. Before, it began unprepared.
  - Under Source Matching, the Wright's Whetstone is now offered wherever a DSD track is converted to PCM below 32 bits, as when digital volume or the equalizer is engaged, or on a DAC without native DSD. The Engine dithers there; until now the control stood greyed.
  - The Artificer's Annex now draws the path of the playing track as that track was built. After a change of Fidelity Policy in the middle of a track, it no longer draws the new policy's path over a track still sounding under the old.
- *The True Boundary.* True peak is now measured through the BS.1770 Annex 2 filter, so the limit on loudness boost no longer sits too high on loud masters; tracks measured before are measured again automatically. A track's loudness normalization now takes effect exactly where that track begins, no longer on the last moments of the track before it.
- *The Kept Sequence.* A very short track no longer causes the track after it to be skipped.
- *The Sounding Track.* In the moment between two tracks, seek, skip, previous, and stop now act on the track you hear. An edit to the queue (a shuffle, a repeat, an insert, or a move) no longer lets the track that was formerly next play in place of the new one.
- *The Culled Echo.* Clean Up Duplicates in a playlist now also removes repeats of the same track, keeping the first.
- *The Settled Shelf.* Playlist titles hold still while you scroll.
- *The Parted Ways.* The fidelity section of Settings is now headed Fidelity Paths. Wide, Source Matching, Bit Perfect, and DSD Modulated stand under *The Sacred Paths*, which require a USB DAC; Heretical and Penitent stand under *The Wayward Paths*, which route through system audio and require no USB DAC. The descriptions of the Sacred Paths are shortened.
- *The Rightful Places.* Every group in Settings now closes in the same way. Where a server asks for credentials, and on the Servers page while none is enrolled, the Engine now names Plex beside Subsonic and Jellyfin.
- *The Spoken Measure.* The Charta Obscura now gives a measured track's loudness as a figure, as in *Loudness: Measured at -14.2 LUFS*, the same figure Advanced Diagnostics shows.
- *The Lift of the Drifting Orbs.* Chromatic Drift and Bokeh Orbs burn brighter, and the colours they draw from a dark cover are raised, so the whole field is no longer dim.
- *Ambient Backgrounds.* Dual Parallax is brighter and moves further. Prismatic now parts its red and blue about the green in a slow orbit, where before they swayed faintly side to side. Where the system asks for reduced motion, both still come to rest.
- *The Overtaken Page.* The Codex Machina is brought level with all of the above.

Access the Engine: https://play.google.com/store/apps/details?id=com.voxmachinaaudio.player

Visit the Temple: https://voxmachina.audio

Thought of the Day: *"Be slow to alter, and swift to preserve."*

The Great Work continues.
