"""UnifiedPush wake-ups, through ntfy (https://ntfy.sh) or any UnifiedPush server.

The phone's push distributor (the ntfy app, from F-Droid) gives the hledger app an endpoint
URL, and the app sends it here. On news, the Worker POSTs the word ``sync`` to that URL; the
phone then fetches what changed over HTTPS with its own token. No amount, payee or category
ever passes through the push server, so the message needs no encryption, and no Google
service is involved anywhere.
"""

from __future__ import annotations

import logging
from urllib.parse import urlsplit

from ..application.ports import Http

log = logging.getLogger("jago.push")

WAKE_BODY = b"sync"


def endpoint_allowed(url: str, allowed_hosts: list[str]) -> bool:
    """Only https URLs on the configured push servers, so a phone can't make the Worker call anything else."""
    try:
        parts = urlsplit(url)
    except ValueError:
        return False
    if parts.scheme != "https" or not parts.hostname or parts.username or parts.password or parts.port not in (None, 443):
        return False
    host = parts.hostname.lower()
    return any(host == h or host.endswith("." + h) for h in (x.lower().strip() for x in allowed_hosts) if h)


class UnifiedPushNotifier:
    def __init__(self, http: Http, allowed_hosts: list[str]):
        self.http, self.allowed_hosts = http, allowed_hosts

    async def wake(self, endpoints: list[str]) -> list[str]:
        gone: list[str] = []
        for url in dict.fromkeys(endpoints):  # each phone once, in order
            if not endpoint_allowed(url, self.allowed_hosts):
                gone.append(url)
                continue
            try:
                # TTL and Urgency are the Web Push headers UnifiedPush servers read; ntfy ignores what it doesn't use.
                resp = await self.http.request(
                    "POST", url, {"content-type": "text/plain", "ttl": "86400", "urgency": "high"}, WAKE_BODY
                )
            except Exception as e:  # a push server being down must never break mail intake
                log.warning("push to %s failed: %s", urlsplit(url).hostname, e)
                continue
            # 404 and 410 mean the registration is gone (the app was uninstalled or unregistered).
            if resp.status in (404, 410):
                gone.append(url)
            elif not resp.ok:
                log.warning("push to %s answered %s", urlsplit(url).hostname, resp.status)
        return gone
