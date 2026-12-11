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
 * 工具盒子 卡密绕过 v6（精简稳妥版）
 *
 * 只用最基础的 API：findAndHookMethod / hookMethod / hookAllMethods。
 * 核心手段：hook ClassLoader.loadClass，等 com.toolbox.assistant.* 的类一出现就挂 hook。
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final int AUTH_OK = 5;

    private static final String[] WATCH = new String[]{
            "com.toolbox.assistant.auth.CardAuthBridge",
            "com.toolbox.assistant.auth.CardAuthenticator",
            "com.toolbox.assistant.auth.AuthRepository",
            "com.toolbox.assistant.nativebridge.DirectNativeModuleGateway",
            "com.toolbox.assistant.nativebridge.NativeModuleBridge",
            "com.toolbox.assistant.xposed.WalkingAuthUi",
            "com.toolbox.assistant.ui.module.ModulesCall"
    };

    private static final Set<String> DONE = new HashSet<String>();
    private static volatile boolean BUSY = false;

    private static final Set<ClassLoader> SEEN =
            java.util.Collections.synchronizedSet(new HashSet<ClassLoader>());

    private static void log(String s) {
        XposedBridge.log("[" + TAG + "] " + s);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.toolbox.assistant".equals(pkg) && !"com.netease.x19".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch, skip " + pkg); return; }

        log("loaded in " + pkg + " / " + lp.processName);

        // 1) 拦截 loadClass：任何类加载都会经过这里
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                    String.class, boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (r instanceof Class) {
                        Class<?> c = (Class<?>) r;
                        String n = c.getName();
                        if (n != null && n.startsWith("com.toolbox.assistant.")) onClass(c);
                    }
                }
            });
            log("hook ClassLoader.loadClass ok");
        } catch (Throwable t) {
            log("hook loadClass FAIL: " + t);
        }

        // 2) 抓工具盒子自己的 ClassLoader：它注册生命周期回调时会把自身对象交出来
        try {
            XposedHelpers.findAndHookMethod(
                    android.app.Application.class,
                    "registerActivityLifecycleCallbacks",
                    android.app.Application.ActivityLifecycleCallbacks.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            Object cb = p.args[0];
                            if (cb == null) return;
                            ClassLoader l = cb.getClass().getClassLoader();
                            if (l == null) return;
                            if (SEEN.add(l)) log("captured loader from callback: " + l);
                            tryAll(l);
                        }
                    });
            log("hook registerActivityLifecycleCallbacks ok");
        } catch (Throwable t) {
            log("hook callback FAIL: " + t);
        }

        // 3) 每次 Activity 生命周期都重试一遍（登录窗弹出时必然经过）
        try {
            XC_MethodHook act = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object self = p.thisObject;
                        if (self == null) return;
                        ClassLoader l = self.getClass().getClassLoader();
                        while (l != null) {
                            if (SEEN.add(l)) log("captured loader from activity: " + l);
                            tryAll(l);
                            l = l.getParent();
                        }
                    } catch (Throwable ignored) {}
                }
            };
            try { XposedBridge.hookAllMethods(android.app.Activity.class, "onCreate", act); } catch (Throwable ignored) {}
            try { XposedBridge.hookAllMethods(android.app.Activity.class, "onResume", act); } catch (Throwable ignored) {}
            log("hook Activity lifecycle ok");
        } catch (Throwable t) {
            log("hook Activity FAIL: " + t);
        }

        // 3.5) 关键：工具盒子每次装 hook 都会把自己的回调对象交出来，
        //      那个对象的 ClassLoader 就是 LspModuleClassLoader
        try {
            XC_MethodHook bridgeCb = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (BUSY) return;
                    try {
                        Object[] args = p.args;
                        for (int i = 0; i < args.length; i++) {
                            Object a = args[i];
                            if (a == null) continue;
                            if (!(a instanceof XC_MethodHook)) continue;
                            ClassLoader l = a.getClass().getClassLoader();
                            if (l == null) continue;
                            if (l == UnlockEntry.class.getClassLoader()) continue;
                            if (SEEN.add(l)) log("captured loader from bridge: " + l);
                            tryAll(l);
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(XposedBridge.class, "hookMethod", bridgeCb);
            XposedBridge.hookAllMethods(XposedBridge.class, "hookAllMethods", bridgeCb);
            XposedBridge.hookAllMethods(XposedBridge.class, "hookAllConstructors", bridgeCb);
            log("hook XposedBridge.* ok");
        } catch (Throwable t) {
            log("hook XposedBridge FAIL: " + t);
        }

        // 4) 每 1 秒重试一次，持续 10 分钟（登录窗要等资源下载完才弹）
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 600; i++) {
                    try {
                        ClassLoader[] ls;
                        synchronized (SEEN) { ls = SEEN.toArray(new ClassLoader[0]); }
                        for (int j = 0; j < ls.length; j++) tryAll(ls[j]);
                        for (String cn : WATCH) {
                            if (DONE.contains(cn)) continue;
                            try {
                                Class.forName(cn, false,
                                        UnlockEntry.class.getClassLoader());
                            } catch (Throwable ignored) {
                            }
                        }
                        if (DONE.size() >= WATCH.length) {
                            log("all hooked (" + DONE.size() + ")");
                            return;
                        }
                        Thread.sleep(1000);
                    } catch (Throwable t) {
                        break;
                    }
                }
                log("retry loop end, hooked=" + DONE.size() + "/" + WATCH.length);
            }
        });
        th.setName("ToolboxUnlock-retry");
        th.start();
    }

    private static void tryAll(ClassLoader l) {
        for (int i = 0; i < WATCH.length; i++) {
            String cn = WATCH[i];
            if (DONE.contains(cn)) continue;
            try {
                Class<?> c = Class.forName(cn, false, l);
                if (c != null) onClass(c);
            } catch (Throwable ignored) {
            }
        }
    }

    private static synchronized void onClass(Class<?> c) {
        String n = c.getName();
        if (DONE.contains(n)) return;
        DONE.add(n);
        BUSY = true;
        log("class: " + n);
        try {
            if (n.equals("com.toolbox.assistant.auth.CardAuthBridge")) {
                hookTrue(c, "canEnableModules");
                hookTrue(c, "isAuthenticated");
                hookStatus(c);
            } else if (n.equals("com.toolbox.assistant.nativebridge.DirectNativeModuleGateway")) {
                hookTrue(c, "hasAuthorization");
                hookTrue(c, "requestModuleEnablePermission");
            } else if (n.equals("com.toolbox.assistant.nativebridge.NativeModuleBridge")) {
                hookTrue(c, "isCoreReady");
                hookEnable(c, "setModuleEnabled");
            } else if (n.equals("com.toolbox.assistant.ui.module.ModulesCall")) {
                hookEnable(c, "setModuleEnabled");
                hookEnable(c, "setModuleEnabledState");
            } else if (n.equals("com.toolbox.assistant.xposed.WalkingAuthUi")) {
                hookVoid(c, "show");
                hookTrue(c, "isFirstLoginAnnouncementPending");
            } else if (n.equals("com.toolbox.assistant.auth.CardAuthenticator")
                    || n.equals("com.toolbox.assistant.auth.AuthRepository")) {
                hookTrue(c, "isLoggedIn");
                hookLogin(c);
            }
        } catch (Throwable t) {
            log("onClass " + n + " err: " + t);
        } finally {
            BUSY = false;
        }
    }

    private static void hookTrue(Class<?> c, String name) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name)) continue;
            if (m.getReturnType() != Boolean.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        return Boolean.TRUE;
                    }
                });
                log("  + " + name + "() -> true");
            } catch (Throwable t) {
                log("  - " + name + " : " + t);
            }
        }
    }

    private static void hookVoid(Class<?> c, String name) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name)) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        return null;
                    }
                });
                log("  + " + name + "() -> noop");
            } catch (Throwable t) {
                log("  - " + name + " : " + t);
            }
        }
    }

    private static void hookStatus(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals("authorizationStatus")) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        return Integer.valueOf(AUTH_OK);
                    }
                });
                log("  + authorizationStatus() -> " + AUTH_OK);
            } catch (Throwable t) {
                log("  - authorizationStatus : " + t);
            }
        }
    }

    private static void hookLogin(Class<?> c) {
        Class<?> rc = null;
        try {
            rc = XposedHelpers.findClass(
                    "com.toolbox.assistant.auth.AuthResult", c.getClassLoader());
        } catch (Throwable t) {
            return;
        }
        if (rc == null) return;
        final Class<?> resultCls = rc;
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals("login")) continue;
            if (m.getParameterTypes().length != 2) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        try {
                            return XposedHelpers.newInstance(resultCls,
                                    Boolean.TRUE, "");
                        } catch (Throwable t) {
                            return null;
                        }
                    }
                });
                log("  + login() -> AuthResult(true)");
            } catch (Throwable t) {
                log("  - login : " + t);
            }
        }
    }

    private static void hookEnable(Class<?> c, String name) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name)) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 2 || pt[1] != Boolean.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        p.args[1] = Boolean.TRUE;
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        Object r = p.getResult();
                        if (r instanceof Boolean && !((Boolean) r).booleanValue()) {
                            p.setResult(Boolean.TRUE);
                        }
                    }
                });
                log("  + " + name + "(..,boolean) -> true");
            } catch (Throwable t) {
                log("  - " + name + " : " + t);
            }
        }
    }
}
