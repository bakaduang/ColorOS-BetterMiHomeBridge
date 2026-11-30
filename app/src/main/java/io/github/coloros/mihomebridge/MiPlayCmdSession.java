package io.github.coloros.mihomebridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Pure-Java MiPlay TCP command channel (default port 8899).
 * Implements the complete live-verified 4-step handshake (version cmd=54 -> Auth 40/41 ->
 * SafetyInfo 0x1400/0x1401 -> mutual SafetyAuth 0x1402/0x1403), 5s HeartBeat keepalive,
 * device info / volume / state queries, Open/Close WFD triggers, and speaker Notify handling.
 */
final class MiPlayCmdSession {
    static final int CMD_OPEN = 0;
    static final int CMD_OPEN_ACK = 1;
    static final int CMD_CLOSE = 2;
    static final int CMD_CLOSE_ACK = 3;
    static final int CMD_PAUSE = 4;
    static final int CMD_RESUME = 6;
    static final int CMD_FLUSH = 8;
    static final int CMD_SET_VOLUME = 12;
    static final int CMD_GET_VOLUME = 14;
    static final int CMD_GET_VOLUME_ACK = 15;
    static final int CMD_SET_MEDIA_INFO = 18;
    static final int CMD_HEARTBEAT = 26;
    static final int CMD_HEARTBEAT_ACK = 27;
    static final int CMD_GET_STATE = 28;
    static final int CMD_GET_STATE_ACK = 29;
    static final int CMD_GET_DEVICE_INFO = 30;
    static final int CMD_GET_DEVICE_INFO_ACK = 31;
    static final int CMD_MUTE_AUDIO = 32;
    static final int CMD_NOTIFY = 34;
    static final int CMD_AUTH = 40;
    static final int CMD_AUTH_ACK = 41;
    static final int CMD_GET_MIRROR_MODE = 52;
    static final int CMD_GET_MIRROR_MODE_ACK = 53;
    static final int CMD_VERSION = 54;
    static final int CMD_VERSION_ACK = 55;
    static final int CMD_SET_MEDIA_STATE = 94;
    static final int CMD_SAFETY_INFO = 0x1400;
    static final int CMD_SAFETY_INFO_ACK = 0x1401;
    static final int CMD_SAFETY_AUTH = 0x1402;
    static final int CMD_SAFETY_AUTH_ACK = 0x1403;

    private static final byte[] PROTOCOL_VERSION = "2.1.4111518\0".getBytes(StandardCharsets.US_ASCII);
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 2000;
    private static final long HEARTBEAT_INTERVAL_MS = 5000L;
    private static final long HEARTBEAT_DEAD_MS = 18000L;

    interface Listener {
        void onHandshakeReady(MiPlayCmdSession session);
        void onDeviceInfo(MiPlayCmdSession session, Map<String, String> info);
        void onVolumeChanged(MiPlayCmdSession session, int volume);
        void onStateChanged(MiPlayCmdSession session, int state);
        void onOpenAck(MiPlayCmdSession session, int status);
        void onFirstAudioPcm(MiPlayCmdSession session);
        void onRemoteKey(MiPlayCmdSession session, String key);
        void onSeized(MiPlayCmdSession session);
        void onDisconnected(MiPlayCmdSession session, String reason);
    }

    final String deviceIdKey;
    final String remoteIp;
    final int remotePort;
    private final Listener listener;
    private final BiConsumer<String, Throwable> failure;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicInteger seqGen = new AtomicInteger();
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile String localIp = "";
    private volatile int localPort;
    private volatile MiPlaySafetyCrypto.SafetyCodec safety;
    private volatile String authKey;
    private volatile int authAlg = 4;
    private volatile String clientAuthMsg;
    private volatile long lastActivityMs;

    MiPlayCmdSession(String deviceIdKey, String remoteIp, int remotePort,
                     Listener listener, BiConsumer<String, Throwable> failure) {
        this.deviceIdKey = deviceIdKey;
        this.remoteIp = remoteIp;
        this.remotePort = remotePort > 0 ? remotePort : MiPlayMdnsDiscovery.DEFAULT_CMD_PORT;
        this.listener = listener;
        this.failure = failure;
    }

