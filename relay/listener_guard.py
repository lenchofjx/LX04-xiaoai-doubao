"""Listening-socket failure detection shared by both relay launchers.

Both `relay/win_relay.py` (Windows) and `box/scripts/box_relay.py` (Android box /
Termux) run the same asyncio server. Keeping the detection in one tested function
is the whole point: the two launchers are copies of each other, and they drifted
once already -- the box copy grew a listener guard that the Windows copy lacked.

Why this guard exists at all (2026-12-08 incident): when the listening socket dies,
asyncio's accept callback raises OSError on every loop iteration and the exception
handler logs each one. A relay started 12-08 20:34 ran for 16 hours that way,
wrote `relay_launch.log` to 1 GB, left /data with 48 MB, dropped the 18878
listener, and the speaker reported `SESSION_FAILED SocketException`. Exiting
immediately lets the supervisor restart a healthy process instead.

The two event-loop implementations report the same failure differently, which is
the reason a plain `'accept_connection' in msg` check is not enough:

  * SelectorEventLoop (Linux / Android):
        message = "Exception in callback BaseSelectorEventLoop._accept_connection(...)"
        exception = OSError
  * ProactorEventLoop (Windows):
        message = "Accept failed on a socket"
        exception = OSError
"""

from __future__ import annotations

# Selector loop message (Linux/Android) vs Proactor loop message (Windows).
_SELECTOR_ACCEPT_MARKER = "_accept_connection("
_PROACTOR_ACCEPT_MESSAGE = "Accept failed on a socket"


def is_listener_failure(message: str, exception: BaseException | None) -> bool:
    """Return True when an asyncio exception-handler context means the listener died.

    Only an OSError raised while accepting counts. A session error, a cancelled
    task, or a plain RuntimeError must fall through to the default handler so
    normal failures are still logged instead of killing the process.
    """
    if not isinstance(exception, OSError):
        return False
    if message == _PROACTOR_ACCEPT_MESSAGE:
        return True
    return _SELECTOR_ACCEPT_MARKER in message


def socket_is_alive(sock) -> bool:
    """Return True if a listening socket still resolves its own address.

    An accept callback is not guaranteed to fire when a socket is closed under a
    running loop, so the watchers also poll this every few seconds. `getsockname()`
    raises OSError (EBADF/EINVAL) on a closed or invalidated socket.
    """
    try:
        sock.getsockname()
    except OSError:
        return False
    return True
