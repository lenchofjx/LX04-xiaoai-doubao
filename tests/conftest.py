"""Extend sys.path so the relay modules under relay/ are importable.

Run tests with:  python -m pytest tests   (or)   python -m unittest discover tests
"""
import sys
from pathlib import Path

RELAY = Path(__file__).resolve().parent.parent / 'relay'
if RELAY.is_dir():
    path = str(RELAY)
    if path not in sys.path:
        sys.path.insert(0, path)
