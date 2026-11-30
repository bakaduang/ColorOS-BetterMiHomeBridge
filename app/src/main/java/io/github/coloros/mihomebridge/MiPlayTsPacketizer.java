package io.github.coloros.mihomebridge;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java MPEG-TS + RTP (PT=33 MP2T) + ADTS AAC-LC packetizer matching WFD 1.0 and
 * Xiaomi MiPlay ({@code libaudiomirror-jni.so}) wire format:
 * PAT 0x0000, PMT 0x0100, PCR 0x1000 (fixed PUSI=1 CC=0), Audio PID 0x1100,
 * optional stateful AES-128-CBC content protection (type 4) with PES private data IV,
 * and RTP Marker bit M=1 on the final packet of each access unit.
 */
final class MiPlayTsPacketizer {
    static final int TS_PACKET_SIZE = 188;
    static final int PMT_PID = 0x0100;
    static final int PCR_PID = 0x1000;
    static final int AUDIO_PID = 0x1100;
    static final int RTP_PAYLOAD_TYPE_MP2T = 33;
    static final int MAX_TS_PER_RTP = 7;
    static final int DEFAULT_SSRC = 0xDEADBEEF;
    static final long PCR_LEAD_TICKS_90K = 9000L; // 100 ms buffer lead behind PTS
    /** 48 kHz = ADTS sampling_frequency_index 3. */
    static final int SAMPLE_RATE_INDEX_48K = 3;
    static final int CHANNEL_CONFIG_STEREO = 2;
    /** Valid 48 kHz stereo silent AAC-LC ADTS frame (MPEG-2 ADTS 0xF9 matching MIUI MicRecorder). */
    static final byte[] SILENT_AAC_ADTS = new byte[]{
            (byte) 0xFF, (byte) 0xF9, 0x4C, (byte) 0x80, 0x01, (byte) 0xBF, (byte) 0xFC,
            0x21, 0x00, 0x00, 0x00, 0x00, 0x1C
    };

    private int patCc;
    private int pmtCc;
    private int audioCc;
    private int frameCount;
    private int rtpSeq = 1;

    // Optional MIUI WFD type-4 AES-128-CBC content protection
    private boolean encryptEnabled;
    private SecretKeySpec aesKeySpec;
    private byte[] currentIv;
    private int maxEncryptBytes = 256;
    private Cipher aesCbcCipher;

    /**
     * Enables stateful AES-128-CBC encryption matching MIUI {@code TSPacketizer::packetize}
     * (encrypts first {@code min(len & ~15, maxBytes)} bytes of each ADTS frame and places
     * the pre-encryption 16-byte IV in PES extension private data {@code 0x8E + IV}).
     */
    synchronized void configureEncryption(byte[] key16, byte[] iv16, int maxBytes) {
        if (key16 == null || key16.length != 16 || iv16 == null || iv16.length != 16) {
            throw new IllegalArgumentException("AES-128-CBC requires 16-byte key and IV");
        }
        try {
            aesCbcCipher = Cipher.getInstance("AES/CBC/NoPadding");
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("AES/CBC/NoPadding unavailable", error);
        }
        aesKeySpec = new SecretKeySpec(Arrays.copyOf(key16, 16), "AES");
        currentIv = Arrays.copyOf(iv16, 16);
        maxEncryptBytes = maxBytes > 0 ? (maxBytes & ~15) : 256;
        encryptEnabled = true;
    }

    synchronized boolean isEncryptionEnabled() {
        return encryptEnabled;
    }

    /**
     * Formats a 16-byte AES key or IV for RTSP M4 {@code wfd_encry_key}/{@code wfd_encry_iv},
     * matching MIUI {@code WifiDisplaySource::sendM4} XOR masking and {@code EncryKey::GetStringAesKey}.
     */
    static String formatWfdKey(byte[] raw16, int choseType) {
        if (raw16 == null || raw16.length != 16) {
            throw new IllegalArgumentException("Expected 16-byte key/IV");
        }
        StringBuilder sb = new StringBuilder(48);
        for (int i = 0; i < 16; i++) {
            int masked = (raw16[i] ^ ((choseType + i) & 0xFF)) & 0xFF;
            sb.append(String.format(Locale.US, "%X ", masked));
        }
        return sb.toString();
    }

