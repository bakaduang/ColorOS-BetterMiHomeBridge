package io.github.coloros.mihomebridge;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Pure-Java WFD 1.0 RTSP server for Xiaomi MiPlay audio mirroring.
 * Negotiates M1..M7 matching native MIUI ({@code wfd_type_encryp: 0 0 0 0 0},
 * {@code wfd_audio_codecs_v2: 1 1} for AAC 48 kHz stereo with legacy fallback, and
 * {@code Range: npt=now-} on M7 PLAY), supporting both TCP interleaved (LX06) and UDP unicast.
 *
 * <p>The speaker schedules every frame on a clock shared with the source, as MiLink's
 * {@code libaudiomirror-jni.so} does: the source runs a UDP timer service and advertises it in
 * M1 ({@code wfd_timer_server_port:<ipv4 as u32>:<port>}), the sink's TimerClient syncs to it,
 * and a {@code TIME_OFFSET} request sent before the SETUP reply maps PTS 0 onto that clock
 * ({@code TimeOffset = now - sendPos + playDelay}). Without it the LX06 plays about one second
 * of audio and then drops the rest of the stream.
 */
final class MiPlayRtspServer {
    private static final String TAG = "MiPlayRtsp";
    private static final String SESSION_ID = "12345678";
    private static final int ACCEPT_TIMEOUT_MS = 8000;
    private static final int HANDSHAKE_READ_TIMEOUT_MS = 5000;
    /** Buffer between sending a frame and the speaker playing it; MiLink's default {@code playDelayTime}. */
    static final long PLAY_DELAY_US = 1_000_000L;
    /** Matches MiLink's {@code sendM1}; the speaker logs it as the source library version. */
    static final String LIB_VERSION = "audio-display-release2.1 2.1.4111518";
    /** MiLink TimerService datagram: the sink fills its own fields, the service stamps receive/send times. */
    static final int TIMER_PACKET_BYTES = 40;
    static final int TIMER_RECEIVE_OFFSET = 0x18;
    static final int TIMER_SEND_OFFSET = 0x10;
    private static final int TIMER_TOS = 0xfc;

    interface Listener {
        void onStreamingStarted(MiPlayRtspServer server);
        void onStreamingStopped(MiPlayRtspServer server, String reason);
    }

    private final String localIp;
    private final Listener listener;
    private final BiConsumer<String, Throwable> failure;
    private final MiPlayTsPacketizer packetizer = new MiPlayTsPacketizer();
    private final int ssrc = MiPlayTsPacketizer.DEFAULT_SSRC;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean streaming = new AtomicBoolean();
    private final Object sendLock = new Object();

    private ServerSocket serverSocket;
    private volatile Socket clientSocket;
    private volatile OutputStream clientOut;
    private volatile DatagramSocket udpSocket;
    private volatile InetAddress udpRemoteAddr;
    private volatile int udpRemotePort;
    private volatile boolean useTcpInterleaved = true;
    private volatile int cseqOut = 1;
    private volatile DatagramSocket timerSocket;
    /** Source clock time the TIME_OFFSET was computed at, or 0 when the speaker got no time offset. */
    private volatile long timeOffsetBaseUs;
    /** Added to the capture PTS so the first frame plays a full play delay after it is sent; -1 until it is known. */
    private long ptsBase90k = -1;

    MiPlayRtspServer(String localIp, Listener listener, BiConsumer<String, Throwable> failure) {
        this.localIp = localIp;
        this.listener = listener;
        this.failure = failure;
    }

    int start() throws IOException {
        startTimerService();
        serverSocket = new ServerSocket(0);
        serverSocket.setReuseAddress(true);
        serverSocket.setSoTimeout(ACCEPT_TIMEOUT_MS);
        int port = serverSocket.getLocalPort();
        Thread t = new Thread(this::runServer, "MiPlayRtsp-" + port);
        t.setDaemon(true);
        t.start();
        return port;
    }

    boolean isStreaming() { return streaming.get() && !closed.get(); }

