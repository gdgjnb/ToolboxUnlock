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

/** v54: validate 返回完整结构的伪造 payload */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String KILL = "/sdcard/ToolboxUnlock.off";
    private static final String BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String FAKE_OK = "{\"version\":2,\"kid\":\"78356d51d46c4102\",\"product\":\"walking\",\"appid\":\"APP_1791349327908\",\"device\":\"aab708d5959fd10c\",\"nonce\":\"a9fea71dd03268d10b805db90bd50baefca0dbb7dcd99beb34c4ee735863\",\"issued_at\":1797073910,\"expires_at\":4102444800,\"session_id\":\"2b2f64f342b4b263dca0cf8742fd606b\",\"success\":true,\"message\":\"[LMH]Logined\",\"error_code\":\"OK\",\"card_id\":645,\"card_expire_time\":\"2099-12-31 23:59:59\",\"app_info\":{\"name\":\"CS\",\"version\":\"1.0.0\"},\"duration_type\":\"months\",\"duration_value\":1}";

    private static volatile boolean done = false;
    private static Method FIND_LOADED;
    private static final Set<ClassLoader> SEEN = new HashSet<ClassLoader>();

    private static void log(String s) { XposedBridge.log("[" + TAG + "] " + s); }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        String pkg = lp.packageName;
        if (!"com.netease.x19".equals(pkg) && !"com.toolbox.assistant".equals(pkg)) return;
        if (new File(KILL).exists()) { log("kill switch"); return; }
        log("v54 loaded in " + pkg);
        try {
            FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
            FIND_LOADED.setAccessible(true);
        } catch (Throwable t) { log("findLoadedClass fail"); return; }

        XC_MethodHook cap = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length > 0) grab(p.args[0]);
                grab(p.thisObject);
            }
        };
        try {
            XposedBridge.hookAllMethods(android.os.Handler.class, "post", cap);
            log("capture ok");
        } catch (Throwable t) { log("capture fail " + t); }
    }

    private static void grab(Object o) {
        if (o == null || done) return;
        try {
            ClassLoader l = o.getClass().getClassLoader();
            if (l == null || l == UnlockEntry.class.getClassLoader()) return;
            synchronized (SEEN) { SEEN.add(l); }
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
            if (!m.getName().equals("validate") || m.getReturnType() != String.class) continue;
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam p) {
                        log("validate -> FULL_FAKE");
                        return FAKE_OK;
                    }
                });
                log("validate hooked");
            } catch (Throwable t) { log("hook fail"); }
        }
    }
}
