# x3-java

A pure-Java decoder (and encoder) for the **X3** lossless acoustic codec. X3 is the lossless compression algorithm
used by Ocean Instruments **SoundTrap** recorders in their `.SUD` container
format. 

The X3 algorithm was originally described in this paper: 

Mark Johnson, Jim Partan, Tom Hurst; Low complexity lossless compression of underwater sound recordings. 
J. Acoust. Soc. Am. 1 March 2013; 133 (3): 1387–1398. 
https://doi.org/10.1121/1.4776206

This implementation targets JDK 25, built around the Foreign Function & Memory API,
virtual threads, and allocation-free hot paths — no JNI, no native libraries.


## Requirements

- JDK 25 (the build pins a Gradle toolchain to `25`, so any installed JDK works —
  Gradle will provision 25 itself if needed).
- Git LFS — `test/*.sud` and `test/*.wav` fixtures are tracked via
  [`.gitattributes`](.gitattributes); run `git lfs pull` after cloning if those
  files look like small pointer stubs.
- No other native dependencies. The Gradle wrapper (`gradlew` / `gradlew.bat`)
  is checked in, so no local Gradle install is required.

## Build

```bash
./gradlew build   # compile + run the full test suite
./gradlew test    # tests only
```

`./gradlew test` exercises the codec against real fixtures: a full 83 MB
SoundTrap `.SUD` capture, round-trip `.wav` ↔ `.x3` conversion (lossless
bit-for-bit), and parallel-vs-sequential decode equivalence.

## Running

This repo is a **library**, not a CLI application — there's no `./gradlew run`.
Two runnable entry points exist for manual testing and performance work:

### GUI verification app

```bash
./gradlew runTestApp
```

Opens a small JavaFX window with a single drop zone. Drag in one `.x3` (or `.x3a`) file
and it converts on a background thread, same as before. Drag in one or more
`.SUD` files, or a folder (scanned recursively for `.SUD` files), and they
decode in parallel across virtual threads, with an overall progress bar and a
per-file status list. Every output gets a `.wav` (and a `.xml` metadata
sidecar, when metadata is available) next to its source file.
This is test scaffolding for manually verifying the decoder end-to-end — it's
not part of the library API and isn't exported from the Java module.

### Benchmarks

```bash
./gradlew jmh                                        # all JMH microbenchmarks
./gradlew jmh -Pjmh.includes=.*BitstreamReader.*      # filter to one benchmark
./gradlew conversionBenchmark                         # wav<->x3 throughput, CSV output similar to x3-rust benchmark
```

`conversionBenchmark` runs the same six-file suite (`GI16`, `GI60`,
`GR48`, `LI192`, `NO96`, `PI240`) used throughout development to track
encode/decode MB/s and compression ratio.

## Usage

The public API lives in two packages: `edu.cornell.raven.x3a` (codec, readers,
file conversion) and `edu.cornell.raven.x3a.sud` (the `.SUD` container +
facade) — the only two packages exported by the JPMS module
(`src/main/java/module-info.java`). Everything in
`edu.cornell.raven.x3a.internal` is implementation detail and unreachable from
other modules.

### Decoding, container-agnostic

`X3Streams.open` sniffs the file's magic bytes and returns an `X3StreamingDecoder`
— `X3ArchiveStreamingDecoder` for a bare `.x3` archive, `sud.SudStreamingDecoder` for a `.SUD`
container. Prefer this over naming a concrete decoder: SoundTrap file naming is
inconsistent, so the extension is not a reliable signal.

```java
import edu.cornell.raven.x3a.X3Streams;
import edu.cornell.raven.x3a.X3StreamingDecoder;

try (X3StreamingDecoder reader = X3Streams.open(Path.of("recording.sud"))) {
    int channels = reader.channels();           // also sampleRate(), bitDepth(), totalSamples()

    short[] window = new short[65536 * channels]; // allocate once, reuse per window
    long offset = 0;
    while (offset < reader.totalSamples()) {
        int got = reader.decodeSamplesInt(offset, 65536, window);
        if (got <= 0) break;
        // ...consume window[0, got * channels)...
        offset += got;
    }
}
```