    /** Wraps one raw AAC-LC access unit with a 7-byte MPEG-2 ADTS header (48 kHz, stereo). */
    static byte[] wrapAdts(byte[] rawAac, int offset, int length, int sampleRateIndex, int channelConfig) {
        if (length < 0 || offset < 0 || offset + length > rawAac.length) {
            throw new IllegalArgumentException("Invalid AAC slice");
        }
        // If caller already passed ADTS-framed data, return a clean copy.
        if (length >= 7 && (rawAac[offset] & 0xFF) == 0xFF && (rawAac[offset + 1] & 0xF6) == 0xF0) {
            return Arrays.copyOfRange(rawAac, offset, offset + length);
        }
        int frameLen = length + 7;
        byte[] out = new byte[frameLen];
        int profile = 1; // AAC-LC (objectType 2 - 1)
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xF9; // MPEG-2, layer 0, no CRC (matches MIUI MicRecorder)
        out[2] = (byte) (((profile & 0x03) << 6) | ((sampleRateIndex & 0x0F) << 2) | ((channelConfig >> 2) & 0x01));
        out[3] = (byte) (((channelConfig & 0x03) << 6) | ((frameLen >> 11) & 0x03));
        out[4] = (byte) ((frameLen >> 3) & 0xFF);
        out[5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
        out[6] = (byte) 0xFC;
        System.arraycopy(rawAac, offset, out, 7, length);
        return out;
    }

    /** Standard ISO/IEC 13818-1 MPEG-TS PSI CRC32 (poly 0x04C11DB7, MSB-first, init 0xFFFFFFFF). */
    static int mpegTsCrc32(byte[] data, int offset, int length) {
        int crc = 0xFFFFFFFF;
        for (int i = offset, end = offset + length; i < end; i++) {
            crc ^= (data[i] & 0xFF) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? ((crc << 1) ^ 0x04C11DB7) : (crc << 1);
            }
        }
        return crc;
    }

    /** Packetizes one ADTS AAC-LC frame into 188-byte MPEG-TS packets with periodic PAT/PMT/PCR. */
    synchronized List<byte[]> packetizeAdtsFrame(byte[] adtsFrame, long pts90k) {
        List<byte[]> packets = new ArrayList<>(6);
        if (frameCount % 5 == 0) {
            packets.add(buildPat());
            packets.add(buildPmt());
            long pcrBase = pts90k >= PCR_LEAD_TICKS_90K ? (pts90k - PCR_LEAD_TICKS_90K) : 0L;
            packets.add(buildPcr(pcrBase));
        }
        frameCount++;

        byte[] payload = adtsFrame;
        byte[] preIv = null;
        if (encryptEnabled) {
            payload = Arrays.copyOf(adtsFrame, adtsFrame.length);
            preIv = Arrays.copyOf(currentIv, 16);
            int encLen = (maxEncryptBytes > 0 && payload.length >= maxEncryptBytes)
                    ? maxEncryptBytes
                    : (payload.length & ~15);
            if (encLen > 0) {
                try {
                    aesCbcCipher.init(Cipher.ENCRYPT_MODE, aesKeySpec, new IvParameterSpec(currentIv));
                    byte[] ct = aesCbcCipher.doFinal(payload, 0, encLen);
                    System.arraycopy(ct, 0, payload, 0, encLen);
                    System.arraycopy(ct, encLen - 16, currentIv, 0, 16);
                } catch (GeneralSecurityException error) {
                    throw new IllegalStateException("MiPlay AES-CBC encryption failed", error);
                }
            }
        }

        long pts = pts90k & 0x1FFFFFFFFL;
        int pesHeaderDataLen = encryptEnabled ? (5 + 17) : 5;
        int pesPayloadLen = 3 + pesHeaderDataLen + payload.length;
        byte[] pes = new byte[6 + pesPayloadLen];
        pes[0] = 0x00;
        pes[1] = 0x00;
        pes[2] = 0x01;
        pes[3] = (byte) 0xC0; // audio stream 0
        pes[4] = (byte) ((pesPayloadLen >> 8) & 0xFF);
        pes[5] = (byte) (pesPayloadLen & 0xFF);
        pes[6] = (byte) 0x84; // marker 10, data_alignment_indicator=1
        pes[7] = (byte) (encryptEnabled ? 0x81 : 0x80); // PTS (+ PES_extension_flag when encrypted)
        pes[8] = (byte) pesHeaderDataLen;
        pes[9] = (byte) (0x21 | (((pts >> 30) & 0x07) << 1));
        pes[10] = (byte) ((pts >> 22) & 0xFF);
        pes[11] = (byte) (0x01 | (((pts >> 15) & 0x7F) << 1));
        pes[12] = (byte) ((pts >> 7) & 0xFF);
        pes[13] = (byte) (0x01 | ((pts & 0x7F) << 1));
        int payloadOff = 14;
        if (encryptEnabled) {
            pes[14] = (byte) 0x8E; // PES_private_data_flag=1
            System.arraycopy(preIv, 0, pes, 15, 16);
            payloadOff = 31;
        }
        System.arraycopy(payload, 0, pes, payloadOff, payload.length);

        int offset = 0;
        boolean first = true;
        while (offset < pes.length) {
            int remaining = pes.length - offset;
            int pusi = first ? 0x40 : 0x00;
            first = false;
            byte[] pkt = new byte[TS_PACKET_SIZE];
            pkt[0] = 0x47;
            pkt[1] = (byte) (pusi | ((AUDIO_PID >> 8) & 0x1F));
            pkt[2] = (byte) (AUDIO_PID & 0xFF);
            if (remaining >= 184) {
                pkt[3] = (byte) (0x10 | (audioCc & 0x0F));
                System.arraycopy(pes, offset, pkt, 4, 184);
                offset += 184;
            } else {
                int stuffLen = 184 - remaining;
                pkt[3] = (byte) (0x30 | (audioCc & 0x0F));
                if (stuffLen == 1) {
                    pkt[4] = 0x00;
                } else {
                    pkt[4] = (byte) (stuffLen - 1);
                    pkt[5] = 0x00;
                    Arrays.fill(pkt, 6, 4 + stuffLen, (byte) 0xFF);
                }
                System.arraycopy(pes, offset, pkt, 4 + stuffLen, remaining);
                offset = pes.length;
            }
            audioCc = (audioCc + 1) & 0x0F;
            packets.add(pkt);
        }
        return packets;
    }

