"""HTTP API used by the Ledger app's Jago plugin, Pub/Sub, and each person's Google sign-in in the browser."""


import base64
import hmac
import html
import logging
from collections.abc import Awaitable, Callable
from datetime import datetime
from typing import Annotated, Any
from urllib.parse import urlencode

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import HTMLResponse, JSONResponse, PlainTextResponse, RedirectResponse, Response
from pydantic import BaseModel, Field

from ..application.services import AppError, Session, is_allowed, month_range
from ..domain.models import Category, Transaction
from ..infrastructure.container import Container
from ..infrastructure.google import GmailClient, GoogleError, StaticToken
from ..infrastructure.jwt import InvalidToken
from .pages import HOME_HTML, PRIVACY_HTML

log = logging.getLogger("jago.api")

ContainerFactory = Callable[[Request], Awaitable[Container]]


# ---------------------------------------------------------------------------- schemas


class TransactionOut(BaseModel):
    id: str
    method: str
    direction: str
    amount_idr: int
    occurred_at: datetime
    name: str
    counterparty_bank: str | None
    account_last4: str | None
    pocket: str | None
    source_account: str | None
    is_internal: bool
    is_spending: bool
    fixed_account: str | None
    category_id: str | None
    categorized_by: str | None
    note: str | None
    status: str
    version: int
    written_at: datetime | None
    updated_at: datetime | None

    @staticmethod
    def of(t: Transaction) -> "TransactionOut":
        return TransactionOut(
            id=t.id, method=t.method.value, direction=t.direction.value, amount_idr=t.amount_idr,
            occurred_at=t.occurred_at, name=t.display_name, counterparty_bank=t.counterparty_bank,
            account_last4=t.account_last4, pocket=t.pocket, source_account=t.source_account, is_internal=t.is_internal, is_spending=t.is_spending,
            fixed_account=t.fixed_account, category_id=t.category_id, categorized_by=t.categorized_by,
            note=t.note, status=t.status.value, version=t.version, written_at=t.written_at, updated_at=t.updated_at,
        )  # fmt: skip


class CategoryOut(BaseModel):
    id: str
    name: str
    hledger_account: str
    icon: str | None
    sort_order: int
    archived: bool

    @staticmethod
    def of(c: Category) -> "CategoryOut":
        return CategoryOut(**{k: getattr(c, k) for k in CategoryOut.model_fields})


class MeOut(BaseModel):
    user_id: str
    email: str | None
    display_name: str | None
    role: str | None


class CategorizeIn(BaseModel):
    category_id: str | None = None
    version: int
    note: str | None = Field(default=None, max_length=200)
    remember: bool = True
    ignore: bool = False


class PushIn(BaseModel):
    # The phone's UnifiedPush endpoint (an ntfy URL), or null to stop wake-ups.
    endpoint: str | None = Field(default=None, max_length=2048)


class TokenIn(BaseModel):
    code: str = Field(min_length=16, max_length=128)
    code_verifier: str = Field(min_length=43, max_length=128)
    device_name: str | None = Field(default=None, max_length=60)


class TokenOut(BaseModel):
    token: str
    user_id: str
    email: str | None


class DeviceOut(BaseModel):
    id: str
    name: str | None
    created_at: datetime
    current: bool


class WrittenIn(BaseModel):
    # True when the phone found the entry already in the journal (typed by hand) and skipped it.
    skipped: bool = False


class QueueOut(BaseModel):
    # Pass this back as ``since`` next time.
    now: datetime
    items: list[TransactionOut]
    categories: list[CategoryOut]


class CategoryIn(BaseModel):
    name: str = Field(min_length=1, max_length=40)
    icon: str | None = None
    hledger_account: str | None = Field(default=None, pattern=r"^expenses(:[a-z0-9-]+)+$")


class CategoryPatch(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=40)
    icon: str | None = None
    hledger_account: str | None = Field(default=None, pattern=r"^expenses(:[a-z0-9-]+)+$")
    sort_order: int | None = None
    archived: bool | None = None


# ---------------------------------------------------------------------------- app


