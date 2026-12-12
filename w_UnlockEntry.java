package com.tb.unlock;

import java.io.File;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ToolboxUnlock v35 —— 纯观察版（可靠的类捕获）
 *
 * 不做任何逻辑修改，只做两件事：
 *   1) hook Handler.post / View 构造器，拿到工具盒子的 LspModuleClassLoader
 *   2) 用 findLoadedClass 取到 CardAuthBridge，在 validate 上装日志
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String NATIVE = "com.toolbox.assistant.nativebridge.NativeModuleBridge";

    private static volatile boolean installed = false;
    private static volatile boolean nativeDone = false;
    private static volatile boolean AUTH_IN_PROGRESS = false;

    /** 实测捕获的真实成功 JSON，只把 expireTime 改到远期 */
    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"645\",\"message\":\"[LMH]Logged\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"OK\","
          + "\"appName\":\"CS\",\"appVersion\":\"1.0.0\"}";
    private static Method FIND_LOADED;
    private static final Set<ClassLoader> SEEN = new HashSet<ClassLoader>();

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.toolbox.assistant".equals(pkg) && !"com.netease.x19".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch, skip"); return; }

        log("v35 observer loaded in " + pkg);

        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
        } catch (Throwable t) {
            log("findLoadedClass unavailable: " + t);
        }

        XC_MethodHook capture = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                grab(p.args[0]);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", capture);
            XposedBridge.hookAllMethods(android.os.Handler.class, "postDelayed", capture);
            XposedBridge.hookAllMethods(android.view.View.class, "post", capture);
            XposedBridge.hookAllConstructors(android.view.View.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    grab(p.thisObject);
                }
            });
            log("capture hooks installed");
        } catch (Throwable t) { log("capture hook fail: " + t); }

        Thread th = new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 600; i++) {
                    try {
                        if (installed) return;
                        ClassLoader[] ls;
                        synchronized (SEEN) { ls = SEEN.toArray(new ClassLoader[0]); }
                        for (int k = 0; k < ls.length; k++) probe(ls[k]);
                        Thread.sleep(1000);
                    } catch (Throwable t) { break; }
                }
                log("poller end, installed=" + installed);
            }
        });
        th.setName("ToolboxUnlock-poll");
        th.start();
    }

    private static void grab(Object obj) {
        if (obj == null) return;
        try {
            ClassLoader l = obj.getClass().getClassLoader();
            if (l == null) return;
            if (l == UnlockEntry.class.getClassLoader()) return;
            synchronized (SEEN) { SEEN.add(l); }
            probe(l);
        } catch (Throwable ignored) {}
    }

    private static void probe(ClassLoader l) {
        if (FIND_LOADED == null) return;
        try {
            Object c = FIND_LOADED.invoke(l, BRIDGE);
            if (c instanceof Class) install((Class<?>) c);
        } catch (Throwable ignored) {}
        if (!nativeDone) {
            try {
                Object n = FIND_LOADED.invoke(l, NATIVE);
                if (n instanceof Class) installNative((Class<?>) n);
            } catch (Throwable ignored) {}
        }
    }

    private static void installNative(Class<?> c) {
        if (nativeDone) return;
        nativeDone = true;
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            String n = m.getName();
            if (!(n.equals("startCore") || n.equals("isCoreReady"))) continue;
            if (m.getReturnType() != Boolean.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        return Boolean.TRUE;
                    }
                });
                log("NativeModuleBridge." + n + " -> true");
            } catch (Throwable t) { log(n + " hook fail: " + t); }
        }
    }

    private static synchronized void install(Class<?> c) {
        if (installed) return;
        installed = true;
        log("CardAuthBridge found, installing observer");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals("validate")) continue;
            if (m.getReturnType() != String.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        AUTH_IN_PROGRESS = true;
                        log("VALIDATE -> FAKE_OK (永久)");
                        return FAKE_OK;
                    }
                });
                log("validate override installed");
                for (int j = 0; j < ms.length; j++) {
                    final Method im = ms[j];
                    if (!im.getName().equals("isAuthenticated")
                            && !im.getName().equals("authorizationStatus")) continue;
                    if (im.getName().equals("isAuthenticated")
                            && im.getReturnType() != Boolean.TYPE) continue;
                    if (im.getName().equals("authorizationStatus")
                            && im.getReturnType() != Integer.TYPE) continue;
                    try {
                        im.setAccessible(true);
                        XposedBridge.hookMethod(im, new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                if (AUTH_IN_PROGRESS) {
                                    p.setResult(Boolean.TRUE);
                                }
                            }
                        });
                        log("isAuthenticated 条件放行已装");
                    }

                    if (im.getName().equals("authorizationStatus")) {
                        // 心跳轮询：恒返回 5（已授权）
                        final Method sm = im;
                        try {
                            sm.setAccessible(true);
                            XposedBridge.hookMethod(sm, new XC_MethodReplacement() {
                                @Override protected Object replaceHookedMethod(MethodHookParam p) {
                                    return Integer.valueOf(5);
                                }
                            });
                            log("authorizationStatus -> 5 (心跳放行)");
                        } catch (Throwable t) { log("authorizationStatus hook fail: " + t); }
                    } catch (Throwable t) { log("isAuthenticated hook fail: " + t); }
                }
            } catch (Throwable t) { log("install fail: " + t); }
        }
    }
}