Both readers index frame boundaries at open time, so reads are random-access:
only the frames a window touches get decoded. `decodeSamplesFloat` is also
available, normalizing to `[-1.0f, 1.0f]` on the fly. Both methods decode
directly into a caller-owned buffer — no allocation on the steady-state path.

Malformed framing or corrupt coded data surfaces as `X3FormatException`, an
`IOException` subclass, so callers can distinguish a bad file from an I/O
failure without catching runtime exceptions.

Construct `sud.SudStreamingDecoder` or `X3ArchiveStreamingDecoder` directly when you already know
the container and want its type-specific extras — `SudStreamingDecoder.metadata()`
(device tags, `xmlConfig()`) or `X3ArchiveStreamingDecoder.xmlConfig()`.

### Bulk (whole-file) decode and encode

`X3BulkDecoder` / `X3BulkEncoder` are the bulk half of the API: one file in, one
buffer out. They share the streaming decoders' framing and parallel decode
engine, so output is identical — only the access pattern differs. For archives
too large to hold decoded, use `X3Streams.open` and read bounded windows instead.

```java
import edu.cornell.raven.x3a.X3BulkDecoder;
import edu.cornell.raven.x3a.X3BulkEncoder;

X3BulkDecoder.DecodedArchive dec = X3BulkDecoder.decode(Path.of("out.x3"));
// dec.sampleRate(), dec.channels(), dec.pcm() (interleaved short[]), dec.xml() (embedded config)

// An archive already in memory is wrapped, not copied:
X3BulkDecoder.DecodedArchive fromBytes = X3BulkDecoder.decode(archiveBytes);

byte[] archive = X3BulkEncoder.encode(pcm, frames, channels, sampleRate);
```

Frame headers and their CRCs are always verified. Payload CRCs are *not*, by
default — that means a full extra pass over every compressed byte, and corrupt
payloads almost always surface anyway as a bitstream underrun or an invalid
Rice/BFP code. Ask for the strict check when you need to tell "corrupt input"
from "decoder bug":

```java
X3BulkDecoder.decode(path, DecodeOptions.defaults().withVerifyPayloadCrc(true));
```

### Streaming encode

`X3ArchiveWriter` writes an archive from PCM that arrives in chunks, so a long
recording never has to sit in memory. Chunks can be any size; the output is
byte-identical to `X3BulkEncoder.encodeTo` for the same PCM. `close()` writes
the last partial frame and closes the stream. To complete the archive and keep
the stream open, call `finish()` instead.

```java
import edu.cornell.raven.x3a.X3ArchiveWriter;

try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(path));
     X3ArchiveWriter writer = new X3ArchiveWriter(out, channels, sampleRate)) {
    writer.write(pcm, 0, frames); // interleaved short[]; repeat per chunk
}
```

Frames hold up to 10,000 samples per channel, fewer at higher channel counts
(2,000 at 8 channels), so that no frame payload can reach the 32,736-byte limit
of the reference x3 decoder.

### Converting `.wav` ↔ `.x3`

```java
import edu.cornell.raven.x3a.X3Files;

X3Files.wavToX3a(Path.of("in.wav"), Path.of("out.x3"));
X3Files.x3aToWav(Path.of("out.x3"), Path.of("roundtrip.wav"));
```

`.x3` is the conventional extension, but the library never checks it. Encoders
write to whatever path or stream you give them, and decoders recognize an
archive by its `X3ARCHIV` id, so older `.x3a` files open the same way.

### Reading metadata only

No PCM decode; works on both `.x3` and `.SUD`:

```java
X3Streams.X3Header header = X3Streams.readHeader(Path.of("recording.sud"));
// header.sampleRate(), header.channels(), header.bitDepth(), header.frames(), header.deviceId()
```

### Tuning decode concurrency

