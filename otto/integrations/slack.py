"""Slack client — Web API over a bot token.

All calls funnel through :meth:`SlackClient._call`, which posts form-encoded
payloads and translates Slack's ``ok=false`` bodies into ``IntegrationError``.
"""
from __future__ import annotations

import asyncio
import difflib
import json
import logging
import re
import time
from pathlib import Path
from typing import Any, Iterable

import httpx

from . import IntegrationError, NotConfigured

log = logging.getLogger("otto.integrations.slack")

API_BASE = "https://slack.com/api"
TIMEOUT_S = 20.0
PAGE_SIZE = 200

#: channel / group / DM ids are passed through resolve_channel untouched
_CHANNEL_ID = re.compile(r"^[CGD][A-Z0-9]{6,}$")

#: how long a resolved user id → name mapping stays warm
NAME_TTL_S = 1800.0
#: how long a channel list stays warm (resolution + list_channels hit it a lot)
CHANNEL_TTL_S = 300.0
#: users.info lookups per call — the fast path in single-workspace teams
NAME_LOOKUP_BUDGET = 250
#: how many users.info calls to keep in flight
NAME_LOOKUP_CONCURRENCY = 8
#: users.list pages (200 members each) per directory refresh
DIRECTORY_PAGES_PER_CALL = 20
#: how long a complete directory stays fresh
DIRECTORY_TTL_S = 6 * 3600
#: Slack caps conversations.history at 999 messages per page
HISTORY_PAGE = 999


def _normalize_channel(value: str) -> str:
    """Slack channel names are lowercase and hyphenated: "Money Laundering" → money-laundering."""
    flat = re.sub(r"[\s_]+", "-", str(value or "").strip().lstrip("#").lower())
    return flat.strip("-")


def _channel_key(value: str) -> str:
    """Comparison key: people say "the guys" for #theguys, so ignore every separator."""
    return re.sub(r"[^a-z0-9]", "", str(value or "").lower())


def _clean_name(value: Any) -> str:
    """Slack hands out zero-width spaces and stray padding as display names."""
    return " ".join(str(value or "").replace("\u200b", " ").split())


def _oldest_ts(messages: list[dict[str, Any]]) -> float | None:
    stamps = []
    for message in messages:
        try:
            stamps.append(float(message.get("ts") or 0))
        except (TypeError, ValueError):
            continue
    return min(stamps) if stamps else None


def _retry_after(response: Any, default: float = 1.0) -> float:
    raw = ""
    try:
        raw = str(response.headers.get("Retry-After") or "")
    except Exception:  # noqa: BLE001 - headers are optional in fakes
        raw = ""
    try:
        return min(max(float(raw), 0.0), 5.0) if raw else default
    except ValueError:
        return default


def _permalink(channel: str, ts: str) -> str:
    """Deep link for a message; ``slack.com/archives`` redirects to the workspace."""
    if not ts:
        return ""
    stamp = str(ts).replace(".", "")
    return f"https://slack.com/archives/{channel}/p{stamp}"


