"""Windows 适配的中转启动器。

改动仅限平台兼容，会话/音频/字幕逻辑全部复用官方模块：
1. cloud.read_key：跳过 Linux 专属的 0600 权限检查（Windows 的 chmod 无效）。
2. host_service.main：去掉 SIGTERM 注册（Windows 不支持 add_signal_handler），
   改用文件存在与否作为停止信号。
其余（conversation / PcmAdapter / transport / ScreenText）原样使用。
"""
import asyncio
import contextlib
import json
import logging
import os
import signal
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import cloud


def _read_key():
    value = (ROOT / '.secrets' / 'volc-api-key').read_text().strip()
    if not value or any(c.isspace() for c in value):
        raise RuntimeError('Key is empty or malformed')
    return value


cloud.read_key = _read_key

# 设备 IP（音箱）：优先读环境变量，缺省用文档示例地址。
# 发布版不写死真实内网地址，按自己的网络改 .env 或直接设 DEVICE_IP。
os.environ.setdefault('DEVICE_IP', '192.168.1.101')

from relay import DEVICE_IP, PORT, conversation
from transport import ERROR, write_frame


async def main():
    # 让 relay.DEVICE_IP 指向音箱（relay 模块在 import 时读环境变量）
    config = json.loads((ROOT / '.secrets' / 'service-config.json').read_text())
    out = ROOT / 'data'
    out.mkdir(exist_ok=True)
    logger = logging.getLogger('doubao')
    logger.setLevel(logging.WARNING)
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter('%(levelname)s %(message)s'))
    logger.addHandler(handler)

    active = set()
    busy = False
    finished = asyncio.Event()
    status = {'mode': 'persistent', 'running': False, 'active_session': False, 'completed_sessions': 0}

    # 【2026-12-09 事故防护】监听 socket 失效后，asyncio 的 _accept_connection 回调会抛
    # OSError(EINVAL) 并被无限重试。实测 12-08 20:34 启动的进程刷了 16 小时，
    # 把 relay_launch.log 写到 1GB、/data 只剩 48MB、18878 掉监听，
    # 音箱端直接报 SESSION_FAILED SocketException。这里捕获后立刻退出，
    # 由 start_relay.sh 的看门狗重启，绝不允许它继续刷日志。
    def _loop_exception_handler(loop, context):
        exc = context.get('exception')
        msg = context.get('message', '')
        if 'accept_connection' in msg and isinstance(exc, OSError):
            print(f'[guard] listening socket died: {exc}; exiting for restart', flush=True)
            os._exit(1)
        loop.default_exception_handler(context)

    asyncio.get_running_loop().set_exception_handler(_loop_exception_handler)

    def save():
        target = out / 'service-status.json'
        temp = target.with_suffix('.tmp')
        temp.write_text(json.dumps(status, ensure_ascii=False, indent=2) + '\n')
        temp.replace(target)

    async def handle(reader, writer):
        nonlocal busy
        try:
            peer = writer.get_extra_info('peername')[0]
        except Exception:
            peer = ''
        if peer != DEVICE_IP or busy:
            writer.close()
            return
        busy = True
        task = asyncio.current_task()
        active.add(task)
        status['active_session'] = True
        save()
        report = {
            'captured_stereo_bytes': 0, 'uploaded_mono_packets': 0, 'played_pcm_bytes': 0,
            'playback_turns_completed': 0,
        }
        try:
            await conversation(
                reader, writer, config['token'], None, report,
                stop_on_goodbye=True, idle_seconds=45,
                greeting=config.get('greeting', '你好，我是豆包。请说吧。'),
            )
        except Exception as exc:
            status['last_error_type'] = type(exc).__name__
            logger.warning('SESSION_ERROR %s', type(exc).__name__)
            with contextlib.suppress(Exception):
                await write_frame(writer, ERROR, b'{}')
        finally:
            writer.close()
            with contextlib.suppress(Exception):
                await writer.wait_closed()
            if report.get('device_connected'):
                status['completed_sessions'] += 1
            status['last_report'] = report
            status['active_session'] = False
            busy = False
            active.discard(task)
            save()

    listen_host = os.environ.get('LISTEN_HOST', config['host'])
    server = await asyncio.start_server(handle, listen_host, PORT)
    status['running'] = True
    save()
    print(f'[win_relay] listening on {listen_host}:{PORT}, device={DEVICE_IP}', flush=True)

    # Windows: 仅注册 SIGINT；另可用停止文件 data/stop 触发退出
    loop = asyncio.get_running_loop()
    with contextlib.suppress(Exception):
        loop.add_signal_handler(signal.SIGINT, finished.set)

    async def watch_stop():
        ticks = 0
        while not finished.is_set():
            await asyncio.sleep(1)
            if (out / 'stop').exists():
                finished.set()
                return
            ticks += 1
            if ticks % 5 == 0:
                # 监听 socket 也可能静默失效（不触发 accept 回调），定期自检兜底。
                try:
                    for sock in server.sockets:
                        sock.getsockname()
                except OSError as exc:
                    print(f'[guard] listening socket invalid: {exc}; exiting for restart', flush=True)
                    os._exit(1)

    watcher = asyncio.create_task(watch_stop())
    try:
        async with server:
            await finished.wait()
    finally:
        watcher.cancel()
        for task in list(active):
            task.cancel()
        if active:
            await asyncio.gather(*list(active), return_exceptions=True)
        status['running'] = False
        save()
        print('[win_relay] stopped', flush=True)


if __name__ == '__main__':
    try:
        asyncio.run(main())
    except Exception as exc:
        raise SystemExit(f'Relay stopped: {type(exc).__name__}: {exc}')
