"""一次性验证豆包实时语音 Key 是否有效。复用 cloud.py 的会话逻辑，
跳过 Linux 专属的 0600 权限检查；只创建会话再干净关闭，不录音、不留对话。"""
import asyncio
import json
from pathlib import Path
from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus

ENDPOINT = 'wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue'
KEY = Path('.secrets/volc-api-key').read_text().strip()

SESSION_CREATE = {
    'type': 'session.create',
    'session': {
        'model': '1.2.6.1',
        'instructions': '你是豆包，请用中文自然、简短地回答，每次一到三句话。',
        'audio': {
            'input': {'format': {'type': 'pcm', 'rate': 16000}},
            'output': {'format': {'type': 'pcm', 'rate': 24000},
                       'voice': 'zh_female_vv_jupiter_bigtts'},
        },
    },
}


def redact(text):
    return str(text).replace(KEY, '[redacted]')[:700]


async def check():
    report = {'endpoint': ENDPOINT, 'audio_uploaded': False, 'session_created': False}
    try:
        async with asyncio.timeout(25):
            async with connect(
                ENDPOINT,
                additional_headers={'X-Api-Key': KEY},
                proxy=None, compression=None,
                open_timeout=15, close_timeout=3,
                max_size=2 * 1024 * 1024, max_queue=16,
            ) as ws:
                report['websocket_authenticated'] = True
                await ws.send(json.dumps(SESSION_CREATE, ensure_ascii=False))
                while True:
                    event = json.loads(await asyncio.wait_for(ws.recv(), 12))
                    kind = event.get('type')
                    if kind == 'error':
                        detail = event.get('error') or event
                        report['error_code'] = detail.get('code') if isinstance(detail, dict) else None
                        report['error_message'] = redact(
                            detail.get('message', '') if isinstance(detail, dict) else detail)
                        break
                    if kind == 'session.created':
                        report['session_created'] = True
                        await ws.send(json.dumps({'type': 'session.close'}))
                    if kind == 'session.closed':
                        report['session_closed_cleanly'] = True
                        break
    except InvalidStatus as exc:
        report['http_status'] = exc.response.status_code
        report['exception_type'] = type(exc).__name__
        report['response_detail'] = redact(
            bytes(exc.response.body).decode('utf-8', errors='replace'))
    except Exception as exc:
        report['exception_type'] = type(exc).__name__
        report['error_message'] = redact(exc)
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    asyncio.run(check())
