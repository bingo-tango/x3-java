package edu.cornell.raven.x3a;

import edu.cornell.raven.x3a.internal.Crc16;
import edu.cornell.raven.x3a.internal.X3FrameHeader;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class X3ContainerTest {

    private static long exactNanos(long frames, int rate) {
        return BigInteger.valueOf(frames).multiply(BigInteger.valueOf(1_000_000_000L))
                .divide(BigInteger.valueOf(rate)).longValueExact();
    }

    @Test
    void timeNanosIsExactForSmallCounts() {
        assertEquals(0, X3Container.timeNanos(0, 48_000));
        assertEquals(1_000_000_000L, X3Container.timeNanos(48_000, 48_000));
        assertEquals(22_675, X3Container.timeNanos(1, 44_100));
        assertEquals(exactNanos(10_000, 44_100), X3Container.timeNanos(10_000, 44_100));
    }

    @Test
    void timeNanosIsExactPastIntRange() {
        long frames = (1L << 31) + 12_345;
        for (int rate : new int[] {8_000, 44_100, 96_000, 384_000}) {
            assertEquals(exactNanos(frames, rate), X3Container.timeNanos(frames, rate), "rate " + rate);
        }
    }

    /// `frames * 1e9` overflows a `long` just above 9.22e9 frames (26.7 hours at 96 kHz).
    @Test
    void timeNanosIsExactAroundTheOldOverflowPoint() {
        long overflow = Long.MAX_VALUE / 1_000_000_000L;
        for (long frames : new long[] {overflow - 1, overflow, overflow + 1, overflow * 10}) {
            for (int rate : new int[] {44_100, 96_000, 1}) {
                if (frames / rate > Long.MAX_VALUE / 1_000_000_000L - 1) {
                    continue; // the result itself would not fit a long
                }
                assertEquals(exactNanos(frames, rate), X3Container.timeNanos(frames, rate),
                        frames + " frames at " + rate);
            }
        }
        // The naive product has already wrapped negative here.
        assertTrue((overflow + 1) * 1_000_000_000L / 96_000 < 0);
        assertTrue(X3Container.timeNanos(overflow + 1, 96_000) > 0);
    }

    @Test
    void prefixHoldsArchiveIdAndAValidConfigFrame() {
        X3FrameEncoder encoder = new X3FrameEncoder();
        byte[] prefix = X3Container.prefix(44_100, encoder);

        for (int i = 0; i < X3FrameHeader.ARCHIVE_ID.length; i++) {
            assertEquals(X3FrameHeader.ARCHIVE_ID[i], prefix[i]);
        }
        X3FrameHeader h = X3FrameHeader.decode(prefix, X3FrameHeader.ARCHIVE_ID.length);
        assertEquals(0, h.sourceId);
        assertEquals(0, h.channels);
        assertEquals(0, h.samples);
        assertEquals(0, h.payloadLen & 1, "word-aligned payload");
        int xmlOff = X3FrameHeader.ARCHIVE_ID.length + X3FrameHeader.LENGTH;
        assertEquals(prefix.length, xmlOff + h.payloadLen);
        assertEquals(h.payloadCrc, Crc16.crc(prefix, xmlOff, h.payloadLen));
        String xml = new String(prefix, xmlOff, h.payloadLen, StandardCharsets.US_ASCII);
        assertTrue(xml.contains("<FS UNIT=\"Hz\">44100</FS>"), xml);
    }

    @Test
    void validateFormatRejectsOutOfRangeValues() {
        X3Container.validateFormat(1, 1);
        X3Container.validateFormat(8, 384_000);
        assertThrows(IllegalArgumentException.class, () -> X3Container.validateFormat(0, 48_000));
        assertThrows(IllegalArgumentException.class, () -> X3Container.validateFormat(9, 48_000));
        assertThrows(IllegalArgumentException.class, () -> X3Container.validateFormat(1, 0));
        assertThrows(IllegalArgumentException.class, () -> X3Container.validateFormat(1, -48_000));
    }
}
