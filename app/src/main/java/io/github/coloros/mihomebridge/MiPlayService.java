package io.github.coloros.mihomebridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bound LAN network service running in {@code io.github.coloros.mihomebridge} which holds
 * Android 17's {@code ACCESS_LOCAL_NETWORK} and {@code CHANGE_WIFI_MULTICAST_STATE} permissions.
 * SystemUI binds to this service for silent mDNS discovery, TCP 8899 MiPlay command sessions,
 * and WFD RTSP/RTP streaming while SystemUI handles privileged audio capture and media switcher UI.
 */
public final class MiPlayService extends Service {
    private static final String TAG = "MiPlayService";
    private static final String CACHE_PREFS = "miplay_lan_cache_v1";
    private static final String CHANNEL_ID = "miplay_casting";
    private static final int NOTIFICATION_ID = 1002;
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final long IDLE_SCAN_GRACE_MS = 20_000L;

    // SystemUI -> MiPlayService
    static final int MSG_REGISTER = 1;
    static final int MSG_CONFIG = 2;
    static final int MSG_SET_UI_ACTIVE = 3;
    static final int MSG_SCAN_NOW = 4;
    static final int MSG_CONNECT = 5;
    static final int MSG_DISCONNECT = 6;
    static final int MSG_SET_VOLUME = 7;
    static final int MSG_MEDIA_INFO = 8;
    static final int MSG_CLEAR_CACHE = 9;

    // MiPlayService -> SystemUI
    static final int EVT_SNAPSHOT = 101;
    static final int EVT_STREAM_READY = 102;
    static final int EVT_STREAM_STOPPED = 103;
    static final int EVT_CONNECTION_FAILED = 104;
    static final int EVT_REMOTE_KEY = 105;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, MiPlayDevice> devices = new ConcurrentHashMap<>();
    private final Map<String, MiPlayCmdSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> handshakeLatches = new ConcurrentHashMap<>();
    private final Set<String> knownDids = Collections.synchronizedSet(new LinkedHashSet<>());
    private final AtomicInteger generation = new AtomicInteger();

    private Messenger incomingMessenger;
    private volatile Messenger clientReply;
    private volatile int systemUiUid = -1;
    private volatile MiPlayMdnsDiscovery.Scanner scanner;
    private volatile boolean enabled = true;
    private volatile boolean sameAccountOnly = true;
    private volatile String userAccountId = "";
    private volatile boolean uiActive;
    private volatile boolean wifiAvailable = true;
    private volatile MiPlayPolicy.State castState = MiPlayPolicy.State.IDLE;
    private volatile String activeSpeakerId;
    private volatile MiPlayRtspServer activeRtsp;
    private volatile ParcelFileDescriptor activePipeRead;
    private volatile PowerManager.WakeLock wakeLock;
    private volatile WifiManager.WifiLock wifiLock;
    private volatile String lastError = "";
    private volatile long lastDiscoveryMs;

