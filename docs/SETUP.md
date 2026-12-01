# Setup — run Otto yourself

From a fresh clone to Otto answering out loud, on one machine. Every step is a script; the plain
commands are shown too, in case you prefer to do it by hand.

```bash
git clone https://github.com/GuySandler/Otto.git && cd Otto
./scripts/setup.sh     # both envs + deps + .env      (~1 min, + ~7 GB for the voice env)
./scripts/start.sh     # voice :8801 + server :8800  →  http://127.0.0.1:8800
```

Add your **`LUNAROUTE_API_KEY`** to `.env` when setup asks for it. That is the only required
configuration. Open the URL, **Create account**, allow the microphone, and talk.

No CUDA GPU? `./scripts/setup.sh --cpu && ./scripts/start.sh --mock` — a synthetic voice, no torch,
no model download. Just want text? `./scripts/start.sh --text-only`.

---

## 1. What you need

| | Needed for | Notes |
|---|---|---|
| **Python 3.11+** (3.12 recommended) | the server | `setup.sh` creates the venvs with `uv` (which can also download 3.12) or with `python -m venv` |
| **[uv](https://docs.astral.sh/uv/getting-started/installation/)** — optional | faster installs | falls back to `pip` automatically |
| **A [Lunaroute](https://gw.lunaroute.com) API key** | speech-to-text + the model | without it the server runs but nothing answers (`/api/health` shows `lunaroute.configured:false`) |
| **A browser with microphone access** | talking to it | mic works on `localhost` or over HTTPS |
| *Optional:* **CUDA GPU** | the local voice | `./scripts/setup.sh --cpu` skips torch entirely |
| *Optional:* **ffmpeg** | `scripts/voice_check.py` only | audition a voice: synth → transcribe → score |
| *Optional:* **Google Cloud project** | Gmail + Calendar tools | [AUTH.md](AUTH.md) / [MCP.md](MCP.md) |
| *Optional:* **Slack app** | Slack tools | bot token with the scopes from `.env.example` |
| *Optional:* **JDK 17+** | the Android app | [android/README.md](../android/README.md) |

`./scripts/doctor.sh` reports the state of all of the above and installs nothing:

```
  ok    python3 3.12.14 (/usr/bin/python3)
  ok    uv 0.12.9
  ok    app env (.venv) has the dependencies
  ok    voice env (tts/.venv/bin/python)
  ok    torch sees a CUDA GPU (NVIDIA GeForce RTX 5060 Ti)
  ok    LUNAROUTE_API_KEY is set
  ok    port 8800 free
  ok    port 8801 free
```

It exits non-zero only for blocking problems, so it is safe to use in scripts.

## 2. Install

```bash
./scripts/setup.sh              # app env + .env + GPU voice env (~7 GB)
./scripts/setup.sh --no-tts     # app env only  → text-only mode, tools, tests
./scripts/setup.sh --cpu        # app env + mock voice env (no torch, no GPU)
./scripts/setup.sh --tts-only   # just the voice env
./scripts/setup.sh --force      # rebuild the envs from scratch
```

It is idempotent: re-running it skips what is already installed. What it creates:

| | |
|---|---|
| `.venv/` | the server, web UI, tools and tests (`pip install -e ".[dev]"`) |
| `tts/.venv/` | the voice service (`tts/requirements.txt`: torch cu128, chatterbox, faster-qwen3-tts) |
| `.env` | copied from `.env.example`, never overwritten |

By hand:

```bash
uv venv --python 3.12 .venv && uv pip install --python .venv/bin/python -e ".[dev]"
uv venv --python 3.12 tts/.venv && uv pip install --python tts/.venv/bin/python -r tts/requirements.txt
cp .env.example .env && mkdir -p secrets data
```

> The voice env pins `torch==2.9.1+cu128` because 50-series/Blackwell cards have no kernels in the
> default PyPI wheels. On an older card install a torch build that matches your driver — the service
> needs `torch`, `torchaudio`, `chatterbox-tts` and their deps, nothing else.

## 3. Configure

```bash
# .env — the only required line
LUNAROUTE_API_KEY=lr-...
```

Everything else in `.env` is optional; `config/app.yaml` holds the behaviour knobs (model list,
timeouts, VAD, chunk sizes, speech rules) and is fully commented.

| Variable | Default | Meaning |
|---|---|---|
| `LUNAROUTE_API_KEY` | – | **required**: STT + chat models |
| `LUNAROUTE_BASE_URL` | `https://gw.lunaroute.com/v1` | any OpenAI-compatible gateway |
| `OTTO_STT_MODEL` | `whisper-large-v3` | transcription model (`parakeet-tdt-0.6b-v3` = fallback, see `config/app.yaml`) |
| `OTTO_LLM_MODEL` | `deepseek-4.1-flash` | default model (switchable in the UI) |
| `OTTO_TTS_ENABLED` | `true` | `false` → text-only, no voice service needed |
| `OTTO_TTS_URL` | `http://127.0.0.1:8801` | where the voice service listens |
| `OTTO_TTS_BACKEND` | `chatterbox` | `chatterbox` (cloning, `voices/*.wav`) or `qwen` (streaming) |
| `OTTO_TTS_GPU` | `1` | `CUDA_VISIBLE_DEVICES` for the voice service |
| `OTTO_HOST` / `OTTO_PORT` | `127.0.0.1` / `8800` | where the server listens (`0.0.0.0` → LAN, for the phone) |
| `OTTO_PUBLIC_URL` | `http://127.0.0.1:8800` | base URL for links + the Google redirect URI |
| `OTTO_DB_PATH` | `data/otto.db` | users, sessions, per-user connection tokens |
| `GOOGLE_CLIENT_SECRETS` | `secrets/google_client.json` | the one OAuth client users connect with |
| `GOOGLE_ANDROID_CLIENT_ID` | – | only for the Android app's Google sign-in |
| `SLACK_BOT_TOKEN` | – | server-wide Slack fallback (users can paste their own) |

Real environment variables win over `.env`, so `OTTO_PORT=9000 ./scripts/start.sh` works. One
exception worth knowing: once the UI has saved a choice, `data/config.json` (model, voice,
personality, toggles — the *Settings* sheet) outranks both, because the session reads that file.
Delete it, or change the setting in the UI, if an env var seems to be ignored.

## 4. Run

```bash
./scripts/start.sh                  # voice + server, one terminal, Ctrl-C stops both
./scripts/start.sh --no-browser     # do not open a browser
./scripts/start.sh --reload         # restart the server when code changes
./scripts/start.sh --host 0.0.0.0   # reachable from the LAN (phone app)
./scripts/start.sh --text-only      # no voice service
./scripts/start.sh --mock           # synthetic voice, no GPU
```

Logs go to `data/logs/tts.log` and `data/logs/server.log`; the server log is also tailed into the
terminal. If you would rather run the two services in separate terminals:

```bash
./scripts/run_tts.sh                                  # terminal 1 — voice :8801
.venv/bin/python -m uvicorn otto.main:app --port 8800 --reload   # terminal 2 — harness :8800
```

Sanity check while it runs:

```bash
curl -s localhost:8800/api/health     # {"ok":true, ..., "tts":{...}, "lunaroute":{"configured":true}}
curl -s localhost:8801/health         # the voice service
```

## 5. Connect Google, Calendar and Slack (optional)

Per account, in **Settings → Connections**:

* **Google** — create one OAuth client (Google Cloud Console → enable Gmail API + Calendar API →
  OAuth client ID → ***Web application***, with `${OTTO_PUBLIC_URL}/oauth/google/callback` as an
  authorized redirect URI) and save the downloaded JSON as `secrets/google_client.json`. Users then
  click *Connect Google* and consent themselves, so their mail stays theirs. Click-by-click:
  [AUTH.md](AUTH.md).
* **Slack** — paste a token in *Settings → Connections → Slack*. Two modes:
  * **acts as you** (recommended, `xoxp-…`): create the app from
    [`slack-app-manifest.yaml`](slack-app-manifest.yaml) — *Create New App → From an app manifest* — install
    it, and paste the **User OAuth Token**. Reads are bounded by your own access, `slack_search` works
    (Slack only serves `search.messages` to user tokens), and messages appear as you.
  * **acts as a bot** (`xoxb-…`): uncomment the bot scopes + `features` in the same manifest, paste the
    *Bot User OAuth Token* (or set `SLACK_BOT_TOKEN` server-side) and invite the bot to the channels.
    A bot sees only those channels and cannot search.

Gmail and Calendar run on Google's MCP servers by default (`OTTO_MCP_ENABLED`, `OTTO_MCP_MODE`), with
a REST fallback when Google's endpoint is down. Details: [MCP.md](MCP.md).

## 6. Phone / Android Auto (optional)

```bash
make android                                            # debug APK
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
OTTO_HOST=0.0.0.0 ./scripts/start.sh                    # bound to the LAN
```

Enter `http://<your-lan-ip>:8800` in the app and sign in with the same account. Build, Android Auto
and Desktop Head Unit details: [android/README.md](../android/README.md).

## 7. Test it

```bash
./scripts/test.sh                           # whole suite — no GPU, no API key
./scripts/doctor.sh                         # environment check
.venv/bin/python scripts/smoke_test.py      # end-to-end against a running server
.venv/bin/python scripts/voice_check.py --voice Aiden   # audition a voice
```

`smoke_test.py` signs in with `OTTO_SMOKE_EMAIL`/`OTTO_SMOKE_PASSWORD` if set, otherwise it creates
and deletes a throwaway account. `tests/test_session.py` drives the real harness against fake
STT/LLM/TTS, so turn-taking, tools, confirmations, fillers and barge-in are covered offline.

## 8. Where things live

| Path | What | Safe to delete? |
|---|---|---|
| `.venv/`, `tts/.venv/` | the two python envs | yes — `./scripts/setup.sh` recreates them |
| `.env` | your config and secrets | no — it is git-ignored, keep it |
| `secrets/` | Google OAuth client + cached token (`setup.sh` creates the directory) | `secrets/google_token.json` yes (forces re-consent) |
| `data/otto.db` | accounts, sessions, per-user Google/Slack tokens (**plain text**; the server keeps the file `0600` in a `0700` dir) | yes — deleting it resets all accounts |
| `data/config.json` | UI-saved model/voice/personality/toggles — outranks `.env` | yes (resets the UI settings) |
| `data/logs/` | `server.log`, `tts.log` | yes |
| `voices/*.wav` | voice-clone reference clips | tracked; drop your own here to clone a voice |

`make clean` removes caches and build artifacts and leaves the envs, `data/` and `secrets/` alone.

## 9. When it goes wrong

Install and environment problems are covered by `./scripts/doctor.sh` and section 1 above. Runtime
symptoms — "replies in text only", a blocked microphone, Google 403s, slow turns, orphaned ports —
are one page: **[TROUBLESHOOTING.md](TROUBLESHOOTING.md)**.

Two that bite during setup specifically:

* **`uv: command not found`** — install uv, or delete nothing and re-run; `setup.sh` falls back to
  `python -m venv` + `pip` when uv is absent.
* **A `.env` is loaded on top of the environment without overriding it**, so `env -u
  LUNAROUTE_API_KEY ./scripts/start.sh` does *not* disable the key. Set `LUNAROUTE_API_KEY=` (empty)
  to run without one.
