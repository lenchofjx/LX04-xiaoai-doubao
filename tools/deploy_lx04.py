#!/usr/bin/env python3
"""Deploy the LX04 Doubao retrofit to a rooted LX04 speaker.

Modes:
  full (default) : install /vendor init rc + root daemons + APK into /data/app,
                   then reboot so the init rc takes effect.
  --system-app   : install APK as a /vendor/app system app (like the disabled
                   iQIYI/Bilibili packages), pruning unused vendor apps to make
                   room, and keep the root daemons. Reboot required.
  --apk-only     : only overwrite-install the APK (for units already deployed).
  --check        : inspect device-side files / APK / services without changing anything.

Usage:
  python tools/deploy_lx04.py --serial <USB-SERIAL> --system-app --reboot
  python tools/deploy_lx04.py --serial <USB-SERIAL>
  python tools/deploy_lx04.py --serial <SPEAKER-IP>:5555 --apk-only
  python tools/deploy_lx04.py --serial <USB-SERIAL> --check
"""
import argparse
import hashlib
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
BOX = ROOT / "box" / "scripts"
DEFAULT_APK = ROOT / "dist" / "lx04.apk"
DEFAULT_ADB = "adb"

PKG = "local.lx04.doubao.screen"
SVC = PKG + "/.VoiceService"
TMP = "/data/local/tmp"

FILES = [
    # (local relative to box/, remote path, owner, group, mode, selinux context)
    ("doubao_autostart.rc", "/vendor/etc/init/doubao_autostart.rc",
     "root", "root", "0644", "u:object_r:vendor_configs_file:s0"),
    ("doubao_toggle.sh", "/vendor/bin/doubao_toggle.sh",
     "root", "shell", "0755", "u:object_r:vendor_file:s0"),
    ("doubao_autostart.sh", "/vendor/bin/doubao_autostart.sh",
     "root", "shell", "0755", "u:object_r:vendor_file:s0"),
]


def run(adb, serial, *args, check=True, capture=False):
    cmd = [str(adb)]
    if serial:
        cmd += ["-s", serial]
    cmd += list(args)
    if capture:
        return subprocess.run(cmd, capture_output=True, text=True, check=check)
    print("+", " ".join(cmd))
    return subprocess.run(cmd, check=check)


def sh(adb, serial, script, check=True):
    # exec-out avoids the adb shell pty turning LF into CRLF.
    return run(adb, serial, "exec-out", "sh", "-c", script, check=check, capture=True).stdout.strip()


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def ensure_root(adb, serial):
    who = sh(adb, serial, "id -u")
    if who == "0":
        return
    print("adb shell is not root; trying 'adb root' ...")
    run(adb, serial, "root", check=False)
    if serial and ":" in serial and not serial.startswith("USB:"):
        # Network adb drops after adb root; reconnect.
        run(adb, None, "connect", serial, check=False)
    who = sh(adb, serial, "id -u", check=False)
    if who != "0":
        sys.exit("root ADB required. Grant root in the ROM's developer options first.")


def check_state(adb, serial):
    print("=== device check ===")
    for name, remote, owner, group, mode, ctx in FILES:
        local = BOX / name
        want = sha256(local.read_bytes())
        got = sh(adb, serial, f"cat {remote} 2>/dev/null | sha256sum | cut -d' ' -f1", check=False)
        status = "OK" if got == want else ("MISSING" if not got else "DIFF")
        print(f"  {remote:42s} {status}  local={want[:10]} device={(got or '-')[:10]}")
    pm_path = sh(adb, serial, f"pm path {PKG} | head -1", check=False)
    flags = sh(adb, serial, f"dumpsys package {PKG} | grep 'pkgFlags=' | head -1", check=False)
    ver = sh(adb, serial, f"dumpsys package {PKG} | grep -E 'versionName|versionCode' | head -2", check=False)
    key = sh(adb, serial, f"test -s /data/data/{PKG}/files/api_key && echo configured || echo unconfigured")
    running = sh(adb, serial, f"pidof {PKG} >/dev/null && echo running || echo stopped")
    daemon = sh(adb, serial, "cat /sdcard/doubao_toggle.pid 2>/dev/null")
    print(f"  APK path    : {pm_path or '-'}")
    print(f"  APK flags   : {flags.strip() or '-'}")
    print(f"  APK manifest: {ver.replace(chr(10), ' / ')}")
    print(f"  API key     : {key}")
    print(f"  Service     : {running}   daemon pid: {daemon or '-'}")
    token = sh(adb, serial, f"cat /data/data/{PKG}/files/config_token 2>/dev/null", check=False)
    import re
    ip = ""
    net = sh(adb, serial, "ip addr show wlan0 2>/dev/null", check=False)
    m = re.search(r"inet\s+(\d+\.\d+\.\d+\.\d+)/", net)
    if m:
        ip = m.group(1)
    if not ip and ":" in serial:
        ip = serial.split(":")[0]
    if token:
        print(f"  Config URL  : http://{ip}:8080/update" if ip else "  Config URL  : http://<device-ip>:8080/update")
        if ip:
            try:
                import json
                import urllib.request
                url = f"http://{ip}:8080/api/status?t={token}"
                st = json.loads(urllib.request.urlopen(url, timeout=5).read().decode())
                print(f"  Runtime     : version={st.get('ota_version')}|{st.get('ota_code')} "
                      f"mode={st.get('mode')} ota_pending={st.get('ota_pending')} "
                      f"configured={st.get('configured')}")
            except Exception as exc:
                print(f"  Runtime     : status query failed ({exc})")


