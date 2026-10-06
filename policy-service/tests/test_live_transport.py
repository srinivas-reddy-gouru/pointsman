"""F2 (review 23): ONE monotonic deadline bounds the whole call - resolution, connect, TLS, send, headers, body - and
nothing is dispatched after it. No external network: every peer is a localhost socket, and every slow phase is a
process-local seam (patched resolver, a socket whose connect never completes, a TLS peer that never answers).
"""
from __future__ import annotations

import errno
import os
import socket
import threading
import time
from collections.abc import Iterator
from typing import Any

import pytest

from policy_service.sparse_eval import live_runner as lr

TOL = 0.6     # scheduler tolerance on top of the deadline, seconds


class Peer:
    """A localhost TCP peer that records every byte it receives; optionally never answers (TLS stall)."""

    def __init__(self, answer: bool = True):
        self.srv = socket.socket()
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(16)
        self.port = self.srv.getsockname()[1]
        self.received = b""
        self.connections = 0
        self.answer = answer
        self.stop = threading.Event()
        self.t = threading.Thread(target=self._run, daemon=True)
        self.t.start()

    def _run(self) -> None:
        self.srv.settimeout(0.1)
        while not self.stop.is_set():
            try:
                c, _ = self.srv.accept()
            except OSError:
                continue
            self.connections += 1
            threading.Thread(target=self._serve, args=(c,), daemon=True).start()

    def _serve(self, c: socket.socket) -> None:
        c.settimeout(0.1)
        buf = b""
        while not self.stop.is_set():
            try:
                d = c.recv(65536)
            except TimeoutError:
                continue
            except OSError:
                break
            if not d:
                break
            buf += d
            self.received += d
            if self.answer and b"\r\n\r\n" in buf:
                body = b'{"ok":true}'
                c.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s" % (len(body), body))
                break
        c.close()

    def close(self) -> None:
        self.stop.set()
        self.srv.close()


@pytest.fixture
def peer() -> Iterator[Peer]:
    p = Peer()
    yield p
    p.close()


@pytest.fixture
def silent_peer() -> Iterator[Peer]:
    p = Peer(answer=False)
    yield p
    p.close()


def post(url: str, timeout: float = 0.5, **kw: Any) -> lr.HttpResult:
    return lr.http_post(url, "/v1/chat/completions", b'{"x":1}', {"Authorization": "Bearer k"}, timeout, 4096, **kw)


def open_fds() -> int:
    for d in ("/dev/fd", "/proc/self/fd"):
        if os.path.isdir(d):
            return len(os.listdir(d))
    return -1


def test_a_healthy_call_still_works(peer: Peer) -> None:
    r = post(f"http://127.0.0.1:{peer.port}")
    assert r.sent and r.status == 200 and r.error is None


def test_a_stalled_resolver_is_bounded_and_nothing_is_sent(peer: Peer, monkeypatch: pytest.MonkeyPatch) -> None:
    real = socket.getaddrinfo

    def slow(*a: Any, **k: Any) -> Any:
        time.sleep(2.0)
        return real("127.0.0.1", peer.port, type=socket.SOCK_STREAM)

    monkeypatch.setattr(socket, "getaddrinfo", slow)
    t = time.monotonic()
    r = post(f"http://gateway.invalid:{peer.port}", timeout=0.3)
    assert time.monotonic() - t < 0.3 + TOL
    assert r.sent is False and r.error == "connect_timeout"
    time.sleep(2.2)                                   # the resolver returns late: it must not connect or send
    assert peer.connections == 0 and peer.received == b""