    /** Monotonic source clock shared by the timer service and TIME_OFFSET, like MiLink's ALooper::GetNowUs. */
    static long nowUs() { return System.nanoTime() / 1000L; }

    /** Sends one ADTS-framed 48 kHz stereo AAC-LC frame at the given 90 kHz PTS timestamp. */
    boolean sendAdtsFrame(byte[] adtsFrame, long pts90k) {
        if (!isStreaming() || adtsFrame == null || adtsFrame.length == 0) return false;
        long pts = pts90k + ptsBase(pts90k);
        List<byte[]> tsPackets = packetizer.packetizeAdtsFrame(adtsFrame, pts);
        List<byte[]> rtpPackets = packetizer.buildRtpPackets(tsPackets, pts, ssrc);
        try {
            if (useTcpInterleaved) {
                synchronized (sendLock) {
                    OutputStream os = clientOut;
                    if (os == null || closed.get()) return false;
                    for (byte[] rtp : rtpPackets) {
                        os.write(MiPlayTsPacketizer.wrapTcpInterleaved(0, rtp));
                    }
                    os.flush();
                }
            } else {
                DatagramSocket ds = udpSocket;
                InetAddress addr = udpRemoteAddr;
                if (ds == null || addr == null || closed.get()) return false;
                for (byte[] rtp : rtpPackets) {
                    ds.send(new DatagramPacket(rtp, rtp.length, addr, udpRemotePort));
                }
            }
            return true;
        } catch (IOException error) {
            stop("send failed: " + error.getMessage());
            return false;
        }
    }

    /**
     * The speaker plays PTS p at source time {@code timeOffsetBase + playDelay + p}. Capture starts
     * a few hundred milliseconds after TIME_OFFSET, so the first frame is shifted by that gap;
     * later frames keep the capture's own spacing.
     */
    private synchronized long ptsBase(long firstPts90k) {
        if (ptsBase90k < 0) {
            long base = timeOffsetBaseUs;
            ptsBase90k = base == 0 ? 0 : ptsBaseFor(nowUs() - base, firstPts90k);
            if (ptsBase90k > 0) Log.i(TAG, "First frame " + (ptsBase90k / 90) + " ms after TIME_OFFSET");
        }
        return ptsBase90k;
    }

    static long ptsBaseFor(long elapsedSinceOffsetUs, long firstPts90k) {
        long elapsed90k = elapsedSinceOffsetUs * 9 / 100;
        return Math.max(0L, elapsed90k - firstPts90k);
    }

