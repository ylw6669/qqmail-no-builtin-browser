#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Manual lightweight build for the LSPosed modules (no Gradle needed).

Requirements:
  - JDK (javac/java/keytool) in PATH
  - Android SDK pieces placed under <BUILD_ROOT>/sdk :
        sdk/android-15/   -> build-tools 35.0.1 (aapt2, d8, zipalign, apksigner)
        sdk/android-35/   -> platform 35 (android.jar)
    (download: https://dl.google.com/android/repository/build-tools_r35.0.1_windows.zip
               https://dl.google.com/android/repository/platform-35_r02.zip)
  - XposedBridgeApi-82.jar at <BUILD_ROOT>/XposedBridgeApi-82.jar
    (download: https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar)

BUILD_ROOT defaults to this repo's directory; override with env QMBUILD_ROOT.
NOTE (Windows): keep BUILD_ROOT ASCII-only, aapt2 chokes on CJK paths.

Pipeline per module:
  aapt2 compile -> aapt2 link (base.apk + R.java)
  javac --release 11 (against android.jar + XposedBridgeApi-82, compileOnly)
  d8 -> classes.dex
  append classes.dex + assets/xposed_init to base.apk
  zipalign -> apksigner sign -> verify
"""
import os
import shutil
import subprocess
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
BUILD_ROOT = Path(os.environ.get("QMBUILD_ROOT", str(REPO_ROOT)))
BT = BUILD_ROOT / "sdk" / "android-15"          # build-tools 35.0.1
PLATFORM_JAR = BUILD_ROOT / "sdk" / "android-35" / "android.jar"
API_JAR = BUILD_ROOT / "XposedBridgeApi-82.jar"
MODULES = REPO_ROOT / "modules"
DIST = REPO_ROOT / "dist"
KS = BUILD_ROOT / "module.keystore"
KS_PASS = os.environ.get("QMKS_PASS", "qqmail123")
KS_ALIAS = "qmmod"

IS_WIN = os.name == "nt"
AAPT2 = BT / ("aapt2.exe" if IS_WIN else "aapt2")
ZIPALIGN = BT / ("zipalign.exe" if IS_WIN else "zipalign")
D8_JAR = BT / "lib" / "d8.jar"
APKSIGNER_JAR = BT / "lib" / "apksigner.jar"


def run(cmd, **kw):
    print("  $", " ".join(str(c) for c in cmd))
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    r = subprocess.run([str(c) for c in cmd], capture_output=True,
                       text=True, encoding="utf-8", errors="replace", env=env, **kw)
    if r.returncode != 0:
        print("--- stdout ---")
        print(r.stdout)
        print("--- stderr ---")
        print(r.stderr)
        raise SystemExit(f"command failed: {cmd[0]}")
    if r.stdout.strip():
        print(r.stdout.strip()[:800])
    if r.stderr.strip():
        print("(stderr)", r.stderr.strip()[:800])
    return r


def build_module(src_dir: Path, out_name: str):
    print(f"\n===== BUILD {src_dir.name} -> {out_name} =====")
    out = src_dir / "build"
    if out.exists():
        shutil.rmtree(out)
    (out / "classes").mkdir(parents=True)
    (out / "gen").mkdir(parents=True)
    (out / "dex").mkdir(parents=True)

    # 1. aapt2 compile resources
    run([AAPT2, "compile", "--dir", src_dir / "res", "-o", out / "res.zip"])

    # 2. aapt2 link -> base.apk + R.java
    run([AAPT2, "link", "-o", out / "base.apk",
         "-I", PLATFORM_JAR,
         "--manifest", src_dir / "AndroidManifest.xml",
         "--min-sdk-version", "24",
         "--target-sdk-version", "34",
         "--java", out / "gen",
         out / "res.zip"])

    # 3. javac
    sources = [p for p in src_dir.rglob("*.java") if "build" not in p.parts]
    sources += [p for p in (out / "gen").rglob("*.java")]
    cp_sep = ";" if IS_WIN else ":"
    run(["javac", "--release", "11", "-encoding", "UTF-8",
         "-classpath", f"{PLATFORM_JAR}{cp_sep}{API_JAR}",
         "-d", out / "classes", *sources])

    # 4. d8 -> dex
    class_files = [p for p in (out / "classes").rglob("*.class")]
    run(["java", "-cp", D8_JAR, "com.android.tools.r8.D8",
         "--release", "--min-api", "24",
         "--lib", PLATFORM_JAR,
         "--output", out / "dex", *class_files])

    # 5. assemble unsigned apk = base.apk + classes.dex + assets/xposed_init
    unsigned = out / "unsigned.apk"
    shutil.copyfile(out / "base.apk", unsigned)
    with zipfile.ZipFile(unsigned, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(out / "dex" / "classes.dex", "classes.dex")
        z.write(src_dir / "assets" / "xposed_init", "assets/xposed_init")

    # 6. zipalign
    aligned = out / "aligned.apk"
    run([ZIPALIGN, "-f", "-p", "4", unsigned, aligned])

    # 7. sign
    final = DIST / out_name
    run(["java", "-jar", APKSIGNER_JAR, "sign",
         "--ks", KS, "--ks-pass", f"pass:{KS_PASS}",
         "--ks-key-alias", KS_ALIAS, "--key-pass", f"pass:{KS_PASS}",
         "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
         "--out", final, aligned])

    # 8. verify
    run(["java", "-jar", APKSIGNER_JAR, "verify", "--print-certs", final])
    print(f"  OK -> {final}  ({final.stat().st_size} bytes)")


def main():
    DIST.mkdir(parents=True, exist_ok=True)
    if not KS.exists():
        run(["keytool", "-genkeypair", "-keystore", KS,
             "-alias", KS_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10950",
             "-storepass", KS_PASS, "-keypass", KS_PASS,
             "-dname", "CN=QQMail Module, O=Local, C=CN"])
    build_module(MODULES / "QQMailExternalLink", "QQMail-DisableBuiltinBrowser-v1.2.apk")
    build_module(MODULES / "QQMailNoXWeb", "QQMail-NoXWeb-C-v1.0.apk")
    print("\nALL DONE")


if __name__ == "__main__":
    main()
