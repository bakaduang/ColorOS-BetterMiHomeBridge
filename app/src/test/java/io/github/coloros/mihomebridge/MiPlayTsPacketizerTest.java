package io.github.coloros.mihomebridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;

public final class MiPlayTsPacketizerTest {
    @Test public void wrapsRawAacWithValidMpeg2AdtsAndIsIdempotent() {
        byte[] raw = new byte[]{0x21, 0x00, 0x00, 0x00, 0x00, 0x1C};
        byte[] adts = MiPlayTsPacketizer.wrapAdts(raw, 0, raw.length,
                MiPlayTsPacketizer.SAMPLE_RATE_INDEX_48K, MiPlayTsPacketizer.CHANNEL_CONFIG_STEREO);
        assertEquals(13, adts.length);
        assertEquals(0xFF, adts[0] & 0xFF);
        assertEquals(0xF9, adts[1] & 0xFF);
        assertArrayEquals(MiPlayTsPacketizer.SILENT_AAC_ADTS, adts);
        // Wrapping already-ADTS data leaves it unchanged
        byte[] twice = MiPlayTsPacketizer.wrapAdts(adts, 0, adts.length,
                MiPlayTsPacketizer.SAMPLE_RATE_INDEX_48K, MiPlayTsPacketizer.CHANNEL_CONFIG_STEREO);
        assertArrayEquals(adts, twice);
    }

