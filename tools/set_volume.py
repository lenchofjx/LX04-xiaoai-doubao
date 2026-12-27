"""调整 LX04 豆包对话的输出音量。

架构（2026-12-16 定案）：
  豆包播放走 STREAM_VOICE_CALL，本机该流系统衰减 0 dB；而 STREAM_MUSIC 在 16/20 档
  要被扣 −6 dB、在 10/20 档扣 −18 dB —— 这就是「豆包比小爱明显小」的根因。
  音量分两层：
    1) 系统档位（主手段）：由守护脚本在「切入豆包模式」和「开机」时抬到 16/20（≈80%）。
       档位存在 /sdcard/doubao_vol，改这个文件即可，不需要重装 APK。
    2) 软件数字增益（微调手段）：files/out_gain，默认 1.0，重启服务生效。
       只在档位已经到 20/20 还嫌小的时候才用，>1.4 会进入软限幅。

用法：
  python set_volume.py <serial> --level 18        # 改系统档位基准（推荐，立即生效）
  python set_volume.py <serial> --gain 1.3        # 叠加软件增益（需重启服务）
  python set_volume.py <serial> --gain-percent 20 # 播报增益百分比 −20~+60，10 的倍数（默认 0）
  python set_volume.py <serial> --show
  python set_volume.py <serial> --music-stream    # 回退 STREAM_MUSIC（无声时排查用）
  python set_volume.py <serial> --voice-stream    # 恢复默认 VOICE_CALL
"""
import argparse
import os
import subprocess
import sys

ADB = os.environ.get('ADB', 'adb')
PKG = 'local.lx04.doubao.screen'
FILES = '/data/data/%s/files' % PKG
SVC = PKG + '/.VoiceService'
VOLFILE = '/sdcard/doubao_vol'


def sh(serial, cmd, check=False):
    result = subprocess.run([ADB, '-s', serial, 'shell', cmd],
                            capture_output=True, text=True)
    if check and result.returncode != 0:
        sys.exit('命令失败: %s\n%s' % (cmd, result.stderr.strip()))
    return result.stdout.strip()


