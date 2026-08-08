package com.qqmail.extlink;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;

import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 方案 A (v1.1)：QQ 邮箱里的 http(s) 链接直接用外部默认浏览器打开。
 *
 * 三层拦截（按链接生命周期从早到晚）：
 *
 *  0) ContextWrapper / Activity 的 startActivity(Intent[, Bundle])、
 *     startActivityForResult(...)
 *     —— 邮件正文点链接最终都是构造一个指向 WebViewExplorer 的 Intent 再 startActivity。
 *        在这里直接劫持：外链就地改发外部浏览器，内置浏览器 Activity 根本不启动，
 *        从浏览器返回即回到邮件正文（v1.0 的"先闪内置再跳外置/返回白屏"问题由此解决）。
 *
 *  1) WebViewExplorer$BaseWebViewClient.shouldSafeOverrideUrlLoading(IWebView, String)
 *     —— 兜底：内置浏览器（因 QQ 自家功能页等合法原因存在时）内部点击外链也外置，
 *        并 finish() 宿主，返回不会残留白屏壳。
 *
 *  2) WebViewExplorer.initDataSource()
 *     —— 双保险：若有绕过第 0 层的启动路径，Activity 创建早期再拦一次并 finish()。
 *
 * 外置派发逻辑复刻 QQ 自家 openBrowser() 的 smali：
 * ACTION_VIEW + queryIntentActivities(MATCH_DEFAULT_ONLY)
 * + SharedPreferences("spread")/"url" 记忆的默认浏览器 + Intent.createChooser 兜底。
 *
 * 不碰：tel:/mailto:/intent: 等协议；mail.qq.com / exmail.qq.com 自家域名
 * （与 WebViewExplorer.S() 同规则）；登录流程（is_from_login）；
 * 腾讯文档 / 卡片等专用预览页（除非 HOOK_ALL_EXPLORERS=true）。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "QMExtLink";
    private static final String TARGET_PKG = "com.tencent.androidqqmail";

    private static final String EXPLORER =
            "com.tencent.qqmail.activity.webviewexplorer.WebViewExplorer";
    private static final String BASE_CLIENT = EXPLORER + "$BaseWebViewClient";

    /** 默认拦截启动的内置浏览器 Activity（邮件正文普通链接走前两个）。 */
    private static final String[] BASE_EXPLORERS = {
            EXPLORER,
            "com.tencent.qqmail.activity.webviewexplorer.SimpleWebViewExplorer",
            "com.tencent.qqmail.activity.webviewexplorer.SubscribeWebViewExplorer",
            "com.tencent.qqmail.activity.webviewexplorer.PopularizeWebViewExplorer",
    };

    /** HOOK_ALL_EXPLORERS=true 时追加的专用预览页。 */
    private static final String[] EXTRA_EXPLORERS = {
            "com.tencent.qqmail.activity.webviewexplorer.CardWebViewExplorer",
            "com.tencent.qqmail.activity.webviewexplorer.WedriveWebviewExplorer",
            "com.tencent.qqmail.activity.webviewexplorer.WereadWebviewExplorer",
            "com.tencent.qqmail.activity.webviewexplorer.TimeCapsuleWebviewExplorer",
    };

    /**
     * true  = 连腾讯文档/微盘/卡片等专用预览页也外置；
     * false = 专用预览页保持内置，只外置普通链接。
     */
    private static final boolean HOOK_ALL_EXPLORERS = false;

    private static final Pattern HTTP = Pattern.compile("^https?://.+", Pattern.CASE_INSENSITIVE);

    private static ClassLoader sClassLoader;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) return;
        sClassLoader = lpparam.classLoader;

        int ok = 0;
        try {
            if (hookLaunchPoints()) ok++;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook layer-0 failed: " + t);
        }
        try {
            if (hookShouldSafeOverride()) ok++;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook layer-1 failed: " + t);
        }
        try {
            if (hookInitDataSource()) ok++;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook layer-2 failed: " + t);
        }
        XposedBridge.log(TAG + ": v1.1 layers up=" + ok + "/3 pkg=" + lpparam.packageName
                + " process=" + lpparam.processName);
    }

    // ------------------------------------------------------------------
    // 第 0 层：startActivity 劫持 —— 内置浏览器根本不启动
    // ------------------------------------------------------------------

    private final XC_MethodHook launchInterceptor = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            try {
                if (param.args == null || param.args.length == 0) return;
                if (!(param.args[0] instanceof Intent)) return;
                Intent intent = (Intent) param.args[0];
                ComponentName comp = intent.getComponent();
                if (comp == null) return;
                if (!isExplorerClass(comp.getClassName())) return;
                try {
                    if (intent.getBooleanExtra("is_from_login", false)) return; // 登录流程不碰
                } catch (Throwable ignored) {
                }
                String url = extractExplorerUrl(intent);
                if (url == null || !HTTP.matcher(url).matches()) return;
                if (isQQMailDomain(url)) return; // QQ 邮箱自家功能页保持内置
                if (!(param.thisObject instanceof Context)) return;
                if (dispatchExternal((Context) param.thisObject, url)) {
                    param.setResult(null); // 取消内置浏览器的启动（void 方法置结果即跳过原实现）
                    XposedBridge.log(TAG + ": layer-0 intercept -> external: " + url);
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": layer-0 error: " + t);
            }
        }
    };

    private boolean hookLaunchPoints() {
        int n = 0;
        Class<?> cw = XposedHelpers.findClassIfExists("android.content.ContextWrapper", sClassLoader);
        Class<?> act = XposedHelpers.findClassIfExists("android.app.Activity", sClassLoader);
        if (cw != null) {
            n += XposedBridge.hookAllMethods(cw, "startActivity", launchInterceptor).size();
        }
        if (act != null) {
            n += XposedBridge.hookAllMethods(act, "startActivity", launchInterceptor).size();
            n += XposedBridge.hookAllMethods(act, "startActivityForResult", launchInterceptor).size();
        }
        XposedBridge.log(TAG + ": layer-0 hooked startActivity variants x" + n);
        return n > 0;
    }

    /** Intent 里的目标 URL：extra "url" / "arg_url"，以及 safeCheckParams 的 "url" 覆盖项。 */
    private static String extractExplorerUrl(Intent intent) {
        String url = null;
        try {
            url = intent.getStringExtra("url");
        } catch (Throwable ignored) {
        }
        if (url == null) {
            try {
                url = intent.getStringExtra("arg_url");
            } catch (Throwable ignored) {
            }
        }
        try {
            Serializable s = intent.getSerializableExtra("arg_safe_check_params");
            if (s instanceof HashMap) {
                Object u = ((HashMap<?, ?>) s).get("url");
                if (u instanceof String && ((String) u).length() > 0) {
                    url = (String) u;
                }
            }
        } catch (Throwable ignored) {
        }
        return url;
    }

    private static boolean isExplorerClass(String cls) {
        if (cls == null) return false;
        for (String c : BASE_EXPLORERS) {
            if (c.equals(cls)) return true;
        }
        if (HOOK_ALL_EXPLORERS) {
            for (String c : EXTRA_EXPLORERS) {
                if (c.equals(cls)) return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 第 1 层：shouldSafeOverrideUrlLoading —— 内置浏览器内部跳转兜底
    // ------------------------------------------------------------------
    private boolean hookShouldSafeOverride() {
        Class<?> clientClass = XposedHelpers.findClassIfExists(BASE_CLIENT, sClassLoader);
        if (clientClass == null) {
            XposedBridge.log(TAG + ": " + BASE_CLIENT + " not found");
            return false;
        }
        int n = 0;
        for (Method m : clientClass.getDeclaredMethods()) {
            if (!"shouldSafeOverrideUrlLoading".equals(m.getName())) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String url = extractUrlFromArgs(param.args);
                        if (url == null || !HTTP.matcher(url).matches()) return; // tel:/intent: 等不碰
                        if (isQQMailDomain(url)) return; // 内部页面跳转保持内置（cookie 流程不破坏）
                        Object host = getHost(param.thisObject);
                        if (!(host instanceof Activity)) return;
                        Activity act = (Activity) host;
                        if (act.isFinishing()) return;
                        if (openExternalViaHost(act, url)) {
                            param.setResult(Boolean.TRUE); // 阻止 XWeb 内部加载
                            try {
                                act.finish(); // 不留白屏壳：返回直接回到邮件正文
                            } catch (Throwable ignored) {
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + ": layer-1 error: " + t);
                    }
                }
            });
            n++;
        }
        XposedBridge.log(TAG + ": layer-1 hooked shouldSafeOverrideUrlLoading x" + n);
        return n > 0;
    }

    // ------------------------------------------------------------------
    // 第 2 层：initDataSource —— 双保险
    // ------------------------------------------------------------------
    private boolean hookInitDataSource() {
        boolean any = false;
        String[] targets = HOOK_ALL_EXPLORERS
                ? concat(BASE_EXPLORERS, EXTRA_EXPLORERS)
                : BASE_EXPLORERS;
        for (String cn : targets) {
            any |= hookOneInitDataSource(cn);
        }
        return any;
    }

    private boolean hookOneInitDataSource(String className) {
        Class<?> c = XposedHelpers.findClassIfExists(className, sClassLoader);
        if (c == null) return false;
        Method m;
        try {
            m = c.getDeclaredMethod("initDataSource");
        } catch (NoSuchMethodException e) {
            return false; // 未覆写，父类 hook 已覆盖
        }
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Activity act = (Activity) param.thisObject;
                    if (act.isFinishing()) return;
                    try {
                        if (Boolean.TRUE.equals(XposedHelpers.getBooleanField(act, "isFromLogin"))) return;
                    } catch (Throwable ignored) {
                    }
                    String url;
                    try {
                        url = (String) XposedHelpers.getObjectField(act, "url");
                    } catch (Throwable t) {
                        return;
                    }
                    if (url == null || !HTTP.matcher(url).matches()) return;
                    if (isQQMailDomain(url)) return;
                    if (openExternalViaHost(act, url)) {
                        act.finish();
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": layer-2 error: " + t);
                }
            }
        });
        XposedBridge.log(TAG + ": layer-2 hooked " + className + ".initDataSource");
        return true;
    }

    // ------------------------------------------------------------------
    // 外置派发
    // ------------------------------------------------------------------

    /**
     * 有宿主 Activity 时（第 1/2 层）：优先复用 QQ 自家 openBrowser()，
     * 先把宿主 url / safeCheckParams["url"] 换成点击的链接，保证打开的就是目标链接。
     */
    private static boolean openExternalViaHost(Activity host, String url) {
        if (qqReleaseGateOpen()) {
            try {
                try {
                    XposedHelpers.setObjectField(host, "url", url);
                } catch (Throwable ignored) {
                }
                try {
                    Object scp = XposedHelpers.getObjectField(host, "safeCheckParams");
                    if (scp instanceof HashMap && ((HashMap<?, ?>) scp).containsKey("url")) {
                        @SuppressWarnings("unchecked")
                        HashMap<String, Object> map = (HashMap<String, Object>) scp;
                        map.put("url", url);
                    }
                } catch (Throwable ignored) {
                }
                Method ob = findMethod(host.getClass(), "openBrowser");
                if (ob != null) {
                    ob.setAccessible(true);
                    ob.invoke(host);
                    XposedBridge.log(TAG + ": external via openBrowser(): " + url);
                    return true;
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": openBrowser() failed, fallback: " + t);
            }
        }
        return dispatchExternal(host, url);
    }

    /** 复刻 openBrowser() 的派发逻辑：单浏览器直开 / 记忆包名 / createChooser。 */
    private static boolean dispatchExternal(Context ctx, String url) {
        try {
            boolean needNewTask = !(ctx instanceof Activity);
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            if (needNewTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            String remembered = "";
            try {
                SharedPreferences sp = ctx.getSharedPreferences("spread", 0);
                remembered = sp.getString("url", "");
            } catch (Throwable ignored) {
            }

            PackageManager pm = ctx.getPackageManager();
            List<ResolveInfo> list =
                    pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (list == null || list.isEmpty()) {
                Intent chooser = Intent.createChooser(intent, null);
                if (needNewTask) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(chooser);
                XposedBridge.log(TAG + ": external via chooser(no-resolve): " + url);
                return true;
            }
            if (list.size() == 1) {
                ResolveInfo ri = list.get(0);
                intent.setComponent(new ComponentName(
                        ri.activityInfo.packageName, ri.activityInfo.name));
                ctx.startActivity(intent);
                XposedBridge.log(TAG + ": external direct open by "
                        + ri.activityInfo.packageName + ": " + url);
                return true;
            }
            if (remembered != null && remembered.length() > 0) {
                for (ResolveInfo ri : list) {
                    if (ri.activityInfo.packageName.contains(remembered)) {
                        intent.setComponent(new ComponentName(
                                ri.activityInfo.packageName, ri.activityInfo.name));
                        ctx.startActivity(intent);
                        XposedBridge.log(TAG + ": external default open by "
                                + ri.activityInfo.packageName + ": " + url);
                        return true;
                    }
                }
            }
            Intent chooser = Intent.createChooser(intent, null);
            if (needNewTask) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(chooser);
            XposedBridge.log(TAG + ": external via chooser: " + url);
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": dispatchExternal failed: " + t);
            return false;
        }
    }

    /** openBrowser() 里的环境闸 Lsr.u()/Lsr.q()：任一为 true 则 openBrowser() 空转。 */
    private static boolean qqReleaseGateOpen() {
        try {
            Class<?> lsr = Class.forName("sr", false, sClassLoader);
            Method u = lsr.getDeclaredMethod("u");
            Method q = lsr.getDeclaredMethod("q");
            u.setAccessible(true);
            q.setAccessible(true);
            boolean bu = Boolean.TRUE.equals(u.invoke(null));
            boolean bq = Boolean.TRUE.equals(q.invoke(null));
            return !(bu || bq);
        } catch (Throwable t) {
            return true; // 找不到就当作放行
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static String extractUrlFromArgs(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof String) return (String) a;
        }
        for (Object a : args) {
            if (a == null) continue;
            try {
                Method gm = a.getClass().getMethod("getUrl");
                Object u = gm.invoke(a);
                if (u != null) return u.toString();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 内部类的宿主 Activity：沿继承链找合成字段 this$0。 */
    private static Object getHost(Object inner) {
        Class<?> c = inner.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField("this$0");
                f.setAccessible(true);
                return f.get(inner);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... params) {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /** 与 WebViewExplorer.S(String) 相同：host 以 mail.qq.com / exmail.qq.com 结尾视为自家域名。 */
    private static boolean isQQMailDomain(String url) {
        try {
            String host = new URL(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.endsWith("mail.qq.com") || host.endsWith("exmail.qq.com");
        } catch (Throwable t) {
            return false;
        }
    }

    private static String[] concat(String[] a, String[] b) {
        String[] r = new String[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