    @Test public void packetizesTsWithMiuiPcrCadenceAndRtpMarkerBit() {
        MiPlayTsPacketizer packetizer = new MiPlayTsPacketizer();
        List<byte[]> first = packetizer.packetizeAdtsFrame(MiPlayTsPacketizer.SILENT_AAC_ADTS, 90000L);
        // Frame 0 emits PAT + PMT + PCR + 1 audio TS packet = 4 TS packets
        assertEquals(4, first.size());
        for (byte[] pkt : first) {
            assertEquals(188, pkt.length);
            assertEquals(0x47, pkt[0] & 0xFF);
        }
        // Check PIDs: PAT=0x0000, PMT=0x0100, PCR=0x1000, AUDIO=0x1100
        assertEquals(0x0000, ((first.get(0)[1] & 0x1F) << 8) | (first.get(0)[2] & 0xFF));
        assertEquals(0x0100, ((first.get(1)[1] & 0x1F) << 8) | (first.get(1)[2] & 0xFF));
        assertEquals(0x1000, ((first.get(2)[1] & 0x1F) << 8) | (first.get(2)[2] & 0xFF));
        assertEquals(0x1100, ((first.get(3)[1] & 0x1F) << 8) | (first.get(3)[2] & 0xFF));

        // PAT uses TSID=0, version=1 (0xC3)
        assertEquals(0x00, first.get(0)[8] & 0xFF);
        assertEquals(0x00, first.get(0)[9] & 0xFF);
        assertEquals(0xC3, first.get(0)[10] & 0xFF);

        // PCR header must be fixed 47 50 00 20 (PUSI=1, CC=0 never incremented) and lead PTS by 9000 ticks
        byte[] pcr0 = first.get(2);
        assertEquals(0x50, pcr0[1] & 0xFF);
        assertEquals(0x00, pcr0[2] & 0xFF);
        assertEquals(0x20, pcr0[3] & 0xFF);
        long decodedPcr0 = (((long) (pcr0[6] & 0xFF)) << 25)
                | (((long) (pcr0[7] & 0xFF)) << 17)
                | (((long) (pcr0[8] & 0xFF)) << 9)
                | (((long) (pcr0[9] & 0xFF)) << 1)
                | ((pcr0[10] & 0x80) >>> 7);
        assertEquals(90000L - MiPlayTsPacketizer.PCR_LEAD_TICKS_90K, decodedPcr0);

        // Frames 1..4 emit only audio TS packets; frame 5 re-emits PAT + PMT + PCR with CC=0 still fixed
        for (int i = 1; i <= 4; i++) {
            List<byte[]> mid = packetizer.packetizeAdtsFrame(MiPlayTsPacketizer.SILENT_AAC_ADTS, 90000L + i * 1920L);
            assertEquals(1, mid.size());
        }
        List<byte[]> fifth = packetizer.packetizeAdtsFrame(MiPlayTsPacketizer.SILENT_AAC_ADTS, 90000L + 5 * 1920L);
        assertEquals(4, fifth.size());
        assertEquals(0x20, fifth.get(2)[3] & 0xFF);

        // Large AAC payload spanning > 1 TS packet + 1-byte remainder stuffing edge case
        byte[] bigFrame = new byte[170 + 183]; // PES header 14 + 353 = 367 -> 184 + 183 (stuffLen = 1)
        List<byte[]> multi = packetizer.packetizeAdtsFrame(bigFrame, 101520L);
        assertEquals(2, multi.size());
        assertEquals(0, multi.get(1)[4] & 0xFF); // adaptation_field_length=0 for 1-byte stuff

        // Single-RTP AU sets Marker bit M=1 (0xA1)
        List<byte[]> rtps = packetizer.buildRtpPackets(first, 90000L, MiPlayTsPacketizer.DEFAULT_SSRC);
        assertEquals(1, rtps.size());
        byte[] rtp = rtps.get(0);
        assertEquals(12 + 4 * 188, rtp.length);
        assertEquals(0x80, rtp[0] & 0xFF);
        assertEquals(0x80 | 33, rtp[1] & 0xFF);

        // Multi-RTP AU sets M=0 on first packet and M=1 on last packet
        List<byte[]> nineTs = Arrays.asList(
                first.get(0), first.get(1), first.get(2), first.get(3),
                first.get(0), first.get(1), first.get(2), first.get(3), first.get(3));
        List<byte[]> multiRtp = packetizer.buildRtpPackets(nineTs, 91920L, MiPlayTsPacketizer.DEFAULT_SSRC);
        assertEquals(2, multiRtp.size());
        assertEquals(33, multiRtp.get(0)[1] & 0xFF);
        assertEquals(0x80 | 33, multiRtp.get(1)[1] & 0xFF);

        byte[] tcp = MiPlayTsPacketizer.wrapTcpInterleaved(0, rtp);
        assertEquals(4 + rtp.length, tcp.length);
        assertEquals(0x24, tcp[0] & 0xFF);
        assertEquals(0x00, tcp[1] & 0xFF);
        assertEquals(rtp.length, ((tcp[2] & 0xFF) << 8) | (tcp[3] & 0xFF));
    }

