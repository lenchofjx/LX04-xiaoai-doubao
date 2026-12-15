"""联网搜索透传字段的开关行为。

session.create 里带 extension.dialog 是「开了账号才有效」的能力：
没开通却带字段，服务端直接 42000020 把整条会话拒掉。所以这里钉死两条：
  1. 没有密钥文件 -> 消息里不出现 extension（与改动前逐字段一致）
  2. 有密钥 -> extension.dialog 挂在顶层，字段名与角度都对
"""
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import _path  # noqa: F401

import cloud


class WebsearchDialogTest(unittest.TestCase):
    def test_absent_without_key_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.object(cloud, 'ROOT', Path(tmp)):
                message = cloud.session_create()
                self.assertNotIn('extension', message)
                self.assertEqual(set(message), {'type', 'session'})

    def test_present_with_key_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            secrets = Path(tmp) / '.secrets'
            secrets.mkdir()
            (secrets / 'volc-search-key').write_text('test-search-key', encoding='utf-8')
            with mock.patch.object(cloud, 'ROOT', Path(tmp)), \
                 mock.patch.dict(cloud.os.environ, {'VOLC_WEBSEARCH_CITY': '杭州'}, clear=False):
                message = cloud.session_create()
                # extension 与 session 同级：写进 session 里会被服务端忽略。
                self.assertEqual(set(message), {'type', 'session', 'extension'})
                dialog = message['extension']['dialog']
                self.assertTrue(dialog['enable_volc_websearch'])
                self.assertEqual(dialog['volc_websearch_type'], 'web_custom_api')
                self.assertEqual(dialog['volc_websearch_api_key'], 'test-search-key')
                self.assertEqual(dialog['location'], {'city': '杭州'})

    def test_blank_key_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            secrets = Path(tmp) / '.secrets'
            secrets.mkdir()
            (secrets / 'volc-search-key').write_text('   \n', encoding='utf-8')
            with mock.patch.object(cloud, 'ROOT', Path(tmp)):
                self.assertNotIn('extension', cloud.session_create())


if __name__ == '__main__':
    unittest.main()
