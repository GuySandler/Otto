"""Slack tools — read, search, digest, send (send asks first)."""
from __future__ import annotations

import asyncio
import logging
import time
from typing import Any

from ..settings import get_current
from .base import Tool, ToolContext, ToolResult

log = logging.getLogger("otto.tools.slack")

#: hard cap on how many messages one digest may pull (a busy channel is ~1.3k/day)
DIGEST_MAX_MESSAGES = 2000
#: characters of transcript per summarisation chunk
DIGEST_CHUNK_CHARS = 6000
#: chunks summarised at once
DIGEST_CONCURRENCY = 8
#: most chunks one digest will read (beyond that the window is too wide)
DIGEST_MAX_CHUNKS = 16
#: stop summarising after this many seconds and merge whatever is ready
DIGEST_BUDGET_S = 140.0
#: output budgets — thinking models spend tokens on reasoning before any content
DIGEST_CHUNK_TOKENS = 900
DIGEST_MERGE_TOKENS = 1200


def _slack(ctx: ToolContext):
    return ctx.integrations.slack


def _ready(ctx: ToolContext) -> bool:
    """Per-session check: does this signed-in account have a Slack token?"""
    try:
        return bool(ctx.integrations.slack.configured)
    except Exception:  # noqa: BLE001
        return False


def _short(text: str, limit: int = 200) -> str:
    text = " ".join(str(text or "").split())
    return text if len(text) <= limit else text[: limit - 1].rstrip() + "…"


def _card_message(message: dict[str, Any], channel: str) -> dict[str, Any]:
    return {
        "channel": channel,
        "user": message.get("user_name") or message.get("user", ""),
        "text": _short(message.get("text", ""), 600),
        "ts": message.get("ts", ""),
        "permalink": message.get("permalink", ""),
        "replies": message.get("replies") or 0,
    }


