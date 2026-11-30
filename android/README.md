# Otto for Android (+ Android Auto)

A native Android client for the Otto voice assistant. The Python server is unchanged —
STT, the LLM loop, tool calls, and the GPU voice all stay on your machine — and the
app speaks the exact same wire protocol as the browser client (`docs/PROTOCOL.md`):
one WebSocket (`/ws`) with JSON control frames and raw PCM audio frames.

```
 Phone (this app)                          Server (unchanged, runs on your box)
┌────────────────────────────┐            ┌────────────────────────────────┐
│ AudioRecord 16 kHz PCM16   │  PCM16 ──▶ │ parakeet / whisper (STT)      │
│ energy VAD + barge-in      │            │ deepseek-4.1-flash (LLM loop) │
│ AudioTrack 24 kHz PCM16    │ ◀── PCM16  │ Qwen3-TTS (local GPU)         │
│ MediaSession → Android Auto│            │ Gmail / Calendar / Slack …    │
└────────────────────────────┘            └────────────────────────────────┘
```

What is ported from `web/app.js`:

* **VAD** — the browser's adaptive energy VAD: 140 ms onset window, 320 ms preroll,
  hysteresis endpointing (`silence` is below 55 % of the threshold that opened the
  turn), a silence budget that grows with how much you said, and the noise floor
  that adapts to the room but freezes while Otto talks.
* **Barge-in** — the mic stays live while Otto speaks. Sustained speech above
  1.6× the pickup threshold (1.35× during synthesis gaps, 300 ms guard after audio
  starts) stops playback synchronously on the phone, flushes queued audio, and
  tells the server before your `utterance.start` goes out — same order as the web.
* **Playback** — segments keyed by `seq`, lead-silence trimming, 6 ms edge fades,
  `cancel.audio` flush, and `playback.idle` reporting with the 260 ms drain grace.
* **UI** — the same visual language: one orb that breathes when idle and follows
  your voice when listening, quiet bubbles for you, plain text for Otto, muted
  1 px cards for tools/confirmations/jobs, settings sheet, login screen.

## Android Auto

Android Auto has no third-party assistant API: the car microphone belongs to
Google Assistant, and apps participate either as **media**, **messaging**, or
template apps. Otto integrates the way third-party voice assistants do — as a
**media source**:

* Otto appears in the Auto media app list (browse item: **Talk to Otto**).
* Selecting it makes the session the active media app; Otto's replies play
  through the car speakers (USAGE_MEDIA audio is routed by the head unit).
