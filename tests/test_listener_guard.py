"""Tests for the shared listening-socket guard.

These pin the behaviour that the 2026-12-08 incident demanded: an accept failure
must be recognised on BOTH event-loop flavours, and nothing else may be mistaken
for one (a process that exits on a normal session error would be worse than the
original bug).
"""

import socket
import unittest
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "relay"))

from listener_guard import is_listener_failure, socket_is_alive


class ListenerFailureDetectionTest(unittest.TestCase):
    def test_selector_loop_accept_failure_is_detected(self):
        # Linux / Android: message names the private callback, exception is OSError.
        message = (
            "Exception in callback BaseSelectorEventLoop._accept_connection("
            "<asyncio.selector_events.BaseSelectorEventLoop object at 0x1>, "
            "<socket.socket>, <function>, None, 100, None, None, None)"
        )
        self.assertTrue(is_listener_failure(message, OSError(22, "Invalid argument")))

    def test_proactor_loop_accept_failure_is_detected(self):
        # Windows: fixed message string, exception is OSError.
        self.assertTrue(
            is_listener_failure("Accept failed on a socket", OSError(10038, "not a socket"))
        )

    def test_einval_and_ebadf_are_both_listener_failures(self):
        message = "Exception in callback BaseSelectorEventLoop._accept_connection(...)"
        self.assertTrue(is_listener_failure(message, OSError(22, "Invalid argument")))
        self.assertTrue(is_listener_failure(message, OSError(9, "Bad file descriptor")))

    def test_session_errors_are_not_listener_failures(self):
        # A dropped device connection must not kill the relay.
        self.assertFalse(is_listener_failure("Exception in callback handle()", ConnectionResetError()))
        self.assertFalse(is_listener_failure("Task exception was never retrieved", RuntimeError("x")))
        self.assertFalse(is_listener_failure("", ValueError("bad frame")))

    def test_non_oserror_with_accept_message_is_ignored(self):
        # Message alone is not enough: only OSError means the socket is gone.
        self.assertFalse(
            is_listener_failure("Accept failed on a socket", RuntimeError("different cause"))
        )

    def test_unrelated_oserror_is_ignored(self):
        # An OSError during a session is a session problem, not a dead listener.
        self.assertFalse(
            is_listener_failure("Exception in callback handle()", OSError(104, "Connection reset"))
        )

    def test_missing_exception_is_ignored(self):
        # asyncio also reports contexts without an exception (slow callbacks etc.).
        self.assertFalse(is_listener_failure("Executing <Task> took 1.0 seconds", None))


class SocketLivenessTest(unittest.TestCase):
    def test_open_socket_is_alive(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            sock.bind(("127.0.0.1", 0))
            sock.listen(1)
            self.assertTrue(socket_is_alive(sock))
        finally:
            sock.close()

    def test_closed_socket_is_not_alive(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.bind(("127.0.0.1", 0))
        sock.close()
        self.assertFalse(socket_is_alive(sock))


class LaunchersAgreeTest(unittest.TestCase):
    """Both launchers must use the shared guard, not their own copy.

    The bug this fixes was literally a copy drift, so assert on the source.
    """

    def _read(self, relative):
        root = Path(__file__).resolve().parent.parent
        return (root / relative).read_text(encoding="utf-8")

    def test_both_launchers_import_the_shared_guard(self):
        for launcher in ("relay/win_relay.py", "box/scripts/box_relay.py"):
            source = self._read(launcher)
            self.assertIn("from listener_guard import", source, launcher)
            self.assertIn("is_listener_failure(", source, launcher)
            self.assertIn("socket_is_alive(", source, launcher)
            # No inline re-implementation may remain.
            self.assertNotIn("'accept_connection' in msg", source, launcher)

    def test_box_copy_of_guard_matches_relay_copy(self):
        relay_copy = self._read("relay/listener_guard.py")
        box_copy = self._read("box/scripts/listener_guard.py")
        self.assertEqual(relay_copy, box_copy, "box/scripts/listener_guard.py 已漂移")


if __name__ == "__main__":
    unittest.main()