def test_a_connect_that_never_completes_is_bounded(monkeypatch: pytest.MonkeyPatch) -> None:
    class Hanging:
        """connect_ex says 'in progress'; the readiness wait below never reports it writable."""
        closed = False

        def setblocking(self, flag: bool) -> None:
            pass

        def connect_ex(self, addr: Any) -> int:
            return errno.EINPROGRESS

        def close(self) -> None:
            Hanging.closed = True

    waited: list[float] = []

    def never_ready(r: Any, w: Any, x: Any, timeout: float) -> tuple[list[Any], list[Any], list[Any]]:
        waited.append(timeout)
        time.sleep(timeout)                          # the handshake does not complete within the remaining time
        return [], [], []

    monkeypatch.setattr(lr, "_new_socket", lambda family: Hanging())
    monkeypatch.setattr(lr, "_io_wait", never_ready)
    t = time.monotonic()
    r = post("http://127.0.0.1:9", timeout=0.3)
    assert time.monotonic() - t < 0.3 + TOL
    assert r.sent is False and r.error == "connect_timeout" and Hanging.closed
    assert waited and max(waited) <= 0.3            # the wait was the REMAINING deadline, never longer


def test_a_tls_handshake_that_never_answers_is_bounded_and_sends_no_request(silent_peer: Peer) -> None:
    t = time.monotonic()
    r = post(f"https://localhost:{silent_peer.port}", timeout=0.4)
    assert time.monotonic() - t < 0.4 + TOL
    assert r.sent is False and r.error == "connect_timeout"
    time.sleep(0.2)
    assert b"POST" not in silent_peer.received and b"Bearer" not in silent_peer.received


def test_expiry_immediately_before_send_sends_nothing(peer: Peer, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(lr, "_before_send", lambda: time.sleep(0.5))
    r = post(f"http://127.0.0.1:{peer.port}", timeout=0.2)
    time.sleep(0.2)
    assert r.sent is False and r.error == "connect_timeout"
    assert b"POST" not in peer.received


def test_the_run_deadline_bounds_the_call(peer: Peer) -> None:
    t = time.monotonic()
    r = post(f"http://127.0.0.1:{peer.port}", timeout=30, run_deadline=time.time() - 1)
    assert time.monotonic() - t < TOL
    assert r.sent is False and r.error == "run_deadline"
    assert peer.connections == 0


def test_no_resolver_thread_or_descriptor_is_left_behind(peer: Peer, monkeypatch: pytest.MonkeyPatch) -> None:
    real = socket.getaddrinfo

    def slow(*a: Any, **k: Any) -> Any:
        time.sleep(0.6)
        return real("127.0.0.1", peer.port, type=socket.SOCK_STREAM)

    before_fds = open_fds()
    monkeypatch.setattr(socket, "getaddrinfo", slow)
    for _ in range(3):
        post(f"http://gateway.invalid:{peer.port}", timeout=0.1)
    time.sleep(1.0)                                    # every late resolver has returned
    assert [t for t in threading.enumerate() if t.name.startswith("live-resolve")] == []
    monkeypatch.setattr(socket, "getaddrinfo", real)
    for _ in range(5):
        assert post(f"http://127.0.0.1:{peer.port}").status == 200
    assert open_fds() <= before_fds + 1                # sockets closed (one descriptor of scheduler slack)


def test_resolver_threads_are_bounded(peer: Peer, monkeypatch: pytest.MonkeyPatch) -> None:
    release = threading.Event()
    real = socket.getaddrinfo

    def stuck(*a: Any, **k: Any) -> Any:
        release.wait(10)
        return real("127.0.0.1", peer.port, type=socket.SOCK_STREAM)

    monkeypatch.setattr(socket, "getaddrinfo", stuck)
    results = [post(f"http://gateway.invalid:{peer.port}", timeout=0.05) for _ in range(lr.RESOLVER_SLOTS_MAX + 3)]
    live = [t for t in threading.enumerate() if t.name.startswith("live-resolve")]
    assert len(live) <= lr.RESOLVER_SLOTS_MAX
    assert {r.error for r in results} <= {"connect_timeout", "resolver_busy"}
    assert any(r.error == "resolver_busy" for r in results)
    assert all(r.sent is False for r in results)
    release.set()