def install_box_files(adb, serial):
    for name, remote, owner, group, mode, ctx in FILES:
        local = BOX / name
        if not local.is_file():
            sys.exit(f"missing shipping file: {local}")
        data = local.read_bytes()
        if b"\r\n" in data:
            sys.exit(f"CRLF forbidden in shell/init script: {local}")
        tmp = f"{TMP}/deploy_{name}"
        run(adb, serial, "push", str(local), tmp)
        sh(adb, serial,
           f"cp -f {tmp} {remote} && "
           f"chown {owner}:{group} {remote} && "
           f"chmod {mode} {remote} && "
           f"chcon {ctx} {remote} && "
           f"rm -f {tmp}")
    # /vendor may be read-only until remounted.
    print("box files installed")


# Disabled vendor apps that can be pruned to make room for the system APK.
# Backed up to /sdcard before removal; never touch launcher/MTK/browsers.
PRUNE_CANDIDATES = ["iQIYISDK", "bilibili", "Netease", "xiaoxun"]


def install_system_app(adb, serial, apk):
    backup = "/sdcard/doubao_sysapp_backup"
    import zipfile
    with zipfile.ZipFile(apk) as _zf:
        libs_kb = sum(i.file_size for i in _zf.infolist()
                      if i.filename.startswith("lib/armeabi-v7a/") and i.filename.endswith(".so")) // 1024
    need_kb = apk.stat().st_size // 1024 + libs_kb + 4096
    sh(adb, serial, f"mkdir -p {backup}/vendor_app")
    sh(adb, serial,
       f"rm -rf {backup}/data_files && mkdir -p {backup}/data_files && "
       f"cp -r /data/data/{PKG}/files/. {backup}/data_files/ 2>/dev/null || true")
    df = sh(adb, serial, "df -k /vendor", check=False)
    avail = int(df.splitlines()[-1].split()[3])
    print(f"  /vendor available: {avail} KB, needed: {need_kb} KB")
    for name in PRUNE_CANDIDATES:
        if avail >= need_kb:
            break
        src = f"/vendor/app/{name}"
        if sh(adb, serial, f"test -d {src} && echo yes || echo no", check=False) != "yes":
            continue
        bdir = f"{backup}/vendor_app/{name}"
        if sh(adb, serial, f"test -d {bdir} && echo yes || echo no", check=False) != "yes":
            sh(adb, serial, f"cp -r {src} {bdir}")
        du = sh(adb, serial, f"du -sk {src}", check=False)
        size_kb = int(du.split()[0])
        sh(adb, serial, f"rm -rf {src}")
        avail += size_kb
        print(f"  pruned {src} ({size_kb} KB, backup: {bdir})")
    if avail < need_kb:
        sys.exit("not enough /vendor space even after pruning")

    # NEVER `pm uninstall -k` here: on this ROM uninstalling an UPDATED_SYSTEM_APP
    # disables the /vendor/app system package (enabled=0), drops RECORD_AUDIO and
    # reassigns the app UID even with -k, leaving a ghost /data/app record.
    # Copy the baseline into /vendor/app and finish with `pm install -r` so the
    # running copy, /data/data credentials and runtime permissions stay consistent.
    pm_path = sh(adb, serial, f"pm path {PKG} | head -1", check=False)
    if not pm_path:
        # 刚刷完原厂包首次安装系统应用时包本来就不存在，直接继续安装即可。
        print("  package not installed yet -> first-time system-app install")
    tmp = f"{TMP}/doubao_sys.apk"
    dst = "/vendor/app/Doubao/Doubao.apk"
    run(adb, serial, "push", str(apk), tmp)
    sh(adb, serial,
       f"mkdir -p /vendor/app/Doubao && "
       f"cp -f {tmp} {dst} && "
       f"chown root:root {dst} && chmod 0644 {dst} && "
       f"chcon u:object_r:vendor_app_file:s0 {dst}")
    run(adb, serial, "shell", f"pm install -r {tmp}")
    sh(adb, serial, f"pm enable {PKG} && pm grant {PKG} android.permission.RECORD_AUDIO")
    sh(adb, serial, f"rm -f {tmp}")
    print("system APK installed at", dst)

    # Android 8.1 does NOT extract native libraries from a preinstalled /vendor/app APK.
    # Without /vendor/app/Doubao/lib/arm/*.so, System.loadLibrary("sherpa-onnx-c-api")
    # fails and the local KWS wake loop dies with WORKER_RETRY forever. A system-app-only
    # install (no /data/app overlay) must ship the extracted libs explicitly.
    import tempfile
    lib_dir = "/vendor/app/Doubao/lib/arm"
    sh(adb, serial, f"mkdir -p {lib_dir} && "
       f"chown root:shell /vendor/app/Doubao/lib {lib_dir} && "
       f"chmod 0755 /vendor/app/Doubao/lib {lib_dir} && "
       f"chcon u:object_r:vendor_app_file:s0 /vendor/app/Doubao/lib {lib_dir}")
    with zipfile.ZipFile(apk) as zf:
        libs = [i for i in zf.infolist()
                if i.filename.startswith("lib/armeabi-v7a/") and i.filename.endswith(".so")]
        if not libs:
            sys.exit(f"no armeabi-v7a native libs found in {apk}")
        for entry in libs:
            name = entry.filename.rsplit("/", 1)[-1]
            local_so = pathlib.Path(tempfile.gettempdir()) / ("lx04_sys_" + name)
            local_so.write_bytes(zf.read(entry))
            run(adb, serial, "push", str(local_so), f"{TMP}/{name}")
            sh(adb, serial,
               f"cp -f {TMP}/{name} {lib_dir}/{name} && "
               f"chown root:root {lib_dir}/{name} && chmod 0644 {lib_dir}/{name} && "
               f"chcon u:object_r:vendor_app_file:s0 {lib_dir}/{name} && "
               f"rm -f {TMP}/{name}")
            local_so.unlink(missing_ok=True)
            print(f"  native lib {name} ({entry.file_size} B)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=None, help="adb serial (USB id or IP:5555)")
    ap.add_argument("--apk", default=str(DEFAULT_APK), help="APK path")
    ap.add_argument("--adb", default=str(DEFAULT_ADB), help="adb executable")
    ap.add_argument("--system-app", action="store_true", help="install as /vendor/app system app")
    ap.add_argument("--apk-only", action="store_true", help="only install APK, keep /vendor scripts")
    ap.add_argument("--check", action="store_true", help="read-only status check")
    ap.add_argument("--reboot", action="store_true", help="reboot after full deployment")
    args = ap.parse_args()
    if args.system_app and args.apk_only:
        sys.exit("--system-app and --apk-only are mutually exclusive")

    adb = pathlib.Path(args.adb)
    if args.adb != "adb" and not adb.is_file():
        sys.exit(f"adb not found: {adb}")
    devices = run(adb, None, "devices", capture=True).stdout
    if args.serial and args.serial not in devices:
        sys.exit(f"device not connected: {args.serial}\n{devices}")
    if not args.serial:
        lines = [l.split()[0] for l in devices.splitlines()[1:] if "\tdevice" in l]
        if len(lines) != 1:
            sys.exit("specify --serial; connected: " + ", ".join(lines))
        args.serial = lines[0]

    if args.check:
        check_state(adb, args.serial)
        return

    ensure_root(adb, args.serial)
    if not args.apk_only:
        sh(adb, args.serial, "mount -o rw,remount /vendor 2>/dev/null || true")
        install_box_files(adb, args.serial)

    apk = pathlib.Path(args.apk)
    if not apk.is_file():
        sys.exit(f"APK not found: {apk}")
    if args.system_app:
        install_system_app(adb, args.serial, apk)
    else:
        run(adb, args.serial, "install", "-r", str(apk))
    sh(adb, args.serial,
       f"pm grant {PKG} android.permission.RECORD_AUDIO 2>/dev/null || true; "
       f"pm grant {PKG} android.permission.RECEIVE_BOOT_COMPLETED 2>/dev/null || true")

    if args.apk_only:
        print("APK-only upgrade done; no reboot needed.")
    elif args.system_app:
        print("System-app deployment done. Reboot is REQUIRED so PackageManager scans /vendor/app and rc takes effect.")
        if args.reboot:
            run(adb, args.serial, "reboot")
    else:
        print("Full deployment done. Reboot is REQUIRED once so /vendor/etc/init/doubao_autostart.rc takes effect.")
        if args.reboot:
            run(adb, args.serial, "reboot")
    if not args.reboot:
        check_state(adb, args.serial)


if __name__ == "__main__":
    main()
