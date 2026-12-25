"""Rebuild lx04.apk locally without the Android SDK's aapt2.

Only replaces classes.dex, then zipalign + sign, so the existing
assets/model, lib/*.so and binary AndroidManifest are reused as-is.

Requirements (paths configurable via env):
  JAVA_HOME   -> JDK 17 (javac, keytool)
  ANDROID_HOME-> SDK with build-tools/34.0.0 (d8, zipalign, apksigner)
  ANDROID_JAR -> android.jar (platform android-34)

Usage: python build_local_apk.py <base.apk> <out.apk>

Single APK carries both runtime modes (端侧直连 / 局域网中转), switched in Settings.
OTA is manual only: upload the signed APK on the LAN config page.

Env:
  OTA_VERSION   -> logical version name written to assets/ota_version.txt
  OTA_CODE      -> logical version code written to assets/ota_version.txt
  OTA_MIN_CODE  -> minimum code allowed to install this build (default 100)
"""
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "android" / "build" / "local"
JAVA_HOME = Path(os.environ.get("JAVA_HOME", ""))
SDK = Path(os.environ.get("ANDROID_HOME", ""))
ANDROID_JAR = Path(os.environ.get("ANDROID_JAR", ""))
# 密钥必须放在 BUILD 之外，否则每次 rm -rf BUILD 都会换签名，导致必须卸载重装
KEYSTORE = ROOT / "android" / "build" / "keys" / "keystore.jks"
KEYPASS = "android"


def run(cmd, **kwargs):
    print("+", " ".join(str(c) for c in cmd))
    subprocess.run([str(c) for c in cmd], check=True, **kwargs)


def main():
    base = Path(sys.argv[1]).resolve()
    out = Path(sys.argv[2]).resolve()
    if not JAVA_HOME.is_dir():
        sys.exit("JAVA_HOME not set")
    if not ANDROID_JAR.is_file():
        sys.exit("ANDROID_JAR not set")
    tools = SDK / "build-tools" / "34.0.0"
    for tool in ("d8.bat", "zipalign.exe", "apksigner.bat"):
        if not (tools / tool).exists():
            sys.exit(f"missing {tools / tool}")

    if BUILD.exists():
        shutil.rmtree(BUILD)
    (BUILD / "classes").mkdir(parents=True)
    (BUILD / "dex").mkdir()

    env = os.environ.copy()
    env["JAVA_HOME"] = str(JAVA_HOME)
    env["PATH"] = str(JAVA_HOME / "bin") + os.pathsep + env.get("PATH", "")

    sources = sorted(map(str, (ROOT / "screen").glob("*.java"))) + \
              sorted(map(str, (ROOT / "android").glob("*.java")))
    libs = [ROOT.parent.parent / "tools" / name for name in (
        "zxing-core-3.5.3.jar", "okhttp-3.14.9.jar", "okio-1.17.2.jar")]
    libs = [p for p in libs if p.is_file()]
    classpath = str(ANDROID_JAR) + (os.pathsep + os.pathsep.join(map(str, libs)) if libs else "")
    run([JAVA_HOME / "bin" / "javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
         "-cp", classpath, "-d", BUILD / "classes", *sources])

    classes_jar = BUILD / "classes.jar"
    with zipfile.ZipFile(classes_jar, "w") as zf:
        for cls in sorted((BUILD / "classes").rglob("*.class")):
            zf.write(cls, cls.relative_to(BUILD / "classes").as_posix())
    inputs = [str(classes_jar)] + list(map(str, libs))
    run([tools / "d8.bat", "--min-api", "27", "--lib", ANDROID_JAR,
         "--output", BUILD / "dex", *inputs], env=env)

    repacked = BUILD / "unsigned.apk"
    extra = ("assets/licenses/zxing-core-Apache-2.0.txt",
             "assets/licenses/okhttp-Apache-2.0.txt",
             "assets/licenses/okio-Apache-2.0.txt",
             "assets/ota_version.txt")
    with zipfile.ZipFile(base) as src, zipfile.ZipFile(repacked, "w") as dst:
        for info in src.infolist():
            # 基线 APK 已经带过这些文件时跳过，避免 apksigner 报 Duplicate ZIP entry
            if info.filename == "classes.dex" or info.filename in extra:
                continue
            data = src.read(info.filename)
            dst.writestr(info, data, compress_type=info.compress_type)
        dst.write(BUILD / "dex" / "classes.dex", "classes.dex",
                  compress_type=zipfile.ZIP_DEFLATED)
        for name in ("zxing-core-Apache-2.0.txt", "okhttp-Apache-2.0.txt", "okio-Apache-2.0.txt"):
            path = ROOT / "licenses" / name
            if path.is_file():
                dst.writestr("assets/licenses/" + name, path.read_bytes(),
                             compress_type=zipfile.ZIP_DEFLATED)
        ota_version = os.environ.get("OTA_VERSION", "1.4.0")
        ota_code = os.environ.get("OTA_CODE", "107")
        ota_min_code = os.environ.get("OTA_MIN_CODE", "100")
        dst.writestr("assets/ota_version.txt",
                     (ota_version + "|" + ota_code + "|" + ota_min_code).encode("ascii"),
                     compress_type=zipfile.ZIP_DEFLATED)
    print("patched classes.dex into", repacked, "version=" + ota_version + "|" + ota_code)

    aligned = BUILD / "aligned.apk"
    run([tools / "zipalign.exe", "-p", "-f", "4", repacked, aligned])

    if not KEYSTORE.is_file():
        KEYSTORE.parent.mkdir(parents=True, exist_ok=True)
        run([JAVA_HOME / "bin" / "keytool", "-genkeypair", "-keystore", KEYSTORE,
             "-alias", "lx04", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
             "-storepass", KEYPASS, "-keypass", KEYPASS,
             "-dname", "CN=lx04-voice, O=lx04, C=CN"], env=env)

    out.parent.mkdir(parents=True, exist_ok=True)
    run([tools / "apksigner.bat", "sign", "--ks", KEYSTORE,
         "--ks-pass", f"pass:{KEYPASS}", "--key-pass", f"pass:{KEYPASS}",
         "--out", out, aligned], env=env)
    run([tools / "apksigner.bat", "verify", out], env=env)
    print("built", out, out.stat().st_size, "bytes", "version=" + ota_version + "|" + ota_code)


if __name__ == "__main__":
    main()
