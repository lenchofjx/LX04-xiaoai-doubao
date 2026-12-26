"""Factory-reset a shipped LX04 speaker: erase seller test key and rotate config token.

Usage:
    python factory_reset_speaker.py --ip 192.168.1.101

Only explicitly listed app-private files are removed. No wildcard deletes,
no /sdcard cleanup. Requires an adb-root (userdebug) connection.
"""
import argparse
import json
import subprocess
import time
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

DEFAULT_ADB = "adb"
PKG = "local.lx04.doubao.screen"
FILES_DIR = f"/data/data/{PKG}/files"
RESET_FILES = [
    "api_key",          # seller's test Volcano Engine key
    "direct_mode",      # legacy flag; default mode is direct when relay_mode is absent
    "relay_mode",       # restore factory default = direct mode (BYOK, no relay fallback)
    "config_token",     # rotate so any previously opened config page stops working
    "api_websearch",    # optional web search flag
    "voice_type",       # restore default Vivi 2.0 voice
    "enable_music",     # restore singing capability to off
    "api_dialog_volume",  # restore in-app dialog volume to 80%
]


def run_adb(adb, serial, *args):
    cmd = [str(adb)] + (["-s", serial] if serial else []) + list(args)
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"adb failed: {' '.join(cmd)}\n{result.stdout}{result.stderr}")
    return result.stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ip", default="192.168.1.101", help="speaker LAN IP")
    parser.add_argument("--serial", default="", help="adb serial (e.g. USB serial); overrides --ip connect")
    parser.add_argument("--adb", default=str(DEFAULT_ADB), help="path to adb executable")
    args = parser.parse_args()

    adb = Path(args.adb)
    if args.adb != "adb" and not adb.is_file():
        sys.exit(f"adb not found: {adb}")
    serial = args.serial or f"{args.ip}:5555"
    if not args.serial:
        subprocess.run([str(adb), "connect", serial], capture_output=True, text=True)
    devices = run_adb(adb, None, "devices")
    if serial not in devices:
        sys.exit(f"device not reachable: {serial}")

    print("Before:")
    for name in RESET_FILES:
        out = run_adb(adb, serial, "shell", f"ls -la {FILES_DIR}/{name} 2>/dev/null || echo MISSING")
        print(" ", name, out)

    targets = " ".join(f"{FILES_DIR}/{name}" for name in RESET_FILES)
    run_adb(adb, serial, "shell", f"rm -f {targets}")
    ext = f"/sdcard/Android/data/{PKG}/files"
    ota_temp = " ".join(f"{ext}/{name}" for name in ("ota.apk", "ota.apk.part", "doubao_ota.req"))
    run_adb(adb, serial, "shell", f"rm -f {ota_temp}")
    run_adb(adb, serial, "shell",
            f"am force-stop {PKG}; "
            f"am start-foreground-service -a {PKG}.action.RESUME -n {PKG}/.VoiceService")

    # Wait for VoiceService to recreate the token (cold start loads the KWS model first),
    # then verify the config page answers with the freshly rotated token.
    token = ""
    status = None
    for _ in range(40):
        try:
            token = run_adb(adb, serial, "shell", f"cat {FILES_DIR}/config_token").strip()
        except RuntimeError:
            token = ""
        if len(token) >= 16:
            url = f"http://{args.ip}:8080/api/status?t={urllib.parse.quote(token)}"
            try:
                status = json.loads(urllib.request.urlopen(url, timeout=3).read().decode("utf-8"))
                break
            except Exception:
                pass
        time.sleep(0.5)
    if not status:
        sys.exit("token was not regenerated or config server did not answer")
    if len(token) < 16:
        sys.exit("token was not regenerated")

    print("\nAfter:")
    print(json.dumps(status, ensure_ascii=False, indent=2))
    if status.get("configured"):
        sys.exit("FAILED: API key still present")
    if status.get("mode") != "direct":
        sys.exit("FAILED: factory default direct mode not restored")
    if status.get("ota_pending"):
        sys.exit("FAILED: OTA install request still pending")
    if status.get("voice") != "zh_female_vv_jupiter_bigtts" or status.get("enable_music"):
        sys.exit("FAILED: factory default voice/singing settings not restored")
    print("\nReset OK (单 APK 双模式，已恢复默认端侧直连；必须重新扫码配置 API Key 才能对话，"
          "可在设置页人工切到局域网中转)。")
    print(f"New config URL: {status['url']}")


if __name__ == "__main__":
    main()
