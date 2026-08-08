# QQ邮箱取消内置浏览器（LSPosed 模块）

**拦截内置浏览器，邮件正文里的链接直接用外部默认浏览器打开。**

适用于 QQ 邮箱 Android 版（`com.tencent.androidqqmail`，已在 7.1.7 上验证）。安装后在邮件正文里点击 http/https 链接时，不再启动 QQ 邮箱的内置浏览器（腾讯 XWeb 内核的 `WebViewExplorer`），而是直接交给系统默认浏览器；从浏览器返回即回到邮件正文。

## 功能特点

- 点链接直接进外部浏览器，内置浏览器窗口完全不出现
- 复用 QQ 邮箱自家 `openBrowser()` 的"记住默认浏览器"逻辑（SharedPreferences `spread/url`），没有记忆时弹系统选择器
- `tel:` / `mailto:` / `intent:` 等特殊协议不受影响
- `mail.qq.com` / `exmail.qq.com` 等 QQ 邮箱自家功能页、登录流程不受影响
- 腾讯文档 / 微盘 / 卡片等专用预览页默认保持内置（可在源码改为全部外置）

## 工作原理（三层拦截）

邮件正文点链接的链路是：`ReadMailFragment` 构造指向 `WebViewExplorer` 的 Intent → `startActivity` → 内置浏览器启动加载。本模块按链接生命周期从早到晚拦三层：

| 层 | Hook 点 | 作用 |
|----|---------|------|
| 0（主拦截） | `ContextWrapper`/`Activity` 的 `startActivity` / `startActivityForResult` | 启动内置浏览器的 Intent 发出前劫持：外链就地改发外部浏览器，取消原启动 |
| 1（兜底） | `WebViewExplorer$BaseWebViewClient.shouldSafeOverrideUrlLoading` | 内置浏览器内点外链也外置，并 `finish()` 宿主 |
| 2（双保险） | `WebViewExplorer.initDataSource` | 绕过第 0 层的启动路径在 Activity 创建早期再拦一次 |

外置派发按 `openBrowser()` 的 smali 逻辑实现：`ACTION_VIEW` + `queryIntentActivities(MATCH_DEFAULT_ONLY)` + 记忆包名匹配 + `Intent.createChooser` 兜底。

## 安装与使用

1. 手机已 root 并安装 [LSPosed](https://github.com/LSPosed/LSPosed)
2. 安装 [Releases](../../releases) 里的 APK
3. LSPosed 管理器中启用本模块，作用域勾选 **QQ邮箱**
4. 强制停止 QQ 邮箱后重新打开
5. 打开邮件点链接即可；首次若弹"选择浏览器"，选一个并点"始终"

## 附带模块：QQ邮箱禁用XWeb

`modules/QQMailNoXWeb`：把 `XWebGrayManager.shouldUseXWebCore()` / `shouldInitXWebCore()` 恒置 false，让 QQ 邮箱不再使用腾讯 XWeb 内核，所有内置网页回退到系统 WebView。它只做内核回退（弱化），不会把链接外置，可与主模块叠加使用。

## 从源码构建

不依赖 Gradle/Android Studio，用 JDK + Android build-tools 手动链构建：

```
aapt2 compile/link → javac --release 11 → d8 → 打包 → zipalign → apksigner
```

准备：

- JDK（`javac` / `java` / `keytool` 在 PATH）
- 下载并解压到 `<BUILD_ROOT>/sdk/`：
  - [build-tools 35.0.1](https://dl.google.com/android/repository/build-tools_r35.0.1_windows.zip)（解压目录改名为 `android-15`）
  - [platform 35](https://dl.google.com/android/repository/platform-35_r02.zip)（解压目录为 `android-35`）
- 下载 [XposedBridgeApi-82.jar](https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar) 放到 `<BUILD_ROOT>/`

构建（`BUILD_ROOT` 默认为仓库目录，可用环境变量 `QMBUILD_ROOT` 覆盖）：

```bash
python -X utf8 build/build_modules.py
```

产物在 `dist/`。签名库首次构建时自动生成（`module.keystore`）。

> 注意：Windows 下 `BUILD_ROOT` 必须是纯 ASCII 路径，aapt2 不支持中文路径。

## 目录结构

```
modules/QQMailExternalLink/   主模块（QQ邮箱取消内置浏览器）
modules/QQMailNoXWeb/         附带模块（禁用 XWeb 内核）
build/build_modules.py        构建脚本
```

## 免责声明

本项目仅用于个人学习与研究，请遵守相关软件的服务条款与所在地区法律法规。QQ 邮箱是腾讯公司的产品，本项目与腾讯无任何关联。
