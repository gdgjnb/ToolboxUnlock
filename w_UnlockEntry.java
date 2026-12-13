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

/** v50: 用 findLoadedClass 抓 CardAuthBridge，把 validate 改成返回成功 JSON */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"645\",\"message\":\"[LMH]Logined\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"OK\","
          + "\"appName\":\"CS\",\"appVersion\":\"1.0.0\"}";

    private static volatile boolean done = false;
    private static Method FIND_LOADED;
    private static final Set<ClassLoader> SEEN = new HashSet<ClassLoader>();

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        final String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }
        log("v50 loaded in " + pkg);

        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
        } catch (Throwable t) { log("findLoadedClass fail " + t); return; }

        XC_MethodHook cap = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                grab(p.args[0]);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", cap);
            XposedBridge.hookAllMethods(android.os.Handler.class, "postDelayed", cap);
            XposedBridge.hookAllMethods(android.view.View.class, "post", cap);
            XposedBridge.hookAllConstructors(android.view.View.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { grab(p.thisObject); }
            });
            log("capture hooks ok");
        } catch (Throwable t) { log("capture fail " + t); }
    }

    private static void grab(Object o) {
        if (o == null || done) return;
        try {
            ClassLoader l = o.getClass().getClassLoader();
            if (l == null || l == UnlockEntry.class.getClassLoader()) return;
            synchronized (SEEN) { SEEN.add(l); }
            probe(l);
        } catch (Throwable ignored) {}
    }

    private static void probe(ClassLoader l) {
        if (done || FIND_LOADED == null) return;
        try {
            Object c = FIND_LOADED.invoke(l, BRIDGE);
            if (c instanceof Class) install((Class<?>) c);
        } catch (Throwable ignored) {}
    }

    private static synchronized void install(Class<?> c) {
        if (done) return;
        done = true;
        log("CardAuthBridge found");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (!m.getName().equals("validate")) continue;
            if (m.getReturnType() != String.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        log("validate -> FAKE_OK");
                        return FAKE_OK;
                    }
                });
                log("validate hooked");
            } catch (Throwable t) { log("hook fail " + t); }
        }
    }
}