    private final Runnable stopIdleScan = () -> {
        if (!uiActive && castState == MiPlayPolicy.State.IDLE) {
            MiPlayMdnsDiscovery.Scanner s = scanner;
            if (s != null) s.stop();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        try {
            systemUiUid = getPackageManager().getPackageUid(
                    BridgeContract.SYSTEMUI, PackageManager.PackageInfoFlags.of(0));
        } catch (PackageManager.NameNotFoundException ignored) {
            systemUiUid = -1;
        }
        loadCache();
        scanner = new MiPlayMdnsDiscovery.Scanner(this, this::onEndpointDiscovered,
                (msg, err) -> Log.w(TAG, msg, err));
        registerWifiCallback();
        incomingMessenger = new Messenger(new Handler(Looper.getMainLooper(), this::handleMessage));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String name = intent == null ? "" : intent.getStringExtra("speaker_name");
        enterForeground(name);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return incomingMessenger.getBinder();
    }

    @Override public void onDestroy() {
        disconnectSpeaker(false);
        MiPlayMdnsDiscovery.Scanner s = scanner;
        if (s != null) s.stop();
        closeAllSessions();
        exitForeground();
        super.onDestroy();
    }

    private void enterForeground(String speakerName) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "小米妙播音频投射", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            String title = speakerName != null && !speakerName.isBlank()
                    ? "正在投射音频至 " + speakerName
                    : "正在投射音频至小爱音箱";
            Notification notification = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_bridge)
                    .setContentTitle(title)
                    .setContentText("正在通过局域网向小爱音箱稳定传输音频")
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    .setOngoing(true)
                    .build();
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            acquireLocks();
        } catch (RuntimeException error) {
            Log.w(TAG, "enterForeground failed", error);
        }
    }

    private void exitForeground() {
        releaseLocks();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        } catch (RuntimeException ignored) {
        }
    }

    private synchronized void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiHomeBridge:MiPlayCast");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(4 * 60 * 60 * 1000L);
            if (wifiLock == null) {
                WifiManager wm = getSystemService(WifiManager.class);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MiHomeBridge:MiPlayWifi");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (RuntimeException ignored) {
        }
    }

    private synchronized void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (RuntimeException ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (RuntimeException ignored) {}
    }

    private boolean handleMessage(Message msg) {
        if (systemUiUid < 0 || msg.sendingUid != systemUiUid) {
            Log.w(TAG, "Rejected unauthorized MiPlayService caller uid=" + msg.sendingUid);
            return true;
        }
        Bundle data = msg.getData();
        switch (msg.what) {
            case MSG_REGISTER -> {
                if (msg.replyTo != null) clientReply = msg.replyTo;
                applyConfig(data);
                probeCachedEndpoints();
                pushSnapshot();
            }
            case MSG_CONFIG -> {
                applyConfig(data);
                if (!enabled) {
                    disconnectSpeaker(true);
                    MiPlayMdnsDiscovery.Scanner s = scanner;
                    if (s != null) s.stop();
                    closeAllSessions();
                } else if (uiActive && wifiAvailable) {
                    startScanNow();
                }
                pushSnapshot();
            }
            case MSG_SET_UI_ACTIVE -> {
                uiActive = msg.arg1 != 0;
                main.removeCallbacks(stopIdleScan);
                if (!enabled) {
                    MiPlayMdnsDiscovery.Scanner s = scanner;
                    if (s != null) s.stop();
                } else if (uiActive && wifiAvailable) {
                    startScanNow();
                } else if (castState == MiPlayPolicy.State.IDLE) {
                    main.postDelayed(stopIdleScan, IDLE_SCAN_GRACE_MS);
                }
            }
            case MSG_SCAN_NOW -> {
                if (enabled && wifiAvailable) startScanNow();
                pushSnapshot();
            }
            case MSG_CONNECT -> {
                String id = data.getString("speaker_id", "");
                ParcelFileDescriptor pipeRead = data.getParcelable("audio_pipe", ParcelFileDescriptor.class);
                connectSpeaker(id, pipeRead);
            }
            case MSG_DISCONNECT -> disconnectSpeaker(msg.arg1 != 0);
            case MSG_SET_VOLUME -> {
                String id = data.getString("speaker_id", "");
                setVolume(id, msg.arg1);
            }
            case MSG_MEDIA_INFO -> {
                String id = activeSpeakerId;
                MiPlayCmdSession cmd = id == null ? null : sessions.get(id);
                if (cmd != null && cmd.isReady()) {
                    String title = data.getString("title", "");
                    String artist = data.getString("artist", "");
                    String album = data.getString("album", "");
                    long duration = data.getLong("duration", 0L);
                    int mediaState = data.getInt("media_state", -1);
                    MiPlayDevice curDev = devices.get(id);
                    int vol = curDev != null ? curDev.volume : 50;
                    int status = mediaState >= 0 ? mediaState : 2;
                    Thread t = new Thread(() -> {
                        cmd.setMediaInfo(title, artist, album, duration, status, vol);
                        if (mediaState >= 0) cmd.setMediaState(mediaState);
                    }, "MiPlayMeta");
                    t.setDaemon(true);
                    t.start();
                }
            }
            case MSG_CLEAR_CACHE -> {
                userAccountId = "";
                knownDids.clear();
                getSharedPreferences(CACHE_PREFS, MODE_PRIVATE).edit().clear().apply();
                pushSnapshot();
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void applyConfig(Bundle data) {
        if (data == null) return;
        if (data.containsKey("enabled")) enabled = data.getBoolean("enabled", true);
        if (data.containsKey("same_account")) sameAccountOnly = data.getBoolean("same_account", true);
        String acct = MiPlayPolicy.sanitizeAccountId(data.getString("account_id", ""));
        boolean cacheChanged = false;
        if (!acct.isEmpty() && !acct.equals(userAccountId)) {
            userAccountId = acct;
            cacheChanged = true;
        }
        ArrayList<String> dids = data.getStringArrayList("known_dids");
        if (dids != null && !dids.isEmpty()) {
            synchronized (knownDids) {
                for (String did : dids) {
                    if (did != null && !did.isBlank() && knownDids.size() < 512 && knownDids.add(did.trim())) {
                        cacheChanged = true;
                    }
                }
            }
        }
        if (cacheChanged) saveCache();
    }

    private void startScanNow() {
        probeCachedEndpoints();
        MiPlayMdnsDiscovery.Scanner s = scanner;
        if (s != null) {
            if (!s.isRunning()) s.start();
            else s.sendQueryNow();
        }
    }

    private void connectSpeaker(String speakerId, ParcelFileDescriptor pipeRead) {
        if (!enabled || !MiPlayDevice.isMiPlayId(speakerId) || pipeRead == null) {
            closeQuietly(pipeRead);
            return;
        }
        MiPlayDevice target = devices.get(speakerId);
        if (target == null) {
            closeQuietly(pipeRead);
            sendEvent(EVT_CONNECTION_FAILED, speakerId, "未找到小爱音箱");
            return;
        }
        int gen = generation.incrementAndGet();
        stopActiveStreamOnly(true);

        activeSpeakerId = speakerId;
        activePipeRead = pipeRead;
        castState = MiPlayPolicy.State.CONNECTING;
        lastError = "";
        enterForeground(target.displayName());
        updateDeviceState(speakerId, false, true);
        pushSnapshot();

        Thread worker = new Thread(() -> connectWorker(gen, speakerId, pipeRead), "MiPlaySvcConnect");
        worker.setDaemon(true);
        worker.start();
    }

    private void connectWorker(int gen, String speakerId, ParcelFileDescriptor pipeRead) {
        try {
            MiPlayDevice dev = devices.get(speakerId);
            if (dev == null) throw new IOException("音箱已离线");

            MiPlayCmdSession cmd = ensureSession(dev);
            CountDownLatch latch = handshakeLatches.get(speakerId);
            if (!cmd.isReady() && latch != null) {
                latch.await(5000L, TimeUnit.MILLISECONDS);
            }
            if (gen != generation.get()) return;
            if (!cmd.isReady()) throw new IOException("小爱音箱控制通道连接超时");

            String hostIp = cmd.localIp();
            if (hostIp == null || hostIp.isEmpty()) throw new IOException("无法获取局域网地址");

            CountDownLatch playLatch = new CountDownLatch(1);
            MiPlayRtspServer rtsp = new MiPlayRtspServer(hostIp, new MiPlayRtspServer.Listener() {
                @Override public void onStreamingStarted(MiPlayRtspServer server) {
                    playLatch.countDown();
                    if (gen != generation.get()) {
                        server.teardownAndClose();
                        return;
                    }
                    castState = MiPlayPolicy.State.CONNECTED;
                    updateDeviceState(speakerId, true, false);
                    pushSnapshot();
                    sendEvent(EVT_STREAM_READY, speakerId, "");
                    startPipePump(gen, server, pipeRead);
                    if (cmd.isReady()) cmd.resume();
                }

                @Override public void onStreamingStopped(MiPlayRtspServer server, String reason) {
                    if (gen != generation.get()) return;
                    lastError = reason == null ? "" : reason;
                    disconnectSpeaker(false);
                }
            }, (msg, err) -> Log.w(TAG, msg, err));

            activeRtsp = rtsp;
            int rtspPort = rtsp.start();
            if (gen != generation.get()) {
                rtsp.teardownAndClose();
                return;
            }
            cmd.openWfd(hostIp, rtspPort);

            if (!playLatch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                if (gen == generation.get()) {
                    throw new IOException("小爱音箱音频流建链超时");
                }
            }
        } catch (Throwable error) {
            if (gen != generation.get()) return;
            String msg = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            lastError = msg;
            Log.w(TAG, "MiPlay connect failed for " + speakerId, error);
            stopActiveStreamOnly(false);
            activeSpeakerId = null;
            castState = MiPlayPolicy.State.IDLE;
            updateDeviceState(speakerId, false, false);
            exitForeground();
            pushSnapshot();
            sendEvent(EVT_CONNECTION_FAILED, speakerId, msg);
        }
    }

    private void startPipePump(int gen, MiPlayRtspServer rtsp, ParcelFileDescriptor pipeRead) {
        Thread pump = new Thread(() -> {
            long frames = 0;
            try (DataInputStream in = new DataInputStream(new FileInputStream(pipeRead.getFileDescriptor()))) {
                while (gen == generation.get() && rtsp.isStreaming()) {
                    int len = in.readUnsignedShort();
                    long pts90k = in.readLong();
                    if (len == 0 || len > 8192) break;
                    byte[] adts = new byte[len];
                    in.readFully(adts);
                    if (!rtsp.sendAdtsFrame(adts, pts90k)) break;
                    frames++;
                    if (frames == 1 || frames == 50 || frames % 200 == 0) {
                        Log.i(TAG, "Streamed ADTS frames=" + frames + " len=" + len + " pts=" + pts90k);
                        if (frames == 50) {
                            String id = activeSpeakerId;
                            MiPlayCmdSession cmd = id == null ? null : sessions.get(id);
                            if (cmd != null && cmd.isReady()) cmd.queryState();
                        }
                    }
                }
            } catch (EOFException ignored) {
            } catch (IOException error) {
                if (gen == generation.get()) Log.w(TAG, "MiPlay audio pipe closed after frames=" + frames, error);
            } finally {
                Log.i(TAG, "Pipe pump exited after frames=" + frames);
                closeQuietly(pipeRead);
            }
        }, "MiPlayPipePump");
        pump.setDaemon(true);
        pump.start();
    }

    private void disconnectSpeaker(boolean userInitiated) {
        generation.incrementAndGet();
        stopActiveStreamOnly(userInitiated);
        String oldId = activeSpeakerId;
        activeSpeakerId = null;
        castState = MiPlayPolicy.State.IDLE;
        if (oldId != null) updateDeviceState(oldId, false, false);
        exitForeground();
        pushSnapshot();
        sendEvent(EVT_STREAM_STOPPED, oldId == null ? "" : oldId, "");
        if (!uiActive) {
            main.removeCallbacks(stopIdleScan);
            main.postDelayed(stopIdleScan, IDLE_SCAN_GRACE_MS);
        }
    }

    private void stopActiveStreamOnly(boolean sendCloseCmd) {
        closeQuietly(activePipeRead);
        activePipeRead = null;
        MiPlayRtspServer rtsp = activeRtsp;
        activeRtsp = null;
        String activeId = activeSpeakerId;
        MiPlayCmdSession cmd = (sendCloseCmd && activeId != null) ? sessions.get(activeId) : null;
        if (rtsp != null || (cmd != null && cmd.isReady())) {
            Thread t = new Thread(() -> {
                if (rtsp != null) rtsp.teardownAndClose();
                if (cmd != null && cmd.isReady()) cmd.closeWfd();
            }, "MiPlaySvcStop");
            t.setDaemon(true);
            t.start();
        }
    }

    private void setVolume(String speakerId, int volume) {
        if (!enabled || speakerId == null) return;
        int clamped = MiPlayPolicy.clampVolume(volume);
        MiPlayDevice dev = devices.get(speakerId);
        if (dev != null) {
            devices.put(speakerId, dev.withVolume(clamped));
            pushSnapshot();
        }
        MiPlayCmdSession session = sessions.get(speakerId);
        if (session != null && session.isReady()) {
            Thread t = new Thread(() -> session.setVolume(clamped), "MiPlaySvcVol");
            t.setDaemon(true);
            t.start();
        }
    }

    private void onEndpointDiscovered(MiPlayMdnsDiscovery.DiscoveredEndpoint ep) {
        if (!enabled) return;
        long now = SystemClock.elapsedRealtime();
        lastDiscoveryMs = now;
        String id = MiPlayDevice.makeId(ep.mac(), ep.deviceId(), ep.ip());
        MiPlayDevice existing = devices.get(id);
        MiPlayDevice updated = existing == null
                ? new MiPlayDevice(id, ep.mac(), ep.mdnsName(), "", "",
                        ep.ip(), ep.cmdPort(), ep.deviceId(), "", "", ep.modelHint(), ep.idHash(),
                        50, false, false, false, now)
                : existing.withEndpoint(ep.ip(), ep.cmdPort(), ep.mdnsName(), ep.deviceId(), ep.idHash(), now);
        devices.put(id, updated);
        saveKnownEndpoint(updated);
        if (!updated.probed || !hasReadySession(id)) {
            ensureSession(updated);
        }
        pushSnapshot();
    }

    private boolean hasReadySession(String id) {
        MiPlayCmdSession s = sessions.get(id);
        return s != null && s.isReady();
    }

    private synchronized MiPlayCmdSession ensureSession(MiPlayDevice dev) {
        MiPlayCmdSession existing = sessions.get(dev.id);
        if (existing != null && !existing.isClosed()
                && existing.remoteIp.equals(dev.ip) && existing.remotePort == dev.port) {
            return existing;
        }
        if (existing != null) existing.close();

        CountDownLatch latch = new CountDownLatch(1);
        handshakeLatches.put(dev.id, latch);
        MiPlayCmdSession created = new MiPlayCmdSession(dev.id, dev.ip, dev.port, new MiPlayCmdSession.Listener() {
            @Override public void onHandshakeReady(MiPlayCmdSession session) {
                latch.countDown();
            }

            @Override public void onDeviceInfo(MiPlayCmdSession session, Map<String, String> info) {
                MiPlayDevice cur = devices.get(session.deviceIdKey);
                if (cur == null) return;
                MiPlayDevice next = cur.withDeviceInfo(
                        info.get("miName"), info.get("roomName"), info.get("miotDid"),
                        info.get("accountId"), info.get("model"), info.get("deviceId"));
                devices.put(session.deviceIdKey, next);

                String inferred = MiPlayPolicy.inferAccountId(userAccountId, devices.values(), snapshotKnownDids());
                if (!inferred.isEmpty() && !inferred.equals(userAccountId)) {
                    userAccountId = inferred;
                    saveCache();
                }

                String effAcct = effectiveAccountId();
                if (sameAccountOnly && (!effAcct.isEmpty() || !knownDids.isEmpty())
                        && !MiPlayPolicy.matchesAccount(next, true, effAcct, snapshotKnownDids())
                        && !session.deviceIdKey.equals(activeSpeakerId)) {
                    session.close();
                }
                pushSnapshot();
            }

            @Override public void onVolumeChanged(MiPlayCmdSession session, int volume) {
                Log.i(TAG, "Speaker volume=" + volume + " id=" + session.deviceIdKey);
                MiPlayDevice cur = devices.get(session.deviceIdKey);
                if (cur == null) return;
                MiPlayDevice next = cur.withVolume(volume);
                if (next != cur) {
                    devices.put(session.deviceIdKey, next);
                    pushSnapshot();
                }
            }

            @Override public void onStateChanged(MiPlayCmdSession session, int state) {
                Log.i(TAG, "Speaker state=" + state + " id=" + session.deviceIdKey);
            }

            @Override public void onOpenAck(MiPlayCmdSession session, int status) {
                Log.i(TAG, "Speaker Open_Ack status=" + status + " id=" + session.deviceIdKey);
                if (status != 0 && session.deviceIdKey.equals(activeSpeakerId)
                        && castState == MiPlayPolicy.State.CONNECTING) {
                    lastError = "音箱拒绝投射 (" + status + ")";
                    disconnectSpeaker(false);
                    sendEvent(EVT_CONNECTION_FAILED, session.deviceIdKey, lastError);
                }
            }

            @Override public void onFirstAudioPcm(MiPlayCmdSession session) {
                Log.i(TAG, "Speaker first-audiopcm confirmed! id=" + session.deviceIdKey);
            }

            @Override public void onRemoteKey(MiPlayCmdSession session, String key) {
                if (!session.deviceIdKey.equals(activeSpeakerId)) return;
                if ("key-stop".equals(key) || "key-stop-one".equals(key)) {
                    disconnectSpeaker(false);
                    return;
                }
                sendEvent(EVT_REMOTE_KEY, session.deviceIdKey, key);
            }

            @Override public void onSeized(MiPlayCmdSession session) {
                if (session.deviceIdKey.equals(activeSpeakerId)) {
                    lastError = "音箱已被其他播放占用";
                    disconnectSpeaker(false);
                }
            }

            @Override public void onDisconnected(MiPlayCmdSession session, String reason) {
                latch.countDown();
                sessions.remove(session.deviceIdKey, session);
                if (session.deviceIdKey.equals(activeSpeakerId)
                        && (castState == MiPlayPolicy.State.CONNECTING || castState == MiPlayPolicy.State.CONNECTED)) {
                    lastError = "与音箱断开连接";
                    disconnectSpeaker(false);
                }
            }
        }, (msg, err) -> Log.w(TAG, msg, err));
        sessions.put(dev.id, created);
        created.start();
        return created;
    }

    private void closeAllSessions() {
        for (MiPlayCmdSession s : sessions.values()) s.close();
        sessions.clear();
        handshakeLatches.clear();
    }

    private void updateDeviceState(String speakerId, boolean connected, boolean connecting) {
        for (Map.Entry<String, MiPlayDevice> entry : devices.entrySet()) {
            MiPlayDevice d = entry.getValue();
            boolean isTarget = entry.getKey().equals(speakerId);
            MiPlayDevice next = d.withConnection(isTarget && connected, isTarget && connecting);
            if (next != d) devices.put(entry.getKey(), next);
        }
    }

    private void pushSnapshot() {
        Messenger reply = clientReply;
        if (reply == null) return;
        List<MiPlayDevice> visible = enabled
                ? MiPlayPolicy.visibleDevices(devices.values(), sameAccountOnly, userAccountId,
                        snapshotKnownDids(), activeSpeakerId, SystemClock.elapsedRealtime())
                : List.of();
        ArrayList<Bundle> rows = new ArrayList<>(visible.size());
        for (MiPlayDevice d : visible) {
            Bundle b = new Bundle();
            b.putString("id", d.id);
            b.putString("mac", d.mac);
            b.putString("mdns_name", d.mdnsName);
            b.putString("mi_name", d.miName);
            b.putString("room_name", d.roomName);
            b.putString("ip", d.ip);
            b.putInt("port", d.port);
            b.putString("device_id", d.deviceId);
            b.putString("miot_did", d.miotDid);
            b.putString("account_id", d.accountId);
            b.putString("model", d.model);
            b.putString("id_hash", d.idHash);
            b.putInt("volume", d.volume);
            b.putBoolean("connected", d.connected);
            b.putBoolean("connecting", d.connecting);
            b.putBoolean("probed", d.probed);
            b.putLong("last_seen", d.lastSeenMs);
            rows.add(b);
        }
        Bundle payload = new Bundle();
        payload.putParcelableArrayList("devices", rows);
        payload.putInt("discovered", devices.size());
        payload.putString("state", castState.name());
        payload.putString("active_id", activeSpeakerId == null ? "" : activeSpeakerId);
        payload.putString("account_id", effectiveAccountId());
        payload.putBoolean("account_ready", !effectiveAccountId().isEmpty() || !knownDids.isEmpty());
        payload.putString("error", lastError);
        payload.putLong("last_seen", lastDiscoveryMs);
        payload.putBoolean("local_net_granted",
                checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED);

        Message msg = Message.obtain(null, EVT_SNAPSHOT);
        msg.setData(payload);
        try { reply.send(msg); }
        catch (RemoteException ignored) { clientReply = null; }
    }

    private void sendEvent(int what, String speakerId, String detail) {
        Messenger reply = clientReply;
        if (reply == null) return;
        Bundle payload = new Bundle();
        payload.putString("speaker_id", speakerId);
        payload.putString("detail", detail);
        Message msg = Message.obtain(null, what);
        msg.setData(payload);
        try { reply.send(msg); }
        catch (RemoteException ignored) { clientReply = null; }
    }

    private void registerWifiCallback() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    wifiAvailable = true;
                    if (uiActive && enabled) startScanNow();
                }

                @Override public void onLost(Network network) {
                    wifiAvailable = false;
                    if (activeSpeakerId != null) {
                        lastError = "Wi-Fi 已断开";
                        disconnectSpeaker(false);
                    }
                    closeAllSessions();
                    devices.clear();
                    pushSnapshot();
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private String effectiveAccountId() {
        return MiPlayPolicy.inferAccountId(userAccountId, devices.values(), snapshotKnownDids());
    }

    private Set<String> snapshotKnownDids() {
        synchronized (knownDids) { return new LinkedHashSet<>(knownDids); }
    }

    private void saveKnownEndpoint(MiPlayDevice dev) {
        if (dev == null || dev.ip.isEmpty()) return;
        try {
            SharedPreferences sp = getSharedPreferences(CACHE_PREFS, MODE_PRIVATE);
            Set<String> set = new LinkedHashSet<>(sp.getStringSet("known_endpoints", Set.of()));
            String prefix = dev.id + "|";
            set.removeIf(s -> s.startsWith(prefix));
            if (set.size() < 16) {
                set.add(dev.id + "|" + dev.ip + "|" + dev.port + "|" + dev.mac + "|" + dev.mdnsName);
                sp.edit().putStringSet("known_endpoints", set).apply();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void probeCachedEndpoints() {
        if (!enabled) return;
        try {
            SharedPreferences sp = getSharedPreferences(CACHE_PREFS, MODE_PRIVATE);
            Set<String> cached = sp.getStringSet("known_endpoints", null);
            if (cached == null || cached.isEmpty()) return;
            long now = SystemClock.elapsedRealtime();
            for (String entry : cached) {
                String[] parts = entry.split("\\|", -1);
                if (parts.length < 3) continue;
                String id = parts[0];
                String ip = parts[1];
                int port;
                try { port = Integer.parseInt(parts[2]); } catch (NumberFormatException e) { port = 8899; }
                String mac = parts.length > 3 ? parts[3] : "";
                String name = parts.length > 4 ? parts[4] : "";
                if (!MiPlayDevice.isMiPlayId(id) || ip.isEmpty()) continue;
                MiPlayDevice existing = devices.get(id);
                if (existing == null) {
                    MiPlayDevice seed = new MiPlayDevice(id, mac, name, "", "",
                            ip, port, "", "", "", "", "", 50, false, false, false, now);
                    devices.put(id, seed);
                    ensureSession(seed);
                } else if (!existing.probed || !hasReadySession(id)) {
                    ensureSession(existing);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void loadCache() {
        try {
            SharedPreferences sp = getSharedPreferences(CACHE_PREFS, MODE_PRIVATE);
            userAccountId = MiPlayPolicy.sanitizeAccountId(sp.getString("account_id", ""));
            Set<String> savedDids = sp.getStringSet("known_dids", null);
            if (savedDids != null) synchronized (knownDids) { knownDids.addAll(savedDids); }
        } catch (RuntimeException ignored) {
        }
    }

    private void saveCache() {
        try {
            getSharedPreferences(CACHE_PREFS, MODE_PRIVATE).edit()
                    .putString("account_id", userAccountId)
                    .putStringSet("known_dids", snapshotKnownDids())
                    .apply();
        } catch (RuntimeException ignored) {
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try { pfd.close(); } catch (IOException ignored) {}
        }
    }
}
