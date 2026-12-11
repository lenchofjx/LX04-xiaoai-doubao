"""Repository hygiene check: no secrets, no credential files, no real LAN hosts.

Run:  python tools/check_repo_hygiene.py [repo_root]

The check is intentionally precise. A naive regex over "192.168.x.x" flags
legitimate RFC1918 *network* constants such as ``192.168.0.0/16`` inside
``relay/setup_relay.py`` -- that is a CIDR block used to validate user input,
not a real device address. So IPv4 literals are classified properly:

* ``192.168.0.0/16``  -> CIDR network block, allowed
* ``192.168.1.100``   -> plain host address, must be an allowed example
* ``8.8.8.8``         -> public address, not a LAN leak, allowed

Only the second category is reported. Allowed example hosts are the ones the
documentation already uses as placeholders.
"""
from __future__ import annotations

import ipaddress
import re
import sys
from pathlib import Path

# Example hosts used by the documentation and the example config files.
ALLOWED_HOSTS = {
    '192.168.1.100',   # relay / NAS placeholder
    '192.168.1.101',   # speaker placeholder
}

# Hosts that are meaningful but must never appear in tracked files.
SECRET_PATTERNS = (
    (re.compile(r'BEGIN [A-Z ]*PRIVATE KEY'), 'private key block'),
    (re.compile(r'\bsk-[A-Za-z0-9]{20,}'), 'api key'),
    (re.compile(r'\bAKIA[0-9A-Z]{16}\b'), 'aws access key id'),
    (re.compile(r'\bgh[pousr]_[A-Za-z0-9]{30,}'), 'github token'),
)

# Credential-bearing paths that must never be tracked.
SECRET_PATH = re.compile(
    r'(^|/)\.secrets/|(^|/)private/|\.keystore$|\.jks$|(^|/)\.env$|(^|/)credentials?\.json$',
    re.IGNORECASE,
)

# A bare IPv4 literal; the host part is classified below.
IPV4 = re.compile(r'(?<![\w.])(\d{1,3}(?:\.\d{1,3}){3})(?![\w.])')

# Files whose contents are deliberate samples of the patterns we look for.
# They are excluded from the text scan and covered by dedicated unit tests.
SAMPLE_FILES = re.compile(r'^tests/test_repo_hygiene\.py$')


def classify_ip(literal: str, line: str) -> str:
    """Return 'cidr', 'allowed', 'leak' or 'public' for one IPv4 literal."""
    try:
        address = ipaddress.IPv4Address(literal)
    except ValueError:
        return 'public'
    # Wildcard / loopback binds are not network topology, so they never leak
    # anything about the user's LAN.
    if address.is_unspecified or address.is_loopback:
        return 'public'
    # RFC5737 documentation ranges (192.0.2.0/24, 198.51.100.0/24,
    # 203.0.113.0/24) are reserved for examples and are not routable.
    if address in ipaddress.IPv4Network('192.0.2.0/24') \
            or address in ipaddress.IPv4Network('198.51.100.0/24') \
            or address in ipaddress.IPv4Network('203.0.113.0/24'):
        return 'public'
    if not address.is_private:
        return 'public'
    # A CIDR block (e.g. 192.168.0.0/16) is a range used to validate input.
    tail = line[line.find(literal) + len(literal):].lstrip()
    if tail.startswith('/'):
        return 'cidr'
    if literal in ALLOWED_HOSTS:
        return 'allowed'
    return 'leak'


def scan_text(text: str) -> list[str]:
    """Return one message per problem found in a blob of text."""
    problems: list[str] = []
    for number, line in enumerate(text.splitlines(), start=1):
        for pattern, label in SECRET_PATTERNS:
            if pattern.search(line):
                problems.append(f'line {number}: possible {label}')
        for literal in IPV4.findall(line):
            if classify_ip(literal, line) == 'leak':
                problems.append(f'line {number}: real private address {literal}')
    return problems


def iter_tracked_files(root: Path):
    """Yield (relative_path, text) for every file git tracks, plus plain files."""
    seen: set[Path] = set()
    tracked = root / '.git'
    if tracked.exists():
        import subprocess
        try:
            out = subprocess.run(
                ['git', '-C', str(root), 'ls-files', '-z'],
                capture_output=True, text=True, check=True,
            ).stdout
        except (OSError, subprocess.CalledProcessError):
            out = ''
        for name in out.split('\0'):
            if not name:
                continue
            path = root / name
            if path.is_file():
                seen.add(path)
                yield name, path
    for path in sorted(root.rglob('*')):
        if not path.is_file() or path in seen:
            continue
        if any(part in ('.git', '__pycache__', 'node_modules') for part in path.parts):
            continue
        if path.suffix.lower() in ('.png', '.jpg', '.jpeg', '.gif', '.zip', '.gz',
                                   '.jar', '.apk', '.so', '.onnx', '.ttf', '.jar'):
            continue
        seen.add(path)
        yield str(path.relative_to(root)).replace('\\', '/'), path


def check(root: Path) -> list[str]:
    problems: list[str] = []
    for name, path in iter_tracked_files(root):
        if SECRET_PATH.search(name):
            problems.append(f'{name}: credential file must not be tracked')
            continue
        if SAMPLE_FILES.match(name):
            continue
        try:
            text = path.read_text(encoding='utf-8')
        except (UnicodeDecodeError, OSError):
            continue
        for message in scan_text(text):
            problems.append(f'{name}: {message}')
    return problems


def main() -> int:
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent
    root = root.resolve()
    problems = check(root)
    if problems:
        for problem in problems:
            print(f'::error::{problem}')
        print(f'{len(problems)} problem(s) found.')
        return 1
    print('Repository hygiene check passed: no secrets, no credential files, no real LAN addresses.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
