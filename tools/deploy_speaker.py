"""Deploy the LX04 wake/dialogue app to another speaker over adb.

Reuse checklist in one place, so bringing up speaker #N does not depend on
remembering a sequence of adb commands:

  1. adb connect <speaker>:5555
  2. install the current APK
  3. copy the relay config (host / port / token) from the known-good speaker
     instead of retyping it - the token never has to be printed or re-entered
  4. fix the config's owner to the app's uid (the app cannot read it otherwise
     and reports a generic "connection failed")
  5. start the foreground service and check it actually holds the microphone

Usage:
    python tools/deploy_speaker.py --target 192.168.123.249 --source 21065/B9S947221

Both --target and --source are adb serials (`adb devices` output). --source is
the already-working speaker; only its service-config.json is read.
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def _find_adb() -> Path:
    """adb 不在仓库里（体积大、按平台分发），按环境变量 → PATH → 同级工具目录查找。"""
    import os
    import shutil
    env = os.environ.get("ADB")
    if env and Path(env).is_file():
        return Path(env)
    found = shutil.which("adb")
    if found:
        return Path(found)
    for candidate in (ROOT / ".." / "tools" / "platform-tools" / "adb.exe",
                      ROOT / ".." / "tools" / "platform-tools" / "adb"):
        if candidate.is_file():
            return candidate.resolve()
    raise SystemExit("adb not found; set ADB=/path/to/adb")


ADB = _find_adb()
# APK 是构建产物，不进仓库：默认用开发树里最近一次构建，可用 --apk 覆盖。
APK = Path(__import__("os").environ.get(
    "APK", str(ROOT.parent / "xiaoai-voice-bridge" / "lx04-guard2.apk")))
PKG = "local.lx04.doubao.screen"
CONFIG_REMOTE = f"/data/data/{PKG}/files/service-config.json"


def adb(serial: str, *args: str, capture: bool = True) -> str:
    cmd = [str(ADB), "-s", serial, *args]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout if capture else ""


def uid_of(serial: str) -> int:
    """Package uid, across ROM versions.

    Android 8.1 的 `dumpsys package` 里没有 `appId=`，但 `pm list packages -U`
    一直都有。两者都试，避免脚本在不同固件上莫名失败。
    """
    for cmd in (f"pm list packages -U | grep '{PKG}'",
                f"dumpsys package {PKG} | grep -m1 -E 'userId=|appId='"):
        try:
            out = adb(serial, "shell", cmd)
        except RuntimeError:
            continue
        match = re.search(r"uid:(\d+)", out) or re.search(r"(?:userId|appId)=(\d+)", out)
        if match:
            return int(match.group(1))
    raise RuntimeError("cannot determine app uid; is the package installed?")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, help="serial of the new speaker")
    parser.add_argument("--source", required=True, help="serial of the working speaker")
    parser.add_argument("--skip-install", action="store_true")
    parser.add_argument("--skip-permission-tap", action="store_true",
                        help="跳过自动点「继续」（权限复核弹窗）")
    parser.add_argument("--tap", default="752 431",
                        help="权限弹窗「继续」的坐标，默认适配 800x480 的 LX04")
    args = parser.parse_args()

    print(f"[1/5] checking adb link to {args.target}")
    adb(args.target, "shell", "true")

    if not args.skip_install:
        print(f"[2/5] installing {APK.name}")
        adb(args.target, "install", "-r", str(APK))
    else:
        print("[2/5] install skipped")

    print("[3/5] copying relay config from the working speaker")
    with tempfile.TemporaryDirectory() as tmp:
        local = Path(tmp) / "service-config.json"
        subprocess.run([str(ADB), "-s", args.source, "pull", CONFIG_REMOTE, str(local)],
                       check=True, capture_output=True)
        adb(args.target, "shell", f"mkdir -p /data/data/{PKG}/files")
        adb(args.target, "push", str(local), CONFIG_REMOTE)
        # The token is never printed; only its length is reported for sanity.
        print(f"      config copied ({local.stat().st_size} bytes)")

    print("[4/5] fixing ownership of the whole files dir")
    uid = uid_of(args.target)
    # 只 chown 那个文件是不够的：adb push 会把 files/ 目录本身建成 root:root，
    # 于是 APP 既写不了 model/ 也解不出模型，日志只报一个 FileNotFoundException。
    adb(args.target, "shell",
        f"chown -R {uid}:{uid} /data/data/{PKG}/files && "
        f"chmod 771 /data/data/{PKG}/files && chmod 600 {CONFIG_REMOTE}")
    print(f"      owner set to {uid}")

    print("[5/5] starting the app")
    adb(args.target, "shell",
        f"am start -n {PKG}/.ConversationActivity")
    # 首次安装时系统会弹「权限复核」，不点掉的话 APP 拿不到麦克风、服务也起不来。
    if not args.skip_permission_tap:
        import time
        time.sleep(4)
        focus = adb(args.target, "shell", "dumpsys window windows | grep mCurrentFocus")
        if "ReviewPermissionsActivity" in focus:
            print("      permission review dialog detected; tapping 继续")
            adb(args.target, "shell", f"input tap {args.tap}")
            time.sleep(3)
        else:
            print("      no permission dialog")
    adb(args.target, "shell",
        f"am start-foreground-service -a {PKG}.action.RESUME -n {PKG}/.VoiceService")
    print("done. verify on the device with:")
    print(f"  adb -s {args.target} shell dumpsys audio | grep 'session:'")


if __name__ == "__main__":
    sys.exit(main())