    void start() {
        if (!started.compareAndSet(false, true)) return;
        Thread reader = new Thread(this::runLoop, "MiPlayCmd-" + remoteIp);
        reader.setDaemon(true);
        reader.start();
    }

    boolean isReady() { return ready.get() && !closed.get(); }
    boolean isClosed() { return closed.get(); }
    String localIp() { return localIp; }

    void queryDeviceInfo() { sendEncrypted(CMD_GET_DEVICE_INFO, new byte[0]); }
    void queryVolume() { sendEncrypted(CMD_GET_VOLUME, new byte[0]); }
    void queryState() { sendEncrypted(CMD_GET_STATE, new byte[0]); }
    void setVolume(int volume) { sendEncrypted(CMD_SET_VOLUME, MiPlaySafetyCrypto.int32Be(MiPlayPolicy.clampVolume(volume))); }
    void openWfd(String hostIp, int rtspPort) {
        String url = "wfd://" + hostIp + ":" + rtspPort + "?mirrorMode=1";
        sendEncrypted(CMD_OPEN, url.getBytes(StandardCharsets.US_ASCII));
    }
    void closeWfd() { sendEncrypted(CMD_CLOSE, new byte[0]); }
    void pause() { sendEncrypted(CMD_PAUSE, new byte[0]); }
    void resume() { sendEncrypted(CMD_RESUME, new byte[0]); }
    void setMediaState(int state) { sendEncrypted(CMD_SET_MEDIA_STATE, MiPlaySafetyCrypto.int32Be(state)); }

    void setMediaInfo(String title, String artist, String album, long durationMs) {
        setMediaInfo(title, artist, album, durationMs, 2, 50);
    }

    /** Sends track metadata matching MIUI {@code MetaInfoManager} JSON keys. */
    void setMediaInfo(String title, String artist, String album, long durationMs, int status, int volume) {
        if (!isReady()) return;
        String json = "{\"mTitle\":\"" + MiPlaySafetyCrypto.escapeJson(title)
                + "\",\"mArtist\":\"" + MiPlaySafetyCrypto.escapeJson(artist)
                + "\",\"mAlbum\":\"" + MiPlaySafetyCrypto.escapeJson(album)
                + "\",\"mDuration\":" + Math.max(0L, durationMs)
                + ",\"status\":" + status
                + ",\"volume\":" + MiPlayPolicy.clampVolume(volume)
                + ",\"mDeviceState\":1"
                + ",\"mSourceName\":\"ColorOS\""
                + ",\"id\":\"\",\"mCoverUrl\":\"\",\"mArt\":\"\",\"mExtension\":\"\"}";
        sendEncrypted(CMD_SET_MEDIA_INFO, json.getBytes(StandardCharsets.UTF_8));
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready.set(false);
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void runLoop() {
        String reason = "closed";
        try {
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(remoteIp, remotePort), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READ_TIMEOUT_MS);
            socket = s;
            out = s.getOutputStream();
            localIp = s.getLocalAddress().getHostAddress();
            localPort = s.getLocalPort();
            lastActivityMs = System.currentTimeMillis();

            // Step 0: send protocol version immediately on connect (required by LX06 before Auth)
            sendRaw(CMD_VERSION, nextSeq(), PROTOCOL_VERSION);

            InputStream in = s.getInputStream();
            long lastHeartbeatSent = System.currentTimeMillis();
            while (!closed.get()) {
                try {
                    MiPlaySafetyCrypto.Frame frame = MiPlaySafetyCrypto.readFrame(in, safety);
                    lastActivityMs = System.currentTimeMillis();
                    handleFrame(frame);
                } catch (SocketTimeoutException timeout) {
                    long now = System.currentTimeMillis();
                    if (ready.get()) {
                        if (now - lastActivityMs > HEARTBEAT_DEAD_MS) {
                            reason = "heartbeat timeout";
                            break;
                        }
                        if (now - lastHeartbeatSent >= HEARTBEAT_INTERVAL_MS) {
                            sendEncrypted(CMD_HEARTBEAT, new byte[0]);
                            lastHeartbeatSent = now;
                        }
                    } else if (now - lastActivityMs > 8000L) {
                        reason = "handshake timeout";
                        break;
                    }
                }
            }
        } catch (IOException error) {
            reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        } catch (RuntimeException error) {
            reason = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            failure.accept("MiPlay command session error on " + remoteIp, error);
        } finally {
            close();
            if (listener != null) {
                try { listener.onDisconnected(this, reason); }
                catch (RuntimeException error) { failure.accept("MiPlay disconnect callback failed", error); }
            }
        }
    }