class SlackClient:
    def __init__(self, settings, token: str | None = None) -> None:
        self.settings = settings
        #: per-user token when running in server mode, env token otherwise
        self._token = str(token or "").strip()
        self._http: httpx.AsyncClient | None = None
        self._users_cache: list[dict[str, Any]] | None = None
        #: id → display name, filled lazily per author we actually see
        self._names: dict[str, str] = {}
        self._names_at = 0.0
        #: users.info can answer with `member: null` on some workspaces (Grid);
        #: after that we stop asking and use the cached users.list directory
        self._info_usable: bool | None = None
        #: channel caches (name ↔ id resolution walks these)
        self._mine: list[dict[str, Any]] | None = None
        self._mine_at = 0.0
        self._directory: list[dict[str, Any]] | None = None
        self._directory_at = 0.0

    @property
    def token(self) -> str:
        return self._token or str(self.settings.slack_bot_token or "").strip()

    @property
    def configured(self) -> bool:
        return bool(self.token)

    # ------------------------------------------------------------------ plumbing
    @property
    def _client(self) -> httpx.AsyncClient:
        if self._http is None:
            self._http = httpx.AsyncClient(timeout=TIMEOUT_S)
        return self._http

    async def aclose(self) -> None:
        if self._http is not None:
            await self._http.aclose()
            self._http = None

    def status(self) -> dict[str, Any]:
        if self.configured:
            return {"configured": True, "connected": True, "team": None, "detail": "Slack bot token is configured"}
        return {
            "configured": False,
            "connected": False,
            "team": None,
            "detail": "No Slack bot token — add one in Settings → Connections",
        }

    # ------------------------------------------------------------------ http seam
    async def _call(self, method: str, *, _retried: bool = False, **payload: Any) -> dict[str, Any]:
        token = self.token
        if not token:
            raise NotConfigured("Slack bot token is missing — add one in Settings → Connections")
        url = f"{API_BASE}/{method}"
        headers = {"Authorization": f"Bearer {token}"}
        try:
            response = await self._client.post(url, data=_form(payload), headers=headers)
        except httpx.HTTPError as exc:
            raise IntegrationError(f"Slack {method} request failed: {exc}") from exc
        if response.status_code == 429 and not _retried:
            # Slack tells us how long to wait; one retry keeps a read alive
            delay = _retry_after(response)
            log.warning("Slack %s rate limited — retrying in %.1fs", method, delay)
            await asyncio.sleep(delay)
            return await self._call(method, _retried=True, **payload)
        if response.status_code >= 400:
            raise IntegrationError(
                f"Slack {method} failed with HTTP {response.status_code}: {_excerpt(response)}"
            )
        try:
            data = response.json()
        except ValueError as exc:
            raise IntegrationError(
                f"Slack {method} returned a non-JSON body: {_excerpt(response)}"
            ) from exc
        if not isinstance(data, dict):
            raise IntegrationError(
                f"Slack {method} returned an unexpected body: {_excerpt(response)}"
            )
        if not data.get("ok"):
            error = str(data.get("error") or "unknown_error")
            raise IntegrationError(_slack_error(method, error, data))
        return data

    # ------------------------------------------------------------------ channels
    async def channels(self, limit: int = 200) -> list[dict[str, Any]]:
        if self._directory is not None and (time.monotonic() - self._directory_at) < CHANNEL_TTL_S:
            return self._directory[:limit]
        out: list[dict[str, Any]] = []
        cursor = ""
        while len(out) < limit:
            payload: dict[str, Any] = {
                "types": "public_channel,private_channel",
                "exclude_archived": True,
                "limit": min(PAGE_SIZE, max(1, limit - len(out))),
            }
            if cursor:
                payload["cursor"] = cursor
            data = await self._call("conversations.list", **payload)
            for channel in data.get("channels") or []:
                out.append(
                    {
                        "id": str(channel.get("id") or ""),
                        "name": str(channel.get("name") or ""),
                        "is_private": bool(channel.get("is_private")),
                        "is_im": bool(channel.get("is_im")),
                        "member_count": int(channel.get("num_members") or 0),
                        "topic": str((channel.get("topic") or {}).get("value") or ""),
                    }
                )
            cursor = str((data.get("response_metadata") or {}).get("next_cursor") or "")
            if not cursor:
                break
        self._directory = out
        self._directory_at = time.monotonic()
        return out[:limit]

    async def my_channels(self, limit: int = 400) -> list[dict[str, Any]]:
        """Channels *this account* is a member of — the ones the user means.

        ``conversations.list`` is the whole workspace (300+ channels here, paginated
        and ordered by creation), so a private channel the user cares about can sit
        beyond any page limit and "not be found". ``users.conversations`` answers with
        their membership only — 66 channels in one fast call.
        """
        if self._mine is not None and (time.monotonic() - self._mine_at) < CHANNEL_TTL_S:
            return self._mine[:limit]
        out: list[dict[str, Any]] = []
        cursor = ""
        while len(out) < limit:
            payload: dict[str, Any] = {
                "types": "public_channel,private_channel",
                "exclude_archived": True,
                "limit": min(PAGE_SIZE, max(1, limit - len(out))),
            }
            if cursor:
                payload["cursor"] = cursor
            try:
                data = await self._call("users.conversations", **payload)
            except IntegrationError as exc:
                # older/CPS tokens may not have users:read — fall back below
                log.warning("users.conversations unavailable: %s", exc)
                return []
            for channel in data.get("channels") or []:
                out.append(
                    {
                        "id": str(channel.get("id") or ""),
                        "name": str(channel.get("name") or ""),
                        "is_private": bool(channel.get("is_private")),
                        "is_im": bool(channel.get("is_im")),
                        "member_count": int(channel.get("num_members") or 0),
                        "topic": str((channel.get("topic") or {}).get("value") or ""),
                        "member": True,
                    }
                )
            cursor = str((data.get("response_metadata") or {}).get("next_cursor") or "")
            if not cursor:
                break
        self._mine = out[:limit]
        self._mine_at = time.monotonic()
        return self._mine

    async def resolve_channel_info(self, name_or_id: str) -> tuple[str, str]:
        """(id, canonical name) — so summaries say #money-laundering, not the spoken words."""
        value = str(name_or_id or "").strip()
        if not value:
            raise IntegrationError("a Slack channel name or id is required")
        if _CHANNEL_ID.match(value):
            for channel in await self.my_channels():
                if str(channel.get("id") or "") == value:
                    return value, str(channel.get("name") or value)
            return value, value
        key = _channel_key(value)
        for source in ("mine", "directory"):
            channels = await (self.my_channels() if source == "mine" else self.channels(limit=1000))
            for channel in channels:
                name = str(channel.get("name") or "")
                if _channel_key(name) == key:
                    return str(channel.get("id") or ""), name
            if source == "mine":
                # unique near match in the account's own channels wins over a sweep
                found = self._near_match(channels, key)
                if found:
                    log.info("Slack channel %r resolved to #%s", value, found[1])
                    return found
        mine = await self.my_channels()
        options = self.candidates(mine, value)
        hint = (" Did you mean " + ", ".join(f"#{name}" for name in options) + "?") if options else ""
        raise IntegrationError(
            f"Slack channel '{value}' not found in this account's channels.{hint}"
            " (slack_list_channels lists them; a private channel is only visible to its members)"
        )

    @staticmethod
    def candidates(channels: list[dict[str, Any]], query: str, limit: int = 5) -> list[str]:
        """Channel names closest to a spoken fragment — used for "did you mean"."""
        names = [str(channel.get("name") or "") for channel in channels if channel.get("name")]
        key = _channel_key(query)
        if not key:
            return names[:limit]
        scored: list[tuple[float, str]] = []
        for name in names:
            name_key = _channel_key(name)
            if key in name_key or name_key in key:
                scored.append((1.0, name))
            else:
                scored.append((difflib.SequenceMatcher(None, key, name_key).ratio(), name))
        scored.sort(key=lambda item: -item[0])
        return [name for score, name in scored[:limit] if score >= 0.6]

    @staticmethod
    def _near_match(channels: list[dict[str, Any]], wanted_key: str) -> tuple[str, str] | None:
        names = SlackClient.candidates(channels, wanted_key, limit=2)
        ids = {str(channel.get("name") or ""): str(channel.get("id") or "") for channel in channels}
        # one clear winner (and no close second) is safe to adopt
        if len(names) == 1 or (
            len(names) > 1
            and difflib.SequenceMatcher(None, _channel_key(names[0]), wanted_key).ratio()
            > difflib.SequenceMatcher(None, _channel_key(names[1]), wanted_key).ratio() + 0.15
        ):
            return ids[names[0]], names[0]
        return None

    async def resolve_channel(self, name_or_id: str) -> str:
        """Just the id — see resolve_channel_info for the canonical name too."""
        channel_id, _ = await self.resolve_channel_info(name_or_id)
        return channel_id

    # ------------------------------------------------------------------- messages
    async def history(
        self,
        channel: str,
        limit: int = 20,
        oldest: float | str | None = None,
        latest: float | str | None = None,
    ) -> list[dict[str, Any]]:
        """Up to ``limit`` messages, optionally inside ``oldest``..``latest``.

        Pages with ``next_cursor`` instead of stopping at Slack's 999-per-page cap,
        so "the last three days" is one call for the caller.
        """
        wanted = max(1, int(limit))
        try:
            floor = float(oldest) if oldest else None
        except (TypeError, ValueError):
            floor = None
        try:
            ceiling = float(latest) if latest else None
        except (TypeError, ValueError):
            ceiling = None

        # Pages are walked newest → oldest and the window is applied here, not via
        # Slack's ``oldest`` parameter: a windowed first page intermittently comes
        # back empty (``ok: true, messages: []``) even when the range has messages,
        # which made "summarise the last 3 days" fail or need a retry.
        messages: list[dict[str, Any]] = []
        cursor = ""
        for _ in range(20):  # hard stop: ~20k messages
            payload: dict[str, Any] = {"channel": channel, "limit": min(max(wanted - len(messages), 1), HISTORY_PAGE)}
            if cursor:
                payload["cursor"] = cursor
            data = await self._call("conversations.history", **payload)
            batch = list(data.get("messages") or [])
            if not batch:
                break
            messages.extend(batch)
            oldest_ts = _oldest_ts(batch)
            if floor is not None and oldest_ts is not None and oldest_ts < floor:
                break  # we have walked past the window
            cursor = str((data.get("response_metadata") or {}).get("next_cursor") or "")
            if len(messages) >= wanted or not cursor or not data.get("has_more"):
                break

        def _ts(message: dict[str, Any]) -> float | None:
            try:
                return float(message.get("ts") or 0) or None
            except (TypeError, ValueError):
                return None

        if floor is not None:
            messages = [m for m in messages if (_ts(m) or 0) >= floor]
        if ceiling is not None:
            messages = [m for m in messages if (_ts(m) or 0) <= ceiling]
        messages = messages[:wanted]
        messages.reverse()  # Slack returns newest first; callers want oldest first
        names = await self.resolve_names(str(message.get("user") or "") for message in messages)
        out: list[dict[str, Any]] = []
        for message in messages:
            text = str(message.get("text") or "")
            if message.get("subtype") == "bot_message" and not text.strip():
                continue
            user_id = str(message.get("user") or "")
            ts = str(message.get("ts") or "")
            out.append(
                {
                    "ts": ts,
                    "user": user_id,
                    "user_name": names.get(user_id) or str(message.get("username") or "") or user_id,
                    "text": text,
                    "thread_ts": str(message.get("thread_ts") or ""),
                    "replies": len(message.get("replies") or []),
                    "permalink": _permalink(channel, ts),
                }
            )
        return out

    async def search(self, query: str, count: int = 10) -> list[dict[str, Any]]:
        data = await self._call(
            "search.messages",
            query=query,
            count=int(count),
            sort="timestamp",
            sort_dir="desc",
        )
        matches = (data.get("messages") or {}).get("matches") or []
        # search results already carry the author's handle — no lookups needed
        names = await self.resolve_names(
            str(match.get("user") or "") for match in matches if not match.get("username")
        )
        out: list[dict[str, Any]] = []
        for match in matches:
            channel = match.get("channel") or {}
            user_id = str(match.get("user") or "")
            out.append(
                {
                    "ts": str(match.get("ts") or ""),
                    "channel": str(channel.get("id") or ""),
                    "channel_name": str(channel.get("name") or ""),
                    "user": user_id,
                    "user_name": names.get(user_id) or str(match.get("username") or "") or user_id,
                    "text": str(match.get("text") or ""),
                    "permalink": str(match.get("permalink") or ""),
                }
            )
        return out

    async def post_message(
        self,
        channel: str,
        text: str,
        thread_ts: str | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {"channel": channel, "text": text, "unfurl_links": False}
        if thread_ts:
            payload["thread_ts"] = str(thread_ts)
        data = await self._call("chat.postMessage", **payload)
        return {
            "ok": bool(data.get("ok")),
            "ts": str(data.get("ts") or ""),
            "channel": str(data.get("channel") or channel),
        }

    # ---------------------------------------------------------------------- users
    async def users(self) -> list[dict[str, Any]]:
        if self._users_cache is not None:
            return self._users_cache
        out: list[dict[str, Any]] = []
        cursor = ""
        while True:
            payload: dict[str, Any] = {"limit": PAGE_SIZE}
            if cursor:
                payload["cursor"] = cursor
            data = await self._call("users.list", **payload)
            for member in data.get("members") or []:
                profile = member.get("profile") or {}
                out.append(
                    {
                        "id": str(member.get("id") or ""),
                        "name": str(member.get("name") or ""),
                        "real_name": str(profile.get("real_name") or member.get("real_name") or ""),
                        "email": str(profile.get("email") or ""),
                        "is_bot": bool(member.get("is_bot")),
                    }
                )
            cursor = str((data.get("response_metadata") or {}).get("next_cursor") or "")
            if not cursor:
                break
        self._users_cache = out
        return out

    async def resolve_names(self, user_ids: Iterable[str]) -> dict[str, str]:
        """id → display name for just the ids we are about to show.

        Workspaces can have tens of thousands of members (``users.list`` is 200 per
        page — 60+ requests, rate-limited), while a read usually mentions a handful
        of people. So we look up the authors we actually see, once, and cache them.
        """
        wanted = {str(uid) for uid in user_ids if uid and str(uid) != "None"}
        if not wanted:
            return {}
        if self._names and (time.monotonic() - self._names_at) > NAME_TTL_S:
            self._names.clear()
        unknown = sorted(uid for uid in wanted if uid not in self._names)[:NAME_LOOKUP_BUDGET]
        if unknown:
            await self._fill_from_users_info(unknown)
            missing = [uid for uid in unknown if uid not in self._names]
            # Only fall back to the users.list directory when users.info is unusable:
            # on a 10k-member workspace that walk is rate limited and slow, and one
            # missing display name is not worth 15 seconds.
            if missing and self._info_usable is False:
                directory = await self._directory()
                for uid in missing:
                    name = directory.get(uid)
                    if name:
                        self._names[uid] = name
        self._names_at = time.monotonic()
        return {uid: self._names.get(uid, uid) for uid in wanted}

    async def _fill_from_users_info(self, user_ids: list[str]) -> None:
        """users.info: one call per author. Some workspaces answer ``member: null``
        for everything (Enterprise Grid), so we stop after a few empty replies."""
        if self._info_usable is False:
            return
        gate = asyncio.Semaphore(NAME_LOOKUP_CONCURRENCY)
        answered = 0

        async def lookup(uid: str) -> None:
            nonlocal answered
            async with gate:
                try:
                    data = await self._call("users.info", user=uid)
                except IntegrationError as exc:
                    log.warning("could not resolve Slack user %s: %s", uid, exc)
                    return
            member = data.get("user") or data.get("member") or {}
            profile = member.get("profile") or {}
            name = _clean_name(profile.get("real_name") or member.get("real_name") or member.get("name"))
            if name:
                self._names[uid] = name
                answered += 1

        probe = user_ids[:3]
        await asyncio.gather(*(lookup(uid) for uid in probe))
        if answered == 0:
            self._info_usable = False
            return
        self._info_usable = True
        rest = user_ids[3:]
        if rest:
            await asyncio.gather(*(lookup(uid) for uid in rest))

    def _directory_file(self):
        root = getattr(self.settings, "root", None)
        base = root if root is not None else Path(".")
        return Path(base) / "data" / "slack_users.json"

    async def _directory(self) -> dict[str, str]:
        """Cached id → name map built from users.list, resumed across calls.

        A big workspace has 10k+ members (60+ users.list pages, rate limited), so
        the walk continues where the last call stopped and is cached on disk for
        ``DIRECTORY_TTL_S``. Names are a nicety — an unknown id degrades to the id.
        """
        path = self._directory_file()
        state: dict[str, Any] = {}
        try:
            state = json.loads(path.read_text())
        except (OSError, ValueError):
            state = {}
        names: dict[str, str] = dict(state.get("names") or {})
        cursor = str(state.get("cursor") or "")
        complete = bool(state.get("complete"))
        fetched_at = float(state.get("fetched_at") or 0)
        if complete and (time.time() - fetched_at) < DIRECTORY_TTL_S:
            return names

        for _ in range(DIRECTORY_PAGES_PER_CALL):
            payload: dict[str, Any] = {"limit": PAGE_SIZE}
            if cursor:
                payload["cursor"] = cursor
            try:
                data = await self._call("users.list", **payload)
            except IntegrationError as exc:
                log.warning("could not read the Slack user directory: %s", exc)
                break
            for member in data.get("members") or []:
                uid = str(member.get("id") or "")
                if not uid:
                    continue
                profile = member.get("profile") or {}
                names[uid] = _clean_name(
                    profile.get("real_name") or member.get("real_name") or member.get("name")
                ) or uid
            cursor = str((data.get("response_metadata") or {}).get("next_cursor") or "")
            if not cursor:
                complete = True
                fetched_at = time.time()
                break

        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps({"names": names, "cursor": cursor, "complete": complete, "fetched_at": fetched_at}))
        except OSError as exc:  # noqa: BLE001 - cache is best-effort
            log.debug("could not cache the Slack user directory: %s", exc)
        return names

    async def _user_names(self) -> dict[str, str]:
        """Every member of the workspace. Avoid in big workspaces — see resolve_names."""
        try:
            members = await self.users()
        except IntegrationError as exc:
            log.warning("could not resolve Slack user names: %s", exc)
            return {}
        return {
            member["id"]: (member["real_name"] or member["name"] or member["id"])
            for member in members
            if member["id"]
        }


# ------------------------------------------------------------------ payload helpers
def _form(payload: dict[str, Any]) -> dict[str, str]:
    """Form-encode values; Slacks wants lowercase booleans and no ``None`` keys."""
    out: dict[str, str] = {}
    for key, value in payload.items():
        if value is None:
            continue
        if isinstance(value, bool):
            out[key] = "true" if value else "false"
        else:
            out[key] = str(value)
    return out


def _excerpt(response: httpx.Response, limit: int = 300) -> str:
    text = " ".join(str(getattr(response, "text", "") or "").split())
    return text[:limit]


def _slack_error(method: str, error: str, data: Any) -> str:
    if error == "missing_scope":
        needed = ""
        if isinstance(data, dict):
            needed = str(data.get("needed") or "")
        if needed:
            return (
                f"Slack {method} failed: missing_scope — the bot token needs '{needed}'. "
                "Add it in the Slack app's OAuth scopes and reinstall the app."
            )
        return (
            f"Slack {method} failed: missing_scope — the bot token lacks a required OAuth scope. "
            "Check the app's OAuth scopes and reinstall it."
        )
    return f"Slack {method} failed: {error}"