    /** Groups TS packets (up to 7 per packet) into RTP packets with PT=33 (MP2T) and M=1 on the final packet. */
    synchronized List<byte[]> buildRtpPackets(List<byte[]> tsPackets, long rtpTimestamp90k, int ssrc) {
        List<byte[]> result = new ArrayList<>();
        for (int i = 0; i < tsPackets.size(); i += MAX_TS_PER_RTP) {
            int count = Math.min(MAX_TS_PER_RTP, tsPackets.size() - i);
            boolean isLast = (i + count) >= tsPackets.size();
            byte[] rtp = new byte[12 + count * TS_PACKET_SIZE];
            rtp[0] = (byte) 0x80; // V=2
            rtp[1] = (byte) (isLast ? (0x80 | RTP_PAYLOAD_TYPE_MP2T) : RTP_PAYLOAD_TYPE_MP2T);
            int seq = rtpSeq++ & 0xFFFF;
            rtp[2] = (byte) ((seq >> 8) & 0xFF);
            rtp[3] = (byte) (seq & 0xFF);
            int ts = (int) rtpTimestamp90k;
            rtp[4] = (byte) ((ts >> 24) & 0xFF);
            rtp[5] = (byte) ((ts >> 16) & 0xFF);
            rtp[6] = (byte) ((ts >> 8) & 0xFF);
            rtp[7] = (byte) (ts & 0xFF);
            rtp[8] = (byte) ((ssrc >> 24) & 0xFF);
            rtp[9] = (byte) ((ssrc >> 16) & 0xFF);
            rtp[10] = (byte) ((ssrc >> 8) & 0xFF);
            rtp[11] = (byte) (ssrc & 0xFF);
            for (int j = 0; j < count; j++) {
                System.arraycopy(tsPackets.get(i + j), 0, rtp, 12 + j * TS_PACKET_SIZE, TS_PACKET_SIZE);
            }
            result.add(rtp);
        }
        return result;
    }

    /** Wraps an RTP packet in RFC 2326 TCP interleaved framing: '$' + u8(channel) + u16_be(len) + rtp. */
    static byte[] wrapTcpInterleaved(int channel, byte[] rtpPacket) {
        byte[] out = new byte[4 + rtpPacket.length];
        out[0] = 0x24;
        out[1] = (byte) (channel & 0xFF);
        out[2] = (byte) ((rtpPacket.length >> 8) & 0xFF);
        out[3] = (byte) (rtpPacket.length & 0xFF);
        System.arraycopy(rtpPacket, 0, out, 4, rtpPacket.length);
        return out;
    }

