package com.acfan.purify;

import android.app.Application;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** LSPosed module entry point. */
public class HookEntry implements IXposedHookLoadPackage {

    public static final String PKG = "com.ouzwwb.ryftvrrc";
    public static volatile boolean enabled = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!PKG.equals(lpparam.packageName)) {
            return;
        }
        enabled = true;

        hookRootBeer(lpparam.classLoader);
        hookApplication(lpparam.classLoader);
    }

    private void hookRootBeer(ClassLoader cl) {
        try {
            Class<?> nativeCls = XposedHelpers.findClassIfExists("com.scottyab.rootbeer.RootBeerNative", cl);
            if (nativeCls != null) {
                XposedHelpers.findAndHookMethod(nativeCls, "checkForRoot",
                        XC_MethodReplacement.returnConstant(0));
                XposedHelpers.findAndHookMethod(nativeCls, "setLogDebugMessages", boolean.class,
                        XC_MethodReplacement.returnConstant(null));
            }
            Class<?> rootBeerCls = XposedHelpers.findClassIfExists("com.scottyab.rootbeer.RootBeer", cl);
            if (rootBeerCls != null) {
                XposedHelpers.findAndHookMethod(rootBeerCls, "isRooted",
                        XC_MethodReplacement.returnConstant(false));
                XposedHelpers.findAndHookMethod(rootBeerCls, "isRootedWithBusyBoxCheck",
                        XC_MethodReplacement.returnConstant(false));
            }
        } catch (Throwable ignored) {
        }
    }

    private void hookApplication(ClassLoader cl) {
        try {
            Class<?> appCls = XposedHelpers.findClass("android.app.Application", cl);
            XposedHelpers.findAndHookMethod(appCls, "attach", android.content.Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Application app = (Application) param.thisObject;
                            NativeBridge.init(app, 0x0f);
                            VideoDownloadUi.install(app);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }
}
