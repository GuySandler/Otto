"""Saved conversations: the store, the harness state and the four voice tools."""
from __future__ import annotations

import time

import pytest

from otto.db import Database
from otto.pipeline.llm import StreamDone, TextDelta
from otto.protocol import ToolCall
from otto.tools.base import ToolContext
from otto.tools.conversations import TOOLS, Conversations, derive_title

# reuse the harness from the session tests: real Session, fake LLM/STT/TTS, temp config
from .fakes import FakeLLM
from .test_session import make_session

USER = "user-1"


def make_harness(tmp_path):
    """A live session persisting conversations into the temp database it already owns."""
    session, collector = make_session(tmp_path)
    session.conversations = Conversations(session.actions_store.db)
    return session, collector


def store_of(tmp_path) -> Conversations:
    return Conversations(Database(tmp_path / "conv.db"))


def tool(name: str):
    return next(t for t in TOOLS if t.name == name)


def ctx_for(session) -> ToolContext:
    return ToolContext(settings=session.settings, session=session)


def history(*turns: str) -> list[dict]:
    messages: list[dict] = [{"role": "system", "content": "You are Otto."}]
    for index, text in enumerate(turns):
        role = "user" if index % 2 == 0 else "assistant"
        messages.append({"role": role, "content": text})
    return messages


# --------------------------------------------------------------------- storage
def test_conversation_round_trips_through_sqlite(tmp_path):
    store = store_of(tmp_path)
    saved = store.save(USER, "conv-a", history("about the invoices", "Which ones?"), title="Invoices")

    loaded = store.get(USER, "conv-a")
    assert loaded is not None
    assert loaded.title == "Invoices"
    assert loaded.messages == saved.messages
    assert loaded.messages[1] == {"role": "user", "content": "about the invoices"}
    assert loaded.archived is False
    assert [c.id for c in store.recent(USER)] == ["conv-a"]


def test_second_save_keeps_the_first_timestamp(tmp_path):
    store = store_of(tmp_path)
    first = store.save(USER, "conv-a", history("hello"), title="Greeting")
    time.sleep(0.01)
    second = store.save(USER, "conv-a", history("hello", "hi", "bye"))

    assert second.created_at == pytest.approx(first.created_at)
    assert second.updated_at > first.updated_at
    assert second.title == "Greeting"


def test_title_is_derived_from_the_first_user_message():
    assert derive_title(history("  sort\tout\n the   invoices ")) == "sort out the invoices"

    long_text = "x" * 100
    derived = derive_title(history(long_text))
    assert len(derived) == 61 and derived.endswith("…")

    assert derive_title([{"role": "system", "content": "s"}]) == ""


def test_a_conversation_is_never_untitled(tmp_path):
    store = store_of(tmp_path)
    saved = store.save(USER, "conv-a", [{"role": "system", "content": "s"}])
    assert saved.title == "New conversation"


def test_derived_title_survives_trimming_the_message_it_came_from(tmp_path):
    store = store_of(tmp_path)
    store.save(USER, "conv-a", history("about the invoices", "Which ones?"))
    # the user message at the head is trimmed away later; the title must stick
    trimmed = store.save(USER, "conv-a", history("something else entirely"))
    assert trimmed.title == "about the invoices"


def test_corrupt_history_reads_as_empty(tmp_path):
    store = store_of(tmp_path)
    store.db.execute(
        "INSERT INTO conversations (id, user_id, title, created_at, updated_at, messages) VALUES "
        "('bad', ?, 'Broken', 1, 1, 'not json')",
        (USER,),
    )
    loaded = store.get(USER, "bad")
    assert loaded is not None and loaded.messages == []


# ---------------------------------------------------------------------- search
def test_search_matches_a_few_words_from_the_title(tmp_path):
    store = store_of(tmp_path)
    store.save(USER, "conv-a", history("invoices from acme"), title="Invoices from Acme")
    store.save(USER, "conv-b", history("trip to lisbon"), title="Trip to Lisbon")

    assert [c.id for c in store.search(USER, "lisbon")] == ["conv-b"]
    assert [c.id for c in store.search(USER, "the acme invoices")] == ["conv-a"]
    assert [c.id for c in store.search(USER, "go back to the invoices from acme")] == ["conv-a"]
    assert [c.id for c in store.search(USER, "conv-b")] == ["conv-b"]
    assert store.search(USER, "dentist appointment") == []


