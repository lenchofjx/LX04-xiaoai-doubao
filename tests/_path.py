"""Import the relay package before test modules load.

Kept separate from conftest.py because unittest's discovery does not load
conftest files, while it does import every ``test_*.py`` module.
"""
import sys
from pathlib import Path

RELAY = Path(__file__).resolve().parent.parent / 'relay'
if RELAY.is_dir():
    path = str(RELAY)
    if path not in sys.path:
        sys.path.insert(0, path)
