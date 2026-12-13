package com.tb.unlock;

import java.io.File;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** v51: validate 假成功 + isAuthenticated 恒 true + 关掉守卫协程 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String GUARD = "com.toolbox.assistant.xposed.InProcessOverlayController$1";
    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"645\",\"message\":\"[LMH]Logined\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"OK\","
          + "\"appName\":\"CS\",\"appVersion\":\"1.0.0\"}";

    private static volatile boolean bridgeDone = false;
    private static volatile boolean guardDone = false;
    private static Method FIND_LOADED;
    private static final Set<ClassLoader> SEEN = new HashSet<ClassLoader>();

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }
        log("v51 loaded in " + pkg);

        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
        } catch (Throwable t) { log("findLoadedClass fail"); return; }

        XC_MethodHook cap = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                grab(p.args[0]);
                grab(p.thisObject);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", cap);
            XposedBridge.hookAllMethods(android.os.Handler.class, "postDelayed", cap);
            XposedBridge.hookAllMethods(android.view.View.class, "post", cap);
            XposedBridge.hookAllConstructors(android.view.View.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { grab(p.thisObject); }
            });
            log("capture ok");
        } catch (Throwable t) { log("capture fail " + t); }
    }

    private static void grab(Object o) {
        if (o == null) return;
        try {
            ClassLoader l = o.getClass().getClassLoader();
            if (l == null || l == UnlockEntry.class.getClassLoader()) return;
            synchronized (SEEN) { SEEN.add(l); }
            probe(l);
        } catch (Throwable ignored) {}
    }

    private static void probe(ClassLoader l) {
        if (FIND_LOADED == null) return;
        if (!bridgeDone) {
            try {
                Object c = FIND_LOADED.invoke(l, BRIDGE);
                if (c instanceof Class) installBridge((Class<?>) c);
            } catch (Throwable ignored) {}
        }
        if (!guardDone) {
            try {
                Object g = FIND_LOADED.invoke(l, GUARD);
                if (g instanceof Class) installGuard((Class<?>) g);
            } catch (Throwable ignored) {}
        }
    }

    private static synchronized void installBridge(Class<?> c) {
        if (bridgeDone) return;
        bridgeDone = true;
        log("CardAuthBridge found");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            String n = m.getName();
            try {
                if (n.equals("validate") && m.getReturnType() == String.class) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                        @Override protected Object replaceHookedMethod(MethodHookParam p) {
                            log("validate -> FAKE_OK");
                            return FAKE_OK;
                        }
                    });
                    log("validate hooked");
                } else if (n.equals("isAuthenticated") && m.getReturnType() == Boolean.TYPE) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                        @Override protected Object replaceHookedMethod(MethodHookParam p) {
                            return Boolean.TRUE;
                        }
                    });
                    log("isAuthenticated -> true");
                }
            } catch (Throwable t) { log(n + " hook fail"); }
        }
    }

    private static synchronized void installGuard(Class<?> c) {
        if (guardDone) return;
        Object unit = null;
        try {
            Class<?> uc = Class.forName("kotlin.Unit", false, c.getClassLoader());
            unit = uc.getField("INSTANCE").get(null);
        } catch (Throwable ignored) {}
        final Object ret = unit;
        guardDone = true;
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (!m.getName().equals("invokeSuspend")) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return ret; }
                });
                log("guard disabled");
            } catch (Throwable t) { log("guard fail"); }
        }
    }
}
