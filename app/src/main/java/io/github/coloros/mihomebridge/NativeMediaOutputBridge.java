package io.github.coloros.mihomebridge;

import android.content.Context;
import android.media.MediaRoute2Info;
import android.media.RouteListingPreference;
import android.media.RoutingSessionInfo;
import android.media.session.MediaController;
import android.os.Handler;
import android.os.Looper;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * Hooks ColorOS 17 SystemUI's {@code LocalMediaManager}, {@code MediaDevice}, and
 * {@code OplusMediaDeviceManagerExImpl} so discovered same-account XiaoAi speakers appear
 * natively in both the Quick Settings music card chip and the media output switcher sheet.
 */
final class NativeMediaOutputBridge {
    private static final int MEDIA_DEVICE_TYPE_CAST = 6;
    private static final int STATE_CONNECTING = 1;
    private static final int STATE_DISCONNECTED = 2;
    private static final int STATE_SELECTED = 4;

    private final XposedModule module;
    private final BooleanSupplier enabled;
    private final MiPlayController controller;
    private final BiConsumer<String, Throwable> failure;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object managersLock = new Object();
    private final Set<Object> managers = Collections.newSetFromMap(new WeakHashMap<>());
    private final Map<Object, Object> lastNativeConnected = new WeakHashMap<>();

    private Class<?> infoMediaDeviceClass;
    private Constructor<?> infoMediaDeviceCtor;
    private Constructor<?> dynamicRouteAttrsCtor;
    private Field mdContextField;
    private Field mdRouteInfoField;
    private Field mdDynamicAttrsField;
    private Field mdRlpItemField;
    private Field mdStateField;
    private Field mdTypeField;
    private Field lmmContextField;
    private Field lmmMediaDevicesField;
    private Field lmmLockField;
    private Field lmmCurrentConnectedField;
    private Field lmmCallbacksField;
    private Field lmmInfoMediaManagerField;
    private Method mdGetIdMethod;
    private Method mdGetNameMethod;
    private Method lmmDispatchListMethod;
    private Method lmmDispatchSelectedMethod;
    private Method lmmDispatchFailedMethod;
    private Method lmmUpdateCurrentMethod;
    private Method immGetCurrentConnectedMethod;
    private Object unsafeInstance;
    private Method unsafeAllocateInstance;
    private volatile boolean installed;

    NativeMediaOutputBridge(XposedModule module, BooleanSupplier enabled,
                            MiPlayController controller, BiConsumer<String, Throwable> failure) {
        this.module = module;
        this.enabled = enabled;
        this.controller = controller;
        this.failure = failure;
    }

    boolean isInstalled() { return installed; }

