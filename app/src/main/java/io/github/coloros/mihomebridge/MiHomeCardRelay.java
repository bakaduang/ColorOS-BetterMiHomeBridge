package io.github.coloros.mihomebridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;

/**
 * Runs inside MiHome. Its card services open device pages through one launcher that first checks MIUI-only
 * AppOps (background start / overlay) and otherwise only shows a "grant 后台弹出界面" toast, so nothing opens on
 * ColorOS. For cards created by this module's hosts (MyDevices, SystemUI) the intent is handed to the visible host,
 * which starts it, and the card closes as MiHome would after a successful start. Other callers are untouched.
 */
final class MiHomeCardRelay {
    private static final String BASE = "com.milink.cardframelibrary.common.AbsMLService";
    private static final String PROVIDER = "com.milink.cardframelibrary.provider.AbsMLCardViewProviderService";
    /** The two exported card services (manifest names, stable across MiHome builds). */
    private static final List<String> SERVICES = List.of("com.xiaomi.smarthome.fusion.MiJiaControlViewHostService",
            "com.xiaomi.smarthome.control.card.ControlViewHostService");

    static void install(XposedModule module, ClassLoader loader, BiConsumer<String, Throwable> failure) throws ReflectiveOperationException {
        Class<?> provider = Class.forName(PROVIDER, false, loader);
        Method client = Class.forName(BASE, false, loader).getMethod("getMClient");
        if (client.getReturnType() != Messenger.class) throw new NoSuchMethodException("getMClient type");
        Method create = provider.getDeclaredMethod("onCreateViewRequest", Message.class);
        Map<Object, Boolean> trusted = Collections.synchronizedMap(new WeakHashMap<>());
        module.hook(create).intercept(chain -> {
            Object service = chain.getThisObject();
            Message request = (Message) chain.getArg(0);
            try { trusted.put(service, request != null && host((Context) service, request.sendingUid)); }
            catch (RuntimeException error) { trusted.remove(service); failure.accept("MiHome card host check failed", error); }
            return chain.proceed();
        });
        List<String> missing = new ArrayList<>();
        for (String name : SERVICES) {
            Class<?> service;
            try { service = Class.forName(name, false, loader); }
            catch (ClassNotFoundException absent) { missing.add(name); continue; }
            Method launcher = launcher(service);
            Method hide = service.getMethod("hideCard", int.class, boolean.class, boolean.class);
            for (Method caller : service.getDeclaredMethods())
                if (caller.getName().equals("startPlugin") || caller.getName().equals("startMainPage")) module.deoptimize(caller);
            module.hook(launcher).intercept(chain -> {
                Object card = chain.getThisObject();
                if (!Boolean.TRUE.equals(trusted.get(card))) return chain.proceed();
                Intent intent = (Intent) chain.getArg(1);
                ComponentName component = intent == null ? null : intent.getComponent();
                Messenger host = (Messenger) client.invoke(card);
                if (host == null || component == null || !BridgeContract.MIHOME.equals(component.getPackageName())) return chain.proceed();
                Message relay = Message.obtain(null, MiHomeCardPolicy.LAUNCH);
                Bundle data = new Bundle();
                data.putParcelable(MiHomeCardPolicy.INTENT, new Intent(intent));
                relay.setData(data);
                try { host.send(relay); }
                catch (RemoteException error) { failure.accept("MiHome card relay failed", error); return chain.proceed(); }
                hide.invoke(card, chain.getArg(0), true, true);
                return null;
            });
        }
        if (missing.size() == SERVICES.size()) throw new ClassNotFoundException("MiHome card services " + missing);
    }

    /** The private-by-convention {@code (int cardId, Intent)} launcher; exactly one per card service. */
    private static Method launcher(Class<?> service) throws NoSuchMethodException {
        Method match = null;
        for (Method method : service.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.getReturnType() != void.class
                    || !Arrays.equals(method.getParameterTypes(), new Class<?>[]{int.class, Intent.class})) continue;
            if (match != null) throw new NoSuchMethodException("Ambiguous card launcher in " + service.getName());
            match = method;
        }
        if (match == null) throw new NoSuchMethodException("Card launcher in " + service.getName());
        return match;
    }

    private static boolean host(Context context, int uid) {
        String[] packages = context.getPackageManager().getPackagesForUid(uid);
        if (packages == null) return false;
        for (String name : packages) if (BridgeContract.MYDEVICES.equals(name) || BridgeContract.SYSTEMUI.equals(name)) return true;
        return false;
    }

    private MiHomeCardRelay() {}
}