def test_search_reports_every_plausible_match(tmp_path):
    store = store_of(tmp_path)
    store.save(USER, "conv-a", history("invoices from acme"), title="Invoices from Acme")
    store.save(USER, "conv-b", history("invoices from beta"), title="Invoices from Beta")

    assert {c.id for c in store.search(USER, "invoices")} == {"conv-a", "conv-b"}


def test_search_still_finds_an_ended_conversation(tmp_path):
    store = store_of(tmp_path)
    store.save(USER, "conv-a", history("invoices from acme"), title="Invoices from Acme")
    store.archive(USER, "conv-a")

    assert store.recent(USER) == []
    assert [c.id for c in store.search(USER, "invoices")] == ["conv-a"]


# ------------------------------------------------------------------ harness state
def test_load_conversation_keeps_the_live_persona_not_the_stored_one(tmp_path):
    session, _ = make_harness(tmp_path)
    stored = history("about the invoices", "Which ones?")
    stored[0] = {"role": "system", "content": "stale persona"}

    session.load_conversation(stored, "conv-a", "Invoices")

    assert session.conversation_id == "conv-a"
    assert session.conversation_title == "Invoices"
    assert "stale persona" not in session.messages[0]["content"]
    assert session.messages[0]["role"] == "system"
    assert [m["content"] for m in session.messages[1:]] == ["about the invoices", "Which ones?"]


def test_load_conversation_deep_copies_the_stored_history(tmp_path):
    session, _ = make_harness(tmp_path)
    stored = session.conversations.save(USER, "conv-a", history("about the invoices"), title="Invoices")
    handed_in = session.conversations.get(USER, "conv-a")
    assert handed_in is not None

    session.load_conversation(handed_in.messages, handed_in.id, handed_in.title)
    session.messages[1]["content"] = "rewritten by the live turn"

    assert stored.messages[1]["content"] == "about the invoices"
    assert handed_in.messages[1]["content"] == "about the invoices"


def test_load_conversation_drops_an_unfinished_tool_exchange(tmp_path):
    session, _ = make_harness(tmp_path)
    call = {"id": "c1", "type": "function", "function": {"name": "gmail_search", "arguments": "{}"}}
    session.load_conversation(
        [
            {"role": "tool", "tool_call_id": "orphan", "content": "{}"},
            {"role": "user", "content": "any mail?"},
            {"role": "assistant", "content": None, "tool_calls": [call]},
            {"role": "tool", "tool_call_id": "c1", "content": "{}"},
            {"role": "assistant", "content": None, "tool_calls": [call]},
        ],
        "conv-a",
        "Mail",
    )

    assert [m["role"] for m in session.messages] == ["system", "user", "assistant", "tool"]  # the orphan and the unanswered call are gone
    assert session.messages[-1] == {"role": "tool", "tool_call_id": "c1", "content": "{}"}


def test_load_conversation_trims_to_history_turns(tmp_path):
    session, _ = make_harness(tmp_path)
    long_history = [{"role": "system", "content": "s"}]
    for index in range(40):
        long_history.append({"role": "user", "content": f"u{index}"})
        long_history.append({"role": "assistant", "content": f"a{index}"})

    session.load_conversation(long_history, "conv-a", "Long")

    assert session.messages[0]["role"] == "system"
    assert session.messages[1]["role"] != "tool"
    assert len(session.messages) <= 50  # history_turns (24) * 2 + 1, as trim_history leaves it


def test_new_conversation_keeps_only_the_persona(tmp_path):
    session, _ = make_harness(tmp_path)
    previous = session.conversation_id
    session.messages.extend(history("about the invoices")[1:])

    session.new_conversation()

    assert session.conversation_id != previous
    assert session.conversation_title == ""
    assert len(session.messages) == 1 and session.messages[0]["role"] == "system"


