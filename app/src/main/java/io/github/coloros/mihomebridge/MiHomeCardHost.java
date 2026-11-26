package io.github.coloros.mihomebridge;

import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceControlViewHost;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;
import com.miui.circulate.device.api.DeviceInfo;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Hosts MiHome's own control-center card (temperature, modes, positions, scenes of that device) over MyDevices or the
 * SystemUI shade, the way MiLink hosts it on HyperOS: MiHome renders into a SurfaceControlViewHost and hands back the
 * SurfacePackage. The window is an activity dialog in MyDevices and a status-bar sub panel above the shade in SystemUI.
 */
final class MiHomeCardHost {
    private static int sequence;
    private final Context context;
    private final Context app;
    private final MiHomeCardPolicy.Target target;
    private final String title, room;
    private final int windowType;
    private final Consumer<Intent> launcher;
    private final Runnable fallback;
    private final BiConsumer<String, Throwable> failure;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int cardId = 0x4D480000 + (++sequence & 0xFFFF);
    private final Messenger client = new Messenger(new Handler(Looper.getMainLooper(), this::onReply));
    private final Runnable timeout = () -> fail("MiHome card timed out", null);
    private Dialog dialog;
    private SurfaceView surface;
    private ProgressBar loading;
    private Messenger server;
    private SurfaceControlViewHost.SurfacePackage content;
    private int action, mihomeUid = -1;
    private boolean bound, requested, shown, needBack, closed, listening;
    /** Home, recents and screen-off close the card like any other system dialog. */
    private final BroadcastReceiver closer = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) { main.post(MiHomeCardHost.this::dismiss); }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { server = new Messenger(binder); request(); }
        @Override public void onServiceDisconnected(ComponentName name) { server = null; if (shown) dismiss(); else fail("MiHome card service disconnected", null); }
        @Override public void onBindingDied(ComponentName name) { fail("MiHome card binding died", null); }
        @Override public void onNullBinding(ComponentName name) { unbind(); action++; bind(); }
    };

    static boolean supports(String id) { return MiHomeCardPolicy.target(id) != null; }

    /** SystemUI plugin contexts return a null application context; their base context does not. */
    private static Context application(Context context) {
        for (Context current = context; current != null; ) {
            Context application = current.getApplicationContext();
            if (application != null) return application;
            if (!(current instanceof ContextWrapper wrapper) || wrapper.getBaseContext() == current) break;
            current = wrapper.getBaseContext();
        }
        return context;
    }

    /**
     * @param windowType 0 for an ordinary dialog of {@code context}'s activity, otherwise a system window type
     * @param launcher starts the MiHome pages the card asks for, from a context the system lets start activities
     */
    MiHomeCardHost(Context context, String controlId, String title, String room, int windowType, Consumer<Intent> launcher,
                   Runnable fallback, BiConsumer<String, Throwable> failure) {
        this.context = context; this.app = application(context);
        this.target = MiHomeCardPolicy.target(controlId);
        this.title = title; this.room = room; this.windowType = windowType; this.launcher = launcher;
        this.fallback = fallback; this.failure = failure;
    }

    void show() {
        if (target == null) { fallback.run(); return; }
        try { mihomeUid = context.getPackageManager().getPackageUid(BridgeContract.MIHOME, 0); }
        catch (PackageManager.NameNotFoundException error) { fallback.run(); return; }
        FrameLayout root = new FrameLayout(context);
        surface = new SurfaceView(context);
        surface.setZOrderOnTop(true);
        surface.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        loading = new ProgressBar(context);
        root.addView(surface, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(loading, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.setOnClickListener(v -> back());
        dialog = new Dialog(context, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            if (windowType != 0) window.setType(windowType);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams params = window.getAttributes();
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            params.dimAmount = 0.55f;
            WindowManager windows = context.getSystemService(WindowManager.class);
            if (windows != null && windows.isCrossWindowBlurEnabled()) {
                params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                params.setBlurBehindRadius(Math.round(48 * context.getResources().getDisplayMetrics().density));
                params.dimAmount = 0.35f;
            }
            window.setAttributes(params);
        }
        dialog.setOnKeyListener((d, code, event) -> {
            if (code != KeyEvent.KEYCODE_BACK) return false;
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) back();
            return true;
        });
        dialog.setOnDismissListener(d -> dismiss());
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { request(); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
            @Override public void surfaceDestroyed(SurfaceHolder holder) {}
        });
        dialog.show();
        IntentFilter closing = new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        closing.addAction(Intent.ACTION_SCREEN_OFF);
        try { app.registerReceiver(closer, closing, Context.RECEIVER_NOT_EXPORTED); listening = true; }
        catch (RuntimeException error) { failure.accept("MiHome card close receiver rejected", error); }
        main.postDelayed(timeout, MiHomeCardPolicy.CONNECT_TIMEOUT_MS);
        bind();
    }

    /** Closes without asking MiHome first, e.g. when MyDevices pauses. */
    void dismiss() {
        if (closed) return;
        closed = true;
        main.removeCallbacksAndMessages(null);
        if (requested) send(MiHomeCardPolicy.HIDDEN);
        if (surface != null) surface.clearChildSurfacePackage();
        if (content != null) { content.release(); content = null; }
        unbind();
        if (listening) { listening = false; try { app.unregisterReceiver(closer); } catch (IllegalArgumentException ignored) {} }
        if (dialog != null) {
            dialog.setOnDismissListener(null);
            try { if (dialog.isShowing()) dialog.dismiss(); } catch (RuntimeException ignored) {}
        }
    }

    private void bind() {
        if (closed) return;
        while (action < MiHomeCardPolicy.ACTIONS.length) {
            Intent intent = new Intent(MiHomeCardPolicy.ACTIONS[action]).setPackage(BridgeContract.MIHOME);
            try { bound = app.bindService(intent, connection, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT); }
            catch (RuntimeException error) { bound = false; failure.accept("MiHome card bind rejected", error); }
            if (bound) return;
            action++;
        }
        fail("MiHome card service unavailable", null);
    }

    private void unbind() {
        if (!bound) return;
        bound = false; server = null;
        try { app.unbindService(connection); } catch (IllegalArgumentException ignored) {}
    }

    private void request() {
        if (closed || requested || server == null || surface == null || surface.getHostToken() == null) return;
        requested = true;
        Message message = Message.obtain(null, MiHomeCardPolicy.CREATE);
        Bundle data = new Bundle();
        data.putParcelable(MiHomeCardPolicy.DEVICE_INFO, new DeviceInfo(target.deviceId(), MiHomeCardPolicy.CATEGORY,
                MiHomeCardPolicy.DEVICE_TYPE, title, room, target.homeId()));
        data.putBinder(MiHomeCardPolicy.HOST_TOKEN, surface.getHostToken());
        data.putInt(MiHomeCardPolicy.CARD_ID, cardId);
        data.putBoolean(MiHomeCardPolicy.SYSTEM_WINDOW, false);
        message.setData(data);
        message.replyTo = client;
        try { server.send(message); }
        catch (RemoteException error) { fail("MiHome card request failed", error); }
    }

    private boolean onReply(Message message) {
        if (closed || message.sendingUid != mihomeUid) return true;
        Bundle data = message.getData();
        if (message.what != MiHomeCardPolicy.LAUNCH && data.getInt(MiHomeCardPolicy.CARD_ID, cardId) != cardId) return true;
        switch (message.what) {
            case MiHomeCardPolicy.SURFACE -> attach(data);
            case MiHomeCardPolicy.READY -> loading.setVisibility(View.GONE);
            case MiHomeCardPolicy.HIDE_REQUEST -> {
                long delay = Math.max(0, Math.min(500, data.getLong("keyCardContentHideAnimDuration")));
                main.postDelayed(this::dismiss, delay);
            }
            case MiHomeCardPolicy.CONTENT_ERROR -> { if (!shown) fail("MiHome card content error " + data.getInt("keyCardContentErr"), null); }
            case MiHomeCardPolicy.LAUNCH -> launch(data.getParcelable(MiHomeCardPolicy.INTENT, Intent.class));
            default -> {}
        }
        return true;
    }

    private void attach(Bundle data) {
        SurfaceControlViewHost.SurfacePackage next = data.getParcelable(MiHomeCardPolicy.PACKAGE, SurfaceControlViewHost.SurfacePackage.class);
        if (next == null) { fail("MiHome card returned no surface", null); return; }
        if (content != null) content.release();
        content = next;
        needBack = data.getBoolean(MiHomeCardPolicy.NEED_BACK);
        surface.setChildSurfacePackage(next);
        shown = true;
        main.removeCallbacks(timeout);
        main.postDelayed(() -> loading.setVisibility(View.GONE), 400);
    }

    /** MiHome cannot start its own pages from the background on ColorOS; the visible host starts them instead. */
    private void launch(Intent intent) {
        ComponentName component = intent == null ? null : intent.getComponent();
        if (component == null || !BridgeContract.MIHOME.equals(component.getPackageName())) return;
        intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        intent.setSelector(null);
        intent.setClipData(null);
        try { launcher.accept(intent); }
        catch (RuntimeException error) {
            failure.accept("MiHome card page launch failed", error);
            Toast.makeText(context, "无法打开米家页面，请稍后重试", Toast.LENGTH_SHORT).show();
        }
    }

    private void back() {
        if (closed) return;
        if (shown && needBack && send(MiHomeCardPolicy.BACK)) { main.postDelayed(this::dismiss, MiHomeCardPolicy.BACK_TIMEOUT_MS); return; }
        dismiss();
    }

    private boolean send(int what) {
        Messenger target = server;
        if (target == null) return false;
        Message message = Message.obtain(null, what);
        Bundle data = new Bundle();
        data.putInt(MiHomeCardPolicy.CARD_ID, cardId);
        message.setData(data);
        message.replyTo = client;
        try { target.send(message); return true; } catch (RemoteException error) { return false; }
    }

    private void fail(String reason, Throwable error) {
        if (closed) return;
        boolean wasShown = shown;
        failure.accept(reason, error);
        dismiss();
        if (!wasShown) fallback.run();
    }
}
