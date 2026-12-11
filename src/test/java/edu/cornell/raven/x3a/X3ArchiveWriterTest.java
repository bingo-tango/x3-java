package edu.cornell.raven.x3a;

import edu.cornell.raven.x3a.internal.BitstreamWriter;
import edu.cornell.raven.x3a.internal.X3FrameHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Covers [X3ArchiveWriter]: byte identity with [X3BulkEncoder] for any chunking, round trips
/// through the decoders, argument and lifecycle errors, and frame sizing for 8-channel noise.
class X3ArchiveWriterTest {

    private static final int RATE = 48_000;
    private static final X3FrameEncoder DEFAULTS = new X3FrameEncoder();

    @TempDir
    Path tmp;

    // ---------------------------------------------------------------- byte identity

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 8})
    void anyChunkingMatchesBulkEncodeByteForByte(int channels) throws IOException {
        int spf = DEFAULTS.samplesPerFrame(channels);
        for (int frames : new int[] {spf * 3, spf * 3 + 137}) {
            short[] pcm = mixedSignal(frames, channels, 11);
            byte[] expected = X3BulkEncoder.encode(pcm, frames, channels, RATE, DEFAULTS);

            List<String> failures = new ArrayList<>();
            for (int size : new int[] {1, spf - 1, spf, spf + 1, frames}) {
                byte[] actual = writeInChunks(pcm, frames, channels, () -> size);
                if (!Arrays.equals(expected, actual)) {
                    failures.add("fixed chunks of " + size);
                }
            }
            // The handoff's edge sizes in sequence, then whatever is left in one chunk.
            int[] script = {0, 1, spf - 1, spf, spf + 1};
            int[] step = {0};
            byte[] scripted = writeInChunks(pcm, frames, channels,
                    () -> step[0] < script.length ? script[step[0]++] : Integer.MAX_VALUE);
            if (!Arrays.equals(expected, scripted)) {
                failures.add("scripted edge sizes");
            }
            for (long seed = 1; seed <= 5; seed++) {
                SplittableRandom random = new SplittableRandom(seed);
                byte[] actual = writeInChunks(pcm, frames, channels,
                        () -> random.nextInt(8) == 0 ? 0 : random.nextInt(1, 2 * spf + 2));
                if (!Arrays.equals(expected, actual)) {
                    failures.add("random chunks, seed " + seed);
                }
            }
            assertTrue(failures.isEmpty(), channels + " ch, " + frames + " frames: " + failures);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 8})
    void encodeToMatchesWriterAndEncode(int channels) throws IOException {
        int frames = DEFAULTS.samplesPerFrame(channels) * 6 + 41;
        short[] pcm = mixedSignal(frames, channels, 5);

        ByteArrayOutputStream streamed = new ByteArrayOutputStream();
        X3BulkEncoder.encodeTo(streamed, pcm, frames, channels, RATE, DEFAULTS);

        assertArrayEquals(X3BulkEncoder.encode(pcm, frames, channels, RATE, DEFAULTS), streamed.toByteArray());
        assertArrayEquals(streamed.toByteArray(), writeInChunks(pcm, frames, channels, () -> 999));
    }

    // ---------------------------------------------------------------- round trips

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 8})
    void roundTripThroughStreamingDecoderIsBitExact(int channels) throws IOException {
        int spf = DEFAULTS.samplesPerFrame(channels);
        int frames = spf * 4 + 77;
        short[] pcm = mixedSignal(frames, channels, 3);
        Path file = tmp.resolve("rt" + channels + ".x3a");
        SplittableRandom random = new SplittableRandom(channels);
        Files.write(file, writeInChunks(pcm, frames, channels, () -> random.nextInt(0, 3 * spf)));

        try (X3StreamingDecoder decoder = X3Streams.open(file)) {
            assertEquals(RATE, decoder.sampleRate());
            assertEquals(channels, decoder.channels());
            assertEquals(frames, decoder.totalSamples());

            short[] all = new short[frames * channels];
            assertEquals(frames, decoder.decodeSamplesInt(0, frames, all));
            assertArrayEquals(pcm, all);

            // A window straddling a frame boundary.
            int start = spf - 10;
            short[] window = new short[50 * channels];
            assertEquals(50, decoder.decodeSamplesInt(start, 50, window));
            assertArrayEquals(Arrays.copyOfRange(pcm, start * channels, (start + 50) * channels), window);
        }
    }

    @Test
    void fullScaleWhiteNoiseOnEightChannelsRoundTrips() throws IOException {
        int channels = 8;
        int spf = DEFAULTS.samplesPerFrame(channels);
        int frames = spf * 3 + 5;
        short[] pcm = whiteNoise(frames, channels, 42);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, channels, RATE)) {
            writer.write(pcm, 0, frames);
        }
        byte[] archive = bytes.toByteArray();

        List<X3FrameHeader> headers = dataFrameHeaders(archive);
        assertEquals(4, headers.size());
        for (X3FrameHeader h : headers) {
            assertEquals(channels, h.channels);
            assertTrue(h.samples <= spf, "samples " + h.samples);
            assertTrue(h.payloadLen <= X3FrameEncoder.MAX_PAYLOAD_BYTES, "payload " + h.payloadLen);
        }
        X3BulkDecoder.DecodedArchive decoded = X3BulkDecoder.decode(archive,
                DecodeOptions.defaults().withVerifyPayloadCrc(true));
        assertEquals(frames, decoded.frames());
        assertArrayEquals(pcm, decoded.pcm());
    }

    /// The overflow the frame cap prevents: one uncapped 10,000-sample frame of this noise
    /// needs more bytes than the header's 16-bit length field can record.
    @Test
    void uncappedEightChannelNoiseFrameWouldOverflowTheLengthField() {
        int frames = DEFAULTS.samplesPerFrame();
        short[] pcm = whiteNoise(frames, 8, 42);
        BitstreamWriter bp = new BitstreamWriter();
        DEFAULTS.encodeFrame(pcm, 0, frames, 8, bp);
        assertTrue(bp.byteLength() > 0xffff, "payload " + bp.byteLength());
    }

    @Test
    void frameTimestampsFollowTheSampleCount() throws IOException {
        int rate = 44_100;
        int channels = 2;
        int spf = DEFAULTS.samplesPerFrame(channels);
        int frames = spf * 3 + 123;
        short[] pcm = mixedSignal(frames, channels, 9);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, channels, rate)) {
            int done = 0;
            while (done < frames) {
                int n = Math.min(777, frames - done);
                writer.write(pcm, done * channels, n);
                done += n;
            }
        }

        long start = 0;
        for (X3FrameHeader h : dataFrameHeaders(bytes.toByteArray())) {
            assertEquals(start * 1_000_000_000L / rate, h.time, "frame at sample " + start);
            start += h.samples;
        }
        assertEquals(frames, start);
    }

    // ---------------------------------------------------------------- empty archive

    @Test
    void emptyArchiveIsJustThePrefixAndDecodesToZeroFrames() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, 2, RATE)) {
            writer.write(new short[0], 0, 0);
            assertEquals(0, writer.framesWritten());
        }
        byte[] archive = bytes.toByteArray();
        assertArrayEquals(X3Container.prefix(RATE, DEFAULTS), archive);

        X3BulkDecoder.DecodedArchive decoded = X3BulkDecoder.decode(archive);
        assertEquals(0, decoded.frames());
        assertEquals(RATE, decoded.sampleRate());

        Path file = tmp.resolve("empty.x3a");
        Files.write(file, archive);
        try (X3StreamingDecoder decoder = X3Streams.open(file)) {
            assertEquals(0, decoder.totalSamples());
            assertEquals(RATE, decoder.sampleRate());
            // The channel count lives only in data frame headers.
            assertEquals(1, decoder.channels());
            assertEquals(0, decoder.decodeSamplesInt(0, 10, new short[20]));
        }
    }

    // ---------------------------------------------------------------- argument checks

    @Test
    void constructorRejectsInvalidArgumentsWithoutWriting() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertThrows(IllegalArgumentException.class, () -> new X3ArchiveWriter(null, 1, RATE));
        assertThrows(IllegalArgumentException.class, () -> new X3ArchiveWriter(bytes, 1, RATE, null));
        for (int channels : new int[] {-1, 0, 9}) {
            assertThrows(IllegalArgumentException.class, () -> new X3ArchiveWriter(bytes, channels, RATE),
                    channels + " channels");
        }
        for (int rate : new int[] {-1, 0}) {
            assertThrows(IllegalArgumentException.class, () -> new X3ArchiveWriter(bytes, 1, rate),
                    "rate " + rate);
        }
        assertEquals(0, bytes.size());
    }

    @Test
    void writeRejectsBadRangesAndStaysUsable() throws IOException {
        int channels = 2;
        short[] pcm = mixedSignal(100, channels, 1);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, channels, RATE)) {
            writer.write(pcm, 0, 40);
            assertThrows(IllegalArgumentException.class, () -> writer.write(null, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> writer.write(pcm, -1, 1));
            assertThrows(IllegalArgumentException.class, () -> writer.write(pcm, 0, -1));
            assertThrows(IllegalArgumentException.class, () -> writer.write(pcm, 0, 101));
            assertThrows(IllegalArgumentException.class, () -> writer.write(pcm, 2, 100));
            // frames * channels overflows an int; must not wrap into a "valid" range.
            assertThrows(IllegalArgumentException.class, () -> writer.write(pcm, 0, Integer.MAX_VALUE));
            writer.write(pcm, 80, 60);
            assertEquals(100, writer.framesWritten());
        }
        assertArrayEquals(X3BulkEncoder.encode(pcm, 100, channels, RATE), bytes.toByteArray());
    }

    // ---------------------------------------------------------------- lifecycle

    @Test
    void writeAfterFinishOrCloseThrows() throws IOException {
        X3ArchiveWriter finished = new X3ArchiveWriter(new ByteArrayOutputStream(), 1, RATE);
        finished.finish();
        assertThrows(IllegalStateException.class, () -> finished.write(new short[4], 0, 4));
        assertThrows(IllegalStateException.class, () -> finished.write(new short[0], 0, 0));

        X3ArchiveWriter closed = new X3ArchiveWriter(new ByteArrayOutputStream(), 1, RATE);
        closed.close();
        assertThrows(IllegalStateException.class, () -> closed.write(new short[4], 0, 4));
        assertThrows(IllegalStateException.class, () -> closed.write(new short[0], 0, 0));
        closed.finish(); // already finished by close: does nothing
    }

    @Test
    void closeFinishesTheArchiveAndClosesTheStream() throws IOException {
        short[] pcm = mixedSignal(500, 1, 2);
        TrackingStream out = new TrackingStream(Integer.MAX_VALUE);
        try (X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE)) {
            writer.write(pcm, 0, 500);
        }
        assertEquals(1, out.closes);
        assertArrayEquals(X3BulkEncoder.encode(pcm, 500, 1, RATE), out.bytes.toByteArray());
    }

    @Test
    void finishCompletesTheArchiveAndLeavesTheStreamOpen() throws IOException {
        short[] pcm = mixedSignal(500, 1, 2);
        TrackingStream out = new TrackingStream(Integer.MAX_VALUE);
        X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE);
        writer.write(pcm, 0, 500);
        writer.finish();

        assertEquals(1, out.flushes);
        assertEquals(0, out.closes);
        assertArrayEquals(X3BulkEncoder.encode(pcm, 500, 1, RATE), out.bytes.toByteArray());

        // A second finish does nothing; close then only closes the stream.
        int size = out.bytes.size();
        writer.finish();
        writer.close();
        assertEquals(size, out.bytes.size());
        assertEquals(1, out.flushes);
        assertEquals(1, out.closes);
    }

    @Test
    void secondCloseDoesNothing() throws IOException {
        TrackingStream out = new TrackingStream(Integer.MAX_VALUE);
        X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE);
        writer.write(mixedSignal(500, 1, 2), 0, 500);
        writer.close();
        int size = out.bytes.size();
        writer.close();
        assertEquals(size, out.bytes.size());
        assertEquals(1, out.flushes);
        assertEquals(1, out.closes);
    }

    @Test
    void streamCloseFailureIsReported() throws IOException {
        TrackingStream out = new TrackingStream(Integer.MAX_VALUE);
        out.failOnClose = true;
        X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE);
        writer.write(mixedSignal(10, 1, 2), 0, 10);
        IOException e = assertThrows(IOException.class, writer::close);
        assertEquals("close failed", e.getMessage());
        // The archive itself was completed before the close failed.
        assertEquals(1, out.flushes);
        writer.close();
        assertEquals(1, out.closes);
    }

    @Test
    void framesWrittenCountsAcceptedFramesIncludingBuffered() throws IOException {
        int spf = DEFAULTS.samplesPerFrame(2);
        short[] pcm = mixedSignal(spf + 5, 2, 4);
        try (X3ArchiveWriter writer = new X3ArchiveWriter(new ByteArrayOutputStream(), 2, RATE)) {
            writer.write(pcm, 0, 0);
            writer.write(pcm, 0, 5);
            assertEquals(5, writer.framesWritten());
            writer.write(pcm, 10, spf);
            assertEquals(spf + 5, writer.framesWritten());
        }
    }

    @Test
    void callerMayReuseItsArrayAfterWrite() throws IOException {
        int frames = 300;
        short[] original = mixedSignal(frames, 1, 6);
        short[] reused = original.clone();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, 1, RATE)) {
            writer.write(reused, 0, frames);
            Arrays.fill(reused, (short) 0x1234);
        }
        assertArrayEquals(X3BulkEncoder.encode(original, frames, 1, RATE), bytes.toByteArray());
    }

    @Test
    void ioFailureStopsTheWriterAndCloseStillClosesTheStream() throws IOException {
        int prefix = X3Container.prefix(RATE, DEFAULTS).length;
        TrackingStream out = new TrackingStream(prefix);
        X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE);
        int spf = DEFAULTS.samplesPerFrame(1);
        short[] pcm = mixedSignal(spf, 1, 8);

        IOException first = assertThrows(IOException.class, () -> writer.write(pcm, 0, spf));
        IllegalStateException later = assertThrows(IllegalStateException.class, () -> writer.write(pcm, 0, 1));
        assertSame(first, later.getCause());
        assertSame(first, assertThrows(IllegalStateException.class, writer::finish).getCause());

        writer.close();
        assertEquals(0, out.flushes);
        assertEquals(1, out.closes);
        assertEquals(prefix, out.bytes.size());
    }

    /// The final frame fails to write and the stream then fails to close: the caller sees the
    /// write failure, with the close failure attached, and the stream close was still tried.
    @Test
    void finishFailureDuringCloseKeepsTheCloseFailureAsSuppressed() throws IOException {
        int prefix = X3Container.prefix(RATE, DEFAULTS).length;
        TrackingStream out = new TrackingStream(prefix);
        out.failOnClose = true;
        X3ArchiveWriter writer = new X3ArchiveWriter(out, 1, RATE);
        writer.write(mixedSignal(10, 1, 2), 0, 10);

        IOException e = assertThrows(IOException.class, writer::close);
        assertEquals("disk full", e.getMessage());
        assertEquals(1, e.getSuppressed().length);
        assertEquals("close failed", e.getSuppressed()[0].getMessage());
        assertEquals(1, out.closes);
        writer.close();
        assertEquals(1, out.closes);
    }

    /// Rice order 0 with a threshold of 15 lets every sample cost up to 31 bits, so a frame
    /// sized for the 16-bit worst case runs past the payload limit.
    @Test
    void customThresholdsThatOverrunTheFrameLimitFailClearly() throws IOException {
        X3FrameEncoder wide = new X3FrameEncoder(20, 500, new int[] {0, 0, 0}, new int[] {15, 15, 15});
        int frames = wide.samplesPerFrame(1);
        short[] pcm = new short[frames];
        for (int i = 0; i < frames; i++) {
            pcm[i] = (short) ((i & 1) * 15);
        }

        X3ArchiveWriter writer = new X3ArchiveWriter(new ByteArrayOutputStream(), 1, RATE, wide);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> writer.write(pcm, 0, frames));
        assertTrue(e.getMessage().contains("over the X3 limit"), e.getMessage());

        assertThrows(IllegalStateException.class, () -> X3BulkEncoder.encode(pcm, frames, 1, RATE, wide));
    }

    /// Each writer encodes with its own copy of the encoder, so sharing one instance across
    /// threads must not corrupt any output.
    @Test
    void writersSharingOneEncoderAcrossThreadsStayIndependent() throws Exception {
        X3FrameEncoder shared = new X3FrameEncoder();
        int frames = shared.samplesPerFrame(2) * 8 + 3;
        List<short[]> inputs = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            inputs.add(mixedSignal(frames, 2, 100 + t));
        }

        List<Future<byte[]>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (short[] pcm : inputs) {
                results.add(pool.submit(() -> {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, 2, RATE, shared)) {
                        for (int done = 0; done < frames; done += 500) {
                            writer.write(pcm, done * 2, Math.min(500, frames - done));
                        }
                    }
                    return bytes.toByteArray();
                }));
            }
        }
        for (int t = 0; t < inputs.size(); t++) {
            assertArrayEquals(X3BulkEncoder.encode(inputs.get(t), frames, 2, RATE), results.get(t).get(),
                    "writer " + t);
        }
    }

    // ---------------------------------------------------------------- helpers

    /// Encodes `pcm` through a writer, taking chunk sizes (in frames) from `chunkFrames`;
    /// sizes past the end are clamped.
    private static byte[] writeInChunks(short[] pcm, int frames, int channels, IntSupplier chunkFrames)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (X3ArchiveWriter writer = new X3ArchiveWriter(bytes, channels, RATE)) {
            int done = 0;
            while (done < frames) {
                int n = Math.min(chunkFrames.getAsInt(), frames - done);
                writer.write(pcm, done * channels, n);
                done += n;
            }
            assertEquals(frames, writer.framesWritten());
        }
        return bytes.toByteArray();
    }

    /// Headers of every data frame, in order, checked against the archive's layout.
    private static List<X3FrameHeader> dataFrameHeaders(byte[] archive) {
        int pos = X3FrameHeader.ARCHIVE_ID.length;
        X3FrameHeader config = X3FrameHeader.decode(archive, pos);
        assertEquals(0, config.sourceId);
        assertEquals(0, config.channels);
        pos += X3FrameHeader.LENGTH + config.payloadLen;

        List<X3FrameHeader> headers = new ArrayList<>();
        while (pos < archive.length) {
            X3FrameHeader h = X3FrameHeader.decode(archive, pos);
            assertEquals(1, h.sourceId);
            headers.add(h);
            pos += X3FrameHeader.LENGTH + h.payloadLen;
        }
        assertEquals(archive.length, pos, "archive ends on a frame boundary");
        return headers;
    }

    /// A sine plus low-level noise: mixes rice and BFP blocks, so payload lengths vary.
    private static short[] mixedSignal(int frames, int channels, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        short[] pcm = new short[frames * channels];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) (Math.sin(i * 0.003) * 9000 + random.nextInt(-128, 128));
        }
        return pcm;
    }

    private static short[] whiteNoise(int frames, int channels, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        short[] pcm = new short[frames * channels];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) random.nextInt(Short.MIN_VALUE, Short.MAX_VALUE + 1);
        }
        return pcm;
    }

    /// Counts flushes and closes, fails any write that would take it past `limit` bytes, and
    /// optionally fails on close.
    private static final class TrackingStream extends OutputStream {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int limit;
        int flushes;
        int closes;
        boolean failOnClose;

        TrackingStream(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (bytes.size() + len > limit) {
                throw new IOException("disk full");
            }
            bytes.write(b, off, len);
        }

        @Override
        public void flush() {
            flushes++;
        }

        @Override
        public void close() throws IOException {
            closes++;
            if (failOnClose) {
                throw new IOException("close failed");
            }
        }
    }
}
