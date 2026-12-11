package com.tb.unlock;

import android.app.Application;
import android.content.Context;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 工具盒子（com.toolbox.assistant）卡密绕过
 *
 * 打掉四道闸门：
 *   1. auth/CardAuthBridge.canEnableModules()Z        ← 主闸门（native 实现）
 *   2. auth/CardAuthBridge.isAuthenticated()Z
 *   3. nativebridge/DirectNativeModuleGateway.hasAuthorization()Z
 *   4. nativebridge/DirectNativeModuleGateway.requestModuleEnablePermission()Z
 *
 * 另外把 UI 登录态、核心就绪态、模块开关写回都放行，避免"能开但颜色是灰的"。
 *
 * 作用域：com.toolbox.assistant 与 com.netease.x19（模块类会被 LSPosed 注入到游戏进程里）
 * 安全开关：存在 /sdcard/ToolboxUnlock.off 时不打任何 hook
 */
public class UnlockEntry implements IXposedHookLoadPackage {

    private static final String TAG = "ToolboxUnlock";
    private static final String PKG_MODULE = "com.toolbox.assistant";
    private static final String PKG_GAME = "com.netease.x19";
    private static final String KILL_SWITCH = "/sdcard/ToolboxUnlock.off";
    /** 逆向确认：authorizationStatus() 返回 5 表示已授权（DirectNativeModuleGateway.hasAuthorization 里 cmp #5） */
    private static final int AUTHORIZED_STATUS = 5;

    private static boolean killed = false;
    private static boolean inited = false;

    private static final String C_BRIDGE = "com.toolbox.assistant.auth.CardAuthBridge";
    private static final String C_GATEWAY = "com.toolbox.assistant.nativebridge.DirectNativeModuleGateway";
    private static final String C_NATIVE = "com.toolbox.assistant.nativebridge.NativeModuleBridge";
    private static final String C_AUTH_REPO = "com.toolbox.assistant.auth.AuthRepository";
    private static final String C_AUTHER = "com.toolbox.assistant.auth.CardAuthenticator";
    private static final String C_MODCALL = "com.toolbox.assistant.ui.module.ModulesCall";

    private static void log(String s) {
        XposedBridge.log("[" + TAG + "] " + s);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        final String pkg = lpparam.packageName;
        if (!PKG_MODULE.equals(pkg) && !PKG_GAME.equals(pkg)) return;

        killed = new File(KILL_SWITCH).exists();
        if (killed) {
            log("kill switch found, skip: " + pkg);
            return;
        }

        log("loaded in " + pkg + " process=" + lpparam.processName + " startsWith=" + inited);

        // 类加载器：模块自己的进程直接用 lpparam.classLoader；
        // 游戏进程里模块的类由 LSPosed 的注入 classloader 提供，同一个引用即可。
        final ClassLoader cl = lpparam.classLoader;

        hookBool(cl, C_BRIDGE, "canEnableModules");
        hookBool(cl, C_BRIDGE, "isAuthenticated");
        hookBool(cl, C_GATEWAY, "hasAuthorization");
        hookBool(cl, C_GATEWAY, "requestModuleEnablePermission");
        hookBool(cl, C_AUTH_REPO, "isLoggedIn");
        hookBool(cl, C_AUTHER, "isLoggedIn");
        hookBool(cl, C_NATIVE, "isCoreReady");

        hookInitializeRuntime(cl);
        hookSetModuleEnabled(cl, C_NATIVE, "setModuleEnabled");
        hookSetModuleEnabled(cl, C_MODCALL, "setModuleEnabled");
        hookSetModuleEnabled(cl, C_MODCALL, "setModuleEnabledState");
        hookStatus(cl);

        // 兜底：Application.onCreate 之后再补一遍（有些类首次访问才加载）
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (inited) return;
                    inited = true;
                    rehook(cl, pkg);
                }
            });
        } catch (Throwable t) {
            log("Application hook failed: " + t);
        }
    }

    private void rehook(ClassLoader cl, String pkg) {
        log("late pass in " + pkg);
        hookBool(cl, C_BRIDGE, "canEnableModules");
        hookBool(cl, C_GATEWAY, "hasAuthorization");
        hookSetModuleEnabled(cl, C_NATIVE, "setModuleEnabled");
    }

    // ---------------------------------------------------------------- hooks

    /** 让返回 boolean 的闸门恒为 true；native 方法同样可以被 Xposed 替换实现。 */
    private void hookBool(ClassLoader cl, String className, String methodName) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(className, cl);
            if (c == null) return;
            List<Method> hits = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                if (m.getReturnType() != boolean.class) continue;
                hits.add(m);
            }
            if (hits.isEmpty()) return;
            for (final Method m : hits) {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam param) {
                        return Boolean.TRUE;
                    }
                });
                log("hook " + className + "." + methodName + m.getParameterTypes().length + " -> true"
                        + (Modifier.isNative(m.getModifiers()) ? " (native)" : ""));
            }
        } catch (Throwable t) {
            log("hook " + className + "." + methodName + " failed: " + t);
        }
    }

    /** initializeRuntime(Context)Z → true，避免"运行时就绪"判断拦住面板 */
    private void hookInitializeRuntime(ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(C_BRIDGE, cl);
            if (c == null) return;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("initializeRuntime")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam param) {
                        return Boolean.TRUE;
                    }
                });
                log("hook initializeRuntime -> true");
            }
        } catch (Throwable t) {
            log("hook initializeRuntime failed: " + t);
        }
    }

    /** 模块开关的写入：把 enable 参数强行为 true，并返回成功 */
    private void hookSetModuleEnabled(ClassLoader cl, String className, String methodName) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(className, cl);
            if (c == null) return;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || !pt[1].equals(boolean.class)) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        param.args[1] = Boolean.TRUE;
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (param.getResult() instanceof Boolean && !((Boolean) param.getResult())) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                });
                log("hook " + className + "." + methodName + "(String,boolean) -> force true");
            }
        } catch (Throwable t) {
            log("hook " + className + "." + methodName + " failed: " + t);
        }
    }

    /** authorizationStatus()I：只记录不改，避免把"已授权"的语义猜错 */
    private void hookStatus(ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(C_BRIDGE, cl);
            if (c == null) return;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("authorizationStatus")) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        log("authorizationStatus() 原本 = " + param.getResult());
                        param.setResult(AUTHORIZED_STATUS);
                    }
                });
                log("hook authorizationStatus() -> " + AUTHORIZED_STATUS);
            }
        } catch (Throwable t) {
            log("watch authorizationStatus failed: " + t);
        }
    }
}