* **Play / Listen** interrupts Otto if it is talking and just listens
  (it's push-to-listen: press, then talk).
* **Pause / Stop** cancels the current turn.
* The now-playing line shows the state (Listening… / Thinking… / Speaking…).

Two platform realities to know:

1. **The car microphone is not available to third-party apps.** Listening uses
   the phone's mic. With wireless Android Auto the phone is in the car with you,
   so a dash-mounted phone works well; a phone in a pocket is hit-or-miss.
2. **Cold-start from the car only is limited on Android 11+.** Background apps
   may not start a microphone foreground service. Start Otto once from the
   phone (tap the app) — the session then keeps running as a foreground service
   and Auto controls it from there. The notification says
   "Open Otto on your phone to talk" when the mic is blocked.

## Build

Requirements: Android Studio (any recent version) or just the repo + JDK 17+.
The Gradle wrapper pins Gradle 9.8.2; AGP 9.5.3 with built-in Kotlin, so
`org.jetbrains.kotlin.android` is not applied — don't add it.

```bash
cd android
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:assembleRelease        # unsigned release (add signing yourself)
./gradlew :app:test                   # VAD unit tests (pure JVM, no device)
```

Install on a device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

In Android Studio: **File → Open… → the `android/` folder**, let it sync, press Run.

### Building from Android Studio on another machine

The SDK platform used is **android-37.1** (`compileSdk = 37`, `compileSdkMinor = 1`);
Android Studio will offer to install it on first sync. `local.properties` is
git-ignored; AS creates its own pointing at its SDK.

## Run

1. Start the server **bound to the LAN**, not just loopback — the default
   `make server` / `make dev` listens on `127.0.0.1:8800`, which the phone
   cannot reach:

   ```bash
   ./scripts/start.sh --host 0.0.0.0     # or: OTTO_HOST=0.0.0.0 make dev
   ```

   (Or set `OTTO_HOST=0.0.0.0` in `.env`. Check with `curl http://<lan-ip>:8800/api/health`
   from another machine before blaming the app.)
2. On the phone, open Otto, set the server address — the machine's LAN IP, e.g.
   `http://192.168.1.20:8800` (`10.0.2.2:8800` is the default, which works from
   the emulator). Cleartext HTTP is allowed for LAN use; use HTTPS if you expose
   the server beyond your LAN.
3. Sign in (same account as the web app) and allow the microphone + notifications.
4. Hold the mic button to talk; just talk when idle — the VAD opens turns by
   itself, and you can interrupt Otto mid-sentence like on the web.

## Test Android Auto without a car

Use the **Desktop Head Unit**:

```bash
# one-time setup
adb shell mkdir -p /storage/emulated/0/Android/data/com.google.android.autosimulator/files
cp /path/to/dhu-config.ini /storage/emulated/0/Android/data/com.google.android.autosimulator/files/
export ANDROID_HOME=~/Android/Sdk          # or wherever your SDK lives
$ANDROID_HOME/extras/google/auto/dhsync/dhsync.sh   # install the DHU (SDK manager path may differ)

# phone connected via adb, Otto installed and signed in
$ANDROID_HOME/extras/google/auto/desktop-head-unit/desktop-head-unit
```

(If the `extras` DHU paths don't exist, install `com.google.android.apps.automotive.desktopheadunit`
via the SDK Manager → "Android Auto" tools, or use a car-battery of testing on a real head unit.)

In the DHU: tap the **head unit app drawer → Otto** (under media). Select
**Talk to Otto** — the phone becomes the active media source and Otto answers
through the "car speakers" (your PC audio).

> Tip: `adb shell am start -a com.google.android.autosimulator.SIMULATE`-style
> flows are not needed; just keep the phone on the same Wi-Fi as the server
> when testing wirelessly.

## Project layout

```
android/app/src/main/java/com/otto/android/
├── OttoApplication.kt        # DI by hand: settings, api, socket, client
├── MainActivity.kt           # login → mic permission → conversation screen
├── core/
│   ├── Protocol.kt           # wire protocol: messages + AUD1 PCM framing
│   ├── Models.kt            # UiState / transcript entries / bootstrap data
│   ├── Settings.kt           # persisted settings (server URL, auth, config)
│   └── OttoClient.kt         # the session brain (VAD events, barge-in, cards)
├── net/
│   ├── OttoApi.kt            # REST: login, bootstrap, config, voice samples
│   └── OttoSocket.kt         # /ws: JSON + PCM frames, reconnect, keepalive
├── audio/
│   ├── AudioContracts.kt     # VAD/mic/speaker interfaces (ports of app.js)
│   ├── VadImpl.kt            # port of web/app.js Capture (turn-taking)
│   ├── MicEngineImpl.kt      # AudioRecord 16 kHz, echo canceler when present
│   ├── SpeakerImpl.kt        # port of web/app.js Player (streaming AudioTrack)
│   └── AudioStackFactory.kt
├── service/
│   └── OttoMediaService.kt   # mic foreground service + MediaBrowserService for Auto
└── ui/                        # Compose: orb, chat, login, settings, permission
```

## Known gaps vs. the web client (v1)

* No actions dashboard (drafts, deep links) — tool `display` data renders as cards only.
* No voice preview playback, MCP probe UI, or personality editor.
* No browser-ASR mode (`sendTranscriptText`); the server transcribes all audio.
* Confirmation cards support tap only — the spoken "yes" flow is server-side and
  works exactly like the web.
