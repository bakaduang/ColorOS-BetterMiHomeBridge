package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.Test;

public final class MiPlayRtspServerTest {
    @Test public void m1AdvertisesTimerServiceLikeMiLink() {
        String m1 = MiPlayRtspServer.buildM1(1, "192.168.50.82", 52410);
        // MiLink prints the IPv4 address as an unsigned host-order integer: 0xC0A83252.
        assertTrue(m1.contains("\r\nwfd_timer_server_port:3232248402:52410\r\n"));
        assertTrue(m1.startsWith("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nRequire: org.wfa.wfd1.0\r\n"));
        assertTrue(m1.contains("lib_version: audio-display-release2.1 2.1.4111518\r\n"));
        assertTrue(m1.endsWith("\r\n\r\n"));
    }

    @Test public void m1OmitsTimerLineWithoutTimerService() {
        assertFalse(MiPlayRtspServer.buildM1(1, "192.168.50.82", 0).contains("wfd_timer_server_port"));
        assertFalse(MiPlayRtspServer.buildM1(1, "fe80::1", 52410).contains("wfd_timer_server_port"));
    }

    @Test public void convertsOnlyValidIpv4() {
        assertEquals(0xC0A83227L, MiPlayRtspServer.ipv4ToU32("192.168.50.39"));
        assertEquals(0xFFFFFFFFL, MiPlayRtspServer.ipv4ToU32("255.255.255.255"));
        assertEquals(-1, MiPlayRtspServer.ipv4ToU32("256.1.1.1"));
        assertEquals(-1, MiPlayRtspServer.ipv4ToU32("1.2.3"));
        assertEquals(-1, MiPlayRtspServer.ipv4ToU32("1..2.3"));
        assertEquals(-1, MiPlayRtspServer.ipv4ToU32(null));
    }

    @Test public void timerReplyStampsReceiveAndSendTimesAndKeepsSinkFields() {
        // A request captured from the LX06: its clock at 0x00 and a sequence number at 0x20.
        byte[] request = new byte[MiPlayRtspServer.TIMER_PACKET_BYTES];
        ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 0x14222df684L).putLong(0x20, 1);
        byte[] reply = Arrays.copyOf(request, request.length);
        MiPlayRtspServer.stampTimerReply(reply, 1_000L, 1_007L);
        ByteBuffer read = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1_000L, read.getLong(0x18));
        assertEquals(1_007L, read.getLong(0x10));
        assertEquals(0x14222df684L, read.getLong(0));
        assertEquals(1L, read.getLong(0x20));
    }

    @Test public void timeOffsetRequestCarriesMicrosecondsHeader() {
        String request = MiPlayRtspServer.buildTimeOffsetRequest(6, 362183655175L);
        assertTrue(request.startsWith("TIME_OFFSET rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 6\r\n"));
        assertTrue(request.contains("\r\nTimeOffset:362183655175\r\n"));
        assertTrue(request.endsWith("Content-Length: 0\r\n\r\n"));
    }

    @Test public void firstFrameIsShiftedByCaptureStartupDelay() {
        // Capture produced its first frame 400 ms after TIME_OFFSET: shift PTS so it still gets the full play delay.
        assertEquals(36_000L, MiPlayRtspServer.ptsBaseFor(400_000L, 0L));
        assertEquals(36_000L - 1920L, MiPlayRtspServer.ptsBaseFor(400_000L, 1920L));
        assertEquals(0L, MiPlayRtspServer.ptsBaseFor(-5L, 0L));
    }
}
