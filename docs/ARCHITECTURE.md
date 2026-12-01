# Architecture

This is the "how and why" of Otto: the path one turn takes from microphone to speaker, the
latency measured on the reference box, and the design decisions — tools mid-turn, spoken
confirmations, entity memory, detached background work — that make it feel like a conversation
rather than a request/response box. It closes with the limits worth knowing before you expose Otto
to anyone. Install and run steps are in [SETUP.md](SETUP.md); the project front page is
[../README.md](../README.md).

**Contents:** [Why it feels like a conversation](#why-it-feels-like-a-conversation) ·
[The interface](#the-interface) ·
[Measured on this box](#measured-on-this-box-rtx-5060-ti--lunaroute) ·
[How a turn works](#how-a-turn-works) ·
[Workspace tools run on MCP](#workspace-tools-run-on-mcp) ·
[Ending a conversation: the dashboard](#ending-a-conversation-the-dashboard) ·
[Accounts and "Connect Google"](#accounts-and-connect-google) ·
[Background work, subagents and the two toggles](#background-work-subagents-and-the-two-toggles) ·
[Conversation memory](#conversation-memory-why-that-event-works) ·
[Limits](#limits)

The data path, end to end:

```
                        ┌──────────────────────────────────────────────┐
   🎙 mic ──16 kHz PCM──▶│  FastAPI  /ws                                │
   🔊 spk ◀─24 kHz PCM── │  ┌────────────────────────────────────────┐  │
                        │  │ Session harness (otto/session.py)      │  │
                        │  │  VAD turns → STT → model loop → TTS    │  │
                        │  │  tool calls · confirmations · barge-in │  │
                        │  └───────┬───────────────┬────────────────┘  │
                        └──────────┼───────────────┼───────────────────┘
                    Lunaroute      │               │  local GPU 1
              ┌───────────────────────┐   ┌──────────────────────────┐
              │ whisper-large-v3      │   │ Qwen3-TTS / Chatterbox   │
              │ deepseek-4.1-flash    │   │ local, streaming         │
              │ (any model you pick)  │   │ ~130-200 ms first audio  │
              └───────────────────────┘   └──────────────────────────┘
```

## Why it feels like a conversation

| Behaviour | How it is implemented |
|---|---|
| **Natural turn-taking** | The browser runs an energy VAD with an adaptive noise floor; it sends `utterance.start` / `utterance.end` around real speech and streams 16 kHz PCM in between. The server transcribes only complete utterances (`whisper-large-v3`), so there are no half-word hypotheses in the model's context. |
| **Barge-in** | The mic stays live while Otto talks. Speech onset → the browser stops playback *synchronously* and sends `barge_in` → the server aborts the LLM stream, cancels queued TTS segments, flushes the client audio buffer (`cancel.audio`), and goes back to listening — typically within ~100 ms. |
| **Low latency** | Streaming everywhere: model tokens → sentence segmentation → per-sentence TTS → per-chunk PCM pushed the instant it exists. The first chunk is cut aggressively (comma, or ~60 chars) so audio starts before the first sentence is finished. Local voice: **~180–290 ms** to first audio, RTF ≈ 0.42 on an RTX 5060 Ti. A short hedge ("Mm.") covers a model that is slow to start, so silence never stretches past ~2.8 s. |
| **Tools live** | Tools are called mid-turn; the model can speak, call a tool, and keep talking. If a tool is slower than 250 ms and nothing has been said yet, Otto speaks a human filler ("Let me check.") instead of going silent. |
| **Confirmation** | Sending, posting, creating and deleting never happen silently. The tool call is parked, the question is *spoken*, a card appears in the UI, and the answer can be a click or the words "yes, go ahead". |
| **Remembers what it just did** | Every id-bearing tool result is also written to a small entity memory; the freshest events/emails/drafts are re-injected into the system prompt each turn. "What's on my calendar?" → "move **that** to four" works, and `calendar_update_event` can also resolve a *hint* ("the dentist") when the model passes no id. |
| **Background work** | Long jobs run detached (`start_background_task`) while the conversation continues, stream status to the UI, and then **announce the result out loud** — immediately if Otto is idle, or as soon as the current turn ends. |
| **Parallel subagents** | A **toggle** lets Otto split a request into up to six independent questions (four at a time, `agents.max_parallel`), run them in parallel private loops (read-only tools, no confirmations), and read only the conclusions. |
| **Smooth sentence joins** | Queued sentences are merged into one synthesis request, sub-40-char fragments are never sent alone, and the TTS service trims the leading/trailing silence each segment carries. No more reset-flavoured gaps between sentences. |

## The interface

Audio-mode first: one orb that breathes when idle, follows your voice when listening, and reacts to
the reply while speaking. Under it a single state line; the transcript appears as it grows — your
turns as quiet bubbles, Otto's as plain text (no bubbles, no avatars, no timestamps). Tool calls,
confirmations and background jobs are the only things with a surface, and they are 1 px bordered and
muted, not colourful cards.

All tool calls of one stretch of a turn collapse into a **single** row — `2 tool calls · #design: 412
messages over 3 day(s) · 624 ms` — with one compact line per call inside it, each expandable for its
own argument list, payload and summary. A failed tool opens itself so the error is never hidden. The
"reasoning…" line belongs to the model, so it disappears the moment a tool starts and comes back if
the model resumes thinking afterwards.

* **Top bar** — wordmark + live dot, connection pill, account avatar (email, Settings, Connections,
  Sign out).
* **Composer** — pill at the bottom: mic (becomes Stop while speaking), text field, send arrow.
  `Space` hold-to-talk, `Esc` stop, `⌘K` settings.
* **Settings** — a right-hand sheet: Account, Connections, Conversation, Voice, Listening,
  Capabilities, Advanced. The same sheet is where Google and Slack are connected.
* **Login** (`/login`) — same language: wordmark, one 360 px column, inline server errors, quiet red.

Everything is one dark theme, system font stack, 150–220 ms eased transitions, and
`prefers-reduced-motion` respected.

## Measured on this box (RTX 5060 Ti + Lunaroute)

| hop | typical | notes |
|---|---|---|
| STT `whisper-large-v3` | 0.5–0.9 s | ~2× faster round-trip than parakeet through this gateway |
| LLM first token (`deepseek-4.1-flash`, `reasoning_effort: low`) | 0.3–7.5 s | gateway variance; median ≈ 2.8 s, reasoning tokens 0–47 |
| first thing the user *hears* | ~2.8 s | hedge filler at `first_token_filler_ms: 2600` + ~200 ms TTS, regardless of model latency |
| TTS first audio (local, warm) | 180–290 ms | RTF ≈ 0.42, so it speaks ~2.3× faster than playback |
| barge-in → silence | < 100 ms | local flush, then the server cancels the LLM + GPU work |

Practical consequences:

* Transcription is the most reliable place to win time: `whisper-large-v3` round-trips in
  ~0.5–0.9 s versus ~1.4–2.3 s for parakeet on this gateway. Whisper is the default now;
  `GET /api/bootstrap` exposes every option under `sttModels` and the session accepts
  `stt_model` in its config.
* Model latency is dominated by the gateway, not by the model: the same prompt came back in 0.3 s
  and in 7.5 s. Keep the hedge filler (`turn_taking.first_token_filler_ms: 2600`, deliberately above
  the voice's time-to-first-audio or it would speak on every turn) — it is what guarantees the user
  hears something at ~2.8 s even when the model stalls.
* `deepseek-4.1-flash` runs with `reasoning_effort: low` (`config/app.yaml →
  lunaroute.model_options`). Raise it to `medium` if you want more deliberate multi-step tool use,
  or switch the block to `chat_template_kwargs: {enable_thinking: false}` for the absolute lowest
  latency.

## How a turn works

1. **Speech in.** Browser VAD opens an utterance, streams PCM16@16 kHz, closes it after ~750 ms
   of silence — and that budget grows as the turn goes on (+95 ms per spoken second, +220 ms for
   every pause already survived), so someone who talks slowly with thinking pauses is not cut off.
   (While the user talks, the server also emits best-effort `stt.partial` captions.)
2. **Transcribe.** Lunaroute `whisper-large-v3`, ~0.5–0.9 s per utterance. Utterances shorter
   than 220 ms are discarded.
3. **Think & speak.** One streaming chat-completions call to `deepseek-4.1-flash` with the tool
   schemas attached. Text deltas go two places at once: the transcript in the browser, and a
   sentence buffer feeding the TTS queue.
4. **Tools.** A `tool_calls` delta pauses the text stream. Non-interactive tools run immediately
   (a filler phrase covers any wait); interactive ones are parked for confirmation. Results are
   appended to the context and the model continues — up to `max_tool_iterations` rounds.
5. **Speak and settle.** Each TTS segment is bracketed by `audio.start`/`audio.end`; the browser
   schedules them gaplessly. "Turn over" means *audio finished playing*, which the browser reports
   with `playback.idle`.

Barge-in, cancel and confirmation answers short-circuit this loop at any point.

## Workspace tools run on MCP

Gmail and Calendar are **MCP tools now**, not hand-rolled REST calls: Google requires AI agents to
reach Workspace through its MCP servers (agent access to the REST APIs closes on 1 Feb 2027).

* `otto/mcp/` is a small MCP host — streamable-HTTP JSON-RPC client (initialize → `tools/list` →
  `tools/call`, session handling, SSE or JSON responses), a per-user tool manager, and a policy layer
  that maps Google's tool names onto Otto's (`search_threads` → `gmail_search`,
  `create_event` → `calendar_create_event`) so the personas, the entity memory and the UI cards did
  not have to change.
* Confirmation comes from Google's own annotations (`destructiveHint` → spoken confirmation + red
  card), plus explicit policies for calendar writes.
* The tool list is discovered anonymously and *use* is gated on the signed-in account's token, so the
  UI can show “12 tools” before you connect Google, while the model only ever sees callable tools.
* **Gmail has no `send` tool on MCP yet** — Otto reads, searches, labels and drafts, and the persona
  prompt says so out loud. Sending stays a human action (a draft plus *Open in Gmail* on the
  dashboard); the opt-in `gmail_send` REST tool appears only if you add `gmail.send` to
  `config/app.yaml → google.scopes` and reconnect.
* **MCP-first, with a classic-API safety net** — the default is `mcp.allow_rest_fallback: true`: a
  refused MCP call is retried over the corresponding Gmail/Calendar REST operation, so a rollout gap
  on Google's side does not mute the tools, and tools MCP lacks (send, delete) become callable once
  their scope is granted. Set `allow_rest_fallback: false` for strict MCP: the REST twins are then
  unregistered and a refusal surfaces with Google's own reason.
* Workspace MCP servers require the Cloud project to be registered in the
  [Google Workspace Developer Preview Program](https://developers.google.com/workspace/preview)
  (a couple of days, one form, needs your Workspace account + project number).
* Full setup (enable the two MCP services, tick *“Use this client for an AI-powered agent”*, scopes,
  quotas, adding other MCP servers): **[MCP.md](MCP.md)**.

## Ending a conversation: the dashboard

Press **End** in the top bar (or `Shift+Esc`) and Otto hangs up and takes you to
**`/dashboard`** — the “after the call” view:

* **Actions required** — everything a tool produced that *you* have to finish. Today that is email
  drafts: Otto can draft but (on Google's MCP servers) cannot send, so each draft lands here with the
  subject, the recipients, a two-line preview and **Open in Gmail ↗**, which deep-links straight into
  the draft (`#drafts?compose=<id>`, or the draft list when the id is unknown). *Mark done* and
  *Dismiss* clear the card; finished items move to a collapsible *Recently done* list.
* Actions are **persisted per account** in `data/otto.db`, so closing the tab mid-call loses nothing,
  and the live app shows a quiet `N to finish` pill next to your avatar the moment a draft is created
  (`action.created` over the websocket).
* The page is auth-gated like everything else and keeps the same visual language: one column, no
  chrome, no orb.

## Accounts and “Connect Google”

Otto has real users now: a login page, scrypt-hashed passwords, opaque session cookies, and — the
part that matters for tools — **per-user credentials**. Gmail, Calendar and Slack act as the
signed-in account, so two people on one server never see each other's mail.

* First visit → `/login`. Sign up and you're in. Everything lives in `data/otto.db`.
* **Settings → Connections** shows the state of each integration for *your* account:
  * **Connect Google** → consent screen → back to Otto. The Gmail/Calendar tools then appear for
    you (and only you) because availability is resolved per session, not process-wide.
  * **Slack** takes a bot token, validated with one API call before it is stored.
  * **Disconnect** deletes the stored refresh token and the tools disappear immediately.
* The server needs one OAuth *client* (a JSON file or `GOOGLE_CLIENT_ID/SECRET`); each user brings
  their own consent. Click-by-click setup, the exact redirect URI, and the error table live in
  **[AUTH.md](AUTH.md)**.
* The old single-user CLI flow (`python scripts/google_auth.py`) still works for scripts and the
  smoke test; the web app ignores it for signed-in users.

## Background work, subagents and the two toggles

Otto can keep working while it keeps talking. Both behaviours are visible in the settings drawer.

**Background jobs** (always available). A tool named `start_background_task` puts a subagent on a
detached job and returns immediately. The job streams `job.update` events into the UI (a card with a
live status pill and a cancel button, plus a compact "running" strip above the composer). When it
finishes, the result is turned into one spoken turn — "the invoice check came back: two are
overdue" — but never on top of the user: if a turn is in progress or a confirmation is pending, the
announcement waits. `list_tasks` lets the model read results back on request.

**Parallel subagents** (*Capabilities → Parallel subagents*, off by default). When enabled, the
model gets `delegate_task`: it can split a request into up to six sub-questions (four run at once,
`agents.max_parallel`), each in its own private loop with read-only tools (Gmail search/read,
calendar read, Slack read, clock, notes) and a small step budget, all in parallel. The main
conversation then reads the conclusions and answers — the split never reaches the transcript, so the
voice stays one voice.

**Background model** (*Capabilities → Background model*). When Lunaroute publishes a
`<model>-background` sibling (`deepseek-4.1-flash-background`, `glm-5.3-flash-background`, …) this
routes subagents and background jobs there and leaves the faster model for the live conversation.
The toggle disables itself when the selected model has no such variant — `GET /api/bootstrap`
reports `capabilities.background_model = {available, id}`.

Both toggles are per-session, persisted in the browser and in `data/config.json`, and they change
what the model can *see*: with subagents off, `delegate_task` is not in the tool schema at all, so
the model cannot hallucinate a fan-out it does not have.

## Conversations

Every turn autosaves the thread (`conversations` table in `data/otto.db`) under a title derived from
its first thing said. The model can then work the archive by voice, with the usual spoken
confirmation before anything changes: `conversation_list` reads back the recent threads,
`conversation_new` starts a fresh one (the current one is saved first), `conversation_resume` picks
an old thread back up — by title *or* by something said inside it, so "go back to the one about the
invoices" works — and `conversation_end` archives the current thread and clears the stage. Resuming
never loses the thread you are in: it is saved before the switch, and the restored history is
sanitised so a provider never sees an unanswered tool call.

## Conversation memory (why "that event" works)

Every tool result that carries ids (emails, events, drafts, Slack messages) is recorded in
`otto/memory.py::EntityMemory`. At the start of each turn the freshest handful are appended to the
system prompt:

```
Items seen earlier in this conversation (ids are real — use them when the user refers back…):
- event id=evt_a "Design sync" — 2026-11-25 10:00–10:30
- email id=18f2c "Lease renewal" — from sarah@acme.com Mon
```

So a turn can span as many tool calls as it likes, history can be trimmed, and *"move that to
four"* still resolves. The calendar tools additionally accept a `hint` (part of the title) and
resolve it server-side against the same memory, so the model has a second way to hit the right row.

## Limits

- Accounts are local and minimal: no email verification, no password reset. Signups are open to
  anyone who can reach the port, so keep it on `127.0.0.1` (or put an authenticating proxy in
  front) before exposing it.
- One live conversation per websocket. History is trimmed to `history_turns` in the prompt, and the
  whole thread autosaves to `data/otto.db` after every turn — so a reload, a restart or an explicit
  "start a new conversation" never loses it (see [TOOLS.md](TOOLS.md#conversations)).
- TTS runs one utterance at a time on one GPU; a second barge-in simply cancels the first.
- Transcription is utterance-level (the STT model is not a streaming model); live captions are
  best-effort re-transcriptions of the growing buffer.