def test_autosave_writes_the_live_history(tmp_path):
    session, _ = make_harness(tmp_path)
    session.messages.extend(history("about the invoices", "Which ones?")[1:])

    session.autosave()

    saved = session.conversations.get(USER, session.conversation_id)
    assert saved is not None
    assert saved.title == "about the invoices"
    assert session.conversation_title == "about the invoices"
    assert [m["content"] for m in saved.messages[1:]] == ["about the invoices", "Which ones?"]


def test_autosave_is_a_no_op_without_a_store(tmp_path):
    session, _ = make_harness(tmp_path)
    session.conversations = None
    session.messages.extend(history("about the invoices")[1:])

    session.autosave()  # must not raise

    assert session.conversations is None


# ------------------------------------------------------------------------ tools
def test_search_finds_a_conversation_by_what_was_said_not_just_its_title(tmp_path):
    """A spoken reference usually names something said later, not the opening line."""
    store = store_of(tmp_path)
    saved = store.save(
        "u1",
        "conv-1",
        [
            {"role": "user", "content": "what is on my calendar on friday?"},
            {"role": "assistant", "content": "Design sync at 10."},
            {"role": "user", "content": "remind me about the invoices from sarah"},
            {"role": "assistant", "content": "Two unpaid invoices."},
        ],
    )
    assert saved.title.startswith("what is on my calendar")

    for query in ("invoices", "the invoices from sarah", "sarah"):
        matches = store.search("u1", query)
        assert [c.id for c in matches][:1] == ["conv-1"], query


async def test_conversation_list_summarises_recent_conversations(tmp_path):
    session, _ = make_harness(tmp_path)
    session.conversations.save(USER, "conv-a", history("invoices from acme"), title="Invoices from Acme")
    time.sleep(0.01)
    session.conversations.save(USER, "conv-b", history("trip to lisbon"), title="Trip to Lisbon")

    result = await tool("conversation_list").invoke(ctx_for(session), {"limit": 5})

    assert result.ok is True
    assert "- Trip to Lisbon (2 messages, updated just now)" in result.summary
    assert "- Invoices from Acme (2 messages, updated just now)" in result.summary
    assert result.summary.index("Trip to Lisbon") < result.summary.index("Invoices from Acme")
    assert result.display is not None and result.display["kind"] == "conversation_list"
    first = result.display["items"][0]
    assert set(first) == {"id", "title", "messages", "updated", "archived"}
    assert first == {"id": "conv-b", "title": "Trip to Lisbon", "messages": 2, "updated": first["updated"], "archived": False}


async def test_conversation_new_saves_the_previous_one(tmp_path):
    session, collector = make_harness(tmp_path)
    previous = session.conversation_id
    session.messages.extend(history("about the invoices")[1:])

    result = await tool("conversation_new").invoke(ctx_for(session), {})

    assert result.ok is True
    assert "about the invoices" in result.summary
    saved = session.conversations.get(USER, previous)
    assert saved is not None and saved.title == "about the invoices"
    assert session.conversation_id != previous
    assert len(session.messages) == 1 and session.messages[0]["role"] == "system"
    notice = collector.last("notice")
    assert notice is not None and "about the invoices" in notice["message"]


async def test_conversation_resume_saves_first_then_loads(tmp_path):
    session, collector = make_harness(tmp_path)
    session.conversations.save(
        USER, "conv-a", history("about the invoices", "Which ones?"), title="Invoices from Acme"
    )
    live = session.conversation_id
    session.messages.extend(history("my current question")[1:])

    result = await tool("conversation_resume").invoke(ctx_for(session), {"query": "invoices"})

    assert result.ok is True
    assert "Invoices from Acme" in result.summary
    # the conversation being left must be persisted before the switch
    previous = session.conversations.get(USER, live)
    assert previous is not None
    assert previous.messages[1] == {"role": "user", "content": "my current question"}
    assert session.conversation_id == "conv-a"
    assert [m["content"] for m in session.messages[1:]] == ["about the invoices", "Which ones?"]
    assert collector.last("notice") is not None


