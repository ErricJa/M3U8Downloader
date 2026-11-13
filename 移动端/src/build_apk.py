#!/usr/bin/env python
# -*- coding: utf-8 -*-
r"""
M3U8 批量下载器 · 安卓版   版本：V3   —— 一键构建脚本（免 Gradle / 免 Android Studio）

流程：
  复制源码到纯 ASCII 临时工作区（aapt2 / zipalign 原生 exe 不支持中文目录参数）
  → aapt2 compile → aapt2 link (AXML Manifest / resources.arsc / assets / R.java)
  → javac (android.jar as bootclasspath) → classes.jar
  → d8 (classes.dex) → 合入 APK → zipalign → apksigner v1/v2/v3 签名 → verify
  → 复制最终 APK 回交付目录

用法：
  python build_apk.py                      # 使用默认工具链目录
  python build_apk.py --sdk <工具链根目录>  # 自定义 JDK / platform / build-tools 位置

工具链目录结构（位于工作区，不污染交付目录）：
  <sdk>/jdk-17.0.21+9/bin/javac.exe
  <sdk>/android-35/android.jar
  <sdk>/android-14/aapt2.exe  zipalign.exe  lib/d8.jar  lib/apksigner.jar

产物：上级目录 M3U8Downloader_Android_V3.apk
"""
import argparse
import os
import shutil
import subprocess
import zipfile

VERSION = "V3"
APP_LABEL = "M3U8 批量下载器 · 安卓版"
HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_SDK = r"C:\Users\艾力克\WorkBuddy\2026-11-05-14-06-18\_sdk"
WORK = r"C:\Temp\m3u8dl_v1_build"          # 纯 ASCII：原生 aapt2 / zipalign 必需
KS_DIR = r"C:\Temp\m3u8dl_v1_keys"          # 跨版本持久签名密钥（V2+ 覆盖安装必须复用）
VERSION_CODE = 3                            # 每迭代一版 +1，保证可升级安装
KS_PASS = "m3u8dlv1"
KS_ALIAS = "m3u8dl"


def run(cmd, label=None):
    if label:
        print("[build] " + label)
    print("        " + " ".join(str(x) for x in cmd[:4]) + (" ..." if len(cmd) > 4 else ""))
    p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = p.stdout.decode("utf-8", "replace")
    if out.strip():
        for line in out.strip().splitlines()[:40]:
            print("        | " + line)
    if p.returncode != 0:
        raise SystemExit("[FAIL] " + (label or "command") + " 退出码 " + str(p.returncode))
    return out


def stage_sources():
    """把源码与 android.jar 复制到 ASCII 工作区（aapt2/zipalign 无法遍历中文目录）"""
    if os.path.isdir(WORK):
        shutil.rmtree(WORK)
    os.makedirs(WORK)
    for name in ("res", "assets", "java"):
        shutil.copytree(os.path.join(HERE, name), os.path.join(WORK, name))
    shutil.copy2(os.path.join(HERE, "AndroidManifest.xml"), os.path.join(WORK, "AndroidManifest.xml"))
    sdkjar = os.path.join(WORK, "android.jar")
    shutil.copy2(APK_JAR_SRC, sdkjar)
    return sdkjar


