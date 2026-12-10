"""Rebuild lx04.apk locally without the Android SDK's aapt2.

Only replaces classes.dex, then zipalign + sign, so the existing
assets/model, lib/*.so and binary AndroidManifest are reused as-is.

Requirements (paths configurable via env):
  JAVA_HOME   -> JDK 17 (javac, keytool)
  ANDROID_HOME-> SDK with build-tools/34.0.0 (d8, zipalign, apksigner)
  ANDROID_JAR -> android.jar (platform android-34)

Usage: python build_local_apk.py <base.apk> <out.apk>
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
    run([JAVA_HOME / "bin" / "javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
         "-cp", ANDROID_JAR, "-d", BUILD / "classes", *sources])

    classes = [str(p) for p in (BUILD / "classes").rglob("*.class")]
    run([tools / "d8.bat", "--min-api", "27", "--lib", ANDROID_JAR,
         "--output", BUILD / "dex", *classes], env=env)

    repacked = BUILD / "unsigned.apk"
    with zipfile.ZipFile(base) as src, zipfile.ZipFile(repacked, "w") as dst:
        for info in src.infolist():
            if info.filename == "classes.dex":
                continue
            data = src.read(info.filename)
            dst.writestr(info, data, compress_type=info.compress_type)
        dst.write(BUILD / "dex" / "classes.dex", "classes.dex",
                  compress_type=zipfile.ZIP_DEFLATED)
    print("patched classes.dex into", repacked)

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
    print("built", out, out.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
