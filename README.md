# Otto

A voice assistant for your car and a hands-free agent.

This is currently an MVP

Android and web UI builds provided

Current tools available are memory, google calendar, gmail, and slack. but the engine is modular and any tool can easily be added, removed, and modified

You will most likely not be able to run this as-is since most people do not have a lunaroute account. Here are some demos: 

- simple calendar tool: [link](https://drive.google.com/file/d/1ZcwiPj9zMTMFPBOdCWqLArmmkj1gxMjD/view?usp=sharing)
- Combination: [link](https://drive.google.com/file/d/1LYrgVyTmVxohHYV9tIY0O6kOOjbY3eX8/view?usp=sharing)

tts needs some work but that is a self hosting thing and me refusing to pay an API

## Quick start

```bash
git clone https://github.com/GuySandler/Otto.git && cd Otto
./scripts/setup.sh      # both envs + deps + .env  (~1 min, plus a 7 GB model env)
./scripts/start.sh      # local voice + web UI  →  http://127.0.0.1:8800
```

Put your [Lunaroute](https://gw.lunaroute.com) key in `.env` as `LUNAROUTE_API_KEY=...` (setup tells
you if it is missing), open the URL, click **Create account**, allow the microphone, and talk.

**No CUDA GPU?** `./scripts/setup.sh --cpu && ./scripts/start.sh --mock` gives you a synthetic voice
so the whole audio path still works; `./scripts/start.sh --text-only` skips the voice service
entirely. Neither needs torch.

**Check first, or when something breaks:**

```bash
./scripts/doctor.sh     # python, uv, ffmpeg, GPU, envs, .env, key, free ports — installs nothing
```

## Commands

Everything is a script first and a `make` target second, so it works the same on any machine:

| Command | `make` | What it does |
|---|---|---|
| `./scripts/setup.sh` | `make setup` | app env + deps + `.env`, then the GPU voice env (`--no-tts`, `--cpu`, `--force`) |
| `./scripts/start.sh` | `make dev` | voice service (`:8801`) + server and web UI (`:8800`); Ctrl-C stops both |
| `./scripts/doctor.sh` | `make doctor` | preflight report; exits non-zero when something blocking is missing |
| `./scripts/start.sh --text-only` | — | server only, no voice service |
| `./scripts/start.sh --mock` | — | synthetic voice instead of a model — no GPU |
| `./scripts/start.sh --host 0.0.0.0` | — | bind to the LAN (the phone app needs this) |
| `./scripts/run_tts.sh` | `make tts` | only the voice service |
| `./scripts/test.sh` | `make test` | the test suite, no GPU or API key needed |
| — | `make smoke` | end-to-end test against a running server (`scripts/smoke_test.py`) |
| — | `make clean` | remove caches and build artifacts; keeps envs, `data/`, `secrets/` |

All of it by hand is fine too — `python -m uvicorn otto.main:app --port 8800` is the server, and
[SETUP.md](docs/SETUP.md) has the plain commands.

## What you need

* **Python 3.11+** (3.12 recommended) and optionally [`uv`](https://docs.astral.sh/uv/getting-started/installation/)
  — `setup.sh` uses `uv` when present and falls back to `python -m venv` + `pip`.
* **A [Lunaroute](https://lunaroute.com) API key** for speech-to-text and the model. Without it
  the server runs, but nothing answers.
* **A CUDA GPU** for the local voice. Optional — see the no-GPU paths above.
* **A browser with microphone access.** Optional extras: `ffmpeg` (voice auditioning), a Google
  Cloud project (Gmail/Calendar), a Slack app (Slack tools), JDK 17 + Android SDK (the phone app).

## What is in the box

* **Interruptible voice loop** — browser VAD for turn-taking, streaming STT → model → sentence-split
  TTS, barge-in in ~100 ms, no half-word transcripts. Numbers and design: [ARCHITECTURE.md](docs/ARCHITECTURE.md).
* **Tools that actually act** — Gmail, Calendar and Slack; anything that sends, posts, creates or
  deletes is parked behind a *spoken* confirmation plus a card. The full list and how to add your
  own: [TOOLS.md](docs/TOOLS.md).
* **Real accounts** — local signup, hashed passwords, one OAuth client on the server, and each user
  connecting their own Google/Slack so mail stays theirs. [AUTH.md](docs/AUTH.md).
* **A dashboard for what needs you** — drafts Otto could not send land on `/dashboard` with Gmail
  deep links; results survive a closed tab.
* **Background work and subagents** — long jobs run detached and announce out loud when done; a
  toggle lets Otto fan one question out to six read-only loops (four at a time).
* **Memory you can edit** — `remember` / `recall` keep small facts per account, and `update_note`
  / `forget` (confirmed) fix or drop them — no "it remembers the wrong thing forever".
* **Saved conversations** — every thread autosaves; "start a new conversation", "go back to the
  invoices one" and "end this" are confirmed out loud and then carried out (by title *or* by
  something said inside the thread).
* **Personalities** — one YAML file per persona (`config/personalities/`), editable in the UI, voice
  cloning from `voices/<name>.wav`.
* **A phone client** — native Android app with an Android Auto media session, speaking the same wire
  protocol: [android/README.md](android/README.md).

## Docs

| | |
|---|---|
| **[docs/SETUP.md](docs/SETUP.md)** | install, configure, run, no-GPU paths, Google/Slack, Android, troubleshooting |
| **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** | the turn loop, latency, barge-in, memory, jobs, accounts, limits |
| **[docs/TOOLS.md](docs/TOOLS.md)** | tool list, confirmations, personalities, adding a tool |
| **[docs/PROTOCOL.md](docs/PROTOCOL.md)** | the exact `/ws` wire protocol (JSON frames + PCM) |
| **[docs/AUTH.md](docs/AUTH.md)** | Google OAuth click-by-click, redirect URI, error table |
| **[docs/MCP.md](docs/MCP.md)** | the Gmail/Calendar MCP host, scopes, quotas, extra MCP servers |
| **[docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)** | "replies in text only", mic blocked, 403s, slow turns |

## Layout

```
otto/          FastAPI server: auth, /ws, REST, session harness, tools, MCP host
web/           the whole front end (no build step): app, login, dashboard
tts/           local voice service (Chatterbox by default, Qwen3-TTS optional)
android/       native Android + Android Auto client
config/        app.yaml (behaviour) + personalities/
scripts/       setup.sh, start.sh, doctor.sh, run_tts.sh, smoke_test.py, voice_check.py
docs/          the documents listed above
```

## Limits worth knowing

Accounts are local and minimal — no email verification, no password reset, and **signups are open to
anyone who can reach the port**: keep it on `127.0.0.1` or put an authenticating proxy in front.
History lives in memory (trimmed per turn), one conversation per websocket, and the voice service
handles one utterance at a time. More in [ARCHITECTURE.md](docs/ARCHITECTURE.md#limits).

## License

AGPL-3.0 — see [LICENSE](LICENSE).
