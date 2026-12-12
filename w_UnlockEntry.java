package com.tb.unlock;

import java.io.File;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * ToolboxUnlock v34 —— 纯观察版
 *
 * 不修改任何业务逻辑，只在 CardAuthBridge.validate(...) 上加日志，
 * 用于在卡密有效期内抓取「真实成功返回」的 JSON 结构。
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";

    private static void log(String s) {
        XposedBridge.log("[" + TAG + "] " + s);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.toolbox.assistant".equals(pkg) && !"com.netease.x19".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch, skip"); return; }

        log("v34 observer loaded in " + pkg);

        // 只在模块自己的进程里装（类由 LspModuleClassLoader 载入）
        XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                String.class, boolean.class, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof Class)) return;
                Class<?> c = (Class<?>) r;
                if (!BRIDGE.equals(c.getName())) return;
                install(c);
            }
        });
    }

    private static synchronized void install(Class<?> c) {
        if (installed) return;
        installed = true;
        log("CardAuthBridge appeared, installing observer");
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals("validate")) continue;
            if (m.getReturnType() != String.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        StringBuilder sb = new StringBuilder();
                        if (p.args != null) {
                            for (int k = 0; k < p.args.length; k++) {
                                sb.append("[").append(k).append("]=")
                                  .append(p.args[k]).append("  ");
                            }
                        }
                        log("VALIDATE_IN  " + sb);
                    }

                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        log("VALIDATE_OUT " + p.getResult());
                    }
                });
                log("observer installed on validate");
            } catch (Throwable t) {
                log("install fail: " + t);
            }
        }
    }

    private static volatile boolean installed = false;
}
