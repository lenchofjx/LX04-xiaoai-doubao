#!/system/bin/sh
# 开机自启豆包对话前台服务（放 /vendor/bin/，由 init rc 触发）
# 等待系统完全启动 + 音频/网络就绪
sleep 20
# 防重复：服务已在跑则跳过
if pgrep -f 'local.lx04.doubao.screen' >/dev/null 2>&1; then
    exit 0
fi
# 设置必要的运行环境（init 触发的 shell 环境精简）
export PATH=/system/bin:/system/xbin:$PATH
am start-foreground-service -n local.lx04.doubao.screen/.VoiceService >> /data/local/tmp/doubao_autostart.log 2>&1
echo "[autostart] $(date) triggered" >> /data/local/tmp/doubao_autostart.log
