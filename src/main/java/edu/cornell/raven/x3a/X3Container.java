package edu.cornell.raven.x3a;

import edu.cornell.raven.x3a.internal.BitstreamWriter;
import edu.cornell.raven.x3a.internal.Crc16;
import edu.cornell.raven.x3a.internal.X3FrameHeader;

import java.nio.charset.StandardCharsets;

/// The `.x3a` container layout: the `X3ARCHIV` id, the XML config frame, and the data-frame
/// headers. [X3BulkEncoder] and [X3ArchiveWriter] both build archives from these methods, so
/// the two produce identical bytes for the same input.
///
/// Output layout matches the public X3 archive format (x3-rust / `x3new.m`).
final class X3Container {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    /// Source id of data frames; `0` is the XML config frame.
    private static final int DATA_SOURCE_ID = 1;

    private X3Container() {
    }

    /// Rejects stream formats no archive can describe. Checked before anything is written, so
    /// a bad format never leaves a partial archive behind.
    ///
    /// @throws IllegalArgumentException if `channels` is outside `1..8` or `sampleRate <= 0`
    static void validateFormat(int channels, int sampleRate) {
        if (channels <= 0 || channels > X3FrameEncoder.MAX_CHANNELS) {
            throw new IllegalArgumentException("channels must be in 1.." + X3FrameEncoder.MAX_CHANNELS
                    + ", got " + channels);
        }
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be > 0, got " + sampleRate);
        }
    }

    /// The archive id followed by the XML config frame (header and payload), ready to write
    /// at the start of an archive.
    static byte[] prefix(int sampleRate, X3FrameEncoder encoder) {
        byte[] xml = buildXml(sampleRate, encoder).getBytes(StandardCharsets.US_ASCII);
        // Payloads are word-aligned; an odd-length XML drops its trailing pad space.
        int xmlLen = xml.length & ~1;
        int idLen = X3FrameHeader.ARCHIVE_ID.length;
        byte[] out = new byte[idLen + X3FrameHeader.LENGTH + xmlLen];
        System.arraycopy(X3FrameHeader.ARCHIVE_ID, 0, out, 0, idLen);
        // Config frame: source 0, channels 0, samples 0, time 0.
        X3FrameHeader.write(out, idLen, 0, 0, 0, xmlLen, 0L, Crc16.crc(xml, 0, xmlLen));
        System.arraycopy(xml, 0, out, idLen + X3FrameHeader.LENGTH, xmlLen);
        return out;
    }

    /// Writes one data frame (header plus the payload packed in `payload`) into `dest` at
    /// `off`, and returns its total length, [X3FrameHeader#LENGTH] + `payload.byteLength()`.
    ///
    /// @param samples   per-channel samples in the frame
    /// @param timeNanos frame start time, from [#timeNanos]
    /// @throws IllegalStateException if the payload exceeds [X3FrameEncoder#MAX_PAYLOAD_BYTES].
    ///         That can only happen with custom thresholds that let rice codes run longer than
    ///         16 bits per sample.
    static int writeDataFrame(byte[] dest, int off, BitstreamWriter payload, int channels, int samples,
                              long timeNanos) {
        int payloadLen = requirePayloadFits(payload);
        X3FrameHeader.write(dest, off, DATA_SOURCE_ID, channels, samples, payloadLen, timeNanos,
                payload.crc());
        payload.copyTo(dest, off + X3FrameHeader.LENGTH);
        return X3FrameHeader.LENGTH + payloadLen;
    }

    /// Returns `payload`'s length after checking it against [X3FrameEncoder#MAX_PAYLOAD_BYTES].
    ///
    /// @throws IllegalStateException if the payload is too long for one frame
    static int requirePayloadFits(BitstreamWriter payload) {
        int payloadLen = payload.byteLength();
        if (payloadLen > X3FrameEncoder.MAX_PAYLOAD_BYTES) {
            throw new IllegalStateException("encoded frame payload is " + payloadLen
                    + " bytes, over the X3 limit of " + X3FrameEncoder.MAX_PAYLOAD_BYTES
                    + "; the encoder's thresholds allow rice codes longer than 16 bits per sample");
        }
        return payloadLen;
    }

    /// Largest frame [#writeDataFrame] writes, header included.
    static int maxFrameBytes() {
        return X3FrameHeader.LENGTH + X3FrameEncoder.MAX_PAYLOAD_BYTES;
    }

    /// Start time of the frame that begins `frames` samples into the stream, in nanoseconds,
    /// rounded down.
    ///
    /// Whole seconds and the remainder are scaled separately. `frames * 1e9` would overflow a
    /// `long` after about 9.2e9 frames (26.7 hours at 96 kHz); this form stays exact until the
    /// result itself passes `Long.MAX_VALUE` nanoseconds, about 292 years.
    static long timeNanos(long frames, int sampleRate) {
        return (frames / sampleRate) * NANOS_PER_SECOND
                + (frames % sampleRate) * NANOS_PER_SECOND / sampleRate;
    }

    /// The archive's XML config frame, describing the coding parameters `encoder` will use so a
    /// decoder can reconstruct them.
    static String buildXml(int sampleRate, X3FrameEncoder enc) {
        int[] c = enc.riceOrders();
        int[] t = enc.thresholds();
        // Trailing space keeps common layouts even-length after concat.
        return "<X3ARCH PROG=\"x3-java\" VERSION=\"2.0\" />"
                + "<CFG ID=\"0\" FTYPE=\"XML\" />"
                + "<CFG ID=\"1\" FTYPE=\"WAV\">"
                + "<FS UNIT=\"Hz\">" + sampleRate + "</FS>"
                + "<SUFFIX>wav</SUFFIX>"
                + "<CODEC TYPE=\"X3\" VERS=\"2\">"
                + "<BLKLEN>" + enc.blockLen() + "</BLKLEN>"
                + "<CODES N=\"4\">RICE" + c[0] + ",RICE" + c[1] + ",RICE" + c[2] + ",BFP</CODES>"
                + "<FILTER>DIFF</FILTER>"
                + "<NBITS>16</NBITS>"
                + "<T N=\"3\">" + t[0] + "," + t[1] + "," + t[2] + "</T>"
                + "</CODEC>"
                + "</CFG>"
                + " ";
    }
}