    private void handleFrame(MiPlaySafetyCrypto.Frame frame) throws IOException {
        switch (frame.cmd()) {
            case CMD_VERSION_ACK -> {
                // Speaker protocol version acknowledged.
            }
            case CMD_AUTH -> {
                // Step 1: reply Auth_Ack(41) with same seq
                sendRaw(CMD_AUTH_ACK, frame.seq(), MiPlaySafetyCrypto.computeAuthAck(frame.payload()));
                // Step 2: send SafetyInfo(0x1400)
                String infoJson = "{\"authKeyTypes\":\"1\",\"authAlgorithmTypes\":\"7\","
                        + "\"integrityTypes\":\"1\",\"aesKeyTypes\":\"3\",\"aesIvTypes\":\"3\"}";
                byte[] opack = MiPlaySafetyCrypto.packOPack(30, infoJson.getBytes(StandardCharsets.UTF_8), false);
                sendRaw(CMD_SAFETY_INFO, nextSeq(), opack);
            }
            case CMD_SAFETY_INFO_ACK -> {
                MiPlaySafetyCrypto.OPackEntry entry = MiPlaySafetyCrypto.parseOPack(frame.payload());
                try {
                    Map<String, String> obj = MiPlaySafetyCrypto.parseFlatJson(new String(entry.data(), StandardCharsets.UTF_8));
                    if (!"0".equals(obj.getOrDefault("result", ""))) {
                        throw new IOException("SafetyInfo rejected: " + obj);
                    }
                    authAlg = Integer.parseInt(obj.getOrDefault("authAlgorithmType", "4"));
                    int integrity = Integer.parseInt(obj.getOrDefault("integrityType", "1"));
                    int keyType = Integer.parseInt(obj.getOrDefault("aesKeyType", "1"));
                    int ivType = Integer.parseInt(obj.getOrDefault("aesIvType", "2"));
                    authKey = MiPlaySafetyCrypto.deriveAuthKey(remoteIp, remotePort, localIp, localPort);
                    byte[] aesKey = MiPlaySafetyCrypto.selectAesSlice(authKey, keyType);
                    byte[] aesIv = MiPlaySafetyCrypto.selectAesSlice(authKey, ivType);
                    // Matches Xiaomi's SafetyDataDeal constructor quirk (useKeyAsIv=true) verified live on LX06.
                    safety = new MiPlaySafetyCrypto.SafetyCodec(true, integrity, aesKey, aesIv, true);
                    clientAuthMsg = MiPlaySafetyCrypto.md5Hex("miplay-" + System.nanoTime());
                    String authJson = "{\"authMsg\":\"" + clientAuthMsg + "\"}";
                    byte[] authOpack = MiPlaySafetyCrypto.packOPack(30, authJson.getBytes(StandardCharsets.UTF_8), false);
                    sendRaw(CMD_SAFETY_AUTH, nextSeq(), authOpack);
                } catch (NumberFormatException error) {
                    throw new IOException("Malformed SafetyInfo_Ack", error);
                }
            }
            case CMD_SAFETY_AUTH -> {
                MiPlaySafetyCrypto.OPackEntry entry = MiPlaySafetyCrypto.parseOPack(frame.payload());
                Map<String, String> obj = MiPlaySafetyCrypto.parseFlatJson(new String(entry.data(), StandardCharsets.UTF_8));
                String speakerMsg = obj.get("authMsg");
                if (speakerMsg == null || speakerMsg.isEmpty()) {
                    throw new IOException("Missing authMsg from speaker");
                }
                String mac = MiPlaySafetyCrypto.hmacHex(authAlg, speakerMsg, authKey);
                String ackJson = "{\"result\":\"0\",\"authMsgAck\":\"" + mac + "\"}";
                byte[] ackOpack = MiPlaySafetyCrypto.packOPack(30, ackJson.getBytes(StandardCharsets.UTF_8), true);
                sendRaw(CMD_SAFETY_AUTH_ACK, frame.seq(), ackOpack);
            }
            case CMD_SAFETY_AUTH_ACK -> {
                MiPlaySafetyCrypto.OPackEntry entry = MiPlaySafetyCrypto.parseOPack(frame.payload());
                Map<String, String> obj = MiPlaySafetyCrypto.parseFlatJson(new String(entry.data(), StandardCharsets.UTF_8));
                if (!"0".equals(obj.getOrDefault("result", ""))) {
                    throw new IOException("SafetyAuth rejected by speaker");
                }
                String expected = MiPlaySafetyCrypto.hmacHex(authAlg, clientAuthMsg, authKey);
                if (!expected.equalsIgnoreCase(obj.getOrDefault("authMsgAck", ""))) {
                    throw new IOException("Speaker SafetyAuth HMAC mismatch");
                }
                if (ready.compareAndSet(false, true)) {
                    if (listener != null) listener.onHandshakeReady(this);
                    queryDeviceInfo();
                    queryVolume();
                }
            }
            case CMD_GET_DEVICE_INFO_ACK -> {
                Map<String, String> info = MiPlaySafetyCrypto.parseDeviceInfo(frame.payload());
                if (listener != null && !info.isEmpty()) listener.onDeviceInfo(this, info);
            }
            case CMD_GET_VOLUME_ACK -> {
                if (frame.payload().length >= 5 && frame.payload()[0] == 0) {
                    int vol = MiPlaySafetyCrypto.readIntBe(frame.payload(), 1);
                    if (listener != null) listener.onVolumeChanged(this, MiPlayPolicy.clampVolume(vol));
                }
            }
            case CMD_GET_STATE_ACK -> {
                if (frame.payload().length >= 5 && frame.payload()[0] == 0) {
                    int st = MiPlaySafetyCrypto.readIntBe(frame.payload(), 1);
                    if (listener != null) listener.onStateChanged(this, st);
                }
            }
            case CMD_OPEN_ACK -> {
                int status = frame.payload().length >= 1 ? (frame.payload()[0] & 0xFF) : 0;
                if (listener != null) listener.onOpenAck(this, status);
            }
            case CMD_NOTIFY -> handleNotify(frame.payload());
            default -> {
                // HeartBeat_Ack(27), Close_Ack(3), GetMirrorMode_Ack(53), etc.
            }
        }
    }

