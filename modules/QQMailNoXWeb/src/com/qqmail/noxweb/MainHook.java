package com.qqmail.noxweb;

import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 方案 C：关闭 QQ 邮箱的 XWeb（X5 继任者）灰度开关，
 * 强制回退到系统 WebView 承载所有内置网页。
 *
 * hook 点：
 *   com.tencent.qqmail.view.webview.XWebGrayManager.shouldUseXWebCore()Z  -> false
 *   com.tencent.qqmail.view.webview.XWebGrayManager.shouldInitXWebCore()Z -> false
 *
 * 注意：本模块只做“弱化/回退系统内核”，不会把链接外置到系统浏览器；
 * 需要外置链接请配合“QQ邮箱链接外置”（方案 A）模块使用。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "QMNoXWeb";
    private static final String TARGET_PKG = "com.tencent.androidqqmail";
    private static final String GRAY_MANAGER = "com.tencent.qqmail.view.webview.XWebGrayManager";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) return;

        Class<?> gray = XposedHelpers.findClassIfExists(GRAY_MANAGER, lpparam.classLoader);
        if (gray == null) {
            XposedBridge.log(TAG + ": " + GRAY_MANAGER + " not found");
            return;
        }

        XC_MethodReplacement forceFalse = new XC_MethodReplacement() {
            @Override
            protected Object replaceHookedMethod(MethodHookParam param) {
                XposedBridge.log(TAG + ": " + param.method.getName() + "() forced to false");
                return Boolean.FALSE;
            }
        };

        int n = 0;
        Set<?> a = XposedBridge.hookAllMethods(gray, "shouldUseXWebCore", forceFalse);
        Set<?> b = XposedBridge.hookAllMethods(gray, "shouldInitXWebCore", forceFalse);
        n += a.size() + b.size();

        XposedBridge.log(TAG + ": hooked " + n + " XWebGrayManager methods (xweb disabled)");
    }
}
