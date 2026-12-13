package com.tb.unlock;

import java.io.File;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ToolboxUnlock v49 —— 只让 validate() 直接返回成功 JSON
 * 配合 native stub 模块验证 native 核心是否能启动
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";

    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"645\",\"message\":\"[LMH]Logined\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"OK\","
          + "\"appName\":\"CS\",\"appVersion\":\"1.0.0\"}";

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }
        log("v49 loaded in " + pkg);

        final ClassLoader fl = lp.classLoader;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 600; i++) {
                    try {
                        Class<?> c = Class.forName("com.toolbox.assistant.auth.CardAuthBridge", false, fl);
                        install(c);
                        return;
                    } catch (Throwable ignored) {}
                    try { Thread.sleep(300); } catch (InterruptedException e) { return; }
                }
                log("CardAuthBridge not found");
            }
        });
        t.setDaemon(true);
        t.start();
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
            } catch (Throwable t) { log("hook fail: " + t); }
        }
    }

    private static volatile boolean done = false;
}