    private void handleNotify(byte[] payload) {
        MiPlaySafetyCrypto.NotifyEvent event = MiPlaySafetyCrypto.parseNotify(payload);
        if (event == null || listener == null) return;
        switch (event.key()) {
            case "volume", "sync-volume" -> listener.onVolumeChanged(this, MiPlayPolicy.clampVolume(event.intValue()));
            case "state" -> listener.onStateChanged(this, event.intValue());
            case "first-audiopcm" -> listener.onFirstAudioPcm(this);
            case "seize" -> listener.onSeized(this);
            case "key-prev", "key-next", "key-pause", "key-resume", "key-stop", "key-stop-one" ->
                    listener.onRemoteKey(this, event.key());
            default -> {
                // mode, mediaInfoEx, deviceInfo, etc.
            }
        }
    }

    private void sendEncrypted(int cmd, byte[] payload) {
        if (!isReady()) return;
        try {
            sendRaw(cmd, nextSeq(), payload);
        } catch (IOException error) {
            close();
        }
    }

    private void sendRaw(int cmd, int seq, byte[] payload) throws IOException {
        synchronized (writeLock) {
            OutputStream os = out;
            if (os == null || closed.get()) throw new IOException("Session closed");
            byte[] encoded = MiPlaySafetyCrypto.encodeFrame(cmd, seq, payload, safety);
            os.write(encoded);
            os.flush();
        }
    }

    private int nextSeq() {
        return seqGen.getAndIncrement() & 0xFFFF;
    }
}
