"""Conversations the user can start, go back to and end by voice.

A voice session only lives as long as its websocket, so without persistence the
thread of a conversation died with the tab. This module keeps each conversation in
SQLite — the live (already trimmed) history, which is exactly what Otto can still
see of it — and exposes the four tools the model uses to manage them.

The store lives here, next to the tools, because ``otto/db.py`` only owns the
generic connection: the shape of a conversation is this module's business.
"""
from __future__ import annotations

import difflib
import json
import logging
import re
import time
from dataclasses import dataclass, field
from typing import Any, Iterable

from .base import Tool, ToolContext, ToolResult

log = logging.getLogger("otto.tools.conversations")

TITLE_CHARS = 60
UNTITLED = "New conversation"
#: words that say nothing about *which* conversation — they only pad a spoken query
_NOISE = {
    "the", "and", "about", "from", "with", "for", "that", "this", "those", "our", "your",
    "back", "conversation", "conversations", "chat", "thread", "one", "one's", "said", "was",
}


# ---------------------------------------------------------------------- titles
def derive_title(messages: Iterable[dict[str, Any]]) -> str:
    """The first thing the user said, squeezed onto one line.

    A title is a handle the user has to be able to say out loud ("go back to the
    one about the invoices"), so it is never an id and never blank.
    """
    for message in messages:
        if message.get("role") != "user":
            continue
        text = " ".join(str(message.get("content") or "").split())
        if text:
            return text[:TITLE_CHARS].rstrip() + ("…" if len(text) > TITLE_CHARS else "")
    return ""


def _relative(when: float, *, now: float | None = None) -> str:
    delta = max(0.0, (now or time.time()) - when)
    if delta < 90:
        return "just now"
    if delta < 3600:
        return f"{int(delta // 60)} min ago"
    if delta < 86400:
        return f"{int(delta // 3600)} h ago"
    if delta < 7 * 86400:
        return f"{int(delta // 86400)} d ago"
    return time.strftime("%Y-%m-%d", time.localtime(when))


def _title_score(needle: str, title: str) -> float:
    """How well a spoken fragment names this conversation (1.0 = certain).

    A whole-phrase match wins outright; otherwise the share of the query's
    meaningful words the title contains decides, which is what lets "the acme
    invoices" find "Invoices from Acme" without letting a stray word match.
    """
    lowered = title.lower()
    if needle in lowered:
        return 1.0
    words = [word for word in re.split(r"[^0-9a-z']+", needle) if len(word) > 2 and word not in _NOISE]
    if words:
        share = sum(1 for word in words if word in lowered) / len(words)
        if share >= 0.5:
            return 0.5 + 0.5 * share
    return difflib.SequenceMatcher(None, needle, lowered).ratio()


def _content_score(needle: str, messages: list[dict[str, Any]]) -> float:
    """Word-share of the query inside what was actually said (user turns weigh more)."""
    words = [word for word in re.split(r"[^0-9a-z']+", needle) if len(word) > 2 and word not in _NOISE]
    if not words or not messages:
        return 0.0
    said = " ".join(
        str(message.get("content") or "") for message in messages if message.get("role") == "user"
    ).lower()
    if not said:
        return 0.0
    if needle in said:
        return 1.0
    return sum(1 for word in words if word in said) / len(words)


# ----------------------------------------------------------------------- model
@dataclass(slots=True)
class Conversation:
    id: str
    user_id: str
    title: str
    created_at: float
    updated_at: float
    messages: list[dict[str, Any]] = field(default_factory=list)
    archived: bool = False

    def to_dict(self) -> dict[str, Any]:
        """Shape handed to the UI card (and to the model through ``data``)."""
        return {
            "id": self.id,
            "title": self.title,
            "messages": len(self.messages),
            "updated": self.updated_at,
            "archived": self.archived,
        }


