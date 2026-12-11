"""The hygiene check must be precise: no false alarms, no missed leaks."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'tools'))

from check_repo_hygiene import classify_ip, scan_text  # noqa: E402


class ClassifyIpTests(unittest.TestCase):
    def test_cidr_block_is_not_a_host_leak(self):
        # relay/setup_relay.py validates user input against RFC1918 ranges.
        line = "for net in ('10.0.0.0/8','172.16.0.0/12','192.168.0.0/16'):"
        self.assertEqual(classify_ip('192.168.0.0', line), 'cidr')
        self.assertEqual(classify_ip('10.0.0.0', line), 'cidr')
        self.assertEqual(classify_ip('172.16.0.0', line), 'cidr')

    def test_documented_example_hosts_are_allowed(self):
        line = "RELAY_BIND_IP=192.168.1.100"
        self.assertEqual(classify_ip('192.168.1.100', line), 'allowed')
        line = "DEVICE_IP=192.168.1.101"
        self.assertEqual(classify_ip('192.168.1.101', line), 'allowed')

    def test_real_device_hosts_are_flagged(self):
        self.assertEqual(classify_ip('192.168.1.209', 'DEVICE_IP=192.168.1.209'), 'leak')
        self.assertEqual(classify_ip('192.168.1.120', 'host 192.168.1.120'), 'leak')
        self.assertEqual(classify_ip('10.1.2.3', 'x 10.1.2.3'), 'leak')

    def test_public_addresses_are_not_lan_leaks(self):
        self.assertEqual(classify_ip('8.8.8.8', 'dns 8.8.8.8'), 'public')
        self.assertEqual(classify_ip('1.2.6.1', 'model 1.2.6.1'), 'public')

    def test_wildcard_and_loopback_binds_are_not_leaks(self):
        # 0.0.0.0 / 127.0.0.1 describe a bind, not a device on the LAN.
        self.assertEqual(classify_ip('0.0.0.0', 'bind 0.0.0.0:18878'), 'public')
        self.assertEqual(classify_ip('127.0.0.1', 'health 127.0.0.1'), 'public')

    def test_documentation_ranges_are_not_leaks(self):
        # RFC5737 example addresses are reserved and never routable.
        self.assertEqual(classify_ip('192.0.2.41', 'default 192.0.2.41'), 'public')
        self.assertEqual(classify_ip('198.51.100.7', 'x 198.51.100.7'), 'public')
        self.assertEqual(classify_ip('203.0.113.9', 'x 203.0.113.9'), 'public')


class ScanTextTests(unittest.TestCase):
    def test_clean_text_has_no_problems(self):
        text = "RELAY_BIND_IP=192.168.1.100\nDEVICE_IP=192.168.1.101\n"
        self.assertEqual(scan_text(text), [])

    def test_real_host_is_reported_with_line_number(self):
        problems = scan_text("ok\nDEVICE_IP=192.168.1.209\n")
        self.assertEqual(len(problems), 1)
        self.assertIn('line 2', problems[0])
        self.assertIn('192.168.1.209', problems[0])

    def test_private_key_block_is_reported(self):
        problems = scan_text("-----BEGIN RSA PRIVATE KEY-----\nabc\n")
        self.assertEqual(len(problems), 1)
        self.assertIn('private key', problems[0])

    def test_api_key_pattern_is_reported(self):
        problems = scan_text("KEY = 'sk-abcdefghijklmnopqrstuvwxyz012345'\n")
        self.assertEqual(len(problems), 1)
        self.assertIn('api key', problems[0])

    def test_github_token_is_reported(self):
        problems = scan_text("token = 'ghp_0123456789abcdefghijklmnopqrstuvwxyz'\n")
        self.assertEqual(len(problems), 1)
        self.assertIn('github token', problems[0])

    def test_version_string_is_not_an_ip(self):
        self.assertEqual(scan_text("'model': '1.2.6.1',\n"), [])


if __name__ == '__main__':
    unittest.main()