def show(serial):
    print('--- 档位基准 (/sdcard/doubao_vol) ---')
    got = sh(serial, 'cat %s 2>/dev/null' % VOLFILE)
    print(got or '(未设置，守护脚本默认 16)')
    print('--- 系统音量档位 ---')
    print(sh(serial, "dumpsys audio | sed -n '/Stream volumes/,/STREAM_ALARM/p' "
                     "| grep -E 'STREAM_|Current' | head -12"))
    print('--- 流衰减 dB（0=VOICE_CALL 3=MUSIC）---')
    print(sh(serial, 'dumpsys media.audio_flinger 2>/dev/null | grep "Stream volumes in dB"'))
    print('--- 播报增益百分比 (files/api_gain_percent) ---')
    gp = sh(serial, 'cat %s/api_gain_percent 2>/dev/null' % FILES)
    print((gp + '%') if gp else '0%（基准）')
    print('--- 开关文件 ---')
    print(sh(serial, 'ls -l %s/out_gain %s/api_gain_percent %s/use_music_stream 2>&1 | sed "s/.*files\\///"' % (FILES, FILES, FILES)))
    print('--- 生效配置（会话建立时打印）---')
    print(sh(serial, 'logcat -d | grep -E "OUT_CFG|OUT_VOL" | tail -3') or '(还没建立过会话)')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('serial', help='adb 序列号或 ip:port')
    ap.add_argument('--level', type=int, help='系统档位基准 1~20（写 /sdcard/doubao_vol）')
    ap.add_argument('--gain', type=float, help='软件增益 0.5~4.0（写 files/out_gain，重启生效）')
    ap.add_argument('--gain-percent', type=int, help='播报增益 −20~+60，10 的倍数（写 files/api_gain_percent）')
    ap.add_argument('--music-stream', action='store_true')
    ap.add_argument('--voice-stream', action='store_true')
    ap.add_argument('--show', action='store_true')
    args = ap.parse_args()

    if args.show or (args.level is None and args.gain is None and args.gain_percent is None
                     and not args.music_stream and not args.voice_stream):
        show(args.serial)
        return

    if args.level is not None:
        if not (1 <= args.level <= 20):
            sys.exit('level 必须在 1~20')
        sh(args.serial, 'echo %d > %s' % (args.level, VOLFILE))
        # 立刻应用，不等下次切换
        for stream in (0, 3):
            sh(args.serial, 'media volume --stream %d --set %d' % (stream, args.level))
        print('档位基准 -> %d/20（已立即应用，之后每次切入豆包/开机都会补）' % args.level)

    if args.gain is not None:
        if not (0.5 <= args.gain <= 4.0):
            sys.exit('gain 必须在 0.5~4.0')
        tmp = '/sdcard/.out_gain_tmp'
        sh(args.serial, 'echo "%s" > %s' % (args.gain, tmp))
        uid = sh(args.serial, "pm list packages -U | grep %s" % PKG)
        parsed = uid.split('uid:')[-1].strip() if 'uid:' in uid else sh(args.serial, 'stat -c %%u %s' % FILES)
        sh(args.serial, 'cp %s %s/out_gain && chown %s:%s %s/out_gain && '
                        'chmod 660 %s/out_gain && chcon u:object_r:app_data_file:s0:c512,c768 '
                        '%s/out_gain && rm -f %s'
           % (tmp, FILES, parsed, parsed, FILES, FILES, FILES, tmp))
        readback = sh(args.serial, 'cat %s/out_gain' % FILES)
        print('软件增益 -> %s（读回 %r）' % (args.gain, readback))
        sh(args.serial, 'am force-stop %s' % PKG)
        sh(args.serial, 'sleep 2')
        sh(args.serial, 'am start-foreground-service -a %s.action.RESUME -n %s' % (PKG, SVC))
        print('已重启豆包服务')

    if args.gain_percent is not None:
        if not (-20 <= args.gain_percent <= 60) or args.gain_percent % 10 != 0:
            sys.exit('gain-percent 需在 -20~+60 且为 10 的倍数')
        tmp = '/sdcard/.gain_percent_tmp'
        sh(args.serial, 'echo %d > %s' % (args.gain_percent, tmp))
        uid = sh(args.serial, "pm list packages -U | grep %s" % PKG)
        parsed = uid.split('uid:')[-1].strip() if 'uid:' in uid else sh(args.serial, 'stat -c %%u %s' % FILES)
        target = '%s/api_gain_percent' % FILES
        sh(args.serial, 'cp %s %s && chown %s:%s %s && '
                        'chmod 660 %s && chcon u:object_r:app_data_file:s0:c512,c768 '
                        '%s && rm -f %s'
           % (tmp, target, parsed, parsed, target, target, target, tmp))
        readback = sh(args.serial, 'cat %s' % target)
        print('播报增益 -> %+d%%（读回 %r）' % (args.gain_percent, readback))
        sh(args.serial, 'am force-stop %s' % PKG)
        sh(args.serial, 'sleep 2')
        sh(args.serial, 'am start-foreground-service -a %s.action.RESUME -n %s' % (PKG, SVC))
        print('已重启豆包服务')

    if args.music_stream:
        sh(args.serial, 'su -c "touch %s/use_music_stream && chown $(stat -c %%u %s):$(stat -c %%g %s) '
                        '%s/use_music_stream"' % (FILES, FILES, FILES, FILES))
        print('已切 STREAM_MUSIC（会明显变小，仅排查无声用）')
    if args.voice_stream:
        sh(args.serial, 'su -c "rm -f %s/use_music_stream"' % FILES)
        print('已恢复 STREAM_VOICE_CALL')
    if args.music_stream or args.voice_stream:
        sh(args.serial, 'am force-stop %s' % PKG)
        sh(args.serial, 'sleep 2')
        sh(args.serial, 'am start-foreground-service -a %s.action.RESUME -n %s' % (PKG, SVC))
        print('已重启豆包服务')


if __name__ == '__main__':
    main()
