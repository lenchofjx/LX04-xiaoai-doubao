#!/system/bin/sh
# 音源/声道对照：同一段说话，换采集配置看谁能听见。
#
# 结果直接追加到 app 自己的 mic_probe.log（logcat 被 HAL 刷屏，约 2 分钟就滚完）。
# 每换一档先 PAUSE 让出麦克风、改 marker、再 RESUME，让 audioSource()/channelConfig()
# 重新读一次；然后 SHOUT 告诉人开始说。
#
# 用法： sh /data/local/tmp/mic_source_bench.sh <每档秒数> <档位...>
#   档位形如 voicerec / mic / voicecomm / stereo / mono / defaultch

SECS=${1:-15}
shift
PKG=local.lx04.doubao.screen
SVC=$PKG/.VoiceService
DIR=/data/data/$PKG/files
PROBE=/sdcard/Android/data/$PKG/files/mic_probe.log
A_PAUSE=local.lx04.doubao.screen.action.PAUSE
A_RESUME=local.lx04.doubao.screen.action.RESUME

apply() {
  case "$1" in
    voicerec)   rm -f "$DIR/use_voicecomm"; touch "$DIR/use_voicerec" ;;
    voicecomm)  rm -f "$DIR/use_voicerec";  touch "$DIR/use_voicecomm" ;;
    mic)        rm -f "$DIR/use_voicerec" "$DIR/use_voicecomm" ;;
    stereo)     rm -f "$DIR/use_mono" "$DIR/use_defaultch" ;;
    mono)       rm -f "$DIR/use_defaultch"; touch "$DIR/use_mono" ;;
    defaultch)  rm -f "$DIR/use_mono"; touch "$DIR/use_defaultch" ;;
  esac
}

for STAGE in "$@"; do
  apply "$STAGE"
  am start-foreground-service -a "$A_PAUSE"  -n "$SVC" >/dev/null 2>&1
  sleep 2
  am start-foreground-service -a "$A_RESUME" -n "$SVC" >/dev/null 2>&1
  sleep 4
  echo "STAGE_BEGIN $STAGE $(date +%H:%M:%S)" >> "$PROBE"
  sleep "$SECS"
  echo "STAGE_END $STAGE $(date +%H:%M:%S)" >> "$PROBE"
  sleep 1
done
echo "STAGE_ALL_DONE $(date +%H:%M:%S)" >> "$PROBE"
