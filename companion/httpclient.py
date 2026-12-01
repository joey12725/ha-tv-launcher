"""Tiny HTTP transport abstraction over urllib.

Every outbound call in the service goes through a *transport* callable with the
signature ``transport(method, url, headers, body, timeout) -> Response``. Tests
swap in a fake transport so no real network traffic ever happens.

Upstream response bodies are never logged or forwarded to clients: they can
contain message text (Beeper) or tokens (Spotify).
"""

from __future__ import annotations

import json
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from typing import Any, Callable, Mapping, Optional


@dataclass
class Response:
    status: int
    body: bytes = b""
    headers: dict = field(default_factory=dict)

    def json(self) -> Any:
        if not self.body:
            return None
        try:
            return json.loads(self.body.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return None


class TransportError(Exception):
    """The remote service could not be reached (DNS, refused, timeout...)."""


class UpstreamError(Exception):
    """A remote service answered with an unexpected status code."""

    def __init__(self, service: str, status: Optional[int] = None, detail: str = ""):
        self.service = service
        self.status = status
        msg = f"{service} request failed"
        if status is not None:
            msg += f" (HTTP {status})"
        if detail:
            msg += f": {detail}"
        super().__init__(msg)


Transport = Callable[[str, str, Optional[Mapping[str, str]], Optional[bytes], float], Response]

# No proxies: the services we talk to are usually on localhost / the LAN.
_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def urllib_transport(
    method: str,
    url: str,
    headers: Optional[Mapping[str, str]] = None,
    body: Optional[bytes] = None,
    timeout: float = 10.0,
) -> Response:
    req = urllib.request.Request(url, data=body, method=method, headers=dict(headers or {}))
    try:
        with _opener.open(req, timeout=timeout) as resp:
            return Response(resp.status, resp.read(), {k.lower(): v for k, v in resp.headers.items()})
    except urllib.error.HTTPError as exc:
        try:
            data = exc.read()
        except Exception:  # noqa: BLE001
            data = b""
        hdrs = {k.lower(): v for k, v in (exc.headers.items() if exc.headers else [])}
        return Response(exc.code, data, hdrs)
    except (urllib.error.URLError, OSError, TimeoutError) as exc:
        # Do not include the URL (may carry query params); the reason is enough.
        reason = getattr(exc, "reason", exc)
        raise TransportError(type(reason).__name__) from exc


def json_body(data: Any) -> bytes:
    return json.dumps(data).encode("utf-8")
