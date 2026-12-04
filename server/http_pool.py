"""Shared upstream HTTP keep-alive connection pool & worker thread pool for pc-api.

Reuses persistent TCP connections to localhost services (Jellyfin, Seerr, Radarr, Sonarr,
qBittorrent) via urllib3.PoolManager while raising standard urllib.error.HTTPError /
urllib.error.URLError exceptions so existing error handling remains unchanged.
"""

import concurrent.futures
import email.message
import io
import json
import urllib.error
import urllib.request

try:
    import urllib3
    _POOL = urllib3.PoolManager(
        num_pools=16,
        maxsize=16,
        block=False,
        retries=False,
    )
except Exception:  # pragma: no cover
    urllib3 = None
    _POOL = None

SHARED_EXECUTOR = concurrent.futures.ThreadPoolExecutor(
    max_workers=16,
    thread_name_prefix="pcapi-io",
)

_IDEMPOTENT_METHODS = frozenset({"GET", "HEAD", "OPTIONS"})


def _to_email_headers(hdrs):
    msg = email.message.Message()
    if hdrs:
        for k, v in hdrs.items():
            msg[k] = v
    return msg


def request_bytes(method, url, headers=None, body=None, timeout=10.0, max_bytes=None):
    """Execute an HTTP request using the shared keep-alive pool.

    Returns (status_code, headers_dict_lower, body_bytes).
    Raises urllib.error.HTTPError on HTTP >= 400 and urllib.error.URLError on transport errors.
    """
    m = (method or "GET").upper()
    hdrs = dict(headers or {})

    if _POOL is None:
        req = urllib.request.Request(url, data=body, headers=hdrs, method=m)
        with urllib.request.urlopen(req, timeout=timeout) as r:
            data = r.read(max_bytes) if max_bytes else r.read()
            resp_hdrs = {k.lower(): v for k, v in r.headers.items()}
            return r.status, resp_hdrs, data

    attempts = 2 if m in _IDEMPOTENT_METHODS else 1
    last_err = None
    for attempt in range(attempts):
        try:
            r = _POOL.request(
                m,
                url,
                body=body,
                headers=hdrs,
                timeout=urllib3.Timeout(connect=min(float(timeout), 5.0), read=float(timeout)),
                retries=False,
                preload_content=max_bytes is None,
            )
            if max_bytes is not None:
                try:
                    data = r.read(max_bytes)
                    # Check if response ended cleanly so connection can return to keep-alive pool
                    extra = r.read(1)
                    if not extra:
                        r.release_conn()
                    else:
                        r.close()
                except Exception:
                    r.close()
                    raise
            else:
                data = r.data

            status = int(r.status)
            resp_hdrs = {k.lower(): v for k, v in r.headers.items()}
            if status >= 400:
                raise urllib.error.HTTPError(
                    url,
                    status,
                    r.reason or f"HTTP {status}",
                    _to_email_headers(r.headers),
                    io.BytesIO(data),
                )
            return status, resp_hdrs, data
        except urllib.error.HTTPError:
            raise
        except Exception as e:
            last_err = e
            # Retry once on stale keep-alive disconnect for idempotent requests
            if attempt + 1 < attempts and isinstance(e, urllib3.exceptions.ProtocolError):
                continue
            raise urllib.error.URLError(e) from e
    raise urllib.error.URLError(last_err)


def request_json(method, url, headers=None, body=None, timeout=10.0):
    """Execute an HTTP request and decode a JSON response body (or {} if empty)."""
    _, _, raw = request_bytes(method, url, headers=headers, body=body, timeout=timeout)
    return json.loads(raw) if raw and raw.strip() else {}
