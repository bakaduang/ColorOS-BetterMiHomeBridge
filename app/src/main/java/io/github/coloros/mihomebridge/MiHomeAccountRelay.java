package io.github.coloros.mihomebridge;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import org.json.JSONObject;

/**
 * Runs inside MiHome ({@code com.xiaomi.smarthome}). Observes non-secret {@code Home} metadata
 * (numeric {@code ownerUid} for owner homes and {@code allDids}) and relays it to SystemUI
 * so MiPlay filters LAN XiaoAi speakers to the same MiHome account without touching credentials.
 */
final class MiHomeAccountRelay {
    private static final String HOME_CLASS = "com.xiaomi.smarthome.homeroom.model.Home";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> collectedDids = Collections.synchronizedSet(new LinkedHashSet<>());
    private volatile Context appContext;
    private volatile String ownerUid = "";
    private volatile String lastSentFingerprint = "";

    private final Runnable flush = this::broadcastSnapshot;

    void attach(Application app) {
        appContext = app.getApplicationContext();
        scheduleFlush();
    }

    void install(XposedModule module, ClassLoader loader, BiConsumer<String, Throwable> failure)
            throws ReflectiveOperationException {
        Class<?> homeClass = Class.forName(HOME_CLASS, false, loader);
        Method parse = homeClass.getDeclaredMethod("parse", JSONObject.class);
        Constructor<?> fromParcel = homeClass.getDeclaredConstructor(Parcel.class);
        Method isOwner = homeClass.getMethod("isOwner");
        Method getOwnerUid = homeClass.getMethod("getOwnerUid");
        Method getAllDids = homeClass.getMethod("getAllDids");

        module.hook(parse).intercept(chain -> {
            Object home = chain.proceed();
            observeHome(home, isOwner, getOwnerUid, getAllDids, failure);
            return home;
        });

        module.hook(fromParcel).intercept(chain -> {
            Object result = chain.proceed();
            observeHome(chain.getThisObject(), isOwner, getOwnerUid, getAllDids, failure);
            return result;
        });
    }

    private void observeHome(Object home, Method isOwner, Method getOwnerUid, Method getAllDids,
                             BiConsumer<String, Throwable> failure) {
        if (home == null) return;
        try {
            boolean changed = false;
            if (Boolean.TRUE.equals(isOwner.invoke(home))) {
                long uid = (Long) getOwnerUid.invoke(home);
                String clean = uid > 0 ? MiPlayPolicy.sanitizeAccountId(Long.toString(uid)) : "";
                if (!clean.isEmpty() && !clean.equals(ownerUid)) {
                    ownerUid = clean;
                    changed = true;
                }
            }
            Object rawDids = getAllDids.invoke(home);
            if (rawDids instanceof List<?> list) {
                synchronized (collectedDids) {
                    for (Object item : list) {
                        if (item instanceof String s && !s.isBlank()
                                && collectedDids.size() < 512 && collectedDids.add(s.trim())) {
                            changed = true;
                        }
                    }
                }
            }
            if (changed) scheduleFlush();
        } catch (Throwable error) {
            failure.accept("MiHome Home account observation failed", error);
        }
    }

    private void scheduleFlush() {
        main.removeCallbacks(flush);
        main.postDelayed(flush, 500L);
    }

    private void broadcastSnapshot() {
        Context ctx = appContext;
        if (ctx == null) return;
        ArrayList<String> dids;
        synchronized (collectedDids) { dids = new ArrayList<>(collectedDids); }
        String uid = ownerUid;
        if (uid.isEmpty() && dids.isEmpty()) return;
        String fp = uid + ":" + dids.size() + ":" + dids.hashCode();
        if (fp.equals(lastSentFingerprint)) return;
        lastSentFingerprint = fp;
        try {
            Intent intent = new Intent(BridgeContract.MIPLAY_ACCOUNT_ACTION)
                    .setPackage(BridgeContract.SYSTEMUI)
                    .putExtra("account_id", uid)
                    .putStringArrayListExtra("dids", dids);
            ctx.sendBroadcast(intent);
        } catch (RuntimeException ignored) {
        }
    }
}
