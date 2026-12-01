"""Notes: ids, edit, forget, and one pad per account."""
from __future__ import annotations

import json

import pytest

from otto.settings import Settings
from otto.tools import basic
from otto.tools.base import ToolContext


def _tool(name):
    return next(tool for tool in basic.TOOLS if tool.name == name)


@pytest.fixture
def notes(tmp_path, monkeypatch):
    settings = Settings(root=tmp_path)
    monkeypatch.setattr(basic, "get_current", lambda: settings)

    def ctx(user="user-a"):
        return ToolContext(settings=settings, integrations=None, session=type("S", (), {"user_id": user})())

    return settings, ctx


async def test_remember_recall_update_forget(notes):
    settings, ctx = notes
    ctx = ctx()
    for text in ("Prefers metric units", "Wife's name is Dana", "Allergic to peanuts"):
        assert (await _tool("remember").handler(ctx, {"text": text})).ok

    recalled = await _tool("recall").handler(ctx, {})
    assert "Prefers metric units" in recalled.summary
    note_id = recalled.summary.split("]")[0].lstrip("[ ")

    updated = await _tool("update_note").handler(ctx, {"id": note_id, "text": "Prefers metric and Celsius"})
    assert updated.ok and "Celsius" in updated.summary

    forgotten = await _tool("forget").handler(ctx, {"query": "peanuts"})
    assert forgotten.ok
    left = (await _tool("recall").handler(ctx, {})).summary
    assert "peanuts" not in left and "Celsius" in left

    stored = json.loads((settings.data_dir / "notes" / "user-a.json").read_text())
    assert [note["text"] for note in stored] == ["Prefers metric and Celsius", "Wife's name is Dana"]


async def test_update_refuses_when_several_notes_match(notes):
    _, ctx = notes
    ctx = ctx()
    await _tool("remember").handler(ctx, {"text": "dentist on tuesday"})
    await _tool("remember").handler(ctx, {"text": "dentist likes the early slot"})
    result = await _tool("update_note").handler(ctx, {"query": "dentist", "text": "nope"})
    assert result.ok is False
    assert "Several notes match" in result.summary


async def test_forget_needs_confirmation_and_can_clear_all(notes):
    _, ctx = notes
    ctx = ctx()
    forget = _tool("forget")
    assert forget.requires_confirmation is True
    assert forget.danger is True
    assert "dentist" in forget.confirmation_prompt({"query": "dentist"})

    await _tool("remember").handler(ctx, {"text": "dentist on tuesday"})
    await _tool("remember").handler(ctx, {"text": "dentist likes the early slot"})
    ambiguous = await _tool("forget").handler(ctx, {"query": "dentist"})
    assert ambiguous.ok is False
    assert (await _tool("forget").handler(ctx, {"query": "dentist", "all": True})).ok
    assert "No matching notes" in (await _tool("recall").handler(ctx, {})).summary


async def test_each_account_has_its_own_notes(notes):
    _, ctx = notes
    await _tool("remember").handler(ctx("user-a"), {"text": "my own secret"})
    assert "my own secret" in (await _tool("recall").handler(ctx("user-a"), {})).summary
    assert "No matching notes" in (await _tool("recall").handler(ctx("user-b"), {})).summary


async def test_an_old_shared_notes_file_is_adopted(tmp_path, monkeypatch):
    settings = Settings(root=tmp_path)
    monkeypatch.setattr(basic, "get_current", lambda: settings)
    legacy = settings.data_dir / "notes.json"
    legacy.parent.mkdir(parents=True, exist_ok=True)
    legacy.write_text(json.dumps([{"at": "2026-01-01T10:00:00", "text": "old note"}]))

    ctx = ToolContext(settings=settings, integrations=None, session=type("S", (), {"user_id": "user-c"})())
    recalled = await _tool("recall").handler(ctx, {})
    assert "old note" in recalled.summary
    assert not legacy.exists()  # moved aside, not left to be re-adopted
