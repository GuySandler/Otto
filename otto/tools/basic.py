"""Small local tools: clock, and a note pad the assistant can use as memory."""
from __future__ import annotations

import json
from datetime import datetime
from pathlib import Path
from typing import Any

from ..settings import get_current
from .base import Tool, ToolContext, ToolResult


def _notes_file(ctx: ToolContext | None = None) -> Path:
    """Notes belong to an account; the legacy shared file is migrated on first use.

    ``data/notes/<user_id>.json`` keeps two people on one server from reading each
    other's notes, and an older ``data/notes.json`` is adopted by the first account
    that touches the pad so nothing it already held is lost.
    """
    settings = get_current()
    user_id = ""
    if ctx is not None:
        user_id = str(getattr(ctx.session, "user_id", "") or getattr(ctx.integrations, "user_id", "") or "")
    if not user_id:
        return settings.data_dir / "notes.json"
    path = settings.data_dir / "notes" / f"{user_id}.json"
    legacy = settings.data_dir / "notes.json"
    if not path.exists() and legacy.exists():
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(legacy.read_text())
            legacy.rename(legacy.with_suffix(".json.migrated"))
        except OSError:
            pass
    return path


def _load_notes(path: Path) -> list[dict[str, Any]]:
    """Read the pad, giving every note an id so it can be edited or forgotten."""
    try:
        notes = json.loads(path.read_text())
    except (OSError, ValueError):
        return []
    if not isinstance(notes, list):
        return []
    out: list[dict[str, Any]] = []
    for index, note in enumerate(notes):
        if not isinstance(note, dict) or not str(note.get("text") or "").strip():
            continue
        out.append(
            {
                "id": str(note.get("id") or f"n{index + 1}"),
                "at": str(note.get("at") or ""),
                "text": str(note.get("text") or "").strip(),
            }
        )
    return out


def _save_notes(path: Path, notes: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(notes, indent=2, ensure_ascii=False))


def _match_notes(notes: list[dict[str, Any]], query: str) -> list[dict[str, Any]]:
    """Find the notes a spoken reference means: by id, or by words from the text."""
    needle = " ".join(str(query or "").split()).lower()
    if not needle:
        return []
    by_id = [note for note in notes if note["id"] == needle]
    if by_id:
        return by_id
    hits = [note for note in notes if needle in note["text"].lower()]
    if hits:
        return hits
    words = [word for word in needle.split() if len(word) > 2]
    if not words:
        return []
    scored = []
    for note in notes:
        lowered = note["text"].lower()
        share = sum(1 for word in words if word in lowered) / len(words)
        if share >= 0.5:
            scored.append((share, note))
    scored.sort(key=lambda item: -item[0])
    return [note for _, note in scored]


def _now_payload() -> dict[str, Any]:
    now = datetime.now().astimezone()
    return {
        "iso": now.isoformat(timespec="seconds"),
        "local": now.strftime("%A, %B %d %Y at %I:%M %p").replace(" 0", " "),
        "weekday": now.strftime("%A"),
        "date": now.strftime("%Y-%m-%d"),
        "time": now.strftime("%H:%M"),
        "timezone": now.tzname() or "",
        "utc_offset": now.strftime("%z"),
    }


