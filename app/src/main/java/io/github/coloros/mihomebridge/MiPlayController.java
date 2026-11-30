package io.github.coloros.mihomebridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * SystemUI-side MiPlay coordinator. Binds to {@link MiPlayService} in {@code io.github.coloros.mihomebridge}
 * (which holds {@code ACCESS_LOCAL_NETWORK} for silent LAN discovery and streaming without popups)
 * while running privileged {@link MiPlayAudioPipeline} capture and media remote control inside SystemUI.
 */
final class MiPlayController {
    private static final String ACCOUNT_CACHE_PREFS = "coloros_mihome_miplay_account_v1";

    interface Observer {
        void onDevicesChanged();
        void onConnectionFailed(String speakerId, String reason);
    }

    private final BooleanSupplier enabled;
    private final BooleanSupplier sameAccountOnly;
    private final BiConsumer<String, Throwable> failure;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Observer> observers = new CopyOnWriteArrayList<>();
    private final Set<String> knownDids = Collections.synchronizedSet(new LinkedHashSet<>());

    private volatile Context context;
    private volatile Messenger serviceMessenger;
    private volatile Messenger replyMessenger;
    private volatile boolean binding;
    private volatile boolean uiActive;
    private volatile String userAccountId = "";
    private volatile List<MiPlayDevice> visible = List.of();
    private volatile int discoveredCount;
    private volatile MiPlayPolicy.State castState = MiPlayPolicy.State.IDLE;
    private volatile String activeSpeakerId = "";
    private volatile boolean accountReady;
    private volatile boolean localNetGranted = true;
    private volatile String lastError = "";
    private volatile long lastDiscoveryMs;

