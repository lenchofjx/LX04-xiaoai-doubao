"""顶层 extension 能力开关（唱歌 / 联网）的行为。

extension 必须与 session 平级放在 session.create 顶层；写进 session 内部会被服务端静默忽略。
联网走官方 Web demo 的 web_2.0 模式，无需额外 API Key。
"""
import unittest

import _path  # noqa: F401

import cloud


class TopLevelExtensionTest(unittest.TestCase):
    def test_default_has_no_extension(self):
        message = cloud.session_create()
        self.assertEqual(set(message), {'type', 'session'})

    def test_music_and_websearch_on_top_level(self):
        message = cloud.session_create(enable_music=True, enable_websearch=True)
        self.assertEqual(set(message), {'type', 'session', 'extension'})
        self.assertNotIn('extension', message['session'])
        extra = message['extension']['dialog']['extra']
        self.assertTrue(extra['enable_music'])
        self.assertTrue(extra['enable_volc_websearch'])
        self.assertEqual(extra['volc_websearch_type'], 'web_2.0')

    def test_independent_switches(self):
        music = cloud.session_create(enable_music=True)
        self.assertEqual(music['extension']['dialog']['extra'], {'enable_music': True})
        web = cloud.session_create(enable_websearch=True)
        self.assertEqual(web['extension']['dialog']['extra'],
                         {'enable_volc_websearch': True, 'volc_websearch_type': 'web_2.0'})


if __name__ == '__main__':
    unittest.main()
