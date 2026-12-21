"""Cloudflare Python Worker entry point: HTTP via FastAPI, plus one Cron Trigger."""

from workers import WorkerEntrypoint, asgi  # type: ignore[import-not-found]

from jago.api.app import create_app
from jago.infrastructure.cloudflare import D1Database, FetchHttp, KvStore, R2Store, WebCrypto
from jago.infrastructure.container import Config, Container
from jago.infrastructure.local import SystemClock

# Built at import time, so it lands in the deploy-time memory snapshot instead of
# costing CPU on every cold start.
_container: Container | None = None
_crypto = WebCrypto()


def get_container(env) -> Container:
    global _container
    if _container is None:

        def get(name):
            value = getattr(env, name, None)
            return None if value is None else str(value)

        _container = Container(
            Config.from_env(get),
            D1Database(env.DB),
            KvStore(env.KV),
            R2Store(env.RAW_MAIL) if getattr(env, "RAW_MAIL", None) is not None else None,
            FetchHttp(),
            _crypto,
            SystemClock(),
        )
    return _container


async def _from_request(request):
    return get_container(request.scope["env"])


app = create_app(_from_request)


class Default(WorkerEntrypoint):
    async def fetch(self, request):
        return await asgi.fetch(app, request, self.env)

    async def scheduled(self, controller, env, ctx):
        # Every 10 minutes: catch anything Pub/Sub missed and renew the Gmail watch
        # when it has less than a day left.
        container = get_container(self.env)
        sync = await container.sync_service()
        if sync is not None:
            result = await sync.sync()
            print("scheduled sync:", result)
