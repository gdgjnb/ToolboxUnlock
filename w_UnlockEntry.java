package com.tb.unlock;

import java.io.File;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ToolboxUnlock v48 —— 只做一件事：
 * 让 java.security.Signature.verify() 恒返回 true。
 * 用于验证「RSA 验签是否在 Java 层完成」。
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }

        log("v48 loaded in " + pkg);

        try {
            Class<?> sig = Class.forName("java.security.Signature");
            Method[] ms = sig.getDeclaredMethods();
            int n = 0;
            for (int i = 0; i < ms.length; i++) {
                final Method m = ms[i];
                if (!m.getName().equals("verify")) continue;
                if (m.getReturnType() != Boolean.TYPE) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        StackTraceElement[] st = Thread.currentThread().getStackTrace();
                        StringBuilder sb = new StringBuilder();
                        for (int k = 1; k < Math.min(st.length, 8); k++) {
                            sb.append(st[k].getClassName()).append(".").append(st[k].getMethodName()).append(" <- ");
                        }
                        log("Signature.verify called, 原值=" + p.getResult() + " | " + sb);
                        p.setResult(Boolean.TRUE);
                        verifyCalls++;
                    }
                });
                n++;
            }
            log("Signature.verify hooks: " + n);
        } catch (Throwable t) {
            log("Signature hook fail: " + t);
        }
    }

    private static volatile int verifyCalls = 0;
}