async def _get_time(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    payload = _now_payload()
    return ToolResult(
        ok=True,
        summary=(
            f"It is {payload['local']} ({payload['timezone']}, UTC{payload['utc_offset'][:3]}:{payload['utc_offset'][3:]}). "
            f"ISO: {payload['iso']}"
        ),
        display={"kind": "text", "text": payload["local"]},
        data=payload,
    )


async def _remember(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    text = " ".join(str(args.get("text") or "").split())
    if not text:
        return ToolResult(ok=False, error="nothing to remember")
    path = _notes_file(ctx)
    notes = _load_notes(path)
    note = {"id": f"n{len(notes) + 1}-{int(datetime.now().timestamp()) % 10000:04d}", "at": _now_payload()["iso"], "text": text}
    notes.append(note)
    _save_notes(path, notes)
    return ToolResult(
        ok=True,
        summary=f"Noted [{note['id']}]: {text}",
        display={"kind": "text", "text": f"Noted: {text}"},
    )


async def _recall(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    path = _notes_file(ctx)
    query = str(args.get("query") or "").lower().strip()
    notes = _load_notes(path)
    if query:
        notes = _match_notes(notes, query)
    if not notes:
        return ToolResult(ok=True, summary="No matching notes.", display={"kind": "text", "text": "No notes."})
    recent = notes[-10:]
    summary = "; ".join(f"[{n['id']}] {n['text']} (noted {n['at'][:16]})" for n in recent)
    return ToolResult(
        ok=True,
        summary=summary,
        display={"kind": "list", "items": [n["text"] for n in reversed(recent)]},
    )


async def _update_note(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    path = _notes_file(ctx)
    notes = _load_notes(path)
    matches = _match_notes(notes, str(args.get("query") or args.get("id") or ""))
    text = " ".join(str(args.get("text") or "").split())
    if not text:
        return ToolResult(ok=False, error="nothing to write", summary="The new text was empty.")
    if not matches:
        return ToolResult(ok=False, error="no note matched", summary="No note matched that; call recall to list them.")
    if len(matches) > 1:
        listing = "; ".join(f"[{n['id']}] {n['text'][:60]}" for n in matches[:5])
        return ToolResult(
            ok=False,
            error=f"{len(matches)} notes match",
            summary=f"Several notes match: {listing}. Ask which one, then call update_note with its id.",
        )
    target = matches[0]
    before = target["text"]
    for note in notes:
        if note["id"] == target["id"]:
            note["text"] = text
            note["at"] = _now_payload()["iso"]
    _save_notes(path, notes)
    return ToolResult(
        ok=True,
        summary=f"Updated [{target['id']}]: was \"{before}\", now \"{text}\".",
        display={"kind": "text", "text": f"Updated: {text}"},
    )


async def _forget(ctx: ToolContext, args: dict[str, Any]) -> ToolResult:
    path = _notes_file(ctx)
    notes = _load_notes(path)
    matches = _match_notes(notes, str(args.get("query") or args.get("id") or ""))
    if not matches:
        return ToolResult(ok=False, error="no note matched", summary="No note matched that; call recall to list them.")
    if len(matches) > 1 and not args.get("all"):
        listing = "; ".join(f"[{n['id']}] {n['text'][:60]}" for n in matches[:5])
        return ToolResult(
            ok=False,
            error=f"{len(matches)} notes match",
            summary=f"Several notes match: {listing}. Ask which one, then call forget with its id "
            "(or all=true to delete every match).",
        )
    doomed = {note["id"] for note in matches}
    kept = [note for note in notes if note["id"] not in doomed]
    _save_notes(path, kept)
    removed = "; ".join(note["text"] for note in matches[:5])
    return ToolResult(
        ok=True,
        summary=f"Forgotten ({len(matches)}): {removed}",
        display={"kind": "text", "text": f"Forgotten: {removed}"},
    )


TOOLS: list[Tool] = [
    Tool(
        name="get_current_time",
        description=(
            "Get the current local date and time, weekday and timezone. Always call this "
            "before creating or interpreting calendar events expressed relatively "
            "('tomorrow', 'next Tuesday', 'in an hour')."
        ),
        parameters={"type": "object", "properties": {}, "additionalProperties": False},
        handler=_get_time,
        category="system",
        timeout_s=5.0,
    ),
    Tool(
        name="remember",
        description="Store a short note or fact for later recall in this session's notes file.",
        parameters={
            "type": "object",
            "properties": {"text": {"type": "string", "description": "The note to store."}},
            "required": ["text"],
        },
        handler=_remember,
        category="system",
        timeout_s=5.0,
    ),
    Tool(
        name="recall",
        description=(
            "Look up stored notes. Each result carries an [id] — use that id with update_note or "
            "forget to change one. Optionally filter with a keyword."
        ),
        parameters={
            "type": "object",
            "properties": {"query": {"type": "string", "description": "Optional keyword filter."}},
        },
        handler=_recall,
        category="system",
        timeout_s=5.0,
    ),
    Tool(
        name="update_note",
        description=(
            "Rewrite one stored note. Identify it by [id] from recall, or by words from its text when "
            "that is unambiguous."
        ),
        parameters={
            "type": "object",
            "properties": {
                "id": {"type": "string", "description": "Note id from recall."},
                "query": {"type": "string", "description": "Words from the note, when you do not have its id."},
                "text": {"type": "string", "description": "The new text of the note."},
            },
            "required": ["text"],
        },
        handler=_update_note,
        category="system",
        timeout_s=5.0,
    ),
    Tool(
        name="forget",
        description=(
            "Delete a stored note — by [id] from recall, or by words from its text. Asks the user "
            "first; pass all=true only when they want every matching note gone."
        ),
        parameters={
            "type": "object",
            "properties": {
                "id": {"type": "string", "description": "Note id from recall."},
                "query": {"type": "string", "description": "Words from the note, when you do not have its id."},
                "all": {"type": "boolean", "description": "Delete every matching note, not just an unambiguous one."},
            },
        },
        handler=_forget,
        category="system",
        timeout_s=5.0,
        requires_confirmation=True,
        confirmation_prompt=lambda args: (
            f"Forget the note about \"{args.get('query') or args.get('id')}\"?"
            if not args.get("all")
            else f"Forget every note matching \"{args.get('query') or args.get('id')}\"?"
        ),
        danger=True,
    ),
]