    void install(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> lmmClass = Class.forName("com.android.settingslib.media.LocalMediaManager", false, loader);
        Class<?> lmmCallbackClass = Class.forName("com.android.settingslib.media.LocalMediaManager$DeviceCallback", false, loader);
        Class<?> mediaDeviceClass = Class.forName("com.android.settingslib.media.MediaDevice", false, loader);
        infoMediaDeviceClass = Class.forName("com.android.settingslib.media.InfoMediaDevice", false, loader);
        Class<?> dynamicAttrsClass = Class.forName("com.android.settingslib.media.DynamicRouteAttributes", false, loader);
        Class<?> immClass = Class.forName("com.android.settingslib.media.InfoMediaManager", false, loader);

        dynamicRouteAttrsCtor = dynamicAttrsClass.getDeclaredConstructor(boolean.class, boolean.class, boolean.class, boolean.class);
        dynamicRouteAttrsCtor.setAccessible(true);

        try {
            infoMediaDeviceCtor = infoMediaDeviceClass.getDeclaredConstructor(
                    Context.class, MediaRoute2Info.class, dynamicAttrsClass, RouteListingPreference.Item.class);
            infoMediaDeviceCtor.setAccessible(true);
        } catch (NoSuchMethodException strippedByR8) {
            // ColorOS 17 SystemUI R8 strips InfoMediaDevice's trivial forwarding constructor;
            // allocate an authentic InfoMediaDevice instance via Unsafe and populate MediaDevice fields.
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafeInstance = theUnsafe.get(null);
            unsafeAllocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        }

        mdContextField = field(mediaDeviceClass, "mContext");
        mdRouteInfoField = field(mediaDeviceClass, "mRouteInfo");
        mdDynamicAttrsField = field(mediaDeviceClass, "mDynamicRouteAttributes");
        mdRlpItemField = field(mediaDeviceClass, "mRlpItem");
        mdStateField = field(mediaDeviceClass, "mState");
        mdTypeField = field(mediaDeviceClass, "mType");
        mdGetIdMethod = method(mediaDeviceClass, "getId");
        mdGetNameMethod = method(mediaDeviceClass, "getName");
        Method mdIsSelectedMethod = method(mediaDeviceClass, "isSelected");
        Method mdGetStateMethod = method(mediaDeviceClass, "getState");

        lmmContextField = field(lmmClass, "mContext");
        lmmMediaDevicesField = field(lmmClass, "mMediaDevices");
        lmmLockField = field(lmmClass, "mMediaDevicesLock");
        lmmCurrentConnectedField = field(lmmClass, "mCurrentConnectedDevice");
        lmmCallbacksField = field(lmmClass, "mCallbacks");
        lmmInfoMediaManagerField = field(lmmClass, "mInfoMediaManager");
        lmmDispatchListMethod = method(lmmClass, "dispatchDeviceListUpdate");
        lmmDispatchSelectedMethod = method(lmmClass, "dispatchSelectedDeviceStateChanged", mediaDeviceClass);
        lmmDispatchFailedMethod = method(lmmClass, "dispatchOnRequestFailed", int.class);
        lmmUpdateCurrentMethod = method(lmmClass, "updateCurrentConnectedDevice");
        immGetCurrentConnectedMethod = method(immClass, "getCurrentConnectedDevice");

        Class<?> routingChangeInfoClass = Class.forName("android.media.RoutingChangeInfo", false, loader);
        Method registerCb = method(lmmClass, "registerCallback", lmmCallbackClass);
        Method unregisterCb = method(lmmClass, "unregisterCallback", lmmCallbackClass);
        Method connectDevice = method(lmmClass, "connectDevice", mediaDeviceClass, routingChangeInfoClass);
        Method adjustVolume = method(lmmClass, "adjustDeviceVolume", mediaDeviceClass, int.class);
        Method getCurrentConnected = method(lmmClass, "getCurrentConnectedDevice");

        for (Constructor<?> ctor : lmmClass.getDeclaredConstructors()) {
            module.hook(ctor).intercept(chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                synchronized (managersLock) { managers.add(self); }
                return result;
            });
        }

        module.hook(registerCb).intercept(chain -> {
            Object self = chain.getThisObject();
            synchronized (managersLock) { managers.add(self); }
            Object result = chain.proceed();
            updateControllerActivity();
            if (enabled.getAsBoolean()) {
                controller.triggerScanNow();
                main.post(() -> refreshManager(self));
            }
            return result;
        });

        module.hook(unregisterCb).intercept(chain -> {
            Object result = chain.proceed();
            updateControllerActivity();
            return result;
        });

        // Reconcile mMediaDevices and mCurrentConnectedDevice right before every dispatch so
        // ColorOS never flickers native-only lists while XiaoAi speakers are discovered or active.
        module.hook(lmmDispatchListMethod).intercept(chain -> {
            Object self = chain.getThisObject();
            synchronized (managersLock) { managers.add(self); }
            try { reconcileManager(self); }
            catch (Throwable error) { failure.accept("MiPlay media list reconcile failed", error); }
            return chain.proceed();
        });

        module.hook(getCurrentConnected).intercept(chain -> {
            Object result = chain.proceed();
            if (!enabled.getAsBoolean() || controller.state() != MiPlayPolicy.State.CONNECTED) {
                return result;
            }
            MiPlayDevice active = controller.activeSpeaker();
            if (active == null) return result;
            if (result != null && active.id.equals(deviceId(result))) return result;
            try {
                Context ctx = (Context) lmmContextField.get(chain.getThisObject());
                return ctx != null ? buildInfoMediaDevice(ctx, active) : result;
            } catch (Throwable error) {
                return result;
            }
        });

        module.hook(connectDevice).intercept(chain -> {
            if (!enabled.getAsBoolean()) return chain.proceed();
            Object self = chain.getThisObject();
            Object target = chain.getArg(0);
            String targetId = deviceId(target);
            if (MiPlayPolicy.isSwitchToSpeaker(targetId)) {
                controller.connectSpeaker(targetId);
                refreshAllManagers();
                return true;
            }
            if (controller.isCastingOrConnecting()) {
                controller.disconnectSpeaker(true);
                Object nativeConnected = restoreNativeConnected(self);
                if (target != null && nativeConnected != null
                        && deviceId(target).equals(deviceId(nativeConnected))) {
                    // Target is already Android's active underlying route (e.g. Phone speaker);
                    // restoring selection directly avoids a no-op transferToRoute stuck in CONNECTING.
                    refreshAllManagers();
                    try { lmmDispatchSelectedMethod.invoke(self, target); } catch (Throwable ignored) {}
                    return true;
                }
                refreshAllManagers();
            }
            return chain.proceed();
        });