class Conversations:
    """Data access over the ``conversations`` table, scoped to one user."""

    def __init__(self, db: Any) -> None:
        self.db = db

    # ----------------------------------------------------------------- writes
    def save(
        self,
        user_id: str,
        conversation_id: str,
        messages: list[dict[str, Any]],
        *,
        title: str = "",
    ) -> Conversation:
        """Upsert the whole history. Safe to call after every turn.

        The title is sticky: once a conversation is named, trimming the oldest
        messages (the user message the title came from) must not rename it.
        Saving also clears ``archived`` — loading an ended conversation brings it
        back to life, which is what "say resume to come back" means.
        """
        if not user_id:
            raise ValueError("a conversation needs a user")
        now = time.time()
        existing = self.get(user_id, conversation_id)
        resolved = (
            (existing.title.strip() if existing else "")
            or title.strip()
            or derive_title(messages)
            or UNTITLED
        )
        self.db.execute(
            "INSERT INTO conversations (id, user_id, title, created_at, updated_at, messages, archived) "
            "VALUES (?, ?, ?, ?, ?, ?, 0) "
            "ON CONFLICT(id) DO UPDATE SET title = excluded.title, updated_at = excluded.updated_at, "
            "messages = excluded.messages, archived = 0",
            (conversation_id, user_id, resolved[:200], now, now, json.dumps(messages, default=str)),
        )
        return Conversation(
            id=conversation_id,
            user_id=user_id,
            title=resolved,
            created_at=existing.created_at if existing else now,
            updated_at=now,
            messages=list(messages),
        )

    def archive(self, user_id: str, conversation_id: str) -> None:
        self.db.execute(
            "UPDATE conversations SET archived = 1, updated_at = ? WHERE id = ? AND user_id = ?",
            (time.time(), conversation_id, user_id),
        )

    # ------------------------------------------------------------------ reads
    def get(self, user_id: str, conversation_id: str) -> Conversation | None:
        row = self.db.query_one(
            "SELECT * FROM conversations WHERE id = ? AND user_id = ?", (conversation_id, user_id)
        )
        return self._row(row) if row else None

    def recent(self, user_id: str, *, limit: int = 10, include_archived: bool = False) -> list[Conversation]:
        sql = "SELECT * FROM conversations WHERE user_id = ?"
        if not include_archived:
            sql += " AND archived = 0"
        sql += " ORDER BY updated_at DESC LIMIT ?"
        return [self._row(row) for row in self.db.query(sql, (user_id, max(1, int(limit))))]

    def search(self, user_id: str, query: str, *, limit: int = 200) -> list[Conversation]:
        """Conversations matching a spoken reference, best first.

        Ended conversations stay findable — the model tells the user to "say
        resume to come back", so archiving must not hide them from a search.
        """
        needle = " ".join(str(query or "").split()).lower()
        if not needle:
            return []
        candidates = self.recent(user_id, limit=limit, include_archived=True)
        by_id = [c for c in candidates if c.id == needle or c.id.startswith(needle)]
        if by_id:
            return by_id[:1]
        exact = [c for c in candidates if c.title.strip().lower() == needle]
        if exact:
            return exact[:1]
        scored: list[tuple[float, Conversation]] = []
        for conversation in candidates:
            score = _title_score(needle, conversation.title)
            if score < 0.6:
                # the title is only the *first* thing said; "go back to the one about
                # the invoices" usually names something said later in the thread
                content = _content_score(needle, conversation.messages)
                score = max(score, content * 0.8)
            if score >= 0.6:
                scored.append((score, conversation))
        scored.sort(key=lambda item: (-item[0], -item[1].updated_at))
        return [conversation for _, conversation in scored]

    @staticmethod
    def _row(row: Any) -> Conversation:
        try:
            messages = json.loads(row["messages"] or "[]")
        except (ValueError, TypeError):
            log.warning("conversation %s has unreadable history", row["id"])
            messages = []
        if not isinstance(messages, list):
            messages = []
        return Conversation(
            id=str(row["id"]),
            user_id=str(row["user_id"]),
            title=str(row["title"] or ""),
            created_at=float(row["created_at"]),
            updated_at=float(row["updated_at"]),
            messages=[m for m in messages if isinstance(m, dict)],
            archived=bool(row["archived"]),
        )


# --------------------------------------------------------------- tool plumbing
def _store(ctx: ToolContext) -> Conversations | None:
    """The live session owns the store; a REST/script context borrows the database."""
    store = getattr(ctx.session, "conversations", None)
    if store is not None:
        return store
    db = getattr(getattr(ctx.integrations, "users", None), "db", None)
    return Conversations(db) if db is not None else None


def _user_id(ctx: ToolContext) -> str:
    return str(getattr(ctx.session, "user_id", "") or getattr(ctx.integrations, "user_id", "") or "")


def _unavailable() -> ToolResult:
    return ToolResult(
        ok=False,
        error="no signed-in user",
        summary="Conversations belong to a signed-in account, and this call has none.",
    )


async def _notice(ctx: ToolContext, text: str) -> None:
    """Put a line in the transcript — the user should see the switch, not only hear it."""
    session = ctx.session
    if session is None:
        return
    try:
        # the browser renders `message`; `text` keeps the event self-describing
        await session.send({"type": "notice", "level": "info", "message": text, "text": text})
    except Exception:  # noqa: BLE001 — a dropped websocket must not fail the tool
        log.info("could not announce conversation change: %s", text)


def _lines(conversations: list[Conversation]) -> str:
    return "\n".join(
        f"- {c.title} ({len(c.messages)} messages, updated {_relative(c.updated_at)})" for c in conversations
    )


def _limit(args: dict[str, Any], default: int = 10) -> int:
    try:
        return max(1, min(int(args.get("limit") or default), 50))
    except (TypeError, ValueError):
        return default


