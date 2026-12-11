package com.tb.unlock;

import android.app.Application;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 工具盒子（com.toolbox.assistant）卡密绕过 v2
 *
 * v2 新增：
 *   - 不再弹游戏内登录窗（WalkingAuthUi.show 置空）
 *   - CardAuthenticator.login / AuthRepository.login 直接返回 AuthResult(true, "")
 *   - isFirstLoginAnnouncementPending 恒 false
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String PKG_MODULE = "com.toolbox.assistant";
    private static final String PKG_GAME = "com.netease.x19";
    private static final String KILL_SWITCH = "/sdcard/ToolboxUnlock.off";
    private static final int AUTHORIZED_STATUS = 5;

    private static final String C_BRIDGE   = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String C_GATEWAY  = "com.toolbox.assistant.nativebridge.DirectNativeModuleGateway";
    private static final String C_NATIVE   = "com.toolbox.assistant.nativebridge.NativeModuleBridge";
    private static final String C_AUTHREPO = "com.toolbox.assistant.auth.AuthRepository";
    private static final String C_AUTHER   = "com.toolbox.assistant.auth.CardAuthenticator";
    private static final String C_AUTHUI   = "com.toolbox.assistant.xposed.WalkingAuthUi";
    private static final String C_MODCALL  = "com.toolbox.assistant.ui.module.ModulesCall";

    private static final String LOG_FILE = "/sdcard/ToolboxUnlock.log";

    private static void log(String s) {
        XposedBridge.log("[" + TAG + "] " + s);
        try {
            java.io.FileOutputStream f = new java.io.FileOutputStream(LOG_FILE, true);
            try {
                f.write((android.os.Process.myPid() + " " + s + "\n").getBytes("UTF-8"));
            } finally { f.close(); }
        } catch (Throwable ignored) {}
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        String pkg = lpparam.packageName;
        if (!PKG_MODULE.equals(pkg) && !PKG_GAME.equals(pkg)) return;
        if (new File(KILL_SWITCH).exists()) { log("kill switch, skip " + pkg); return; }

        final ClassLoader cl = lpparam.classLoader;
        log("loaded in " + pkg + " / " + lpparam.processName);

        // 1) 布尔闸门
        hookBool(cl, C_BRIDGE, "canEnableModules");
        hookBool(cl, C_BRIDGE, "isAuthenticated");
        hookBool(cl, C_GATEWAY, "hasAuthorization");
        hookBool(cl, C_GATEWAY, "requestModuleEnablePermission");
        hookBool(cl, C_AUTHREPO, "isLoggedIn");
        hookBool(cl, C_AUTHER, "isLoggedIn");
        hookBool(cl, C_NATIVE, "isCoreReady");
        hookBool(cl, C_AUTHUI, "isFirstLoginAnnouncementPending");

        // 2) 授权状态码（5 = 已授权，逆向确认）
        hookStatus(cl);

        // 3) 登录窗：直接不弹
        hookNoop(cl, C_AUTHUI, "show");

        // 4) login(...) -> AuthResult(true, "")
        hookLogin(cl, C_AUTHER);
        hookLogin(cl, C_AUTHREPO);

        // 5) 模块开关
        hookSetEnabled(cl, C_NATIVE, "setModuleEnabled");
        hookSetEnabled(cl, C_MODCALL, "setModuleEnabled");
        hookSetEnabled(cl, C_MODCALL, "setModuleEnabledState");

        // 6) 类延迟加载：轮询 20 秒，类一出现就挂 hook
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i < 100; i++) {
                    try {
                        Class<?> ui = XposedHelpers.findClassIfExists(C_AUTHUI, cl);
                        if (ui != null) {
                            hookNoop(cl, C_AUTHUI, "show");
                            hookBool(cl, C_AUTHUI, "isFirstLoginAnnouncementPending");
                            hookNoop(cl, C_AUTHUI + "$AuthWindowController", "show");
                            log("polled hook on WalkingAuthUi (try " + i + ")");
                            return;
                        }
                        Thread.sleep(200);
                    } catch (Throwable t) { break; }
                }
                log("poll gave up, WalkingAuthUi never loaded");
            }
        }, "ToolboxUnlock-poll").start();
    }

    private void hookBool(ClassLoader cl, String cn, String mn) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(mn) || m.getReturnType() != boolean.class) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return Boolean.TRUE; }
                });
                log("hook " + cn + "." + mn + " -> true");
            }
        } catch (Throwable t) { log("fail " + cn + "." + mn + ": " + t); }
    }

    private void hookNoop(ClassLoader cl, String cn, String mn) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(mn)) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return null; }
                });
                log("hook " + cn + "." + mn + " -> noop");
            }
        } catch (Throwable t) { log("fail " + cn + "." + mn + ": " + t); }
    }

    private void hookStatus(ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(C_BRIDGE, cl);
            if (c == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("authorizationStatus")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        p.setResult(AUTHORIZED_STATUS);
                    }
                });
                log("hook authorizationStatus -> " + AUTHORIZED_STATUS);
            }
        } catch (Throwable t) { log("fail status: " + t); }
    }

    private void hookLogin(ClassLoader cl, String cn) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) return;
            final Class<?> resultCls = XposedHelpers.findClassIfExists(
                    "com.toolbox.assistant.auth.AuthResult", cl);
            if (resultCls == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("login")) continue;
                if (m.getParameterTypes().length != 2) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        try {
                            return XposedHelpers.newInstance(resultCls, Boolean.TRUE, "");
                        } catch (Throwable t) { return null; }
                    }
                });
                log("hook " + cn + ".login -> AuthResult(true)");
            }
        } catch (Throwable t) { log("fail login " + cn + ": " + t); }
    }

    private void hookSetEnabled(ClassLoader cl, String cn, String mn) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(mn)) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[1] != boolean.class) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { p.args[1] = Boolean.TRUE; }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (Boolean.FALSE.equals(p.getResult())) p.setResult(Boolean.TRUE);
                    }
                });
                log("hook " + cn + "." + mn + " -> force true");
            }
        } catch (Throwable t) { log("fail " + cn + "." + mn + ": " + t); }
    }
}