async def _channels(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    channels = await _slack(ctx).channels(limit=min(int(args.get("limit") or 100), 400))
    if not channels:
        return ToolResult(ok=True, summary="No channels visible to this bot.", display={"kind": "list", "items": []})
    names = [c["name"] for c in channels]
    return ToolResult(
        ok=True,
        summary="Channels: " + ", ".join(names[:60]),
        display={"kind": "slack_channels", "items": channels},
    )


def _window(args: dict[str, Any]) -> float | None:
    """Turn ``days``/``hours`` into a Slack ``oldest`` epoch, if either was given."""
    try:
        days = float(args.get("days") or 0)
        hours = float(args.get("hours") or 0)
    except (TypeError, ValueError):
        return None
    seconds = days * 86400 + hours * 3600
    return time.time() - seconds if seconds > 0 else None


def _stamp(ts: str) -> str:
    try:
        return time.strftime("%a %H:%M", time.localtime(float(ts)))
    except (TypeError, ValueError):
        return ""


async def _read(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    channel = str(args.get("channel") or "").strip()
    if not channel:
        channel = get_current().slack_default_channel
    if not channel:
        return ToolResult(ok=False, error="channel is required (name like 'general' or a channel id)")
    limit = min(max(int(args.get("limit") or 30), 1), 500)
    oldest = _window(args)
    resolved, label = await _slack(ctx).resolve_channel_info(channel)
    messages = await _slack(ctx).history(resolved, limit=limit, oldest=oldest)
    if not messages:
        return ToolResult(
            ok=True,
            summary=f"No messages in #{label}{' in that window' if oldest else ''}.",
            display={"kind": "slack_messages", "channel": label, "items": []},
        )
    lines = [
        f"- {_stamp(m.get('ts', ''))} {m.get('user_name') or m.get('user')}: {_short(m.get('text', ''), 220)}"
        for m in messages
    ]
    summary = f"Last {len(messages)} message(s) in #{label}:\n" + "\n".join(lines)
    if len(messages) >= limit:
        summary += (
            f"\n(#{label} may have more in this window — raise limit up to 500, "
            "narrow the window, or use slack_digest to summarise instead of reading everything)"
        )
    return ToolResult(
        ok=True,
        summary=summary,
        display={
            "kind": "slack_messages",
            "channel": channel,
            "items": [_card_message(m, channel) for m in messages],
        },
    )


# ------------------------------------------------------------------- digest
def _transcript(messages: list[dict[str, Any]]) -> str:
    """One line per message, cheap on tokens, keeps author + time + text."""
    out = []
    for message in messages:
        who = message.get("user_name") or message.get("user") or "?"
        text = _short(message.get("text", ""), 400)
        if not text:
            continue
        out.append(f"[{_stamp(message.get('ts', ''))}] {who}: {text}")
    return "\n".join(out)


def _chunks(text: str, size: int = DIGEST_CHUNK_CHARS) -> list[str]:
    chunks: list[str] = []
    current: list[str] = []
    used = 0
    for line in text.splitlines():
        if used + len(line) + 1 > size and current:
            chunks.append("\n".join(current))
            current, used = [], 0
        current.append(line)
        used += len(line) + 1
    if current:
        chunks.append("\n".join(current))
    return chunks


async def _llm_text(session: Any, prompt: list[dict[str, Any]], *, budgets: tuple[int, ...]) -> str:
    """Completion with retries for the empty replies thinking models sometimes give.

    A model that runs out of output tokens while still reasoning returns an empty
    message, so each attempt gets a bigger budget; if all fail the caller decides
    what to fall back to (the digest never drops messages).
    """
    for budget in budgets:
        try:
            text = await session.auxiliary_complete(prompt, max_tokens=budget)
        except Exception as exc:  # noqa: BLE001 - a utility call must not kill the digest
            log.warning("slack digest call failed: %s", exc)
            continue
        if text.strip():
            return text.strip()
    return ""


async def _digest(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    channel = str(args.get("channel") or "").strip()
    if not channel:
        channel = get_current().slack_default_channel
    if not channel:
        return ToolResult(ok=False, error="channel is required (name like 'general' or a channel id)")
    days = float(args.get("days") or 3)
    focus = str(args.get("focus") or "").strip()
    limit = min(int(args.get("limit") or DIGEST_MAX_MESSAGES), DIGEST_MAX_MESSAGES)
    slack = _slack(ctx)
    resolved, label = await slack.resolve_channel_info(channel)
    oldest = time.time() - days * 86400
    messages = await slack.history(resolved, limit=limit, oldest=oldest)
    if not messages:
        return ToolResult(
            ok=True,
            summary=f"No messages in #{label} in the last {days:g} day(s).",
            display={"kind": "slack_messages", "channel": label, "items": []},
        )

    transcript = _transcript(messages)
    authors: dict[str, int] = {}
    for message in messages:
        who = message.get("user_name") or message.get("user") or "?"
        authors[who] = authors.get(who, 0) + 1
    busiest = ", ".join(f"{name} ({count})" for name, count in sorted(authors.items(), key=lambda kv: -kv[1])[:6])
    head = f"#{label}: {len(messages)} messages over {days:g} day(s); busiest: {busiest}"

    session = ctx.session
    llm = getattr(session, "llm", None)
    if session is None or llm is None or not getattr(llm, "configured", False):
        # no model available (scripts/REST): hand back what fits, clearly truncated
        return ToolResult(
            ok=True,
            summary=head + "\n\n" + transcript[:8000] + ("\n…(truncated)" if len(transcript) > 8000 else ""),
            display={"kind": "slack_messages", "channel": label, "items": [_card_message(m, label) for m in messages[:40]]},
        )

    chunks = _chunks(transcript)
    semaphore = asyncio.Semaphore(DIGEST_CONCURRENCY)

    async def summarise(index: int, chunk: str) -> str:
        prompt = [
            {
                "role": "system",
                "content": (
                    "You condense Slack conversation excerpts. Keep decisions, questions, blockers, "
                    "names, links and numbers; drop greetings and chatter. Bullet points, no preamble, "
                    "at most 120 words."
                    + (f" The reader cares especially about: {focus}." if focus else "")
                ),
            },
            {"role": "user", "content": chunk},
        ]
        async with semaphore:
            text = await _llm_text(
                session, prompt, budgets=(DIGEST_CHUNK_TOKENS, DIGEST_CHUNK_TOKENS * 2, DIGEST_CHUNK_TOKENS * 3)
            )
            if text:
                return text
            # never silently drop content: hand the merge the raw excerpt instead
            return f"(part {index + 1} unsummarised, raw excerpt follows)\n{chunk[:800]}"

    deadline = time.monotonic() + DIGEST_BUDGET_S
    tasks = [asyncio.create_task(summarise(i, chunk)) for i, chunk in enumerate(chunks[:DIGEST_MAX_CHUNKS])]
    done, pending = await asyncio.wait(tasks, timeout=max(1.0, deadline - time.monotonic()))
    for task in pending:
        task.cancel()
    parts = [task.result() for task in tasks if task in done and not task.cancelled()]
    if pending:
        log.warning("slack digest ran out of time: %d/%d chunks summarised", len(done), len(tasks))
    if not parts:
        return ToolResult(
            ok=False,
            error="The digest ran out of time before summarising anything — try a shorter window.",
            summary="The digest timed out; nothing was summarised.",
        )
    if len(parts) == 1 or len("\n\n".join(parts)) < 2500:
        # short digests merge perfectly well without another model round-trip
        body = "\n\n".join(parts)
    else:
        merged = await _llm_text(
            session,
            [
                {
                    "role": "system",
                    "content": (
                        "Merge these partial summaries of one Slack channel into a single brief. "
                        "Group related points, name the people who own them, keep concrete facts "
                        "(dates, links, numbers), at most 200 words, bullet points, no preamble."
                        + (f" Emphasis: {focus}." if focus else "")
                    ),
                },
                {"role": "user", "content": "\n\n".join(f"Part {i + 1}:\n{p}" for i, p in enumerate(parts))},
            ],
            budgets=(DIGEST_MERGE_TOKENS, DIGEST_MERGE_TOKENS * 2),
        )
        # if even the merge fails, the partial summaries are better than nothing
        body = merged or "\n\n".join(parts)
    return ToolResult(
        ok=True,
        summary=head + "\n\n" + body.strip(),
        display={
            "kind": "slack_messages",
            "channel": channel,
            "items": [_card_message(m, label) for m in messages[-40:]],
        },
        data={"messages": len(messages), "chunks": len(chunks), "days": days},
    )


async def _search(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    query = str(args.get("query") or "").strip()
    if not query:
        return ToolResult(ok=False, error="query is required")
    results = await _slack(ctx).search(query, count=min(int(args.get("count") or 10), 25))
    if not results:
        return ToolResult(
            ok=True,
            summary=f"No Slack messages matched '{query}'.",
            display={"kind": "slack_messages", "channel": "", "items": []},
        )
    lines = [
        f"- #{m.get('channel_name', m.get('channel', ''))} | {m.get('user_name') or m.get('user')} | {_short(m.get('text', ''), 220)}"
        for m in results
    ]
    return ToolResult(
        ok=True,
        summary=f"{len(results)} Slack message(s) for '{query}':\n" + "\n".join(lines),
        display={
            "kind": "slack_messages",
            "channel": "",
            "items": [_card_message(m, m.get("channel_name", "")) for m in results],
        },
    )


def _send_prompt(args: dict[str, Any]) -> str:
    channel = str(args.get("channel") or "the channel")
    text = _short(str(args.get("text") or ""), 140)
    return f"I'll post to {channel}: {text}. Send it?"


def _send_preview(args: dict[str, Any]) -> dict[str, Any]:
    return {
        "kind": "slack_send",
        "channel": str(args.get("channel") or ""),
        "text": str(args.get("text") or ""),
    }


async def _send(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    channel = str(args.get("channel") or "").strip() or get_current().slack_default_channel
    text = str(args.get("text") or "").strip()
    if not channel:
        return ToolResult(ok=False, error="channel is required")
    if not text:
        return ToolResult(ok=False, error="text is required")
    resolved = await _slack(ctx).resolve_channel(channel)
    result = await _slack(ctx).post_message(resolved, text, thread_ts=args.get("thread_ts"))
    return ToolResult(
        ok=True,
        summary=f"Posted to {channel}.",
        display={
            "kind": "slack_sent",
            "channel": channel,
            "text": text,
            "ts": result.get("ts", ""),
        },
    )


TOOLS: list[Tool] = [
    Tool(
        name="slack_list_channels",
        description="List the Slack channels this account can see (use it to turn a channel name into an id).",
        parameters={
            "type": "object",
            "properties": {"limit": {"type": "integer", "description": "Max channels (default 100)."}},
        },
        handler=_channels,
        category="slack",
        timeout_s=60.0,
        available_for=_ready,
        unavailable_hint="Connect Slack in Settings → Connections to use Slack tools.",
    ),
    Tool(
        name="slack_read_channel",
        description=(
            "Read messages from a Slack channel, oldest first. The channel may be spoken loosely — "
            "'the guys', 'hash general', 'money laundry' are matched against the account's channels, "
            "spaces and punctuation ignored — so call it with what the user said instead of asking "
            "them to spell it. Give `days` or `hours` to cover a time window (paging is internal). "
            "For a long window use slack_digest: reading thousands of messages here is wasteful."
        ),
        parameters={
            "type": "object",
            "properties": {
                "channel": {"type": "string", "description": "Channel name ('general', '#general') or id."},
                "limit": {"type": "integer", "description": "How many messages (default 30, max 500)."},
                "days": {"type": "number", "description": "Only messages from the last N days."},
                "hours": {"type": "number", "description": "Only messages from the last N hours."},
            },
            "required": ["channel"],
        },
        handler=_read,
        category="slack",
        timeout_s=90.0,
        available_for=_ready,
        unavailable_hint="Connect Slack in Settings → Connections to use Slack tools.",
    ),
    Tool(
        name="slack_digest",
        description=(
            "Summarise a Slack channel over a time window in ONE step, without pulling thousands of "
            "messages into the conversation: it fetches the range, summarises it in parallel chunks "
            "and returns a short brief. Use this whenever the user asks to summarise, recap or catch "
            "up on a channel ('last 3 days of #design', 'what happened in the guys'), then speak the "
            "result. The channel name is matched leniently, so pass the words the user said."
        ),
        parameters={
            "type": "object",
            "properties": {
                "channel": {"type": "string", "description": "Channel name ('general', '#general') or id."},
                "days": {"type": "number", "description": "Window in days (default 3)."},
                "focus": {"type": "string", "description": "Optional: what the user cares about, e.g. 'decisions about the launch'."},
                "limit": {"type": "integer", "description": "Hard cap on messages pulled (default 2000)."},
            },
            "required": ["channel"],
        },
        handler=_digest,
        category="slack",
        timeout_s=180.0,
        available_for=_ready,
        unavailable_hint="Connect Slack in Settings → Connections to use Slack tools.",
    ),
    Tool(
        name="slack_search",
        description=(
            "Search Slack message text. Use it for content ('what did anyone say about X'), not to "
            "find a channel — for a channel use slack_list_channels / slack_read_channel, which cover "
            "the user's own channels including private ones. Supports modifiers like 'in:#design', "
            "'from:@sarah', 'has:link'."
        ),
        parameters={
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "Search query."},
                "count": {"type": "integer", "description": "Max results (default 10)."},
            },
            "required": ["query"],
        },
        handler=_search,
        category="slack",
        timeout_s=60.0,
        available_for=_ready,
        unavailable_hint="Connect Slack with a user token (search:read) in Settings → Connections to search.",
    ),
    Tool(
        name="slack_send_message",
        description=(
            "Post a message to a Slack channel or reply in a thread. The user is asked to "
            "confirm before it is posted — call it with the final text."
        ),
        parameters={
            "type": "object",
            "properties": {
                "channel": {"type": "string", "description": "Channel name or id."},
                "text": {"type": "string", "description": "Message text (Slack markdown allowed)."},
                "thread_ts": {"type": "string", "description": "Optional thread timestamp to reply in a thread."},
            },
            "required": ["channel", "text"],
        },
        handler=_send,
        category="slack",
        requires_confirmation=True,
        confirmation_prompt=_send_prompt,
        preview=_send_preview,
        available_for=_ready,
        unavailable_hint="Connect Slack in Settings → Connections to use Slack tools.",
    ),
]
