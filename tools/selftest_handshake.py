"""模拟 LX04 客户端连中转，验证设备令牌握手与 ready 响应。不发音频、不开豆包会话。"""
import asyncio
import json
import struct
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CFG = json.loads((ROOT / '.secrets' / 'service-config.json').read_text())
HOST = '192.168.1.120'
PORT = CFG['port']


async def frame(reader):
    header = await reader.readexactly(5)
    kind, size = struct.unpack('>BI', header)
    return kind, await reader.readexactly(size)


async def main():
    reader, writer = await asyncio.open_connection(HOST, PORT)
    hello = json.dumps({
        'token': CFG['token'], 'rate': 16000, 'channels': 2, 'version': 1,
    }).encode()
    writer.write(struct.pack('>BI', 0, len(hello)) + hello)
    await writer.drain()
    kind, payload = await asyncio.wait_for(frame(reader), 6)
    print('first frame kind=', kind, 'payload=', payload.decode(errors='replace')[:200])
    kind, payload = await asyncio.wait_for(frame(reader), 6)
    print('second frame kind=', kind, 'payload=', payload.decode(errors='replace')[:200])
    writer.close()
    await writer.wait_closed()
    print('HANDSHAKE OK' if kind in (3,) else 'UNEXPECTED')


if __name__ == '__main__':
    asyncio.run(main())
