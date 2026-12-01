"""slack_digest — map-reduce summarisation of a channel window.

The point of the tool is that a busy channel (thousands of messages a day) never
enters the conversation: the tool fetches the range, summarises chunks in
parallel on the session's model, and returns a short brief.
"""
from __future__ import annotations

import time

import pytest

from otto.integrations.slack import SlackClient
from otto.settings import Settings
from otto.tools.base import ToolContext
from otto.tools.slack import TOOLS


class FakeSession:
    """Stands in for otto.session.Session: only auxiliary_complete is used."""

    def __init__(self, *, configured: bool = True) -> None:
        self.llm = type("LLM", (), {"configured": configured})()
        self.config = type("Config", (), {"model": "test-model"})()
        self.prompts: list[list[dict]] = []

    def _llm_api_key(self) -> None:
        return None

    async def auxiliary_complete(self, messages, *, max_tokens=512, temperature=0.2):
        self.prompts.append(messages)
        payload = messages[-1]["content"]
        if payload.startswith("Part 1:"):
            return "merged brief"
        # verbose enough that the digest cannot skip the merge step
        return ("- " + ("detail " * 260)).strip()


def _tool(name: str):
    return next(tool for tool in TOOLS if tool.name == name)


def _ctx(monkeypatch, session, messages, *, oldest_seen=None):
    settings = Settings(slack_bot_token="xoxp-test")
    ctx = ToolContext(settings=settings, integrations=None, session=session)

    class FakeSlack:
        configured = True

        async def resolve_channel_info(self, name):
            return "C0PRIVATE", name.lstrip("#")

        async def resolve_channel(self, name):
            return "C0PRIVATE"

        async def history(self, channel, limit=20, oldest=None, latest=None):
            if oldest_seen is not None:
                oldest_seen.append(oldest)
            return messages

    ctx.integrations = type("Integrations", (), {"slack": FakeSlack()})()
    return ctx


def _message(index: int, *, author: str = "Sarah", text: str | None = None) -> dict:
    return {
        "ts": f"{time.time() - index * 60:.6f}",
        "user": f"U{index}",
        "user_name": author,
        "text": text if text is not None else f"message {index} about the launch",
        "permalink": "",
        "replies": 0,
    }


async def test_digest_summarises_in_chunks_and_merges(monkeypatch):
    messages = [_message(i) for i in range(400)]
    session = FakeSession()
    ctx = _ctx(monkeypatch, session, messages)

    result = await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 3})

    assert result.ok
    assert "400 messages over 3 day(s)" in result.summary
    assert "#private-x" in result.summary
    assert "merged brief" in result.summary
    # chunk summaries + one merge call
    assert len(session.prompts) >= 2
    assert session.prompts[-1][0]["content"].startswith("Merge these partial summaries")
    # the brief is small: this is what keeps the conversation fast
    assert len(result.summary) < 2000


async def test_digest_passes_the_days_window(monkeypatch):
    oldest_seen: list[float | None] = []
    ctx = _ctx(monkeypatch, FakeSession(), [_message(1)], oldest_seen=oldest_seen)

    before = time.time()
    await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 2})

    assert oldest_seen and oldest_seen[0] is not None
    age_days = (before - oldest_seen[0]) / 86400
    assert 1.99 <= age_days < 2.1


async def test_digest_carries_the_focus_into_the_prompt(monkeypatch):
    session = FakeSession()
    ctx = _ctx(monkeypatch, session, [_message(i) for i in range(10)])

    await _tool("slack_digest").handler(
        ctx, {"channel": "private-x", "days": 1, "focus": "the launch date"}
    )

    assert "the launch date" in session.prompts[0][0]["content"]


async def test_digest_without_a_model_returns_a_truncated_transcript(monkeypatch):
    messages = [_message(i) for i in range(300)]
    ctx = _ctx(monkeypatch, FakeSession(configured=False), messages)

    result = await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 3})

    assert result.ok
    assert "300 messages over 3 day(s)" in result.summary
    assert "truncated" in result.summary
    assert len(result.summary) < 9000


async def test_digest_reports_an_empty_window(monkeypatch):
    ctx = _ctx(monkeypatch, FakeSession(), [])
    result = await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 3})
    assert result.ok
    assert result.summary == "No messages in #private-x in the last 3 day(s)."


async def test_digest_survives_a_failing_chunk(monkeypatch):
    """A dead gateway must not lose the messages: they fall back to a raw excerpt."""
    session = FakeSession()
    calls = {"n": 0}

    async def boom(messages, **kwargs):
        calls["n"] += 1
        raise RuntimeError("gateway exploded")

    session.auxiliary_complete = boom  # type: ignore[assignment]
    ctx = _ctx(monkeypatch, session, [_message(i) for i in range(5)])

    result = await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 1})
    assert result.ok
    assert "could not be summarised" not in result.summary
    # chunk retried, then the raw excerpt is what reaches the user
    assert calls["n"] >= 2
    assert "message 0 about the launch" in result.summary or "raw excerpt" in result.summary


async def test_digest_retries_an_empty_completion(monkeypatch):
    """Thinking models can spend the whole budget on reasoning and return ''."""
    session = FakeSession()
    budgets: list[int] = []

    async def empty_then_text(messages, *, max_tokens=512, temperature=0.2):
        budgets.append(max_tokens)
        if len(budgets) == 1:
            return ""
        return f"summary of {len(messages[-1]['content'])} chars"

    session.auxiliary_complete = empty_then_text  # type: ignore[assignment]
    ctx = _ctx(monkeypatch, session, [_message(i) for i in range(5)])

    result = await _tool("slack_digest").handler(ctx, {"channel": "private-x", "days": 1})
    assert result.ok
    assert budgets[1] > budgets[0]
    assert "summary of" in result.summary


async def test_read_tool_reports_the_window_and_the_limit(monkeypatch):
    ctx = _ctx(monkeypatch, FakeSession(), [_message(i) for i in range(5)])
    result = await _tool("slack_read_channel").handler(
        ctx, {"channel": "private-x", "limit": 5, "days": 3}
    )
    assert result.ok
    assert "Last 5 message(s) in #private-x" in result.summary
    assert "slack_digest" in result.summary
