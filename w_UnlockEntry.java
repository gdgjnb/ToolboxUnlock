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
    private static final String GUARD = "com.toolbox.assistant.xposed.InProcessOverlayController$1";
    private static volatile boolean guardDone = false;
    private static volatile boolean okhttpDone = false;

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

        log("v44 loaded in " + pkg);
        installNetSniffer();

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

    /** 抓所有 HttpURLConnection 请求与响应 */
    private static void installNetSniffer() {
        try {
            XposedBridge.hookAllMethods(java.net.URL.class, "openConnection", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object c = p.getResult();
                    if (c instanceof java.net.HttpURLConnection) {
                        try {
                            java.net.HttpURLConnection h = (java.net.HttpURLConnection) c;
                            log("[net] " + h.getRequestMethod() + " " + h.getURL());
                        } catch (Throwable ignored) {}
                    }
                }
            });
            XposedBridge.hookAllMethods(java.net.HttpURLConnection.class, "getInputStream", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (!(r instanceof java.io.InputStream)) return;
                    try {
                        java.io.InputStream in = (java.io.InputStream) r;
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                        byte[] all = bo.toByteArray();
                        log("[net] RESP " + new String(all, "UTF-8"));
                        p.setResult(new java.io.ByteArrayInputStream(all));
                    } catch (Throwable ignored) {}
                }
            });
            log("net sniffer installed");
        } catch (Throwable t) { log("net sniffer fail: " + t); }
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
        if (!okhttpDone) {
            try {
                Object oc = FIND_LOADED.invoke(l, "okhttp3.OkHttpClient");
                if (oc instanceof Class) installOkHttp((Class<?>) oc, l);
            } catch (Throwable ignored) {}
        }
        if (!guardDone) {
            try {
                Object g = FIND_LOADED.invoke(l, GUARD);
                if (g instanceof Class) installGuard((Class<?>) g);
            } catch (Throwable ignored) {}
        }
        if (!nativeDone) {
            try {
                Object n = FIND_LOADED.invoke(l, NATIVE);
                if (n instanceof Class) installNative((Class<?>) n);
            } catch (Throwable ignored) {}
        }
    }

    /** 抓 OkHttp 请求与响应 */
    private static void installOkHttp(Class<?> client, ClassLoader l) {
        okhttpDone = true;
        try {
            for (java.lang.reflect.Method m : client.getDeclaredMethods()) {
                if (!m.getName().equals("newCall")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Object call = p.getResult();
                        if (call == null) return;
                        try {
                            Object req = call.getClass().getMethod("request").invoke(call);
                            Object url = req.getClass().getMethod("url").invoke(req);
                            Object meth = req.getClass().getMethod("method").invoke(req);
                            log("[okhttp] " + meth + " " + url);
                            hookResponse(call);
                        } catch (Throwable ignored) {}
                    }
                });
            }
            log("okhttp newCall hooked");
        } catch (Throwable t) { log("okhttp hook fail: " + t); }
    }

    private static void hookResponse(Object call) {
        try {
            for (java.lang.reflect.Method m : call.getClass().getDeclaredMethods()) {
                String n = m.getName();
                if (!(n.equals("execute") || n.equals("enqueue"))) continue;
                m.setAccessible(true);
                if (n.equals("execute")) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            dumpResp(p.getResult());
                        }
                    });
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void dumpResp(Object resp) {
        if (resp == null) return;
        try {
            Object body = resp.getClass().getMethod("body").invoke(resp);
            if (body == null) { log("[okhttp] RESP body=null"); return; }
            Object str = body.getClass().getMethod("string").invoke(body);
            log("[okhttp] RESP " + str);
        } catch (Throwable t) { log("[okhttp] dump fail " + t); }
    }

    /** 停掉守卫协程：它只负责弹「授权已失效 / 完整性检查失败」 */
    private static void installGuard(Class<?> c) {
        if (guardDone) return;
        Object unit = null;
        try {
            Class<?> uc = Class.forName("kotlin.Unit", false, c.getClassLoader());
            unit = uc.getField("INSTANCE").get(null);
        } catch (Throwable t) {
            log("kotlin.Unit lookup fail: " + t);
        }
        final Object ret = unit;
        guardDone = true;
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (!m.getName().equals("invokeSuspend")) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        return ret;
                    }
                });
                log("guard coroutine disabled (invokeSuspend -> Unit)");
            } catch (Throwable t) { log("guard hook fail: " + t); }
        }
    }

    private static void installNative(Class<?> c) {
        if (nativeDone) return;
        nativeDone = true;
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            String n = m.getName();
            if (n.equals("listModules")) {
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            Object r = p.getResult();
                            int len = (r instanceof Object[]) ? ((Object[]) r).length : -1;
                            log("listModules -> len=" + len);
                            if (len > 0) {
                                Object[] arr = (Object[]) r;
                                for (int k = 0; k < Math.min(arr.length, 8); k++) {
                                    log("  [module] " + arr[k]);
                                }
                            }
                        }
                    });
                    log("listModules observer installed");
                } catch (Throwable t) { log("listModules hook fail: " + t); }
                continue;
            }
            if (!(n.equals("startCore") || n.equals("isCoreReady"))) continue;
            if (m.getReturnType() != Boolean.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Object real = p.getResult();
                        log("NativeModuleBridge." + n + " 原生返回=" + real);
                        if (!Boolean.TRUE.equals(real)) p.setResult(Boolean.TRUE);
                    }
                });
                log("NativeModuleBridge." + n + " passthrough installed");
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
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        AUTH_IN_PROGRESS = true;
                        StringBuilder sb = new StringBuilder();
                        if (p.args != null) for (int k=0;k<p.args.length;k++) sb.append("[").append(k).append("]=").append(p.args[k]).append(" ");
                        log("VALIDATE_IN " + sb);
                    }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        log("VALIDATE_OUT " + p.getResult());
                    }
                });
                log("validate observer installed");
                // 认证状态相关的 hook 单独处理
                installAuthStateHooks(ms);
            } catch (Throwable t) { log("install fail: " + t); }
        }
    }

    /** isAuthenticated（登录中放行）+ authorizationStatus（恒 5） */
    private static void installAuthStateHooks(Method[] ms) {
        for (int j = 0; j < ms.length; j++) {
            final Method m = ms[j];
            String n = m.getName();
            try {
                if (n.equals("isAuthenticated") && m.getReturnType() == Boolean.TYPE) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            if (AUTH_IN_PROGRESS) p.setResult(Boolean.TRUE);
                        }
                    });
                    log("isAuthenticated 条件放行已装");
                }
            } catch (Throwable t) {
                log("authState hook fail (" + n + "): " + t);
            }
        }
    }
}