    private volatile ParcelFileDescriptor activePipeWrite;
    private volatile MiPlayAudioPipeline activeAudio;
    private volatile Runnable activePipeWatchdog;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            serviceMessenger = new Messenger(binder);
            binding = false;
            sendRegister();
            if (uiActive && enabled.getAsBoolean()) {
                sendSimple(MiPlayService.MSG_SET_UI_ACTIVE, 1);
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            serviceMessenger = null;
            binding = false;
            stopLocalAudio();
            if (castState != MiPlayPolicy.State.IDLE) {
                castState = MiPlayPolicy.State.IDLE;
                activeSpeakerId = "";
                notifyDevicesChanged();
            }
            scheduleRebind();
        }
    };

    private final Runnable rebindTask = this::ensureBound;

    MiPlayController(BooleanSupplier enabled, BooleanSupplier sameAccountOnly,
                     BiConsumer<String, Throwable> failure) {
        this.enabled = enabled;
        this.sameAccountOnly = sameAccountOnly;
        this.failure = failure;
    }

    void addObserver(Observer observer) {
        if (observer != null) observers.add(observer);
    }

    synchronized void attach(Context appContext) {
        if (context != null || appContext == null) return;
        context = appContext.getApplicationContext();
        loadAccountCache();
        replyMessenger = new Messenger(new Handler(Looper.getMainLooper(), this::handleServiceEvent));
        ensureBound();
    }

    void setUiActive(boolean active) {
        uiActive = active;
        if (active && enabled.getAsBoolean()) ensureBound();
        sendSimple(MiPlayService.MSG_SET_UI_ACTIVE, active ? 1 : 0);
    }

    void triggerScanNow() {
        if (!enabled.getAsBoolean() || context == null) return;
        ensureBound();
        sendSimple(MiPlayService.MSG_SCAN_NOW, 0);
    }

    void updateAccountInfo(String accountId, Collection<String> dids) {
        boolean changed = false;
        String cleanAccount = MiPlayPolicy.sanitizeAccountId(accountId);
        if (!cleanAccount.isEmpty() && !cleanAccount.equals(userAccountId)) {
            userAccountId = cleanAccount;
            changed = true;
        }
        if (dids != null && !dids.isEmpty()) {
            synchronized (knownDids) {
                for (String did : dids) {
                    if (did != null && !did.isBlank() && knownDids.size() < 512 && knownDids.add(did.trim())) {
                        changed = true;
                    }
                }
            }
        }
        if (changed) {
            saveAccountCache();
            sendConfig();
        }
    }

    void updateKnownDidsFromControlIds(Collection<String> controlIds) {
        Set<String> extracted = MiPlayPolicy.extractDids(controlIds);
        if (extracted.isEmpty()) return;
        boolean changed = false;
        synchronized (knownDids) {
            for (String did : extracted) {
                if (knownDids.size() < 512 && knownDids.add(did)) changed = true;
            }
        }
        if (changed) {
            saveAccountCache();
            sendConfig();
        }
    }

    void clearAccountCache() {
        userAccountId = "";
        knownDids.clear();
        Context ctx = context;
        if (ctx != null) {
            try { ctx.getSharedPreferences(ACCOUNT_CACHE_PREFS, Context.MODE_PRIVATE).edit().clear().apply(); }
            catch (RuntimeException ignored) {}
        }
        sendSimple(MiPlayService.MSG_CLEAR_CACHE, 0);
    }

    List<MiPlayDevice> visibleDevices() {
        return enabled.getAsBoolean() ? visible : List.of();
    }

    MiPlayDevice activeSpeaker() {
        String id = activeSpeakerId;
        if (id == null || id.isEmpty() || castState == MiPlayPolicy.State.IDLE) return null;
        for (MiPlayDevice d : visible) {
            if (id.equals(d.id)) return d;
        }
        return null;
    }

    boolean isCastingOrConnecting() {
        return activeSpeakerId != null && !activeSpeakerId.isEmpty()
                && (castState == MiPlayPolicy.State.CONNECTING || castState == MiPlayPolicy.State.CONNECTED);
    }

    MiPlayPolicy.State state() { return castState; }

    void connectSpeaker(String speakerId) {
        if (!enabled.getAsBoolean() || context == null || !MiPlayDevice.isMiPlayId(speakerId)) return;
        ensureBound();
        Messenger svc = serviceMessenger;
        if (svc == null) {
            notifyConnectionFailed(speakerId, "妙播后台服务尚未就绪");
            return;
        }
        stopLocalAudio();
        try {
            // Start MiPlayService as a mediaPlayback Foreground Service so ColorOS HANS
            // never freezes the LAN streaming process in the background while casting.
            String speakerName = "";
            for (MiPlayDevice d : visible) {
                if (speakerId.equals(d.id)) { speakerName = d.displayName(); break; }
            }
            try {
                Intent fg = new Intent();
                fg.setComponent(new ComponentName(BridgeContract.MODULE, MiPlayService.class.getName()));
                fg.putExtra("speaker_name", speakerName);
                context.startForegroundService(fg);
            } catch (RuntimeException ignored) {
            }

            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor readEnd = pipe[0];
            ParcelFileDescriptor writeEnd = pipe[1];
            activePipeWrite = writeEnd;
            activeSpeakerId = speakerId;
            castState = MiPlayPolicy.State.CONNECTING;
            notifyDevicesChanged();

            Bundle data = new Bundle();
            data.putString("speaker_id", speakerId);
            data.putParcelable("audio_pipe", readEnd);
            Message msg = Message.obtain(null, MiPlayService.MSG_CONNECT);
            msg.setData(data);
            try {
                svc.send(msg);
            } finally {
                // Service holds its own dup'd fd over Binder; close our copy of readEnd.
                try { readEnd.close(); } catch (IOException ignored) {}
            }
        } catch (IOException | RemoteException error) {
            stopLocalAudio();
            activeSpeakerId = "";
            castState = MiPlayPolicy.State.IDLE;
            failure.accept("Failed to initiate MiPlay connect", error);
            notifyDevicesChanged();
            notifyConnectionFailed(speakerId, "无法建立音频通道");
        }
    }

    void disconnectSpeaker(boolean userInitiated) {
        stopLocalAudio();
        activeSpeakerId = "";
        castState = MiPlayPolicy.State.IDLE;
        sendSimple(MiPlayService.MSG_DISCONNECT, userInitiated ? 1 : 0);
        notifyDevicesChanged();
    }

    void setVolume(String speakerId, int volume) {
        if (!enabled.getAsBoolean() || speakerId == null) return;
        Messenger svc = serviceMessenger;
        if (svc == null) return;
        Bundle data = new Bundle();
        data.putString("speaker_id", speakerId);
        Message msg = Message.obtain(null, MiPlayService.MSG_SET_VOLUME, MiPlayPolicy.clampVolume(volume), 0);
        msg.setData(data);
        try { svc.send(msg); } catch (RemoteException ignored) {}
    }

    void settingsChanged() {
        if (!enabled.getAsBoolean()) {
            stopLocalAudio();
            activeSpeakerId = "";
            castState = MiPlayPolicy.State.IDLE;
        } else {
            ensureBound();
        }
        sendConfig();
        notifyDevicesChanged();
    }

    void status(Bundle result) {
        MiPlayDevice active = activeSpeaker();
        result.putBoolean("miplay_enabled", enabled.getAsBoolean());
        result.putBoolean("miplay_same_account", sameAccountOnly.getAsBoolean());
        result.putBoolean("miplay_account_ready", accountReady || !userAccountId.isEmpty() || !knownDids.isEmpty());
        result.putBoolean("miplay_service_bound", serviceMessenger != null);
        result.putBoolean("miplay_local_net_granted", localNetGranted);
        result.putInt("miplay_discovered", discoveredCount);
        result.putInt("miplay_visible", visibleDevices().size());
        result.putString("miplay_state", castState.name().toLowerCase(java.util.Locale.ROOT));
        result.putString("miplay_active_name", active == null ? "" : active.displayName());
        result.putString("miplay_error", lastError);
        result.putLong("miplay_last_seen", lastDiscoveryMs);
    }

    private boolean handleServiceEvent(Message msg) {
        Bundle data = msg.getData();
        switch (msg.what) {
            case MiPlayService.EVT_SNAPSHOT -> {
                if (data == null) return true;
                ArrayList<Bundle> rows = data.getParcelableArrayList("devices", Bundle.class);
                List<MiPlayDevice> next = new ArrayList<>();
                if (rows != null) {
                    for (Bundle b : rows) {
                        next.add(new MiPlayDevice(
                                b.getString("id", ""),
                                b.getString("mac", ""),
                                b.getString("mdns_name", ""),
                                b.getString("mi_name", ""),
                                b.getString("room_name", ""),
                                b.getString("ip", ""),
                                b.getInt("port", 8899),
                                b.getString("device_id", ""),
                                b.getString("miot_did", ""),
                                b.getString("account_id", ""),
                                b.getString("model", ""),
                                b.getString("id_hash", ""),
                                b.getInt("volume", 50),
                                b.getBoolean("connected", false),
                                b.getBoolean("connecting", false),
                                b.getBoolean("probed", false),
                                b.getLong("last_seen", 0L)));
                    }
                }
                visible = List.copyOf(next);
                discoveredCount = data.getInt("discovered", next.size());
                activeSpeakerId = data.getString("active_id", "");
                try { castState = MiPlayPolicy.State.valueOf(data.getString("state", "IDLE")); }
                catch (IllegalArgumentException ignored) { castState = MiPlayPolicy.State.IDLE; }
                String acct = MiPlayPolicy.sanitizeAccountId(data.getString("account_id", ""));
                if (!acct.isEmpty() && !acct.equals(userAccountId)) {
                    userAccountId = acct;
                    saveAccountCache();
                }
                accountReady = data.getBoolean("account_ready", false);
                localNetGranted = data.getBoolean("local_net_granted", true);
                lastError = data.getString("error", "");
                lastDiscoveryMs = data.getLong("last_seen", lastDiscoveryMs);
                notifyDevicesChanged();
            }
            case MiPlayService.EVT_STREAM_READY -> {
                ParcelFileDescriptor writeEnd = activePipeWrite;
                if (writeEnd != null && context != null) {
                    startLocalAudio(writeEnd);
                    syncActiveMediaInfoToService();
                }
            }
            case MiPlayService.EVT_STREAM_STOPPED -> {
                stopLocalAudio();
                notifyDevicesChanged();
            }
            case MiPlayService.EVT_CONNECTION_FAILED -> {
                stopLocalAudio();
                String id = data == null ? "" : data.getString("speaker_id", "");
                String reason = data == null ? "" : data.getString("detail", "");
                notifyConnectionFailed(id, reason);
            }
            case MiPlayService.EVT_REMOTE_KEY -> {
                String key = data == null ? "" : data.getString("detail", "");
                MiPlayAudioPipeline.dispatchRemoteKey(context, key, failure);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void startLocalAudio(ParcelFileDescriptor writeEnd) {
        stopLocalAudioOnlyPipeline();
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new FileOutputStream(writeEnd.getFileDescriptor()), 8192));
        AtomicLong writeInFlightSinceNs = new AtomicLong(0L);
        MiPlayAudioPipeline.FrameSink sink = new MiPlayAudioPipeline.FrameSink() {
            private volatile boolean open = true;
            @Override public boolean isOpen() { return open && activePipeWrite == writeEnd; }
            @Override public synchronized boolean sendAdtsFrame(byte[] adtsFrame, long pts90k) {
                if (!isOpen() || adtsFrame == null || adtsFrame.length == 0) return false;
                writeInFlightSinceNs.set(System.nanoTime());
                try {
                    out.writeShort(adtsFrame.length);
                    out.writeLong(pts90k);
                    out.write(adtsFrame);
                    out.flush();
                    return true;
                } catch (IOException error) {
                    open = false;
                    return false;
                } finally {
                    writeInFlightSinceNs.set(0L);
                }
            }
        };
        MiPlayAudioPipeline pipeline = new MiPlayAudioPipeline(context, sink, failure);
        activeAudio = pipeline;
        pipeline.start();

        // Watchdog: if MiPlayService is frozen by ColorOS HANS, pipe write() blocks and would
        // keep AudioPolicy registered (muting phone speaker). Abort cleanly after 3s stall.
        Runnable watchdog = new Runnable() {
            @Override public void run() {
                if (activeAudio != pipeline || activePipeWrite != writeEnd) return;
                long startedNs = writeInFlightSinceNs.get();
                if (startedNs != 0L && (System.nanoTime() - startedNs) > 3_000_000_000L) {
                    String stalledSpeaker = activeSpeakerId;
                    lastError = "后台投射服务被系统暂停，请在「米家桥接 → 应用详情 → 耗电管理」开启「完全允许后台行为」";
                    // Close pipe first so blocked write() unblocks immediately, then tear down AudioPolicy.
                    try { writeEnd.close(); } catch (IOException ignored) {}
                    stopLocalAudio();
                    activeSpeakerId = "";
                    castState = MiPlayPolicy.State.IDLE;
                    sendSimple(MiPlayService.MSG_DISCONNECT, 0);
                    notifyDevicesChanged();
                    notifyConnectionFailed(stalledSpeaker, lastError);
                    return;
                }
                main.postDelayed(this, 1000L);
            }
        };
        activePipeWatchdog = watchdog;
        main.postDelayed(watchdog, 1000L);
    }

    private void stopLocalAudioOnlyPipeline() {
        Runnable watchdog = activePipeWatchdog;
        activePipeWatchdog = null;
        if (watchdog != null) main.removeCallbacks(watchdog);
        MiPlayAudioPipeline pipeline = activeAudio;
        activeAudio = null;
        if (pipeline != null) pipeline.stop();
    }

    private void stopLocalAudio() {
        stopLocalAudioOnlyPipeline();
        ParcelFileDescriptor writeEnd = activePipeWrite;
        activePipeWrite = null;
        if (writeEnd != null) {
            try { writeEnd.close(); } catch (IOException ignored) {}
        }
    }

    private void syncActiveMediaInfoToService() {
        Context ctx = context;
        Messenger svc = serviceMessenger;
        if (ctx == null || svc == null) return;
        try {
            MediaSessionManager msm = ctx.getSystemService(MediaSessionManager.class);
            if (msm == null) return;
            List<MediaController> list = msm.getActiveSessions(null);
            if (list == null || list.isEmpty()) return;
            MediaController active = null;
            for (MediaController mc : list) {
                if (BridgeContract.MODULE.equals(mc.getPackageName())) continue;
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) { active = mc; break; }
            }
            if (active == null) {
                for (MediaController mc : list) {
                    if (!BridgeContract.MODULE.equals(mc.getPackageName())) { active = mc; break; }
                }
            }
            if (active == null) active = list.get(0);
            Bundle data = new Bundle();
            MediaMetadata meta = active.getMetadata();
            if (meta != null) {
                data.putString("title", nonNull(meta.getString(MediaMetadata.METADATA_KEY_TITLE)));
                data.putString("artist", nonNull(meta.getString(MediaMetadata.METADATA_KEY_ARTIST)));
                data.putString("album", nonNull(meta.getString(MediaMetadata.METADATA_KEY_ALBUM)));
                data.putLong("duration", meta.getLong(MediaMetadata.METADATA_KEY_DURATION));
            }
            PlaybackState ps = active.getPlaybackState();
            if (ps != null) {
                data.putInt("media_state", ps.getState() == PlaybackState.STATE_PLAYING ? 2 : 1);
            }
            Message msg = Message.obtain(null, MiPlayService.MSG_MEDIA_INFO);
            msg.setData(data);
            svc.send(msg);
        } catch (RuntimeException | RemoteException ignored) {
        }
    }

    private synchronized void ensureBound() {
        Context ctx = context;
        if (ctx == null || serviceMessenger != null || binding) return;
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(BridgeContract.MODULE, MiPlayService.class.getName()));
            binding = ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
            if (!binding) scheduleRebind();
        } catch (RuntimeException error) {
            binding = false;
            failure.accept("Cannot bind MiPlayService", error);
            scheduleRebind();
        }
    }

    private void scheduleRebind() {
        main.removeCallbacks(rebindTask);
        if (enabled.getAsBoolean()) main.postDelayed(rebindTask, 3000L);
    }

    private void sendRegister() {
        Messenger svc = serviceMessenger;
        if (svc == null) return;
        Message msg = Message.obtain(null, MiPlayService.MSG_REGISTER);
        msg.replyTo = replyMessenger;
        msg.setData(buildConfigBundle());
        try { svc.send(msg); } catch (RemoteException ignored) {}
    }

    private void sendConfig() {
        Messenger svc = serviceMessenger;
        if (svc == null) return;
        Message msg = Message.obtain(null, MiPlayService.MSG_CONFIG);
        msg.setData(buildConfigBundle());
        try { svc.send(msg); } catch (RemoteException ignored) {}
    }

    private void sendSimple(int what, int arg1) {
        Messenger svc = serviceMessenger;
        if (svc == null) return;
        try { svc.send(Message.obtain(null, what, arg1, 0)); } catch (RemoteException ignored) {}
    }

    private Bundle buildConfigBundle() {
        Bundle b = new Bundle();
        b.putBoolean("enabled", enabled.getAsBoolean());
        b.putBoolean("same_account", sameAccountOnly.getAsBoolean());
        b.putString("account_id", userAccountId);
        synchronized (knownDids) {
            b.putStringArrayList("known_dids", new ArrayList<>(knownDids));
        }
        return b;
    }

    private void loadAccountCache() {
        Context ctx = context;
        if (ctx == null) return;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(ACCOUNT_CACHE_PREFS, Context.MODE_PRIVATE);
            userAccountId = MiPlayPolicy.sanitizeAccountId(sp.getString("account_id", ""));
            Set<String> saved = sp.getStringSet("known_dids", null);
            if (saved != null) synchronized (knownDids) { knownDids.addAll(saved); }
        } catch (RuntimeException ignored) {}
    }

    private void saveAccountCache() {
        Context ctx = context;
        if (ctx == null) return;
        try {
            Set<String> copy;
            synchronized (knownDids) { copy = new LinkedHashSet<>(knownDids); }
            ctx.getSharedPreferences(ACCOUNT_CACHE_PREFS, Context.MODE_PRIVATE).edit()
                    .putString("account_id", userAccountId)
                    .putStringSet("known_dids", copy)
                    .apply();
        } catch (RuntimeException ignored) {}
    }

    private void notifyDevicesChanged() {
        main.post(() -> {
            for (Observer observer : observers) {
                try { observer.onDevicesChanged(); }
                catch (RuntimeException error) { failure.accept("MiPlay observer failed", error); }
            }
        });
    }

    private void notifyConnectionFailed(String speakerId, String reason) {
        main.post(() -> {
            for (Observer observer : observers) {
                try { observer.onConnectionFailed(speakerId, reason); }
                catch (RuntimeException error) { failure.accept("MiPlay error observer failed", error); }
            }
        });
    }

    private static String nonNull(String s) { return s == null ? "" : s; }
}