        module.hook(adjustVolume).intercept(chain -> {
            if (!enabled.getAsBoolean()) return chain.proceed();
            Object target = chain.getArg(0);
            String targetId = deviceId(target);
            if (MiPlayDevice.isMiPlayId(targetId)) {
                int volume = (Integer) chain.getArg(1);
                controller.setVolume(targetId, volume);
                return null;
            }
            return chain.proceed();
        });

        module.hook(mdIsSelectedMethod).intercept(chain -> {
            if (!enabled.getAsBoolean()) return chain.proceed();
            Object self = chain.getThisObject();
            String id = deviceId(self);
            if (MiPlayDevice.isMiPlayId(id)) {
                MiPlayDevice active = controller.activeSpeaker();
                return active != null && active.id.equals(id) && controller.state() == MiPlayPolicy.State.CONNECTED;
            }
            if (controller.state() == MiPlayPolicy.State.CONNECTED) {
                return false;
            }
            return chain.proceed();
        });

        module.hook(mdGetStateMethod).intercept(chain -> {
            if (!enabled.getAsBoolean()) return chain.proceed();
            Object self = chain.getThisObject();
            String id = deviceId(self);
            if (MiPlayDevice.isMiPlayId(id)) {
                MiPlayDevice active = controller.activeSpeaker();
                if (active != null && active.id.equals(id)) {
                    if (controller.state() == MiPlayPolicy.State.CONNECTED) return STATE_SELECTED;
                    if (controller.state() == MiPlayPolicy.State.CONNECTING) return STATE_CONNECTING;
                }
                return STATE_DISCONNECTED;
            }
            if (controller.state() == MiPlayPolicy.State.CONNECTED) {
                int nativeState = (Integer) chain.proceed();
                if (nativeState == STATE_SELECTED || nativeState == 0) return STATE_DISCONNECTED;
                return nativeState;
            }
            return chain.proceed();
        });

