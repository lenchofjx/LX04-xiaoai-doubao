"""Patch a rebuilt native library into the APK, then re-align and re-sign.

`build_local_apk.py` only replaces classes.dex (it reuses the binary manifest and
all assets). A change to `kws_bridge.cpp` needs the same treatment for
`lib/armeabi-v7a/liblx04-kws.so`, so it lives here instead of duplicating the
zip/re-align/sign dance.

Usage: python build_patch_so.py <base.apk> <new.so> <out.apk>
"""
from __future__ import annotations

import os
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "android" / "build" / "local"
JAVA_HOME = Path(os.environ.get("JAVA_HOME", ""))
SDK = Path(os.environ.get("ANDROID_HOME", ""))
# 签名密钥不在仓库里（见 .gitignore），用 APK_SIGNING_KEYSTORE 指过去；
# 缺省值只对本机开发树成立。
KEYSTORE = Path(os.environ.get("APK_SIGNING_KEYSTORE",
                               str(ROOT / "android" / "build" / "keys" / "keystore.jks")))
KEYPASS = "android"
SO_ENTRY = "lib/armeabi-v7a/liblx04-kws.so"


def run(cmd):
    print("+", " ".join(str(c) for c in cmd))
    subprocess.run([str(c) for c in cmd], check=True)


def main():
    base, so, out = (Path(a).resolve() for a in sys.argv[1:4])
    if not JAVA_HOME.is_dir():
        sys.exit("JAVA_HOME not set")
    tools = SDK / "build-tools" / "34.0.0"
    BUILD.mkdir(parents=True, exist_ok=True)

    repacked = BUILD / "so-unsigned.apk"
    replaced = False
    with zipfile.ZipFile(base) as src, zipfile.ZipFile(repacked, "w") as dst:
        for info in src.infolist():
            if info.filename == SO_ENTRY:
                # 16 KB page alignment is mandatory on newer Android and harmless here.
                dst.writestr(info, so.read_bytes(), compress_type=zipfile.ZIP_STORED)
                replaced = True
                continue
            dst.writestr(info, src.read(info.filename), compress_type=info.compress_type)
    if not replaced:
        sys.exit(f"{SO_ENTRY} not found in {base}")

    aligned = BUILD / "so-aligned.apk"
    run([tools / "zipalign.exe", "-p", "-f", "4", repacked, aligned])
    run([tools / "apksigner.bat", "sign", "--ks", KEYSTORE,
         "--ks-pass", f"pass:{KEYPASS}", "--key-pass", f"pass:{KEYPASS}",
         "--out", out, aligned])
    run([tools / "apksigner.bat", "verify", out])
    print("built", out, out.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