async def _list(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    store, user_id = _store(ctx), _user_id(ctx)
    if store is None or not user_id:
        return _unavailable()
    conversations = store.recent(user_id, limit=_limit(args))
    if not conversations:
        return ToolResult(
            ok=True,
            summary="No saved conversations yet — this one is saved automatically as we talk.",
            display={"kind": "conversation_list", "items": []},
        )
    return ToolResult(
        ok=True,
        summary=f"Recent conversations:\n{_lines(conversations)}\n"
        "Use conversation_resume with a few words from a title to go back to one.",
        display={"kind": "conversation_list", "items": [c.to_dict() for c in conversations]},
    )


async def _new(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    session = ctx.session
    store, user_id = _store(ctx), _user_id(ctx)
    if session is None or store is None or not user_id:
        return _unavailable()
    previous = store.save(user_id, session.conversation_id, session.messages, title=session.conversation_title)
    session.new_conversation()
    await _notice(ctx, f"Started a new conversation. '{previous.title}' is saved.")
    return ToolResult(
        ok=True,
        summary=f"New conversation started. The previous one is saved as '{previous.title}' "
        f"({len(previous.messages)} messages); say 'go back to {previous.title}' to resume it.",
        display={"kind": "conversation_new", "id": previous.id, "title": previous.title},
    )


async def _resume(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    query = " ".join(str(args.get("query") or "").split())
    session = ctx.session
    store, user_id = _store(ctx), _user_id(ctx)
    if session is None or store is None or not user_id:
        return _unavailable()
    if not query:
        return ToolResult(ok=False, error="a query is required", summary="Ask the user which conversation to go back to.")
    matches = store.search(user_id, query)
    if not matches:
        return ToolResult(
            ok=False,
            error=f"no conversation matches {query!r}",
            summary=f"No saved conversation matches '{query}'. Say 'list conversations' to hear what is saved.",
        )
    if len(matches) > 1:
        candidates = matches[:5]
        return ToolResult(
            ok=False,
            error=f"{len(matches)} conversations match {query!r}",
            summary=f"Several saved conversations match '{query}':\n{_lines(candidates)}\n"
            "Ask the user which one they mean, then call conversation_resume again with that title.",
            display={"kind": "conversation_list", "items": [c.to_dict() for c in candidates]},
        )
    target = matches[0]
    # save first: a switch must never lose the thread the user is in right now
    store.save(user_id, session.conversation_id, session.messages, title=session.conversation_title)
    session.load_conversation(target.messages, target.id, target.title)
    await _notice(ctx, f"Picked up '{target.title}' where we left it.")
    return ToolResult(
        ok=True,
        summary=f"Resumed '{target.title}' ({len(target.messages)} messages, updated "
        f"{_relative(target.updated_at)}). Continue that thread; do not ask what they wanted.",
        display={"kind": "conversation_resume", "id": target.id, "title": target.title},
    )


async def _end(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    session = ctx.session
    store, user_id = _store(ctx), _user_id(ctx)
    if session is None or store is None or not user_id:
        return _unavailable()
    saved = store.save(user_id, session.conversation_id, session.messages, title=session.conversation_title)
    store.archive(user_id, saved.id)
    session.new_conversation()
    await _notice(ctx, f"Ended '{saved.title}' — it is saved. Say resume to come back to it.")
    return ToolResult(
        ok=True,
        summary=f"Ended '{saved.title}' ({len(saved.messages)} messages); it is saved. "
        f"Say 'resume {saved.title}' to come back to it.",
        display={"kind": "conversation_end", "id": saved.id, "title": saved.title},
    )


TOOLS: list[Tool] = [
    Tool(
        name="conversation_list",
        description=(
            "List the user's recent saved conversations with their titles. Use it when the user asks "
            "what they were talking about before, or which conversations exist."
        ),
        parameters={
            "type": "object",
            "properties": {
                "limit": {"type": "integer", "description": "How many conversations to return (default 10)."}
            },
        },
        handler=_list,
        category="session",
    ),
    Tool(
        name="conversation_new",
        description=(
            "Save the current conversation and start a fresh one. Use it when the user says 'start a new "
            "conversation', 'new topic', 'forget this thread'."
        ),
        parameters={"type": "object", "properties": {}},
        handler=_new,
        category="session",
        requires_confirmation=True,
        confirmation_prompt="Start a new conversation? This one is saved first — you can come back to it by name.",
    ),
    Tool(
        name="conversation_resume",
        description=(
            "Go back to a saved conversation. Pass a few words from its title (or its id); if several "
            "match, the candidates come back so you can ask which one."
        ),
        parameters={
            "type": "object",
            "properties": {
                "query": {
                    "type": "string",
                    "description": "Words from the conversation title, e.g. 'invoices'.",
                }
            },
            "required": ["query"],
        },
        handler=_resume,
        category="session",
        requires_confirmation=True,
        confirmation_prompt=lambda args: (
            f"Switch to the conversation about '{args.get('query') or 'that'}'? This conversation is saved first."
        ),
    ),
    Tool(
        name="conversation_end",
        description=(
            "End the current conversation: it is saved and archived and a fresh one begins. Use it when "
            "the user says 'end this conversation', 'that's all for now'."
        ),
        parameters={"type": "object", "properties": {}},
        handler=_end,
        category="session",
        requires_confirmation=True,
        confirmation_prompt="End this conversation? It is saved, and you can come back to it later.",
        danger=True,
    ),
]
