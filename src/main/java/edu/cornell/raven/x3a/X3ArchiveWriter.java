package edu.cornell.raven.x3a;

import edu.cornell.raven.x3a.internal.BitstreamWriter;

import java.io.IOException;
import java.io.OutputStream;

/// Writes an `.x3a` archive incrementally from interleaved 16-bit PCM chunks.
///
/// The archive id and XML config frame are written by the constructor. [#write] accepts
/// chunks of any size and writes a data frame each time a full frame of
/// [X3FrameEncoder#samplesPerFrame(int)] samples per channel has arrived. [#finish] writes the
/// final partial frame. For the same PCM, sample rate and encoder settings, the output is
/// byte-identical to [X3BulkEncoder#encodeTo], however the input is split into chunks.
///
/// Memory use is fixed at construction: one frame of PCM plus one encoded frame, whatever the
/// length of the recording. Frame timestamps use a `long` sample count, so recordings of any
/// practical length are timed exactly.
///
/// Like other `java.io` wrappers, the writer takes ownership of `out`: [#close] finishes the
/// archive and then closes `out`. To complete the archive and keep `out` open, call
/// [#finish] instead, the way `ZipOutputStream.finish()` works. Closing after `finish()` then
/// only closes `out`.
///
/// An archive closed before any PCM was written holds only the id and config frame. The
/// decoders open it and report 0 frames and the sample rate. They report 1 channel, because
/// X3 records the channel count only in data frame headers.
///
/// Instances are not thread-safe. Separate writers can run on separate threads, even when
/// they were given the same [X3FrameEncoder], since each writer encodes with its own copy.
///
/// If a write fails (an `IOException` from `out`, or an encoding error), the archive is
/// incomplete and the writer stops accepting input. Later [#write] and [#finish] calls throw
/// `IllegalStateException`. [#close] still closes `out`, without writing anything more.
public final class X3ArchiveWriter implements AutoCloseable {

    private final OutputStream out;
    private final int channels;
    private final int sampleRate;
    /// This writer's own copy; [X3FrameEncoder] keeps scratch state on the instance.
    private final X3FrameEncoder encoder;
    /// Samples per channel in each full frame.
    private final int frameSamples;

    /// Interleaved samples of the frame being filled; `frameSamples * channels` long.
    private final short[] pending;
    /// Interleaved samples currently held in [#pending].
    private int pendingSamples;

    private final BitstreamWriter payload;
    /// One encoded frame, header and payload, staged for a single `out.write`.
    private final byte[] frameBuf;

    /// Frames accepted by [#write], including those still in [#pending].
    private long framesWritten;
    /// Frames already written to `out`; the next frame's start time.
    private long framesEncoded;

    /// Set by [#finish]: the final frame is written and no more input is accepted.
    private boolean finished;
    /// Set by [#close]: `out` has been closed (or its close attempted).
    private boolean closed;
    /// First failure from [#write] or [#finish]; once set, the archive is incomplete.
    private Exception failure;

    /// Opens a writer using [X3FrameEncoder]'s default coding parameters.
    ///
    /// @param out        destination; the writer closes it in [#close]
    /// @param channels   channel count, `1..8`
    /// @param sampleRate sample rate in Hz, `> 0`
    /// @throws IllegalArgumentException if `out` is null or a format value is out of range
    /// @throws IOException if writing the archive prefix to `out` fails
    public X3ArchiveWriter(OutputStream out, int channels, int sampleRate) throws IOException {
        this(out, channels, sampleRate, new X3FrameEncoder());
    }

    /// Opens a writer and writes the archive id and XML config frame to `out`.
    ///
    /// @param out        destination; the writer closes it in [#close]
    /// @param channels   channel count, `1..8`
    /// @param sampleRate sample rate in Hz, `> 0`
    /// @param encoder    coding parameters; the writer encodes with its own copy, so the same
    ///                   instance may be shared between writers
    /// @throws IllegalArgumentException if `out` or `encoder` is null, or a format value is out
    ///         of range. Nothing is written to `out` in that case, and it is not closed.
    /// @throws IOException if writing the archive prefix to `out` fails
    public X3ArchiveWriter(OutputStream out, int channels, int sampleRate, X3FrameEncoder encoder)
            throws IOException {
        if (out == null) {
            throw new IllegalArgumentException("out must not be null");
        }
        if (encoder == null) {
            throw new IllegalArgumentException("encoder must not be null");
        }
        X3Container.validateFormat(channels, sampleRate);

        this.out = out;
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.encoder = encoder.newInstance();
        this.frameSamples = encoder.samplesPerFrame(channels);
        this.pending = new short[frameSamples * channels];
        this.payload = new BitstreamWriter(encoder.maxPayloadBytes(frameSamples, channels));
        // Sized to the format limit rather than maxPayloadBytes: custom thresholds can push a
        // payload past that estimate, and X3Container rejects anything over the limit before
        // copying.
        this.frameBuf = new byte[X3Container.maxFrameBytes()];

        out.write(X3Container.prefix(sampleRate, encoder));
    }

