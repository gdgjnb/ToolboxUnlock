package com.tb.unlock;

import android.app.Application;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 工具盒子 卡密绕过 v4
 *
 * v4 关键改动：工具盒子的类不是由游戏默认 ClassLoader 加载的，而是 LSPosed 运行时
 * 用独立 LspModuleClassLoader + InMemoryDexFile 从 files/hkp/modules/toolbox-HKP/*.apk 载入。
 * 所以改成 hook ClassLoader.loadClass / Class.forName，类一出现立刻挂 hook。
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String PKG_MODULE = "com.toolbox.assistant";
    private static final String PKG_GAME = "com.netease.x19";
    private static final String KILL_SWITCH = "/sdcard/ToolboxUnlock.off";
    private static final int AUTHORIZED_STATUS = 5;

    private static final Set<String> WATCH = new HashSet<String>(Arrays.asList(
            "com.toolbox.assistant.auth.CardAuthBridge",
            "com.toolbox.assistant.auth.CardAuthenticator",
            "com.toolbox.assistant.auth.AuthRepository",
            "com.toolbox.assistant.nativebridge.DirectNativeModuleGateway",
            "com.toolbox.assistant.nativebridge.NativeModuleBridge",
            "com.toolbox.assistant.xposed.WalkingAuthUi",
            "com.toolbox.assistant.ui.module.ModulesCall"
    ));

    private static final Set<String> DONE = new HashSet<String>();
    private static final Set<ClassLoader> SEEN = new java.util.Collections.synchronizedSet(
            new HashSet<ClassLoader>());

    private static void log(String s) {
        XposedBridge.log("[" + TAG + "] " + s);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        final String pkg = lpparam.packageName;
        if (!PKG_MODULE.equals(pkg) && !PKG_GAME.equals(pkg)) return;
        if (new File(KILL_SWITCH).exists()) { log("kill switch on, skip " + pkg); return; }

        log("loaded in " + pkg + " / " + lpparam.processName);

        // 1) 直接挂（万一类已可见）
        for (String cn : WATCH) hookClassByName(lpparam.classLoader, cn);

        // 2) 拦截 ClassLoader：工具盒子的类从动态 dex 载入，必须走这条路
        hookClassLoader();

        // 3) 进程内所有已存在的 ClassLoader 都扫一遍
        try {
            hookExistingLoaders();
        } catch (Throwable t) { log("scan loaders fail: " + t); }

        // 4) DexFile 直接按名加载（LspModuleClassLoader 走这条，绕过 ClassLoader.loadClass）
        hookDexFileLoader();

        // 5) Activity 生命周期：每次界面切换都重试一次（登录窗弹出时必然会走 Activity 回调）
        hookActivityLifecycle();
    }

    // ---------------------------------------------------------------- 核心

    private void hookClassLoader() {
        try {
            XC_MethodHook h = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object self = p.thisObject;
                    if (self instanceof ClassLoader) {
                        ClassLoader cl0 = (ClassLoader) self;
                        if (cl0 != UnlockEntry.class.getClassLoader()) SEEN.add(cl0);
                    }
                    if (p.getThrowable() != null) return;
                    Object r = p.getResult();
                    if (r instanceof Class) {
                        String n = ((Class<?>) r).getName();
                        if (n.startsWith("com.toolbox.assistant.") && WATCH.contains(n)) {
                            hookLoadedClass((Class<?>) r);
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                    String.class, boolean.class, h);
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass", String.class, h);
            XposedBridge.hookAllMethods(Class.class, "forName", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object self = p.thisObject;
                    if (self instanceof ClassLoader) {
                        ClassLoader cl0 = (ClassLoader) self;
                        if (cl0 != UnlockEntry.class.getClassLoader()) SEEN.add(cl0);
                    }
                    if (p.getThrowable() != null) return;
                    Object r = p.getResult();
                    if (r instanceof Class) {
                        String n = ((Class<?>) r).getName();
                        if (WATCH.contains(n)) hookLoadedClass((Class<?>) r);
                    }
                }
            });
            log("classloader hooks installed");
            new Thread(new Runnable() {
                @Override public void run() {
                    for (int i = 0; i < 1200; i++) {
                        try {
                            ClassLoader[] ls;
                            synchronized (SEEN) { ls = SEEN.toArray(new ClassLoader[0]); }
                            for (ClassLoader l : ls) {
                                for (String cn : WATCH) {
                                    if (DONE.contains(cn)) continue;
                                    Class<?> c = null;
                                    try { c = l.loadClass(cn); } catch (Throwable ignored) {}
                                    if (c != null) hookLoadedClass(c);
                                }
                            }
                            if (DONE.size() >= WATCH.size()) { log("all target classes hooked"); return; }
                            Thread.sleep(1000);
                        } catch (Throwable t) { break; }
                    }
                    log("poller exit, hooked=" + DONE.size() + "/" + WATCH.size());
                }
            }, "ToolboxUnlock-poller").start();
        } catch (Throwable t) { log("classloader hook fail: " + t); }
    }

    private void hookExistingLoaders() {
        try {
            java.lang.reflect.Field f = ClassLoader.class.getDeclaredField("systemClassLoader");
            f.setAccessible(true);
        } catch (Throwable ignored) {}
        // 主动构造一次游戏主线 classloader 上的类（无副作用），保留 v1 行为
        for (String cn : WATCH) hookClassByName(UnlockEntry.class.getClassLoader(), cn);
    }

    private void hookDexFileLoader() {
        try {
            XC_MethodHook h = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (r instanceof Class) {
                        Class<?> c = (Class<?>) r;
                        String n = c.getName();
                        if (n.startsWith("com.toolbox.assistant.")) {
                            if (WATCH.contains(n)) hookLoadedClass(c);
                        }
                    }
                }
            };
            Class<?> df = Class.forName("dalvik.system.DexFile");
            for (java.lang.reflect.Method m : df.getDeclaredMethods()) {
                if (!m.getName().startsWith("loadClass")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, h);
                log("hook DexFile." + m.getName());
            }
        } catch (Throwable t) { log("DexFile hook fail: " + t); }
    }

    private void hookActivityLifecycle() {
        try {
            XC_MethodHook h = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        ClassLoader l = p.thisObject.getClass().getClassLoader();
                        while (l != null) {
                            SEEN.add(l);
                            l = l.getParent();
                        }
                        for (ClassLoader cl2 : SEEN.toArray(new ClassLoader[0])) {
                            for (String cn : WATCH) {
                                if (DONE.contains(cn)) continue;
                                Class<?> c = null;
                                try { c = cl2.loadClass(cn); } catch (Throwable ignored) {}
                                if (c != null) hookLoadedClass(c);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            };
            for (String mn : new String[]{"onCreate", "onResume", "onStart"}) {
                try { XposedBridge.hookAllMethods(android.app.Activity.class, mn, h); } catch (Throwable ignored) {}
            }
            log("activity lifecycle hooks installed");
        } catch (Throwable t) { log("activity hook fail: " + t); }
    }

    private void hookClassByName(ClassLoader cl, String cn) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c != null) hookLoadedClass(c);
        } catch (Throwable ignored) {}
    }

    private synchronized void hookLoadedClass(Class<?> c) {
        String cn = c.getName();
        if (DONE.contains(cn)) return;
        DONE.add(cn);
        log("class appeared: " + cn + " (loader=" + c.getClassLoader() + ")");
        try {
            if (cn.equals("com.toolbox.assistant.auth.CardAuthBridge")) {
                hookBool(c, "canEnableModules");
                hookBool(c, "isAuthenticated");
                hookStatus(c);
            } else if (cn.equals("com.toolbox.assistant.nativebridge.DirectNativeModuleGateway")) {
                hookBool(c, "hasAuthorization");
                hookBool(c, "requestModuleEnablePermission");
            } else if (cn.equals("com.toolbox.assistant.nativebridge.NativeModuleBridge")) {
                hookBool(c, "isCoreReady");
                hookSetEnabled(c, "setModuleEnabled");
            } else if (cn.equals("com.toolbox.assistant.ui.module.ModulesCall")) {
                hookSetEnabled(c, "setModuleEnabled");
                hookSetEnabled(c, "setModuleEnabledState");
            } else if (cn.equals("com.toolbox.assistant.xposed.WalkingAuthUi")) {
                hookNoop(c, "show");
                hookBool(c, "isFirstLoginAnnouncementPending");
            } else if (cn.equals("com.toolbox.assistant.auth.CardAuthenticator")
                    || cn.equals("com.toolbox.assistant.auth.AuthRepository")) {
                hookBool(c, "isLoggedIn");
                hookLogin(c);
            }
        } catch (Throwable t) { log("hook " + cn + " fail: " + t); }
    }

    // ---------------------------------------------------------------- 工具

    private void hookBool(Class<?> c, String mn) {
        for (final Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(mn) || m.getReturnType() != boolean.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return Boolean.TRUE; }
                });
                log("  hook " + mn + " -> true" + (isNative(m) ? " [native]" : ""));
            } catch (Throwable t) { log("  hook " + mn + " fail: " + t); }
        }
    }

    private void hookNoop(Class<?> c, String mn) {
        for (final Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(mn)) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return null; }
                });
                log("  hook " + mn + " -> noop");
            } catch (Throwable t) { log("  hook " + mn + " fail: " + t); }
        }
    }

    private void hookStatus(Class<?> c) {
        for (final Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("authorizationStatus")) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) { return AUTHORIZED_STATUS; }
                });
                log("  hook authorizationStatus -> " + AUTHORIZED_STATUS);
            } catch (Throwable t) { log("  hook status fail: " + t); }
        }
    }

    private void hookLogin(Class<?> c) {
        Class<?> rc = null;
        try { rc = XposedHelpers.findClassIfExists("com.toolbox.assistant.auth.AuthResult", c.getClassLoader()); }
        catch (Throwable ignored) {}
        if (rc == null) return;
        final Class<?> resultCls = rc;
        for (final Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("login") || m.getParameterTypes().length != 2) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        try { return XposedHelpers.newInstance(resultCls, Boolean.TRUE, ""); }
                        catch (Throwable t) { return null; }
                    }
                });
                log("  hook login -> AuthResult(true)");
            } catch (Throwable t) { log("  hook login fail: " + t); }
        }
    }

    private void hookSetEnabled(Class<?> c, String mn) {
        for (final Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(mn)) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 2 || pt[1] != boolean.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { p.args[1] = Boolean.TRUE; }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (Boolean.FALSE.equals(p.getResult())) p.setResult(Boolean.TRUE);
                    }
                });
                log("  hook " + mn + "(..,boolean) -> true");
            } catch (Throwable t) { log("  hook " + mn + " fail: " + t); }
        }
    }

    private static boolean isNative(Method m) {
        return (m.getModifiers() & java.lang.reflect.Modifier.NATIVE) != 0;
    }
}
