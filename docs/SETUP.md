# Running Otto yourself

Everything you need to get Otto listening on your own machine, from a fresh clone.
The short version is three commands; the rest of this page is the details and the ways it can go
wrong.

```bash
make setup          # python env + deps            (~1 min)
make env            # create .env, then add LUNAROUTE_API_KEY
make dev            # text + tools + browser UI on http://127.0.0.1:8800
```

Add the local GPU voice with `make setup-tts` (or `make setup-all` to do both up front).

---

## 1. What you need

| | Needed for | Notes |
|---|---|---|
| **Python 3.11+** (3.12 recommended) | the server | `make setup` pins the venvs to 3.12; if you don't have it, `uv` downloads it for you |
| **[uv](https://docs.astral.sh/uv/getting-started/installation/)** | creating the venvs | `make setup` / `make setup-tts` use it. Plain `pip` works too (see below) |
| **A [Lunaroute](https://gw.lunaroute.com) API key** | speech-to-text + the model | `LUNAROUTE_API_KEY` in `.env`. Without it the server runs, but nothing answers |
| **A browser with mic access** | talking to it | Chrome/Edge/Safari on `localhost` or over HTTPS |
| *Optional:* **CUDA GPU** | the local voice | Chatterbox/Qwen3-TTS run locally, no cloud TTS. No GPU? See [without a GPU](#5-without-a-gpu) |
| *Optional:* **ffmpeg** | `scripts/voice_check.py` | auditions a voice: synth → transcribe → score |
| *Optional:* **Google Cloud project** | Gmail + Calendar tools | one OAuth client, see [docs/AUTH.md](AUTH.md) |
| *Optional:* **Slack app** | Slack tools | a bot token with the scopes listed in `.env.example` |
| *Optional:* **JDK 17+** and Android SDK | the Android app | see [android/README.md](../android/README.md) |

Check your machine with:

```bash
make doctor
```

It prints the python/uv/ffmpeg/GPU/.env state and tells you which step is missing.

## 2. Install

```bash
git clone https://github.com/GuySandler/Otto.git && cd Otto
make setup        # .venv + ".[dev]"  — fast, no torch, no GPU needed
make setup-tts    # tts/.venv + chatterbox/qwen + cu128 torch  (~7 GB, only for the local voice)
```

`make setup` is enough for the web UI, the model, the tools and the tests. The voice is the only
thing that needs the second env.

Without `uv`:

```bash
python3.12 -m venv .venv && .venv/bin/pip install -e ".[dev]"
python3.12 -m venv tts/.venv && tts/.venv/bin/pip install -r tts/requirements.txt
```

> The TTS deps pin `torch==2.9.1+cu128` because 50-series/Blackwell cards have no kernels in the
> default PyPI wheels. On an older card or CPU, install a torch build that matches your driver
> instead — the service only needs `torch`, `torchaudio`, `chatterbox-tts` and their deps.

## 3. Configure

```bash
make env          # cp .env.example .env  (skipped if .env exists)
$EDITOR .env      # at minimum: LUNAROUTE_API_KEY=...
```

That is the whole required configuration. The rest of `.env` is optional:

| Variable | Default | Meaning |
|---|---|---|
| `LUNAROUTE_API_KEY` | – | **required**: STT + chat models |
| `LUNAROUTE_BASE_URL` | `https://gw.lunaroute.com/v1` | any OpenAI-compatible gateway |
| `OTTO_STT_MODEL` | `whisper-large-v3` | transcription model (`parakeet-tdt-0.6b-v3` = fallback) |
| `OTTO_LLM_MODEL` | `deepseek-4.1-flash` | default model (switchable in the UI) |
| `OTTO_TTS_ENABLED` | `true` | `false` → text-only mode, no voice service needed |
| `OTTO_TTS_URL` | `http://127.0.0.1:8801` | where the voice service listens |
| `OTTO_TTS_BACKEND` | `chatterbox` | `chatterbox` (cloning, `voices/*.wav`) or `qwen` (streaming) |
| `OTTO_TTS_GPU` | `1` | `CUDA_VISIBLE_DEVICES` for the voice service |
| `OTTO_HOST` / `OTTO_PORT` | `127.0.0.1` / `8800` | where the server listens |
| `OTTO_PUBLIC_URL` | `http://127.0.0.1:8800` | base URL for links + the Google redirect URI |
| `OTTO_DB_PATH` | `data/otto.db` | users, sessions, per-user connection tokens |
| `GOOGLE_CLIENT_SECRETS` | `secrets/google_client.json` | the one OAuth client users connect with |
| `GOOGLE_ANDROID_CLIENT_ID` | – | only for the Android app's Google sign-in |
| `SLACK_BOT_TOKEN` | – | server-wide Slack fallback (users can paste their own) |

Behaviour (timeouts, VAD, chunking, model list, persona rules) lives in `config/app.yaml`,
not in `.env`. Every key there is commented.

## 4. Run

```bash
make dev          # voice on :8801 + server on :8800, one terminal, Ctrl-C stops both
```

Then open **http://127.0.0.1:8800**, click *Create account* (email + password, stored locally in
`data/otto.db`), allow the microphone, and talk. Press the mic once if the browser blocks audio
until a user gesture.

Prefer two terminals (the logs are easier to read, and the server reloads on save):

```bash
make tts          # terminal 1 — voice  :8801
make server       # terminal 2 — harness :8800  (--reload)
```

Sanity check while it runs:

```bash
curl -s localhost:8800/api/health     # {"ok":true, ..., "tts":{...}, "lunaroute":{"configured":true}}
curl -s localhost:8801/health         # the voice service
```

## 5. Without a GPU

Two ways, both fully usable for UI work and for anything text-only:

```bash
# 1. text-only: no voice service at all
OTTO_TTS_ENABLED=false make server

# 2. a synthetic "voice" (a tone, not speech) so the audio path still gets exercised.
#    Mock mode needs no torch and no GPU, so the app venv can serve it:
OTTO_TTS_PYTHON=.venv/bin/python OTTO_TTS_MOCK=1 ./scripts/run_tts.sh
make server
```

`make tts-mock` uses `tts/.venv` by default (torch included, but never loaded in mock mode); the
plain `.venv` works too, as shown above, because mock mode only needs `fastapi`, `uvicorn` and
`numpy`. The real backends do need a CUDA GPU — `make doctor` shows what it finds, and
`tts/.venv/bin/python -c "import torch; print(torch.cuda.is_available())"` answers it directly.

## 6. Connect Gmail, Calendar and Slack (optional)

Per account, in **Settings → Connections**:

* **Google** — create one OAuth client (Google Cloud Console → enable Gmail API + Calendar API →
  OAuth client ID → ***Web application***, with `${OTTO_PUBLIC_URL}/oauth/google/callback` as an
  authorized redirect URI) and drop the downloaded JSON in `secrets/google_client.json`. Then
  users click *Connect Google* and consent themselves, so their mail stays theirs. Click-by-click
  version: [docs/AUTH.md](AUTH.md).
* **Slack** — paste a bot token (`xoxb-…`) with the scopes in `.env.example`, or set
  `SLACK_BOT_TOKEN` server-side. Invite the bot to the channels you care about.

Google tools run on Google's MCP servers by default (`OTTO_MCP_ENABLED`, `OTTO_MCP_MODE`); the
fallback REST client keeps them working when the MCP endpoint is unavailable. Details:
[docs/MCP.md](MCP.md).

## 7. Phone / Android Auto (optional)

```bash
make android                                     # debug APK in android/app/build/outputs/apk/debug/
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Start the server with `OTTO_HOST=0.0.0.0` so the phone can reach it, then enter
`http://<your-lan-ip>:8800` in the app and sign in with the same account. Full build, Android Auto
and Desktop Head Unit instructions: [android/README.md](../android/README.md).

## 8. Test it

```bash
make test        # unit + harness tests, no GPU and no API key required
make smoke       # end-to-end against a *running* server (health, answer, tool, barge-in)
```

`make smoke` uses `OTTO_SMOKE_EMAIL`/`OTTO_SMOKE_PASSWORD` if set, otherwise it creates and deletes
a throwaway account. `tests/test_session.py` runs the real harness against fake STT/LLM/TTS, so
turn-taking, tool loops, confirmations, fillers and barge-in are covered offline.

## 9. Where things live

| Path | What | Safe to delete? |
|---|---|---|
| `.venv/`, `tts/.venv/` | the two python envs | yes — `make setup` / `make setup-tts` recreate them |
| `.env` | your config and secrets | no — it is git-ignored, keep it |
| `secrets/` | Google OAuth client + cached token | `secrets/google_token.json` yes (forces re-consent) |
| `data/otto.db` | accounts, sessions, per-user tokens | yes — deleting it resets all accounts |
| `data/logs/` | `tts.log`, `server.log` when run via `make dev` | yes |
| `voices/*.wav` | voice-clone reference clips | tracked; drop your own here to clone a voice |

`make clean` removes caches and build artifacts and leaves the envs, `data/` and `secrets/` alone.

## 10. Troubleshooting

**`make setup` says uv is missing** — install it (link at the top) or use the `python -m venv` lines
in §2.

**"replies in text only" in the UI** — the voice service is down. `curl 127.0.0.1:8801/health` and
read `data/logs/tts.log`. The first start downloads and loads the model (10–60 s).

**TTS crashes with `property 'upsample' … has no setter`** — `transformers` drifted above 5.15.1:
`uv pip install --python tts/.venv/bin/python transformers==5.15.1`.

**`CUDA initialization: driver too old`** — you need the cu128 torch wheels (Blackwell) or a torch
build matching your driver.

**Nothing answers, `/api/health` shows `lunaroute.configured:false`** — `LUNAROUTE_API_KEY` is empty
in `.env`, or the server was started before you saved it (restart it). Note that a `.env` is loaded
on top of the real environment without overriding it, so `env -u LUNAROUTE_API_KEY` does *not*
disable the key — set `LUNAROUTE_API_KEY=` (empty) to run without one.

**Microphone blocked** — the browser remembers a denied prompt per origin: address-bar tune icon →
*Microphone* → **Allow**, reload, press the mic once.

**Gmail tools missing / "Connect Google" says not configured** — no OAuth client on the server, or
the redirect URI doesn't match. See [docs/AUTH.md](AUTH.md) and [docs/MCP.md](MCP.md).

**Voice talks over you** — raise *end-of-speech* silence in settings, lower VAD sensitivity, or wear
headphones (echo cancellation helps, but loud speakers still leak).

**Exposed it beyond your LAN?** Accounts are local and minimal: no email verification, no password
reset, and **signups are open to anyone who can reach the port**. Keep it on `127.0.0.1` or put an
authenticating proxy in front.