    private byte[] buildPat() {
        byte[] sec = new byte[]{
                0x00,             // table_id
                (byte) 0xB0, 0x0D,// section_length=13
                0x00, 0x00,       // transport_stream_id=0 (matches MIUI TSPacketizer)
                (byte) 0xC3,      // version=1, current_next=1
                0x00, 0x00,       // section_number, last_section_number
                0x00, 0x01,       // program_number=1
                (byte) (0xE0 | ((PMT_PID >> 8) & 0x1F)),
                (byte) (PMT_PID & 0xFF)
        };
        int crc = mpegTsCrc32(sec, 0, sec.length);
        byte[] pkt = new byte[TS_PACKET_SIZE];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = 0x40;
        pkt[2] = 0x00;
        pkt[3] = (byte) (0x10 | (patCc & 0x0F));
        patCc = (patCc + 1) & 0x0F;
        pkt[4] = 0x00; // pointer_field
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        putIntBe(pkt, 5 + sec.length, crc);
        return pkt;
    }

    private byte[] buildPmt() {
        byte[] es = new byte[]{
                0x0F, // ADTS AAC
                (byte) (0xE0 | ((AUDIO_PID >> 8) & 0x1F)),
                (byte) (AUDIO_PID & 0xFF),
                (byte) 0xF0, 0x00
        };
        int sectionLen = 9 + es.length + 4;
        byte[] sec = new byte[3 + sectionLen - 4];
        sec[0] = 0x02; // table_id=PMT
        sec[1] = (byte) (0xB0 | ((sectionLen >> 8) & 0x0F));
        sec[2] = (byte) (sectionLen & 0xFF);
        sec[3] = 0x00;
        sec[4] = 0x01; // program_number=1
        sec[5] = (byte) 0xC3; // version=1, current_next=1
        sec[6] = 0x00;
        sec[7] = 0x00;
        sec[8] = (byte) (0xE0 | ((PCR_PID >> 8) & 0x1F));
        sec[9] = (byte) (PCR_PID & 0xFF);
        sec[10] = (byte) 0xF0;
        sec[11] = 0x00;
        System.arraycopy(es, 0, sec, 12, es.length);
        int crc = mpegTsCrc32(sec, 0, sec.length);
        byte[] pkt = new byte[TS_PACKET_SIZE];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((PMT_PID >> 8) & 0x1F));
        pkt[2] = (byte) (PMT_PID & 0xFF);
        pkt[3] = (byte) (0x10 | (pmtCc & 0x0F));
        pmtCc = (pmtCc + 1) & 0x0F;
        pkt[4] = 0x00;
        System.arraycopy(sec, 0, pkt, 5, sec.length);
        putIntBe(pkt, 5 + sec.length, crc);
        return pkt;
    }

    private byte[] buildPcr(long pcrBase90k) {
        long pcr = pcrBase90k & 0x1FFFFFFFFL;
        byte[] pkt = new byte[TS_PACKET_SIZE];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = (byte) (0x40 | ((PCR_PID >> 8) & 0x1F)); // PUSI=1, PID=0x1000 -> 0x50
        pkt[2] = (byte) (PCR_PID & 0xFF);
        pkt[3] = 0x20; // adaptation_field_only, CC=0 fixed (ISO/IEC 13818-1 §2.4.3.2)
        pkt[4] = (byte) 183; // adaptation_field_length
        pkt[5] = 0x10;       // PCR_flag
        pkt[6] = (byte) ((pcr >> 25) & 0xFF);
        pkt[7] = (byte) ((pcr >> 17) & 0xFF);
        pkt[8] = (byte) ((pcr >> 9) & 0xFF);
        pkt[9] = (byte) ((pcr >> 1) & 0xFF);
        pkt[10] = (byte) (((pcr & 1) << 7) | 0x7E);
        pkt[11] = 0x00;
        return pkt;
    }

    private static void putIntBe(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >> 24) & 0xFF);
        buf[off + 1] = (byte) ((value >> 16) & 0xFF);
        buf[off + 2] = (byte) ((value >> 8) & 0xFF);
        buf[off + 3] = (byte) (value & 0xFF);
    }
}
