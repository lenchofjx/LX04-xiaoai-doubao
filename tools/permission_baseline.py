"""LX04 权限与接管基线备份/回退工具。

借鉴 deploy-nabu-lx04 的「先存基线、可回退」纪律：任何涉及原生小爱接管或
persist.mi.aivs.ip / appops 的改动前，先把原厂状态落盘到
/sdcard/doubao_permission_baseline.txt；需要恢复时按文件原样写回。
原无记录的 app-op 用 default，空属性用空字符串回写，绝不把改后的值当基线。

用法：
  python permission_baseline.py <serial> save [--force]   # 采集并保存（已有基线默认不覆盖）
  python permission_baseline.py <serial> show             # 对比当前值与基线
  python permission_baseline.py <serial> restore          # 按基线恢复（不自动重启）
"""
import argparse
import base64
import datetime
import os
import subprocess
import sys

ADB = os.environ.get('ADB', 'adb')
BASELINE = '/sdcard/doubao_permission_baseline.txt'
MICOLAUNCHER = 'com.xiaomi.micolauncher'
DOUBAO = 'local.lx04.doubao.screen'
KEYS = ('persist.mi.aivs.ip', 'micolauncher.PLAY_AUDIO',
        'micolauncher.SYSTEM_ALERT_WINDOW', 'HOME',
        'doubao.screen.SYSTEM_ALERT_WINDOW', 'doubao_mode')


def sh(serial, cmd, check=True):
    r = subprocess.run([ADB, '-s', serial, 'shell', cmd],
                       capture_output=True, text=True)
    if check and r.returncode != 0:
        sys.exit('命令失败（%s）: %s\n%s' % (serial, cmd, r.stderr.strip()))
    return r.stdout.strip()


def appop(serial, pkg, op):
    out = sh(serial, 'cmd appops get %s %s' % (pkg, op))
    for line in out.splitlines():
        line = line.strip()
        if ':' in line:
            token = line.split(':', 1)[1].strip().split()[0] if line.split(':', 1)[1].strip() else ''
            if token in ('allow', 'ignore', 'default'):
                return token
    return 'default'


def home(serial):
    out = sh(serial, 'cmd package resolve-activity --brief '
                     '-a android.intent.action.MAIN -c android.intent.category.HOME')
    lines = [x.strip() for x in out.splitlines() if x.strip()]
    return lines[-1] if lines else '(unknown)'


def collect(serial):
    return {
        'persist.mi.aivs.ip': sh(serial, 'getprop persist.mi.aivs.ip') or '<empty>',
        'micolauncher.PLAY_AUDIO': appop(serial, MICOLAUNCHER, 'PLAY_AUDIO'),
        'micolauncher.SYSTEM_ALERT_WINDOW': appop(serial, MICOLAUNCHER, 'SYSTEM_ALERT_WINDOW'),
        'HOME': home(serial),
        'doubao.screen.SYSTEM_ALERT_WINDOW': appop(serial, DOUBAO, 'SYSTEM_ALERT_WINDOW'),
        'doubao_mode': sh(serial, 'cat /sdcard/doubao_mode 2>/dev/null', check=False) or '<empty>',
    }


def load(serial):
    raw = sh(serial, 'cat %s 2>/dev/null' % BASELINE, check=False)
    data = {}
    for line in raw.splitlines():
        if not line or line.startswith('#') or '=' not in line:
            continue
        k, v = line.split('=', 1)
        if k in KEYS:
            data[k] = v.strip()
    return data


def save(serial, force=False):
    if not force and load(serial):
        sys.exit('基线已存在，拒绝覆盖（如需覆盖请加 --force）；'
                 '先确认它不是接管/改造后的状态')
    cur = collect(serial)
    stamp = datetime.datetime.now().strftime('%Y-%m-%d %H:%M:%S')
    lines = ['# LX04 permission baseline saved %s' % stamp]
    lines += ['%s=%s' % (k, cur[k]) for k in KEYS]
    payload = '\n'.join(lines) + '\n'
    tmp = '/sdcard/.permission_baseline_tmp'
    b64 = base64.b64encode(payload.encode('utf-8')).decode('ascii')
    sh(serial, "echo '%s' | base64 -d > %s && cp -f %s %s && rm -f %s"
       % (b64, tmp, tmp, BASELINE, tmp))
    print('基线已保存 -> %s' % BASELINE)
    for k in KEYS:
        print('  %-38s = %s' % (k, cur[k]))


def show(serial):
    cur, base = collect(serial), load(serial)
    print('%-38s %-28s %-28s' % ('KEY', 'CURRENT', 'BASELINE'))
    for k in KEYS:
        b = base.get(k, '(未保存)')
        mark = '' if b in ('(未保存)', cur[k]) else '  <-- 偏离'
        print('%-38s %-28s %-28s%s' % (k, cur[k], b, mark))


def restore(serial):
    base = load(serial)
    if not base:
        sys.exit('没有基线文件，拒绝恢复：%s' % BASELINE)
    ip = base.get('persist.mi.aivs.ip', '<empty>')
    sh(serial, "setprop persist.mi.aivs.ip '%s'" % ('' if ip == '<empty>' else ip))
    for label, pkg in (('micolauncher', MICOLAUNCHER), ('doubao.screen', DOUBAO)):
        for op in ('PLAY_AUDIO', 'SYSTEM_ALERT_WINDOW'):
            k = '%s.%s' % (label, op)
            if k in base:
                sh(serial, 'cmd appops set %s %s %s' % (pkg, op, base[k]))
    if 'doubao_mode' in base and base['doubao_mode'] != '<empty>':
        sh(serial, "echo '%s' > /sdcard/doubao_mode" % base['doubao_mode'])
    print('已按基线恢复；HOME 基线=%s（仅记录，不自动改 HOME）' % base.get('HOME', '(未知)'))
    show(serial)
    print('如需让 HOME / app-op 完全生效，请按需重启音箱或原厂桌面。')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('serial', help='adb 序列号或 ip:port')
    ap.add_argument('action', choices=('save', 'show', 'restore'))
    ap.add_argument('--force', action='store_true', help='保存时允许覆盖已有基线')
    args = ap.parse_args()
    {'save': lambda: save(args.serial, args.force),
     'show': lambda: show(args.serial),
     'restore': lambda: restore(args.serial)}[args.action]()


if __name__ == '__main__':
    main()