def main():
    global APK_JAR_SRC
    ap = argparse.ArgumentParser()
    ap.add_argument("--sdk", default=os.environ.get("ANDROID_BUILD_SDK", DEFAULT_SDK))
    args = ap.parse_args()
    sdk = os.path.abspath(args.sdk)

    jdk = os.path.join(sdk, "jdk-17.0.21+9", "bin")
    javac, java, keytool = (os.path.join(jdk, x) for x in ("javac.exe", "java.exe", "keytool.exe"))
    APK_JAR_SRC = os.path.join(sdk, "android-35", "android.jar")
    bt = os.path.join(sdk, "android-14")
    aapt2, zipalign = os.path.join(bt, "aapt2.exe"), os.path.join(bt, "zipalign.exe")
    d8jar = os.path.join(bt, "lib", "d8.jar")
    apksigner = os.path.join(bt, "lib", "apksigner.jar")

    for p in [javac, java, keytool, APK_JAR_SRC, aapt2, zipalign, d8jar, apksigner]:
        if not os.path.isfile(p):
            raise SystemExit("[FAIL] 缺少构建工具: " + p + "\n请用 --sdk 指定正确目录")

    print("=" * 68)
    print("  " + APP_LABEL + "  " + VERSION + "  ·  APK 构建")
    print("=" * 68)
    android_jar = stage_sources()
    print("[build] 0/8 ASCII 工作区: " + WORK)

    build = os.path.join(WORK, "build")
    for d in ("compiled", "gen", "classes", "dex"):
        os.makedirs(os.path.join(build, d))

    res = os.path.join(WORK, "res")
    assets = os.path.join(WORK, "assets")
    manifest = os.path.join(WORK, "AndroidManifest.xml")
    compiled = os.path.join(build, "compiled", "res.zip")
    gen = os.path.join(build, "gen")
    classes = os.path.join(build, "classes")
    dexdir = os.path.join(build, "dex")
    base_apk = os.path.join(build, "base.apk")
    raw_apk = os.path.join(build, "with_dex.apk")
    aligned = os.path.join(build, "aligned.apk")
    signed = os.path.join(build, "signed.apk")
    keystore = os.path.join(KS_DIR, "m3u8dl_v1.keystore")
    out_apk = os.path.abspath(os.path.join(HERE, "..", "M3U8Downloader_Android_" + VERSION + ".apk"))

    # 1) 资源编译
    run([aapt2, "compile", "--dir", res, "-o", compiled], "1/8 aapt2 compile 资源")

    # 2) 链接：生成 AXML Manifest / resources.arsc / assets / R.java
    run([aapt2, "link", "-o", base_apk, "-I", android_jar,
         "--manifest", manifest, "-A", assets, "--java", gen,
         "--min-sdk-version", "23", "--target-sdk-version", "34",
         "--version-code", str(VERSION_CODE), "--version-name", VERSION,
         "--auto-add-overlay", compiled], "2/8 aapt2 link 生成基础 APK 与 R.java")

    # 3) javac（排除单元测试 CoreTest.java）
    java_src = []
    for root, dirs, files in os.walk(os.path.join(WORK, "java")):
        for f in files:
            if f.endswith(".java") and not f.endswith("Test.java"):
                java_src.append(os.path.join(root, f))
    for root, dirs, files in os.walk(gen):
        for f in files:
            if f.endswith(".java"):
                java_src.append(os.path.join(root, f))
    run([javac, "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-bootclasspath", android_jar, "-cp", android_jar,
         "-d", classes] + java_src, "3/8 javac 编译 " + str(len(java_src)) + " 个源文件")

    # 4) classes.jar
    classes_jar = os.path.join(build, "classes.jar")
    n = 0
    with zipfile.ZipFile(classes_jar, "w", zipfile.ZIP_DEFLATED) as z:
        for root, dirs, files in os.walk(classes):
            for f in files:
                full = os.path.join(root, f)
                z.write(full, os.path.relpath(full, classes).replace("\\", "/"))
                n += 1
    print("[build] 4/8 打包 classes.jar：" + str(n) + " 个 class")

    # 5) d8 → classes.dex
    run([java, "-cp", d8jar, "com.android.tools.r8.D8",
         "--lib", android_jar, "--min-api", "23",
         "--output", dexdir, classes_jar], "5/8 d8 生成 classes.dex")
    dex = os.path.join(dexdir, "classes.dex")
    if not os.path.isfile(dex):
        raise SystemExit("[FAIL] 未生成 classes.dex")

    # 6) 合入 dex
    shutil.copyfile(base_apk, raw_apk)
    with zipfile.ZipFile(raw_apk, "a", zipfile.ZIP_DEFLATED) as z:
        z.write(dex, "classes.dex")
    print("[build] 6/8 classes.dex 已合入 APK（" + str(os.path.getsize(dex)) + " B）")

    # 7) zipalign
    run([zipalign, "-f", "4", raw_apk, aligned], "7/8 zipalign 4 字节对齐")

    # 8) 签名与验证（密钥跨版本复用，保证 V2+ 可覆盖安装）
    os.makedirs(KS_DIR, exist_ok=True)
    if not os.path.isfile(keystore):
        run([keytool, "-genkeypair", "-keystore", keystore,
             "-storepass", KS_PASS, "-keypass", KS_PASS,
             "-alias", KS_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000",
             "-dname", "CN=M3U8DL V2, OU=Android, O=ErricJa, C=CN"], "8/8a keytool 生成签名密钥")
    else:
        print("[build] 8/8a 复用持久签名密钥: " + keystore)
    run([java, "-jar", apksigner, "sign",
         "--ks", keystore, "--ks-pass", "pass:" + KS_PASS,
         "--key-pass", "pass:" + KS_PASS, "--ks-key-alias", KS_ALIAS,
         "--min-sdk-version", "23",
         "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "true",
         "--out", signed, aligned], "8/8b apksigner v1/v2/v3 签名")
    run([java, "-jar", apksigner, "verify", "--verbose", signed], "验证签名")

    shutil.copyfile(signed, out_apk)
    print("=" * 68)
    print("  构建完成: " + out_apk)
    print("  大小: " + str(os.path.getsize(out_apk)) + " B")
    print("=" * 68)


if __name__ == "__main__":
    main()
