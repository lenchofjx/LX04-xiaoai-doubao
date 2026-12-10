"""在盒子上验证豆包 Key：复用官方 cloud.py 会话逻辑，跳过 0600 权限检查。"""
import asyncio
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import cloud

def _read_key():
    return (ROOT / '.secrets' / 'volc-api-key').read_text().strip()

cloud.read_key = _read_key

async def main():
    print('checking volc key...', flush=True)
    ok = await cloud.check()
    print('CLOUD_CHECK', ok, flush=True)

if __name__ == '__main__':
    asyncio.run(main())