`X3ArchiveStreamingDecoder`, `sud.SudStreamingDecoder`, `X3Streams.open`, and
`X3BulkDecoder.decode` all accept a `DecodeOptions`:

```java
DecodeOptions opts = DecodeOptions.defaults().withMaxConcurrency(2);
```

Defaults cap per-decoder concurrency at `min(4, cores/2)` with a process-wide
shared limiter on by default (so many decoders in one process don't
oversubscribe CPU) — override via `-Dx3a.decode.maxConcurrency=N` /
`-Dx3a.decode.sharedLimiter=false`, or programmatically.

## Design

The codec was reverse-engineered against a real SoundTrap fixture (no vendor
spec was available) and cross-validated against OceanInstruments' own export
tooling and the public `x3-rust` reference implementation.
Hard performance rules for anyone touching decode/parse/math paths are in
[`AGENTS.md`](AGENTS.md).

**Package layout:**

| Package | Role |
| --- | --- |
| `edu.cornell.raven.x3a` | Public API: `X3StreamingDecoder`, `X3Streams`, `X3ArchiveStreamingDecoder`, `X3BulkDecoder`/`Encoder`, `X3ArchiveWriter`, `X3Files`, `X3FrameDecoder`/`Encoder`, `DecodeOptions`, `X3FormatException` |
| `edu.cornell.raven.x3a.sud` | `.SUD` container: `SudFileMapper`, `FileMetadata`, `TelemetryCallback`, facade `SudStreamingDecoder` |
| `edu.cornell.raven.x3a.internal` | Not exported: `BitstreamReader`/`Writer`, `ChunkPipeline`, `ChunkIndex`, `ArchiveIndex`, framing/CRC helpers |

Dependency direction is one-way (`.sud` → core `x3a`), so the codec can be
used standalone on bare `.x3` archives without any SUD-container concept.

**Key techniques:**

- **Zero-copy file access** — `.SUD` and `.x3` files are mapped off-heap via
  `FileChannel` + `Arena`/`MemorySegment` (FFM API); metadata and chunk
  indexing walk the mapped memory directly rather than copying into `byte[]`.
- **In-memory chunk index** — a single pass builds a flat `long[]` index
  (`Sample_Offset`, `File_Byte_Offset`, `Chunk_Length`, `Frame_Timestamp` per
  chunk) enabling binary-search random seeking without on-disk sidecar files.
  `ChunkIndex` does this for `.SUD` records and `ArchiveIndex` for `.x3`
  frames, sharing one layout so both feed the same `ChunkPipeline`.
- **Allocation-free decode loops** — no heap allocation, boxing, or
  multi-dimensional arrays inside decode/math loops (flat interleaved
  `short[]`/`int[]` throughout); loops are kept branch-free and countable so
  the JIT can auto-vectorize them (see `AGENTS.md`'s four hard rules).
- **Virtual-thread parallel decode** — independent chunks/frames (each holds
  its own filter state) decode concurrently via
  `Executors.newVirtualThreadPerTaskExecutor()`, gated by local + optional
  process-wide `Semaphore` limits. One engine, `ChunkPipeline`, serves both
  containers and both access modes: streaming windows and whole-file bulk decode
  differ only in the window they ask for. A frame lying entirely inside the
  requested window decodes straight into the caller's buffer, so bulk decode
  — where every frame does — allocates and copies nothing beyond the output
  array itself.


## Project layout

```
src/main/java   library source (the two exported packages above)
src/test/java   unit + fixture-integration tests
src/jmh/java    JMH microbenchmarks + the wav<->x3a benchmark
src/tools/java  JavaFX verification app (not part of the library, not exported)
test/           wav/x3a/flac fixtures used by benchmarks
x3-rust/        reference Rust implementation, used for cross-validation only
```

## Trademark notice

SoundTrap (TM) is a trademark of Ocean Instruments New Zealand. This project
is an independent implementation and is not affiliated
with, funded by, or associated with Ocean Instruments.
