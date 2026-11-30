# Troubleshooting

The failures that show up after Otto is installed and running: a silent voice service, a
browser that blocks audio, Gmail scopes that were granted before the APIs were enabled, slow
answers. Install and prerequisite problems (Python, `uv`, CUDA, `./scripts/doctor.sh`) are covered in
[SETUP.md](SETUP.md).

**"replies in text only" in the UI** — the TTS service is not up. Check
`curl 127.0.0.1:8801/health` and `data/logs/tts.log`. First start downloads/loads the model
(~10–60 s).

**TTS crashes with `property 'upsample' … has no setter`** — `transformers` drifted above 5.15.1
(pinned in `tts/requirements.txt`):

```bash
uv pip install --python tts/.venv/bin/python transformers==5.15.1
# no uv: tts/.venv/bin/pip install transformers==5.15.1
```

**`CUDA initialization: driver too old`** — install the cu128 torch wheels
(`--index-url https://download.pytorch.org/whl/cu128`); Blackwell cards need them.

**“Microphone access was blocked”** — Chrome remembers a denied prompt per origin. Click the tune
icon in the address bar → *Microphone* → **Allow**, then reload and press the mic button. (Browsers
also need the click gesture before any `AudioContext` starts.)

**No audio in the browser** — browsers only allow an `AudioContext` after a gesture: press the mic
button once. Check the connection pill is green and the TTS badge is up.

**Gmail 403 / insufficient scope** — re-run `make google-auth` after enabling the APIs; the token
file is cached, so delete `secrets/google_token.json` first.

**Voice talks over me / cuts me off** — raise *end-of-speech* silence in settings, lower VAD
sensitivity, or use headphones (echo cancellation is on, but speakers at high volume still leak).

**Sentences still sound seamed** — check `OTTO_TTS_TRIM_SILENCE=1` (default) and that
`tts.min_chunk_chars` / `tts.coalesce_queue` are on in `config/app.yaml`; if you hear clicks
instead of gaps, the browser is not applying the gain envelope — reload with cache disabled
(`Page.reload ignoreCache`), since `app.js` is served with a plain ETag.

**Gmail/Calendar tools are missing or the Connections card says “Unavailable”** — the MCP services
are probably not enabled, or the OAuth client is not marked as an AI agent. See
[MCP.md](MCP.md); the card's *Check again* button and `POST /api/mcp/probe` show exactly
what Google answered.

**“Connect Google” says the OAuth client is not configured** — the server has no client yet: save
the JSON to `secrets/google_client.json` or set `GOOGLE_CLIENT_ID`/`GOOGLE_CLIENT_SECRET`, and make
sure `OTTO_PUBLIC_URL + /oauth/google/callback` is registered as a redirect URI. See
[AUTH.md](AUTH.md).

**Signed out unexpectedly / everything 401s** — the session cookie was cleared or expired: go to
`/login`. Deleting `data/otto.db` resets every account and connection.

**The background-model toggle is greyed out** — the selected model has no `*-background` sibling on
Lunaroute. Pick another model or leave it off; jobs still run, just on the same model.

**Answers feel slow to start** — check the metrics strip (debug mode on) *before* blaming the
voice: `llm_ttft_ms` is usually the culprit, `first_audio_ms` rarely is. Lower
`turn_taking.first_token_filler_ms`, try `OTTO_STT_MODEL=parakeet-tdt-0.6b-v3` if whisper is slow on
your gateway, or pick a different model in the settings drawer.

**The UI says "speaking" while nothing plays** — the browser only reports `playback.idle` after
every scheduled buffer is finished; if it never arrives, the tab was backgrounded and Chrome
throttled the audio clock.