def create_app(get_container: ContainerFactory) -> FastAPI:
    app = FastAPI(title="Jago spending tracker", docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(AppError)
    async def app_error(_: Request, exc: AppError):
        return JSONResponse({"detail": str(exc)}, status_code=exc.status)

    async def container(request: Request) -> Container:
        return await get_container(request)

    C = Annotated[Container, Depends(container)]

    async def session(c: C, authorization: Annotated[str | None, Header()] = None) -> Session:
        if not authorization or not authorization.lower().startswith("bearer "):
            raise HTTPException(401, "Sign in on this phone first.")
        s = await c.auth.session_for_token(authorization[7:].strip())
        if s is None:
            raise HTTPException(401, "This phone isn't signed in any more. Sign in again.")
        return s

    S = Annotated[Session, Depends(session)]

    def require_admin(c: Container, token: str | None) -> None:
        if not c.config.admin_token or not token or not hmac.compare_digest(token, c.config.admin_token):
            raise HTTPException(403, "Admin token required.")

    # --------------------------------------------------------------------- health

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    # --------------------------------------------------------------------- public pages (Google sign-in branding)

    @app.get("/", response_class=HTMLResponse)
    async def home() -> str:
        return HOME_HTML

    @app.get("/privacy", response_class=HTMLResponse)
    async def privacy() -> str:
        return PRIVACY_HTML

    # --------------------------------------------------------------------- the app's API

    @app.get("/me", response_model=MeOut)
    async def me(s: S):
        return MeOut(
            user_id=s.user.id, email=s.user.email, display_name=s.user.display_name,
            role=s.member.role.value if s.member else None,
        )  # fmt: skip

    @app.put("/devices/me/push", status_code=204)
    async def set_push(body: PushIn, s: S, c: C):
        await c.auth.set_push_endpoint(s, body.endpoint)

    @app.delete("/devices/me", status_code=204)
    async def sign_out(s: S, c: C):
        await c.auth.unpair(s)

    @app.get("/devices", response_model=list[DeviceOut])
    async def devices(s: S, c: C):
        return [DeviceOut(**d) for d in await c.auth.devices(s)]

    @app.delete("/devices/{device_id}", status_code=204)
    async def remove_device(device_id: str, s: S, c: C):
        await c.auth.remove_device(s, device_id)

    @app.get("/queue", response_model=QueueOut)
    async def queue(s: S, c: C, since: datetime | None = None, limit: int = 200):
        now = c.clock.now().replace(microsecond=0)  # read before the query, so nothing slips between
        items = await c.transactions.queue(s, since, max(1, min(limit, 500)))
        cats = await c.categories.list(s, include_archived=True)
        return QueueOut(now=now, items=[TransactionOut.of(t) for t in items], categories=[CategoryOut.of(x) for x in cats])

    @app.post("/transactions/{txn_id}/written", response_model=TransactionOut)
    async def written(txn_id: str, body: WrittenIn, s: S, c: C):
        return TransactionOut.of(await c.transactions.mark_written(s, txn_id, body.skipped))

    @app.get("/transactions/inbox", response_model=list[TransactionOut])
    async def inbox(s: S, c: C):
        return [TransactionOut.of(t) for t in await c.transactions.inbox(s)]

    @app.get("/transactions", response_model=list[TransactionOut])
    async def transactions(
        s: S, c: C, month: Annotated[str | None, Query(pattern=r"^\d{4}-\d{2}$")] = None, limit: int = 200
    ):
        return [TransactionOut.of(t) for t in await c.transactions.list(s, month, min(limit, 1000))]

    @app.get("/transactions/{txn_id}", response_model=TransactionOut)
    async def transaction(txn_id: str, s: S, c: C):
        return TransactionOut.of(await c.transactions.get(s, txn_id))

    @app.get("/transactions/{txn_id}/history")
    async def transaction_history(txn_id: str, s: S, c: C) -> list[dict[str, Any]]:
        return await c.transactions.history(s, txn_id)

    @app.post("/transactions/{txn_id}/categorize", response_model=TransactionOut)
    async def categorize(txn_id: str, body: CategorizeIn, s: S, c: C):
        t = await c.transactions.categorize(
            s, txn_id, body.category_id, body.version, body.note, body.remember, body.ignore
        )
        return TransactionOut.of(t)

    @app.get("/categories", response_model=list[CategoryOut])
    async def categories(s: S, c: C, include_archived: bool = False):
        return [CategoryOut.of(x) for x in await c.categories.list(s, include_archived)]

    @app.post("/categories", response_model=CategoryOut, status_code=201)
    async def create_category(body: CategoryIn, s: S, c: C):
        return CategoryOut.of(await c.categories.create(s, body.name, body.icon, body.hledger_account))

    @app.patch("/categories/{category_id}", response_model=CategoryOut)
    async def update_category(category_id: str, body: CategoryPatch, s: S, c: C):
        return CategoryOut.of(await c.categories.update(s, category_id, **body.model_dump()))

    @app.get("/summary")
    async def summary(s: S, c: C, month: Annotated[str, Query(pattern=r"^\d{4}-\d{2}$")]) -> dict[str, Any]:
        return await c.reports.summary(s, month)

    @app.get("/export/journal", response_class=PlainTextResponse)
    async def export_journal(
        s: S,
        c: C,
        from_month: Annotated[str | None, Query(pattern=r"^\d{4}-\d{2}$")] = None,
        to_month: Annotated[str | None, Query(pattern=r"^\d{4}-\d{2}$")] = None,
    ):
        start = month_range(from_month)[0] if from_month else None
        end = month_range(to_month)[1] if to_month else None
        text = await c.reports.journal(s, start, end)
        return PlainTextResponse(
            text, headers={"content-disposition": 'attachment; filename="jago.journal"', "cache-control": "no-store"}
        )

    # --------------------------------------------------------------------- Pub/Sub push from Gmail

    @app.post("/pubsub/push", status_code=204)
    async def pubsub_push(c: C, request: Request, authorization: Annotated[str | None, Header()] = None):
        token = (authorization or "")[7:].strip() if (authorization or "").lower().startswith("bearer ") else ""
        try:
            await c.verifier.pubsub_push(token, c.config.pubsub_audience, c.config.pubsub_service_account)
        except InvalidToken as e:
            raise HTTPException(401, str(e)) from None
        # The push says which account changed; that account's history API says what.
        email = None
        try:
            email = (decode_pubsub_data(await request.json()) or {}).get("emailAddress")
        except (ValueError, AttributeError, TypeError):
            pass  # an unreadable body still means "something changed": sync every account
        if isinstance(email, str) and await c.repo.gmail_account(email):
            await c.sync(email)
        else:
            await c.sync()
        return Response(status_code=204)

    @app.post("/admin/sync")
    async def admin_sync(c: C, x_admin_token: Annotated[str | None, Header()] = None) -> dict[str, Any]:
        require_admin(c, x_admin_token)
        return await c.sync()

    @app.get("/admin/gmail")
    async def admin_gmail_accounts(c: C, x_admin_token: Annotated[str | None, Header()] = None) -> list[dict]:
        require_admin(c, x_admin_token)
        keep = ("email", "connected_at", "last_sync_at", "last_error", "watch_expires_at")
        return [{k: a.get(k) for k in keep} for a in await c.repo.gmail_accounts()]

    @app.delete("/admin/gmail/{email}", status_code=204)
    async def admin_gmail_disconnect(c: C, email: str, x_admin_token: Annotated[str | None, Header()] = None):
        require_admin(c, x_admin_token)
        if not await c.repo.remove_gmail_account(email):
            raise HTTPException(404, "No such Gmail account.")
        await c.oauth.forget(email)
        return Response(status_code=204)

    # --------------------------------------------------------------------- sign-in in the browser

    @app.get("/auth/start")
    async def auth_start(c: C, code_challenge: str = "", state: str = "", code_challenge_method: str = "S256"):
        """Opened by the app in a Custom Tab. Sends the browser to Google; the app's PKCE challenge waits here."""
        if code_challenge_method != "S256":
            raise HTTPException(400, "Only S256 sign-in challenges are accepted.")
        google_state, verifier = await c.auth.start(state, code_challenge)
        return RedirectResponse(
            c.oauth.consent_url(google_state, verifier), status_code=302, headers={"cache-control": "no-store"}
        )

    @app.get("/auth/google/callback")
    async def auth_callback(c: C, state: str = "", code: str | None = None, error: str | None = None):
        """Google sends the browser here. Checks who signed in, connects their Gmail, and hands the app a code."""
        req = await c.auth.claim(state) if state else None
        if req is None:
            return message_page("This sign-in has expired or was already used. Start again from the Ledger app.", 400)

        def back(**query: str) -> str:
            return APP_REDIRECT + "?" + urlencode({**query, "state": req["app_state"]})

        if error or not code:
            return message_page("Google sign-in was cancelled.", 400, back(error="cancelled"))
        try:
            tokens = await c.oauth.exchange_code(code, req["google_verifier"])
            claims = await c.verifier.google_id_token(tokens["id_token"], c.config.google_client_id)
        except (GoogleError, InvalidToken) as e:
            log.warning("sign-in failed: %s", e)
            return message_page("Google sign-in didn't finish. Try again from the app.", 400, back(error="google"))
        email = str(claims["email"]).lower()
        if not is_allowed(c.settings, email):
            return message_page(
                f"{email} isn't allowed to use this Worker. Sign in with your own allowed Google account.",
                403, back(error="not_allowed"),
            )  # fmt: skip
        try:
            probe = GmailClient(c.http, StaticToken(tokens["access_token"]), "", c.config.pubsub_topic)
            if (await probe.profile_email()).lower() != email:
                return message_page("Google returned a different Gmail account. Try again.", 400, back(error="google"))
            label_id = await probe.label_id_for(c.config.gmail_label)
        except GoogleError as e:
            log.warning("sign-in Gmail check failed: %s", e)
            return message_page("Couldn't read your Gmail labels. Try again.", 502, back(error="google"))
        if label_id is None:
            return message_page(
                f"Your Gmail has no label named {c.config.gmail_label!r}. Make the Jago filter first (see SETUP.md).",
                400, back(error="no_label"),
            )  # fmt: skip
        await c.oauth.save(email, tokens)
        user, ledger = await c.auth.sign_in(str(claims["sub"]), email)
        await c.repo.save_gmail_account(ledger, email, label_id, c.clock.now())
        app_code = await c.auth.issue_app_code(user.id, req["app_challenge"])
        # The cron starts the Gmail watch within two minutes; nothing else to do in the browser.
        return RedirectResponse(back(code=app_code), status_code=302, headers={"cache-control": "no-store"})

    @app.post("/auth/token", response_model=TokenOut)
    async def auth_token(body: TokenIn, c: C):
        """The app trades the one-time code and its PKCE verifier for this phone's own token."""
        token, s = await c.auth.redeem(body.code, body.code_verifier, body.device_name)
        return JSONResponse(
            TokenOut(token=token, user_id=s.user.id, email=s.user.email).model_dump(), headers={"cache-control": "no-store"}
        )

    return app


APP_REDIRECT = "app.hledgerapp://jago-auth"


def message_page(text: str, status: int, back_to_app: str | None = None) -> HTMLResponse:
    """A small page for the end of a sign-in that didn't go through, with a way back to the app."""
    link = f"<p><a href='{html.escape(back_to_app)}'>Back to the Ledger app</a></p>" if back_to_app else ""
    return HTMLResponse(
        "<!doctype html><meta name=viewport content='width=device-width'>"
        f"<p>{html.escape(text)}</p>{link}",
        status_code=status,
        headers={"cache-control": "no-store"},
    )


def decode_pubsub_data(body: dict[str, Any]) -> dict[str, Any]:
    """The base64 JSON Gmail puts in a Pub/Sub message: ``{"emailAddress", "historyId"}``."""
    import json

    data = body.get("message", {}).get("data", "")
    return json.loads(base64.b64decode(data or "e30="))
