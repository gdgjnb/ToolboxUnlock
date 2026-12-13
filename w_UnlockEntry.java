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

/** v52: 假登录 + 记录 NativeModuleBridge 每次调用与返回值 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String NMB = "com.toolbox.assistant.nativebridge.NativeModuleBridge";
    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"645\",\"message\":\"[LMH]Logined\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"OK\","
          + "\"appName\":\"CS\",\"appVersion\":\"1.0.0\"}";

    private static volatile boolean bridgeDone = false;
    private static volatile boolean nmbDone = false;
    private static Method FIND_LOADED;
    private static final Set<ClassLoader> SEEN = new HashSet<ClassLoader>();

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }
        log("v52 loaded in " + pkg);
        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
        } catch (Throwable t) { log("findLoadedClass fail"); return; }

        XC_MethodHook cap = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length > 0) grab(p.args[0]);
                grab(p.thisObject);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", cap);
            XposedBridge.hookAllMethods(android.view.View.class, "post", cap);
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
        try {
            Object c = FIND_LOADED.invoke(l, BRIDGE);
            if (c instanceof Class) installBridge((Class<?>) c);
        } catch (Throwable ignored) {}
        try {
            Object c = FIND_LOADED.invoke(l, NMB);
            if (c instanceof Class) installNmb((Class<?>) c);
        } catch (Throwable ignored) {}
    }

    private static synchronized void installBridge(Class<?> c) {
        if (bridgeDone) return;
        bridgeDone = true;
        log("CardAuthBridge found");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            try {
                if (m.getName().equals("validate") && m.getReturnType() == String.class) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                        @Override protected Object replaceHookedMethod(MethodHookParam p) {
                            log("validate -> FAKE_OK");
                            return FAKE_OK;
                        }
                    });
                    log("validate hooked");
                } else if (m.getName().equals("isAuthenticated") && m.getReturnType() == Boolean.TYPE) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                        @Override protected Object replaceHookedMethod(MethodHookParam p) {
                            return Boolean.TRUE;
                        }
                    });
                    log("isAuthenticated -> true");
                }
            } catch (Throwable t) { log("bridge hook fail"); }
        }
    }

    private static synchronized void installNmb(Class<?> c) {
        if (nmbDone) return;
        nmbDone = true;
        log("NativeModuleBridge found");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            final String n = m.getName();
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        log(n + " ret=" + p.getResult());
                    }
                });
            } catch (Throwable t) { log(n + " hook fail"); }
        }
    }
}