    @Test public void encryptsFirst256BytesStatefulCbcWithPesPrivateIv() throws Exception {
        byte[] key = new byte[]{
                0x2b, 0x7e, 0x15, 0x16, 0x28, (byte) 0xae, (byte) 0xd2, (byte) 0xa6,
                (byte) 0xab, (byte) 0xf7, 0x15, (byte) 0x88, 0x09, (byte) 0xcf, 0x4f, 0x3c
        };
        byte[] iv = new byte[]{
                0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
                0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f
        };
        assertEquals("2F 7B 13 11 20 A7 D8 AD A7 FA 1B 87 19 DE 5D 2F ", MiPlayTsPacketizer.formatWfdKey(key, 4));
        assertEquals("4 4 4 4 C C C C 4 4 4 4 1C 1C 1C 1C ", MiPlayTsPacketizer.formatWfdKey(iv, 4));
        assertEquals(256, MiPlayRtspServer.parseSpProtectionMaxBytes("4 1 256 2 1 1 0 0"));
        assertEquals(-1, MiPlayRtspServer.parseSpProtectionMaxBytes("none"));

        MiPlayTsPacketizer packetizer = new MiPlayTsPacketizer();
        packetizer.configureEncryption(key, iv, 256);

        byte[] frame1 = new byte[675];
        byte[] frame2 = new byte[675];
        for (int i = 0; i < 675; i++) {
            frame1[i] = (byte) (i * 7 + 3);
            frame2[i] = (byte) (i * 11 + 5);
        }

        byte[] pes1 = reassembleAudioPes(packetizer.packetizeAdtsFrame(frame1, 90000L));
        byte[] pes2 = reassembleAudioPes(packetizer.packetizeAdtsFrame(frame2, 91920L));

        assertEquals(0x84, pes1[6] & 0xFF);
        assertEquals(0x81, pes1[7] & 0xFF);
        assertEquals(22, pes1[8] & 0xFF);
        assertEquals(0x8E, pes1[14] & 0xFF);

        byte[] iv1 = Arrays.copyOfRange(pes1, 15, 31);
        byte[] iv2 = Arrays.copyOfRange(pes2, 15, 31);
        assertArrayEquals(iv, iv1);
        // Frame 2's IV must equal the last 16 ciphertext bytes of Frame 1's encrypted 256-byte prefix
        byte[] cipherPrefix1 = Arrays.copyOfRange(pes1, 31, 31 + 256);
        assertArrayEquals(Arrays.copyOfRange(cipherPrefix1, 240, 256), iv2);

        // Decrypt both frames and verify bit-exact recovery (prefix decrypted + tail clear)
        assertArrayEquals(frame1, decryptMiPlayPes(pes1, key, 256));
        assertArrayEquals(frame2, decryptMiPlayPes(pes2, key, 256));
    }

    @Test public void rtspReaderHandlesCoalescedMessagesAndInterleavedRtcp() throws Exception {
        String coalesced =
                "RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n"
                + "OPTIONS * RTSP/1.0\r\nCSeq: 100\r\nRequire: org.wfa.wfd1.0\r\n\r\n";
        byte[] rtcp = new byte[]{0x24, 0x01, 0x00, 0x04, 0x11, 0x22, 0x33, 0x44};
        String teardown = "TEARDOWN rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: 101\r\nContent-Length: 4\r\n\r\ntest";
        byte[] part1 = coalesced.getBytes(StandardCharsets.US_ASCII);
        byte[] part3 = teardown.getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[part1.length + rtcp.length + part3.length];
        System.arraycopy(part1, 0, all, 0, part1.length);
        System.arraycopy(rtcp, 0, all, part1.length, rtcp.length);
        System.arraycopy(part3, 0, all, part1.length + rtcp.length, part3.length);

        MiPlayRtspServer.RtspReader reader = new MiPlayRtspServer.RtspReader(new ByteArrayInputStream(all));
        assertTrue(reader.nextMessage().startsWith("RTSP/1.0 200 OK"));
        assertTrue(reader.nextMessage().startsWith("OPTIONS * RTSP/1.0"));
        String third = reader.nextMessage();
        assertTrue(third.startsWith("TEARDOWN "));
        assertTrue(third.endsWith("test"));
    }

    private static byte[] reassembleAudioPes(List<byte[]> tsPackets) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] pkt : tsPackets) {
            int pid = ((pkt[1] & 0x1F) << 8) | (pkt[2] & 0xFF);
            if (pid != MiPlayTsPacketizer.AUDIO_PID) continue;
            int afc = (pkt[3] >>> 4) & 0x03;
            int payloadStart = 4;
            if (afc == 3) payloadStart = 5 + (pkt[4] & 0xFF);
            out.write(pkt, payloadStart, 188 - payloadStart);
        }
        return out.toByteArray();
    }

    private static byte[] decryptMiPlayPes(byte[] pes, byte[] key, int encLen) throws Exception {
        byte[] iv = Arrays.copyOfRange(pes, 15, 31);
        byte[] payload = Arrays.copyOfRange(pes, 31, pes.length);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] plain = cipher.doFinal(payload, 0, encLen);
        System.arraycopy(plain, 0, payload, 0, encLen);
        return payload;
    }
}
