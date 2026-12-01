"""Fake HTTP transport for tests. No real network access."""

from __future__ import annotations

import json
import urllib.parse

from companion.httpclient import Response, TransportError


def jresp(status: int, data=None) -> Response:
    return Response(status, json.dumps(data).encode() if data is not None else b"")


class FakeTransport:
    """Routes (method, url-without-query) to a Response, a callable, or an exception.

    A list value is consumed one item per call (last item repeats).
    """

    def __init__(self, routes=None):
        self.routes = dict(routes or {})
        self.calls: list[dict] = []

    def __call__(self, method, url, headers=None, body=None, timeout=10.0):
        parts = urllib.parse.urlsplit(url)
        base = f"{parts.scheme}://{parts.netloc}{parts.path}"
        self.calls.append({"method": method, "url": url, "base": base, "headers": dict(headers or {}),
                           "body": body, "query": urllib.parse.parse_qs(parts.query)})
        key = (method, base)
        if key not in self.routes:
            raise TransportError(f"no fake route for {method} {base}")
        value = self.routes[key]
        if isinstance(value, list):
            value = value.pop(0) if len(value) > 1 else value[0]
        if isinstance(value, Exception):
            raise value
        if callable(value):
            return value(method, url, headers, body)
        return value

    def calls_to(self, method, base):
        return [c for c in self.calls if c["method"] == method and c["base"] == base]