async def test_conversation_resume_asks_when_several_match(tmp_path):
    session, _ = make_harness(tmp_path)
    session.conversations.save(USER, "conv-a", history("invoices from acme"), title="Invoices from Acme")
    session.conversations.save(USER, "conv-b", history("invoices from beta"), title="Invoices from Beta")
    live = session.conversation_id

    result = await tool("conversation_resume").invoke(ctx_for(session), {"query": "invoices"})

    assert result.ok is False
    assert "Invoices from Acme" in result.summary and "Invoices from Beta" in result.summary
    assert session.conversation_id == live  # nothing switched
    assert result.display is not None and len(result.display["items"]) == 2


async def test_conversation_resume_without_a_match_says_so(tmp_path):
    session, _ = make_harness(tmp_path)

    result = await tool("conversation_resume").invoke(ctx_for(session), {"query": "dentist"})

    assert result.ok is False
    assert "dentist" in result.summary


async def test_conversation_end_archives_and_starts_fresh(tmp_path):
    session, collector = make_harness(tmp_path)
    live = session.conversation_id
    session.messages.extend(history("about the invoices")[1:])

    result = await tool("conversation_end").invoke(ctx_for(session), {})

    assert result.ok is True and result.summary.startswith("Ended 'about the invoices'")
    ended = session.conversations.get(USER, live)
    assert ended is not None and ended.archived is True
    assert session.conversations.recent(USER) == []  # ended conversations leave the list
    assert [c.id for c in session.conversations.search(USER, "invoices")] == [live]
    assert session.conversation_id != live
    assert len(session.messages) == 1 and session.messages[0]["role"] == "system"
    assert "Ended 'about the invoices'" in collector.last("notice")["message"]


async def test_a_switch_mid_turn_leaves_a_history_providers_accept(tmp_path):
    """Approving conversation_new must not orphan the tool result in the new thread.

    The tool replaces the live history while the turn is still running, so the
    assistant ``tool_calls`` message this result answers is gone; providers reject
    an orphan ``tool`` message, and the resumed conversation would break for good.
    """
    llm = FakeLLM(
        [
            [StreamDone(tool_calls=[ToolCall(id="c1", name="conversation_new", arguments="{}")])],
            [TextDelta("Fresh start."), StreamDone(text="Fresh start.")],
        ]
    )
    session, collector = make_session(tmp_path, llm=llm, tools=[tool("conversation_new")])
    session.conversations = Conversations(session.actions_store.db)
    previous = session.conversation_id

    await session.handle_message({"type": "text", "text": "start a new conversation"})
    await session.turn_task
    assert session.pending is not None  # it asks first

    await session.handle_message({"type": "text", "text": "yes"})
    await session.turn_task

    assert collector.last("assistant.message")["text"] == "Fresh start."
    assert session.conversation_id != previous
    # system + the restated call + its result + the fresh answer
    assert [m["role"] for m in session.messages] == ["system", "assistant", "tool", "assistant"]
    assert session.messages[1]["tool_calls"][0]["id"] == "c1"
    assert [m["role"] for m in llm.requests[1]] == ["system", "assistant", "tool"]
    # the conversation we left is saved, and the fresh one is autosaved after its turn
    saved = session.conversations.get(USER, previous)
    assert saved is not None and saved.messages[1]["content"] == "start a new conversation"
    fresh = session.conversations.get(USER, session.conversation_id)
    assert fresh is not None and fresh.messages[-1]["content"] == "Fresh start."


def test_changing_conversations_asks_first():
    for name in ("conversation_new", "conversation_resume", "conversation_end"):
        entry = tool(name)
        assert entry.requires_confirmation is True, name
        prompt = entry.confirmation_text({"query": "invoices"})
        assert prompt.strip(), name
        assert "?" in prompt, name
    assert tool("conversation_list").requires_confirmation is False
    assert tool("conversation_end").danger is True


async def test_conversation_tools_are_graceful_without_a_session():
    ctx = ToolContext(settings=None)

    for name, args in (
        ("conversation_list", {}),
        ("conversation_new", {}),
        ("conversation_resume", {"query": "invoices"}),
        ("conversation_end", {}),
    ):
        result = await tool(name).invoke(ctx, args)
        assert result.ok is False, name
        assert result.error, name