    /// Appends `frames` interleaved frames (`frames * channels` samples) starting at
    /// `pcm[offset]`.
    ///
    /// Any chunk size is accepted, including 0. Samples are copied or encoded before this
    /// method returns, so the caller may reuse `pcm` straight away.
    ///
    /// @throws IllegalArgumentException if `pcm` is null, or the range is negative or runs past
    ///         the end of `pcm`
    /// @throws IllegalStateException if the writer is finished or closed, an earlier call
    ///         failed, or the encoder's custom thresholds produced a frame too long for the format
    /// @throws IOException if writing to `out` fails
    public void write(short[] pcm, int offset, int frames) throws IOException {
        requireWritable();
        if (pcm == null) {
            throw new IllegalArgumentException("pcm must not be null");
        }
        if (offset < 0 || frames < 0 || offset + (long) frames * channels > pcm.length) {
            throw new IllegalArgumentException("range offset=" + offset + ", frames=" + frames
                    + " x " + channels + " channels is outside pcm of length " + pcm.length);
        }

        try {
            int src = offset;
            int remaining = frames * channels;
            // Top up a partly filled frame first.
            if (pendingSamples > 0) {
                int n = Math.min(remaining, pending.length - pendingSamples);
                System.arraycopy(pcm, src, pending, pendingSamples, n);
                pendingSamples += n;
                src += n;
                remaining -= n;
                if (pendingSamples == pending.length) {
                    emitFrame(pending, 0, frameSamples);
                    pendingSamples = 0;
                }
            }
            // Whole frames are encoded straight from the caller's array, without a copy.
            while (remaining >= pending.length) {
                emitFrame(pcm, src, frameSamples);
                src += pending.length;
                remaining -= pending.length;
            }
            if (remaining > 0) {
                System.arraycopy(pcm, src, pending, 0, remaining);
                pendingSamples = remaining;
            }
        } catch (IOException | RuntimeException e) {
            failure = e;
            throw e;
        }
        framesWritten += frames;
    }

    /// Total frames (samples per channel) accepted by [#write] so far, including any not yet
    /// encoded because they don't fill a frame.
    public long framesWritten() {
        return framesWritten;
    }

    /// Completes the archive without closing `out`: writes the final partial frame, if any,
    /// then flushes `out`. Afterwards [#write] throws; [#close] only closes `out`.
    ///
    /// Only the first call has any effect, and calling it after a successful [#close] does
    /// nothing.
    ///
    /// @throws IllegalStateException if an earlier call failed, or the encoder's custom
    ///         thresholds produced a frame too long for the format
    /// @throws IOException if writing to or flushing `out` fails
    public void finish() throws IOException {
        if (finished) {
            return;
        }
        requireWritable();
        try {
            if (pendingSamples > 0) {
                emitFrame(pending, 0, pendingSamples / channels);
                pendingSamples = 0;
            }
            out.flush();
        } catch (IOException | RuntimeException e) {
            failure = e;
            throw e;
        }
        finished = true;
    }

    /// Finishes the archive if [#finish] hasn't run, then closes `out`.
    ///
    /// `out` is closed even when finishing fails or an earlier [#write] failed; in the latter
    /// case nothing more is written. If both finishing and closing `out` fail, the close
    /// failure is attached to the finishing failure as a suppressed exception. Only the first
    /// call has any effect.
    ///
    /// @throws IllegalStateException if the encoder's custom thresholds produced a final frame
    ///         too long for the format
    /// @throws IOException if writing, flushing, or closing `out` fails
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        try {
            if (!finished && failure == null) {
                finish();
            }
        } catch (IOException | RuntimeException e) {
            closed = true;
            try {
                out.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        closed = true;
        out.close();
    }

    private void requireWritable() {
        if (closed) {
            throw new IllegalStateException("writer is closed");
        }
        if (finished) {
            throw new IllegalStateException("writer is finished");
        }
        if (failure != null) {
            throw new IllegalStateException("an earlier write failed; the archive is incomplete", failure);
        }
    }

    /// Encodes `samples` interleaved frames from `src[off..]` and writes them as one data frame.
    private void emitFrame(short[] src, int off, int samples) throws IOException {
        payload.reset();
        encoder.encodeFrame(src, off, samples, channels, payload);
        int len = X3Container.writeDataFrame(frameBuf, 0, payload, channels, samples,
                X3Container.timeNanos(framesEncoded, sampleRate));
        out.write(frameBuf, 0, len);
        framesEncoded += samples;
    }
}