    /** Sends WFD TEARDOWN trigger (best-effort) and closes all sockets cleanly. */
    void teardownAndClose() {
        if (!closed.compareAndSet(false, true)) return;
        streaming.set(false);
        try {
            synchronized (sendLock) {
                OutputStream os = clientOut;
                if (os != null) {
                    String body = "wfd_trigger_method: TEARDOWN\r\n";
                    String req = "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n"
                            + "CSeq: " + (cseqOut++) + "\r\n"
                            + "Session: " + SESSION_ID + "\r\n"
                            + "Content-Type: text/parameters\r\n"
                            + "Content-Length: " + body.length() + "\r\n\r\n"
                            + body;
                    os.write(req.getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                }
            }
        } catch (IOException ignored) {
        }
        closeSockets();
    }

    private void stop(String reason) {
        boolean wasClosed = !closed.compareAndSet(false, true);
        streaming.set(false);
        closeSockets();
        if (!wasClosed && listener != null) {
            try { listener.onStreamingStopped(this, reason); }
            catch (RuntimeException error) { failure.accept("MiPlay RTSP stop callback failed", error); }
        }
    }

    private void closeSockets() {
        try { if (clientSocket != null) clientSocket.close(); } catch (IOException ignored) {}
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        try { if (udpSocket != null) udpSocket.close(); } catch (RuntimeException ignored) {}
        try { if (timerSocket != null) timerSocket.close(); } catch (RuntimeException ignored) {}
        clientSocket = null;
        clientOut = null;
        udpSocket = null;
        timerSocket = null;
    }

    /**
     * MiLink TimerService: answers each 40-byte sync request in place with the receive time at
     * 0x18 and the send time at 0x10 (little-endian microseconds), leaving the sink's fields intact.
     * A failure only costs clock sync; the stream then runs without TIME_OFFSET as before.
     */
    private void startTimerService() {
        if (ipv4ToU32(localIp) < 0) return;
        DatagramSocket socket;
        try {
            socket = new DatagramSocket(new InetSocketAddress(localIp, 0));
            socket.setSoTimeout(1000);
            try { socket.setTrafficClass(TIMER_TOS); } catch (IOException ignored) {}
        } catch (IOException error) {
            failure.accept("MiPlay timer service unavailable", error);
            return;
        }
        timerSocket = socket;
        Thread t = new Thread(() -> {
            byte[] buffer = new byte[64];
            long served = 0;
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket request = new DatagramPacket(buffer, buffer.length);
                    socket.receive(request);
                    long receivedUs = nowUs();
                    if (request.getLength() < TIMER_PACKET_BYTES) continue;
                    byte[] reply = Arrays.copyOf(buffer, TIMER_PACKET_BYTES);
                    stampTimerReply(reply, receivedUs, nowUs());
                    socket.send(new DatagramPacket(reply, TIMER_PACKET_BYTES, request.getSocketAddress()));
                    if (++served == 1) Log.i(TAG, "Speaker clock sync started from " + request.getSocketAddress());
                } catch (SocketTimeoutException ignored) {
                } catch (IOException error) {
                    if (!closed.get() && !socket.isClosed()) Log.w(TAG, "Timer service error", error);
                }
            }
        }, "MiPlayTimer");
        t.setDaemon(true);
        t.start();
    }

    static void stampTimerReply(byte[] packet, long receivedUs, long sentUs) {
        ByteBuffer buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putLong(TIMER_RECEIVE_OFFSET, receivedUs);
        buffer.putLong(TIMER_SEND_OFFSET, sentUs);
    }

    /** IPv4 dotted quad as the unsigned host-order value MiLink prints with {@code %u}, or -1. */
    static long ipv4ToU32(String ip) {
        if (ip == null) return -1;
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return -1;
        long value = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return -1;
            int octet;
            try { octet = Integer.parseInt(part); } catch (NumberFormatException e) { return -1; }
            if (octet < 0 || octet > 255) return -1;
            value = (value << 8) | octet;
        }
        return value;
    }

    /** M1 as MiLink's {@code WifiDisplaySource::sendM1} builds it; the timer line is left out without a timer service. */
    static String buildM1(int cseq, String localIp, int timerPort) {
        StringBuilder m1 = new StringBuilder("OPTIONS * RTSP/1.0\r\nCSeq: ").append(cseq)
                .append("\r\nRequire: org.wfa.wfd1.0\r\n");
        long ip = ipv4ToU32(localIp);
        if (ip >= 0 && timerPort > 0) {
            m1.append("wfd_timer_server_port:").append(ip).append(':').append(timerPort).append("\r\n");
        }
        m1.append("lib_version: ").append(LIB_VERSION).append("\r\n\r\n");
        return m1.toString();
    }

    /** MiLink's {@code sendTimeOffset}: the speaker reads the {@code TimeOffset} header in microseconds. */
    static String buildTimeOffsetRequest(int cseq, long timeOffsetUs) {
        return "TIME_OFFSET rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + cseq + "\r\n"
                + "Content-Type: text/parameters\r\n"
                + "TimeOffset:" + timeOffsetUs + "\r\n"
                + "Content-Length: 0\r\n\r\n";
    }

    private void runServer() {
        String reason = "closed";
        try {
            Socket conn = serverSocket.accept();
            clientSocket = conn;
            conn.setTcpNoDelay(true);
            conn.setSoTimeout(HANDSHAKE_READ_TIMEOUT_MS);
            clientOut = conn.getOutputStream();
            RtspReader reader = new RtspReader(conn.getInputStream());

            // M1: Source -> Sink OPTIONS, advertising the timer service the speaker syncs its clock to
            DatagramSocket timer = timerSocket;
            sendRtsp(buildM1(cseqOut++, localIp, timer == null ? 0 : timer.getLocalPort()));
            expectOk(reader.nextMessage(), "M1");

            // M2: Sink -> Source OPTIONS (may coalesce in same TCP segment as M1 response)
            String m2 = reader.nextMessage();
            sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(m2) + "\r\n"
                    + "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n\r\n");

            // M3: Source -> Sink GET_PARAMETER
            String m3Body = "wfd_content_SP_protection\r\n"
                    + "wfd_video_formats\r\n"
                    + "wfd_audio_codecs\r\n"
                    + "wfd_audio_codecs_v2\r\n"
                    + "wfd_client_rtp_ports\r\n"
                    + "wfd_tcp_enable\r\n"
                    + "wfd_standby_resume_capability\r\n";
            sendRtsp("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + (cseqOut++) + "\r\n"
                    + "Content-Type: text/parameters\r\nContent-Length: " + m3Body.length() + "\r\n\r\n"
                    + m3Body);
            String r3 = reader.nextMessage();
            expectOk(r3, "M3");

            useTcpInterleaved = r3.contains("RTP/AVP/TCP");
            String rtpPortsLine = extractHeaderValue(r3, "wfd_client_rtp_ports");
            if (rtpPortsLine.isEmpty()) {
                rtpPortsLine = useTcpInterleaved
                        ? "RTP/AVP/TCP;interleaved mode=play"
                        : "RTP/AVP/UDP;unicast 15550 0 mode=play";
            }

            // M4: Source -> Sink SET_PARAMETER (unencrypted wfd_type_encryp: 0 0 0 0 0, live-verified audible on LX06)
            String codecsV2 = extractHeaderValue(r3, "wfd_audio_codecs_v2");
            boolean useCodecsV2 = !codecsV2.isEmpty() && !"none".equalsIgnoreCase(codecsV2);
            StringBuilder m4 = new StringBuilder();
            m4.append("wfd_type_encryp: 0 0 0 0 0\r\n");
            if (useCodecsV2) {
                m4.append("wfd_audio_codecs_v2: 1 1\r\n");
            } else {
                m4.append("wfd_audio_codecs: AAC 00000001 00\r\n");
            }
            m4.append("wfd_client_rtp_ports: ").append(rtpPortsLine).append("\r\n");
            m4.append("wfd_presentation_URL: rtsp://").append(localIp).append("/wfd1.0/streamid=0 none\r\n");
            String m4Body = m4.toString();
            Log.i(TAG, "Negotiating M4 codecsV2=" + useCodecsV2 + " encType=0 tcp=" + useTcpInterleaved);
            sendRtsp("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + (cseqOut++) + "\r\n"
                    + "Content-Type: text/parameters\r\nContent-Length: " + m4Body.length() + "\r\n\r\n"
                    + m4Body);
            expectOk(reader.nextMessage(), "M4");

            // M5: Source -> Sink trigger SETUP
            String m5Body = "wfd_trigger_method: SETUP\r\n";
            sendRtsp("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + (cseqOut++) + "\r\n"
                    + "Content-Type: text/parameters\r\nContent-Length: " + m5Body.length() + "\r\n\r\n"
                    + m5Body);
            expectOk(reader.nextMessage(), "M5");

            // M6: Sink -> Source SETUP
            String m6 = reader.nextMessage();
            String transportReply;
            if (useTcpInterleaved) {
                transportReply = "RTP/AVP/TCP;interleaved=0-1;";
            } else {
                int clientPort = parseUdpClientPort(m6, rtpPortsLine);
                udpSocket = new DatagramSocket(0);
                udpRemoteAddr = conn.getInetAddress();
                udpRemotePort = clientPort;
                transportReply = "RTP/AVP/UDP;unicast;client_port=" + clientPort
                        + ";server_port=" + udpSocket.getLocalPort();
            }
            // Like WifiDisplaySource::onSetupRequest: map PTS 0 onto the synced clock before answering SETUP.
            // Nothing has been sent yet, so sendPos is 0 and the first frame is due one play delay from now.
            if (timerSocket != null) {
                long base = nowUs();
                sendRtsp(buildTimeOffsetRequest(cseqOut++, base + PLAY_DELAY_US));
                timeOffsetBaseUs = base;
            }
            sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(m6) + "\r\n"
                    + "Session: " + SESSION_ID + "\r\n"
                    + "Transport: " + transportReply + "\r\n\r\n");

            // M7: Sink -> Source PLAY (include Range: npt=now- matching native MIUI WifiDisplaySource::onPlayRequest).
            // The TIME_OFFSET reply and keepalives may arrive first.
            String m7;
            while (true) {
                m7 = reader.nextMessage();
                String line = firstLine(m7);
                if (line.startsWith("PLAY ")) break;
                if (line.startsWith("RTSP/")) {
                    if (!line.contains(" 200 ")) Log.w(TAG, "Speaker rejected TIME_OFFSET: " + line);
                } else {
                    sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(m7) + "\r\nSession: " + SESSION_ID + "\r\n\r\n");
                }
            }
            sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(m7) + "\r\n"
                    + "Session: " + SESSION_ID + "\r\n"
                    + "Range: npt=now-\r\n\r\n");

            streaming.set(true);
            if (listener != null) listener.onStreamingStarted(this);

            // Keep reading RTSP control messages (keepalive / TEARDOWN / PAUSE from sink)
            conn.setSoTimeout(3000);
            while (!closed.get()) {
                try {
                    String msg = reader.nextMessage();
                    String firstLine = firstLine(msg);
                    if (firstLine.startsWith("TEARDOWN ")) {
                        sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(msg) + "\r\nSession: " + SESSION_ID + "\r\n\r\n");
                        reason = "sink teardown";
                        break;
                    } else if (firstLine.startsWith("GET_PARAMETER ") || firstLine.startsWith("SET_PARAMETER ")
                            || firstLine.startsWith("OPTIONS ")) {
                        sendRtsp("RTSP/1.0 200 OK\r\nCSeq: " + extractCSeq(msg) + "\r\nSession: " + SESSION_ID + "\r\n\r\n");
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (IOException error) {
            reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        } catch (RuntimeException error) {
            reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            failure.accept("MiPlay RTSP server error", error);
        } finally {
            stop(reason);
        }
    }

    private void sendRtsp(String text) throws IOException {
        synchronized (sendLock) {
            OutputStream os = clientOut;
            if (os == null || closed.get()) throw new IOException("RTSP closed");
            os.write(text.getBytes(StandardCharsets.US_ASCII));
            os.flush();
        }
    }

    private static void expectOk(String msg, String stage) throws IOException {
        String first = firstLine(msg);
        if (!first.contains(" 200 ")) {
            throw new IOException("RTSP " + stage + " failed: " + first);
        }
    }

    private static String firstLine(String msg) {
        int idx = msg.indexOf("\r\n");
        return idx >= 0 ? msg.substring(0, idx) : msg;
    }

    private static int extractCSeq(String msg) {
        String val = extractHeaderValue(msg, "cseq");
        if (val.isEmpty()) return 1;
        try { return Integer.parseInt(val); } catch (NumberFormatException ignored) { return 1; }
    }

    private static String extractHeaderValue(String msg, String headerName) {
        String target = headerName.toLowerCase(Locale.ROOT);
        for (String line : msg.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().toLowerCase(Locale.ROOT).equals(target)) {
                return line.substring(colon + 1).trim();
            }
        }
        return "";
    }

    /**
     * Parses MIUI M3 {@code wfd_content_SP_protection} (e.g. {@code "4 1 256 2 1 1 0 0"}).
     * Returns the negotiated max-encrypt-bytes (>= 0) when type-4 AES-128-CBC with level-1 key
     * transport is supported, or -1 to fall back to unencrypted {@code wfd_type_encryp: 0 0 0 0 0}.
     */
    static int parseSpProtectionMaxBytes(String spLine) {
        if (spLine == null || spLine.isEmpty() || "none".equalsIgnoreCase(spLine)) return -1;
        String[] parts = spLine.trim().split("\\s+");
        if (parts.length < 5) return -1;
        try {
            int typeMask = Integer.parseInt(parts[0]);
            int encLevelMask = Integer.parseInt(parts[1]);
            int maxBytes = Integer.parseInt(parts[2]);
            int keyTransMask = Integer.parseInt(parts[4]);
            if ((typeMask & 4) != 0 && (encLevelMask & 1) != 0 && (keyTransMask & 1) != 0) {
                return maxBytes > 0 ? maxBytes : 256;
            }
        } catch (NumberFormatException ignored) {
        }
        return -1;
    }

    private static int parseUdpClientPort(String setupReq, String rtpPortsLine) {
        String transport = extractHeaderValue(setupReq, "transport");
        int idx = transport.indexOf("client_port=");
        if (idx >= 0) {
            String rest = transport.substring(idx + "client_port=".length());
            int end = 0;
            while (end < rest.length() && Character.isDigit(rest.charAt(end))) end++;
            if (end > 0) {
                try { return Integer.parseInt(rest.substring(0, end)); } catch (NumberFormatException ignored) {}
            }
        }
        String[] parts = rtpPortsLine.split("\\s+");
        if (parts.length >= 2) {
            try { return Integer.parseInt(parts[1]); } catch (NumberFormatException ignored) {}
        }
        return 15550;
    }

    /** Buffered RTSP reader that preserves coalesced messages and skips binary interleaved '$' RTCP frames. */
    static final class RtspReader {
        private final InputStream in;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);

        RtspReader(InputStream in) {
            this.in = in;
        }

        String nextMessage() throws IOException {
            while (true) {
                skipInterleaved();
                byte[] data = buffer.toByteArray();
                int hdrEnd = indexOfCrLfCrLf(data);
                if (hdrEnd >= 0) {
                    int bodyStart = hdrEnd + 4;
                    String hdrText = new String(data, 0, bodyStart, StandardCharsets.US_ASCII);
                    int contentLen = 0;
                    String cl = extractHeaderValue(hdrText, "content-length");
                    if (!cl.isEmpty()) {
                        try { contentLen = Math.max(0, Integer.parseInt(cl)); } catch (NumberFormatException ignored) {}
                    }
                    while (buffer.size() < bodyStart + contentLen) {
                        readMore();
                    }
                    byte[] full = buffer.toByteArray();
                    int total = bodyStart + contentLen;
                    String message = new String(full, 0, total, StandardCharsets.US_ASCII);
                    buffer.reset();
                    if (full.length > total) {
                        buffer.write(full, total, full.length - total);
                    }
                    return message;
                }
                readMore();
            }
        }

        private void skipInterleaved() throws IOException {
            while (true) {
                byte[] data = buffer.toByteArray();
                if (data.length == 0 || data[0] != 0x24) return;
                while (buffer.size() < 4) readMore();
                data = buffer.toByteArray();
                int plen = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
                while (buffer.size() < 4 + plen) readMore();
                data = buffer.toByteArray();
                buffer.reset();
                if (data.length > 4 + plen) {
                    buffer.write(data, 4 + plen, data.length - (4 + plen));
                }
            }
        }

        private void readMore() throws IOException {
            byte[] tmp = new byte[4096];
            int n = in.read(tmp);
            if (n < 0) throw new EOFException("RTSP peer closed");
            buffer.write(tmp, 0, n);
        }

        private static int indexOfCrLfCrLf(byte[] data) {
            for (int i = 0; i <= data.length - 4; i++) {
                if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                    return i;
                }
            }
            return -1;
        }
    }
}