        // Optional ColorOS QS music card name hook: ensure active XiaoAi name wins over local RoutingSessionInfo.
        try {
            Class<?> exImpl = Class.forName("com.oplus.systemui.media.OplusMediaDeviceManagerExImpl", false, loader);
            Method getPhoneName = method(exImpl, "getPhoneName", mediaDeviceClass, MediaController.class, RoutingSessionInfo.class);
            module.hook(getPhoneName).intercept(chain -> {
                Object device = chain.getArg(0);
                if (enabled.getAsBoolean() && device != null && MiPlayDevice.isMiPlayId(deviceId(device))) {
                    String name = deviceName(device);
                    if (name != null && !name.isEmpty()) return name;
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException ignored) {
            // Optional ColorOS-specific chip label hook; core LocalMediaManager switching still works without it.
        }

        controller.addObserver(new MiPlayController.Observer() {
            @Override public void onDevicesChanged() {
                refreshAllManagers();
            }

            @Override public void onConnectionFailed(String speakerId, String reason) {
                refreshAllManagers();
                for (Object manager : snapshotManagers()) {
                    try { lmmDispatchFailedMethod.invoke(manager, 0); } catch (Throwable ignored) {}
                }
            }
        });

        installed = true;
    }

    void status(android.os.Bundle result) {
        result.putBoolean("miplay_hook", installed);
    }

    private void updateControllerActivity() {
        boolean anyActive = false;
        for (Object manager : snapshotManagers()) {
            try {
                Collection<?> cbs = (Collection<?>) lmmCallbacksField.get(manager);
                if (cbs != null && !cbs.isEmpty()) { anyActive = true; break; }
            } catch (Throwable ignored) {}
        }
        controller.setUiActive(anyActive);
    }

    private void refreshAllManagers() {
        main.post(() -> {
            for (Object manager : snapshotManagers()) {
                refreshManager(manager);
            }
        });
    }

    private void refreshManager(Object manager) {
        try {
            Collection<?> cbs = (Collection<?>) lmmCallbacksField.get(manager);
            if (cbs == null || cbs.isEmpty()) return;
            lmmDispatchListMethod.invoke(manager);
        } catch (Throwable error) {
            failure.accept("MiPlay refresh dispatch failed", error);
        }
    }

    @SuppressWarnings("unchecked")
    private void reconcileManager(Object manager) throws Exception {
        Context ctx = (Context) lmmContextField.get(manager);
        Object lock = lmmLockField.get(manager);
        List<Object> mediaDevices = (List<Object>) lmmMediaDevicesField.get(manager);
        if (ctx == null || lock == null || mediaDevices == null) return;

        Object current = lmmCurrentConnectedField.get(manager);
        if (current != null && !MiPlayDevice.isMiPlayId(deviceId(current))) {
            synchronized (managersLock) { lastNativeConnected.put(manager, current); }
        }

        List<MiPlayDevice> speakers = enabled.getAsBoolean() ? controller.visibleDevices() : List.of();
        MiPlayDevice active = enabled.getAsBoolean() && controller.state() == MiPlayPolicy.State.CONNECTED
                ? controller.activeSpeaker() : null;
        Object activeDeviceObj = null;

        synchronized (lock) {
            List<Object> rebuilt = new ArrayList<>(mediaDevices.size() + speakers.size());
            for (Object item : mediaDevices) {
                if (item != null && !MiPlayDevice.isMiPlayId(deviceId(item))) {
                    rebuilt.add(item);
                }
            }
            for (MiPlayDevice speaker : speakers) {
                Object synthetic = buildInfoMediaDevice(ctx, speaker);
                if (synthetic != null) {
                    rebuilt.add(synthetic);
                    if (active != null && active.id.equals(speaker.id)) {
                        activeDeviceObj = synthetic;
                    }
                }
            }
            mediaDevices.clear();
            mediaDevices.addAll(rebuilt);
        }

        if (activeDeviceObj != null) {
            lmmCurrentConnectedField.set(manager, activeDeviceObj);
        } else if (current != null && MiPlayDevice.isMiPlayId(deviceId(current))) {
            restoreNativeConnected(manager);
        }
    }

    private Object restoreNativeConnected(Object manager) {
        try {
            Object imm = lmmInfoMediaManagerField.get(manager);
            Object nativeDev = imm != null ? immGetCurrentConnectedMethod.invoke(imm) : null;
            if (nativeDev == null) {
                nativeDev = lmmUpdateCurrentMethod.invoke(manager);
            }
            if (nativeDev == null) {
                synchronized (managersLock) { nativeDev = lastNativeConnected.get(manager); }
            }
            lmmCurrentConnectedField.set(manager, nativeDev);
            return nativeDev;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object buildInfoMediaDevice(Context ctx, MiPlayDevice speaker) throws Exception {
        int connState = speaker.connected ? MediaRoute2Info.CONNECTION_STATE_CONNECTED
                : speaker.connecting ? MediaRoute2Info.CONNECTION_STATE_CONNECTING
                : MediaRoute2Info.CONNECTION_STATE_DISCONNECTED;
        MediaRoute2Info.Builder routeBuilder = new MediaRoute2Info.Builder(speaker.id, speaker.displayName())
                .addFeature(MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK)
                .setType(MediaRoute2Info.TYPE_REMOTE_SPEAKER)
                .setConnectionState(connState)
                .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
                .setVolumeMax(MiPlayPolicy.MAX_VOLUME)
                .setVolume(speaker.volume);
        String sub = speaker.subtitle();
        if (!sub.isEmpty()) routeBuilder.setDescription(sub);
        MediaRoute2Info routeInfo = routeBuilder.build();

        // DynamicRouteAttributes(transferable, selected, selectable, deselectable)
        Object attrs = dynamicRouteAttrsCtor.newInstance(true, speaker.connected, false, false);
        int state = speaker.connected ? STATE_SELECTED
                : speaker.connecting ? STATE_CONNECTING
                : STATE_DISCONNECTED;

        Object instance;
        if (infoMediaDeviceCtor != null) {
            instance = infoMediaDeviceCtor.newInstance(ctx, routeInfo, attrs, null);
        } else {
            instance = unsafeAllocateInstance.invoke(unsafeInstance, infoMediaDeviceClass);
            mdContextField.set(instance, ctx);
            mdRouteInfoField.set(instance, routeInfo);
            mdDynamicAttrsField.set(instance, attrs);
            mdRlpItemField.set(instance, null);
            mdTypeField.setInt(instance, MEDIA_DEVICE_TYPE_CAST);
        }
        mdStateField.setInt(instance, state);
        return instance;
    }

    private List<Object> snapshotManagers() {
        synchronized (managersLock) {
            return new ArrayList<>(managers);
        }
    }

    private String deviceId(Object mediaDevice) {
        if (mediaDevice == null) return "";
        try {
            Object val = mdGetIdMethod.invoke(mediaDevice);
            return val == null ? "" : val.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String deviceName(Object mediaDevice) {
        if (mediaDevice == null) return "";
        try {
            Object val = mdGetNameMethod.invoke(mediaDevice);
            return val == null ? "" : val.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        Method m = type.getDeclaredMethod(name, params);
        m.setAccessible(true);
        return m;
    }
}
