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
 * 工具盒子 卡密绕过 v9
 *
 * 拿 ClassLoader 的三条路：
 *   1) hook ClassLoader.loadClass —— 类迟到加载时命中
 *   2) hook android.view.View 构造器 —— 工具盒子画窗口必然创建 View，
 *      用 thisObject.getClass().getClassLoader() 拿到它自己的 LspModuleClassLoader
 *   3) hook WindowManagerImpl.addView —— 兜底
 *
 * 拿到 loader 后用 Class.forName(name,false,loader) 主动加载目标类并挂 hook。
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
            "com.toolbox.assistant.ui.module.ModulesCall",
            "com.toolbox.assistant.InitEntry",
            "com.toolbox.assistant.xposed.WalkingAuthUi$AuthWindowController",
            "com.toolbox.assistant.auth.WalkingAuthViewModel"
    };

    private static final String[] EXTRA = new String[]{
            "com.toolbox.assistant.InitEntry",
            "com.toolbox.assistant.xposed.WalkingAuthUi$AuthWindowController",
            "com.toolbox.assistant.xposed.WalkingAuthUi$AuthWindow",
            "com.toolbox.assistant.xposed.InProcessOverlayController",
            "com.toolbox.assistant.auth.WalkingAuthViewModel"
    };

    /** 只有登录过程中才把 isAuthenticated / authorizationStatus 放行，避免启动阶段卡死 UI */
    private static volatile boolean AUTH_IN_PROGRESS = false;

    private static final Set<String> DONE = new HashSet<String>();
    private static java.lang.reflect.Method FIND_LOADED = null;
    private static boolean FIND_LOADED_READY = false;

    private static final Set<Class<?>> HOOKED_LOADERS = new HashSet<Class<?>>();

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

        hookLoadClass();
        hookViewConstructors();
        hookActivity();
        hookHandlers();
        startPoller();
    }

    // ------------------------------------------------------------- 1) loadClass

    private void hookLoadClass() {
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass",
                    String.class, boolean.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (!(r instanceof Class)) return;
                    Class<?> c = (Class<?>) r;
                    String n = c.getName();
                    if (n == null) return;
                    if (n.startsWith("com.toolbox.assistant.")) onClass(c);
                }
            });
            log("hook ClassLoader.loadClass ok");
        } catch (Throwable t) {
            log("hook loadClass FAIL: " + t);
        }
    }

    // ------------------------------------------------------- 2) View 构造器

    private void hookViewConstructors() {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                captureFrom(p.thisObject, "view");
            }
        };
        try {
            XposedBridge.hookAllConstructors(android.view.View.class, cb);
            log("hook View constructors ok");
        } catch (Throwable t) {
            log("hook View FAIL: " + t);
        }
        // 子类构造器不走 View 的构造器 hook 时，addView 兜底
        try {
            Class<?> wmi = Class.forName("android.view.WindowManagerImpl");
            XposedBridge.hookAllMethods(wmi, "addView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0) {
                        captureFrom(p.args[0], "addView");
                    }
                }
            });
            log("hook WindowManagerImpl.addView ok");
        } catch (Throwable t) {
            log("addView hook skip: " + t);
        }
    }

    private static void captureFrom(Object obj, String from) {
        if (obj == null) return;
        try {
            ClassLoader l = obj.getClass().getClassLoader();
            if (l == null) return;
            if (l == UnlockEntry.class.getClassLoader()) return;
            if (SEEN.add(l)) log("captured loader from " + from
                    + " class=" + l.getClass().getName() + " : " + l);
            hookLoaderClass(l.getClass());
            probeLoaded(l);
            tryAll(l);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------- 3) Activity 重试

    private void hookActivity() {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    ClassLoader l = p.thisObject.getClass().getClassLoader();
                    while (l != null) {
                        SEEN.add(l);
                        probeLoaded(l);
                        tryAll(l);
                        l = l.getParent();
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            XposedBridge.hookAllMethods(android.app.Activity.class, "onCreate", cb);
            log("hook Activity.onCreate ok");
        } catch (Throwable t) {
            log("hook Activity FAIL: " + t);
        }
    }

    // ------------------------------------------------ 3.5) Handler 捕获点

    private void hookHandlers() {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.args == null || p.args.length == 0) return;
                captureFrom(p.args[0], "handler");
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", cb);
            log("hook Handler.post ok");
        } catch (Throwable t) {
            log("hook Handler.post FAIL: " + t);
        }
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "postDelayed", cb);
            log("hook Handler.postDelayed ok");
        } catch (Throwable t) {
            log("hook Handler.postDelayed FAIL: " + t);
        }
        try {
            XposedBridge.hookAllMethods(android.view.View.class, "post", cb);
            log("hook View.post ok");
        } catch (Throwable t) {
            log("hook View.post FAIL: " + t);
        }
    }

    // ------------------------------------------------------- 4) 轮询

    private void startPoller() {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 600; i++) {
                    try {
                        ClassLoader[] ls;
                        synchronized (SEEN) { ls = SEEN.toArray(new ClassLoader[0]); }
                        for (int j = 0; j < ls.length; j++) tryAll(ls[j]);
                        if (DONE.size() >= WATCH.length) {
                            log("all hooked (" + DONE.size() + ")");
                            return;
                        }
                        Thread.sleep(1000);
                    } catch (Throwable t) {
                        break;
                    }
                }
                log("poller end, hooked=" + DONE.size() + "/" + WATCH.length);
            }
        });
        th.setName("ToolboxUnlock-poll");
        th.start();
    }

    private static final Set<String> DIAG = new HashSet<String>();

    private static void tryAll(ClassLoader l) {
        hookLoaderClass(l.getClass());
        loadViaDexPathList(l);
        probeLoaded(l);
        for (int i = 0; i < EXTRA.length; i++) {
            String cn = EXTRA[i];
            if (DONE.contains(cn)) continue;
            try {
                Class<?> c = Class.forName(cn, false, l);
                if (c != null) onClass(c);
            } catch (Throwable t) {
                String key = "f|" + cn;
                if (DIAG.add(key)) log("classify FAIL " + cn + " : " + t);
            }
        }
        for (int i = 0; i < WATCH.length; i++) {
            String cn = WATCH[i];
            if (DONE.contains(cn)) continue;
            try {
                Class<?> c = Class.forName(cn, false, l);
                if (c != null) onClass(c);
            } catch (Throwable t) {
                String key = "f|" + cn;
                if (DIAG.add(key)) log("classify FAIL " + cn + " : " + t);
            }
        }
    }

    // ------------------------------------------------------- 挂钩子

    private static synchronized void onClass(Class<?> c) {
        String n = c.getName();
        if (DONE.contains(n)) return;
        DONE.add(n);
        log("class: " + n + "  (loader=" + c.getClassLoader().getClass().getName() + ")");
        try {
            if (n.equals("com.toolbox.assistant.auth.CardAuthBridge")) {
                hookTrue(c, "canEnableModules");
                hookTrue(c, "initializeRuntime");
                hookValidate(c);
                hookAuthStateConditional(c);
            } else if (n.equals("com.toolbox.assistant.nativebridge.NativeModuleBridge")) {
                hookTrue(c, "startCore");
                hookTrue(c, "isCoreReady");
                hookEnable(c, "setModuleEnabled");
            } else if (n.equals("com.toolbox.assistant.auth.AuthRepository")) {
                hookLogin(c);
            } else if (n.equals("com.toolbox.assistant.InitEntry")) {
                hookIntegrity(c);
            }
        } catch (Throwable t) {
            log("onClass " + n + " err: " + t);
        }
    }

    /** 把悬浮层控制器的关键方法全部挂上，只记录调用，不改变行为 */
    private static void logOverlayCalls(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        int n = 0;
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            final String mn = m.getName();
            if (!(mn.startsWith("show") || mn.startsWith("attach")
                    || mn.startsWith("bubble") || mn.startsWith("panel"))) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        log("  [overlay] " + mn + " called");
                    }
                });
                n++;
            } catch (Throwable t) {
                log("  [overlay] hook " + mn + " FAIL: " + t);
            }
        }
        log("  overlay methods hooked: " + n + " / " + ms.length);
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
                log("  - " + name + ": " + t);
            }
        }
    }

    /**
     * 关键补充：findLoadedClass 只查「已加载」的类，不走加载流程，
     * 所以不会被 LspModuleClassLoader 的重写挡住。
     */
    private static void probeLoaded(ClassLoader l) {
        try {
            if (!FIND_LOADED_READY) {
                FIND_LOADED_READY = true;
                try {
                    Method m = ClassLoader.class.getDeclaredMethod(
                            "findLoadedClass", String.class);
                    m.setAccessible(true);
                    FIND_LOADED = m;
                    log("findLoadedClass ready");
                } catch (Throwable t) {
                    log("findLoadedClass unavailable: " + t);
                }
            }
            if (FIND_LOADED == null) return;
            for (int i = 0; i < WATCH.length; i++) {
                if (DONE.contains(WATCH[i])) continue;
                try {
                    Object c = FIND_LOADED.invoke(l, WATCH[i]);
                    if (c instanceof Class) onClass((Class<?>) c);
                } catch (Throwable ignored) {}
            }
            for (int i = 0; i < EXTRA.length; i++) {
                if (DONE.contains(EXTRA[i])) continue;
                try {
                    Object c = FIND_LOADED.invoke(l, EXTRA[i]);
                    if (c instanceof Class) onClass((Class<?>) c);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            if (DIAG.add("flc")) log("probeLoaded FAIL: " + t);
        }
    }

    /**
     * 绕过 loadClass 重写：反射 BaseDexClassLoader.pathList -> DexPathList.dexElements
     * -> Element.dexFile -> DexFile.loadClassBinaryName(name, loader)
     */
    private static void loadViaDexPathList(ClassLoader loader) {
        try {
            java.lang.reflect.Field plF = Class.forName("dalvik.system.BaseDexClassLoader")
                    .getDeclaredField("pathList");
            plF.setAccessible(true);
            Object pl = plF.get(loader);
            if (pl == null) return;
            java.lang.reflect.Field elF = pl.getClass().getDeclaredField("dexElements");
            elF.setAccessible(true);
            Object[] elements = (Object[]) elF.get(pl);
            if (elements == null) return;

            Class<?> dexFileCls = Class.forName("dalvik.system.DexFile");
            java.lang.reflect.Method load = null;
            java.lang.reflect.Method[] mm = dexFileCls.getDeclaredMethods();
            for (int i = 0; i < mm.length; i++) {
                if (mm[i].getName().equals("loadClassBinaryName")
                        && mm[i].getParameterTypes().length == 2) {
                    load = mm[i];
                    break;
                }
            }
            if (load == null) {
                if (DIAG.add("nodex")) log("DexFile.loadClassBinaryName not found");
                return;
            }
            load.setAccessible(true);

            String[] names = allNames();
            for (int e = 0; e < elements.length; e++) {
                Object el = elements[e];
                if (el == null) continue;
                Object dexFile = null;
                try {
                    java.lang.reflect.Field dfF = el.getClass().getDeclaredField("dexFile");
                    dfF.setAccessible(true);
                    dexFile = dfF.get(el);
                } catch (Throwable ignored) {}
                if (dexFile == null) continue;
                for (int i = 0; i < names.length; i++) {
                    if (DONE.contains(names[i])) continue;
                    try {
                        Object c = load.invoke(dexFile, names[i], loader);
                        if (c instanceof Class) onClass((Class<?>) c);
                    } catch (Throwable t) {
                        String k = "d|" + names[i];
                        if (DIAG.add(k)) log("dexlist FAIL " + names[i] + " : " + t);
                    }
                }
            }
        } catch (Throwable t) {
            if (DIAG.add("dpl")) log("DexPathList probe FAIL: " + t);
        }
    }

    private static String[] allNames() {
        String[] r = new String[WATCH.length + EXTRA.length];
        int k = 0;
        for (int i = 0; i < WATCH.length; i++) r[k++] = WATCH[i];
        for (int i = 0; i < EXTRA.length; i++) r[k++] = EXTRA[i];
        return r;
    }

    /**
     * 关键：LspModuleClassLoader 重写了 loadClass，hook 基类收不到。
     * 直接 hook 这个 loader 类自己的 loadClass / findClass，模块每加载一个类我们都能拿到 Class。
     */
    private static synchronized void hookLoaderClass(Class<?> lc) {
        if (lc == null) return;
        if (!HOOKED_LOADERS.add(lc)) return;
        final XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof Class)) return;
                Class<?> c = (Class<?>) r;
                String n = c.getName();
                if (n != null && n.startsWith("com.toolbox.assistant.")) onClass(c);
            }
        };
        try {
            XposedBridge.hookAllMethods(lc, "loadClass", cb);
            log("hooked " + lc.getName() + ".loadClass"
                    + (lc.getName().indexOf("LspModule") >= 0 ? "  <<< MODULE LOADER" : ""));
        } catch (Throwable t) {
            log("hook " + lc.getName() + ".loadClass FAIL: " + t);
        }
        try {
            XposedBridge.hookAllMethods(lc, "findClass", cb);
            log("hooked " + lc.getName() + ".findClass");
        } catch (Throwable t) {
            log("hook " + lc.getName() + ".findClass FAIL: " + t);
        }
    }

    /**
     * WalkingAuthUi.show(Activity, Context, String, Runnable)
     * 最后一个参数是「登录成功」回调 —— 不弹窗，直接把它跑掉。
     */
    private static void hookShowAsSuccess(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (!m.getName().equals("show")) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        try {
                            Object[] a = p.args;
                            Runnable done = null;
                            for (int k = 0; k < a.length; k++) {
                                if (a[k] instanceof Runnable) done = (Runnable) a[k];
                            }
                            log("show() intercepted, callback=" + done);
                            if (done != null) {
                                log("  callback START");
                                try {
                                    done.run();
                                    log("  callback DONE");
                                } catch (Throwable t) {
                                    log("  callback THREW: " + t);
                                }
                            }
                        } catch (Throwable t) {
                            log("  show intercept err: " + t);
                        }
                        return null;
                    }
                });
                log("  + show() -> auto success");
            } catch (Throwable t) {
                log("  - show: " + t);
            }
        }
    }

    private static void hookFalse(Class<?> c, String name) {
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
                        return Boolean.FALSE;
                    }
                });
                log("  + " + name + "() -> false");
            } catch (Throwable t) {
                log("  - " + name + ": " + t);
            }
        }
    }

    private static void hookNoop(Class<?> c, String name) {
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
                log("  - " + name + ": " + t);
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
                log("  - authorizationStatus: " + t);
            }
        }
    }

    /**
     * validate(设备ID, 卡密, 设备标识) 返回 JSON 字符串。
     * 实测失败样本：
     *   {"success":false,"cardId":"0","message":"卡密不存在或已禁用",
     *    "expireTime":"","errorCode":"INVALID_CARD","appName":"","appVersion":""}
     * 这里返回构造的成功 JSON。
     */
    private static final String FAKE_OK =
            "{\"success\":true,\"cardId\":\"1\",\"message\":\"\","
          + "\"expireTime\":\"2099-12-31 23:59:59\",\"errorCode\":\"\","
          + "\"appName\":\"\",\"appVersion\":\"\"}";

    /** 登录进行中才放行 isAuthenticated / authorizationStatus */
    /** 拦截名字里带 integrity / verify / check / tamper / signature 的布尔方法，一律放行 */
    private static void hookIntegrity(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        int n = 0;
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (m.getReturnType() != Boolean.TYPE) continue;
            String low = m.getName().toLowerCase();
            if (!(low.contains("integrity") || low.contains("verify")
                    || low.contains("check") || low.contains("tamper")
                    || low.contains("signature") || low.contains("debug"))) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        log("  [integrity] " + m.getName() + "() -> true");
                        return Boolean.TRUE;
                    }
                });
                n++;
            } catch (Throwable t) { log("  - " + m.getName() + ": " + t); }
        }
        log("  integrity hooks: " + n + " / " + ms.length);
    }

    private static void hookAuthStateConditional(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            final String mn = m.getName();
            final Class<?> rt = m.getReturnType();
            if (mn.equals("isAuthenticated") && rt == Boolean.TYPE) {
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            Object orig = null;
                            try { orig = XposedBridge.invokeOriginalMethod(m, p.thisObject, p.args); }
                            catch (Throwable ignored) {}
                            log("  [watch] isAuthenticated() 原值 = " + orig);
                            if (AUTH_IN_PROGRESS) {
                                p.setResult(Boolean.TRUE);
                                log("  [watch] isAuthenticated() -> true (登录中)");
                            }
                        }
                    });
                    log("  ~ isAuthenticated 条件放行已装");
                } catch (Throwable t) { log("  - isAuthenticated: " + t); }
            } else if (mn.equals("authorizationStatus") && rt == Integer.TYPE) {
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            Object orig = null;
                            try { orig = XposedBridge.invokeOriginalMethod(m, p.thisObject, p.args); }
                            catch (Throwable ignored) {}
                            log("  [watch] authorizationStatus() 原值 = " + orig);
                            if (AUTH_IN_PROGRESS) {
                                p.setResult(Integer.valueOf(5));
                                log("  [watch] authorizationStatus() -> 5 (登录中)");
                            }
                        }
                    });
                    log("  ~ authorizationStatus 条件放行已装");
                } catch (Throwable t) { log("  - authorizationStatus: " + t); }
            }
        }
    }

    private static void watchBool(Class<?> c, String name) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name) || m.getReturnType() != Boolean.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        log("  [watch] " + name + "() = " + p.getResult());
                    }
                });
                log("  ~ watch " + name);
            } catch (Throwable t) { log("  - watch " + name + ": " + t); }
        }
    }

    private static void watchInt(Class<?> c, String name) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name) || m.getReturnType() != Integer.TYPE) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        log("  [watch] " + name + "() = " + p.getResult());
                    }
                });
                log("  ~ watch " + name);
            } catch (Throwable t) { log("  - watch " + name + ": " + t); }
        }
    }

    private static void hookValidate(Class<?> c) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals("validate")) continue;
            if (m.getReturnType() != String.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam p) {
                        AUTH_IN_PROGRESS = true;
                        log("  [validate] -> FAKE_OK (AUTH_IN_PROGRESS=true)");
                        return FAKE_OK;
                    }
                });
                log("  + validate(..) -> FAKE_OK");
            } catch (Throwable t) {
                log("  - validate: " + t);
            }
        }
    }

    private static void hookLogin(Class<?> c) {
        Class<?> rc;
        try {
            rc = XposedHelpers.findClass(
                    "com.toolbox.assistant.auth.AuthResult", c.getClassLoader());
        } catch (Throwable t) {
            log("  - AuthResult not found: " + t);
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
                            return XposedHelpers.newInstance(resultCls, Boolean.TRUE, "");
                        } catch (Throwable t) {
                            return null;
                        }
                    }
                });
                log("  + login() -> AuthResult(true)");
            } catch (Throwable t) {
                log("  - login: " + t);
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
                log("  - " + name + ": " + t);
            }
        }
    }
}
