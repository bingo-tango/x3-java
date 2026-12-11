package edu.cornell.raven.x3a.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class X3FrameHeaderTest {

    @Test
    void writeThenDecodeRoundTripsEveryField() {
        byte[] buf = new byte[4 + X3FrameHeader.LENGTH];
        X3FrameHeader.write(buf, 4, 255, 8, 0xffff, 0xffff, 0x0123_4567_89ab_cdefL, 0x1_beef);

        X3FrameHeader h = X3FrameHeader.decode(buf, 4);
        assertEquals(255, h.sourceId);
        assertEquals(8, h.channels);
        assertEquals(0xffff, h.samples);
        assertEquals(0xffff, h.payloadLen);
        assertEquals(0x0123_4567_89ab_cdefL, h.time);
        assertEquals(0xbeef, h.payloadCrc);
    }

    @Test
    void encodeIntoMatchesStaticWrite() {
        byte[] a = new byte[X3FrameHeader.LENGTH];
        byte[] b = new byte[X3FrameHeader.LENGTH];
        new X3FrameHeader(1, 2, 1000, 1234, 99L, 0xabcd).encodeInto(a, 0);
        X3FrameHeader.write(b, 0, 1, 2, 1000, 1234, 99L, 0xabcd);
        assertArrayEquals(a, b);
    }

    @Test
    void writeRejectsFieldsWiderThanTheirOnDiskWidth() {
        byte[] buf = new byte[X3FrameHeader.LENGTH];
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 0, 1, 1, 1, 0x1_0000, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 0, 1, 1, 1, -1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 0, 1, 1, 0x1_0000, 2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 0, 1, 256, 1, 2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 0, 256, 1, 1, 2, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new X3FrameHeader(1, 1, 1, 70_000, 0, 0).encodeInto(buf, 0));
    }

    @Test
    void writeRejectsADestinationWithoutRoom() {
        byte[] buf = new byte[X3FrameHeader.LENGTH];
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, 1, 1, 1, 1, 2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> X3FrameHeader.write(buf, -1, 1, 1, 1, 2, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> X3FrameHeader.write(buf, Integer.MAX_VALUE, 1, 1, 1, 2, 0, 0));
    }
}
