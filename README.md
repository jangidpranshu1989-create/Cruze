<div align="center">

<img src="docs/icon.svg" width="96" height="96" alt="Cruze logo">

# Cruze

**An AI agent that uses your Android phone for you. Bring your own API key, no subscription needed.**

Tell Cruze what you want done. It reads the screen, then taps, scrolls and types until the task is finished.

[![Download APK](https://img.shields.io/badge/Download-APK-459DFF?style=for-the-badge&logo=android&logoColor=white)](https://github.com/jangidpranshu1989-create/Cruze/releases/latest/download/Cruze.apk)
[![Latest release](https://img.shields.io/github/v/release/jangidpranshu1989-create/Cruze?style=for-the-badge&color=222)](https://github.com/jangidpranshu1989-create/Cruze/releases/latest)

![Android 13+](https://img.shields.io/badge/Android-13%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.x-7F52FF?logo=kotlin&logoColor=white)
![Tests](https://img.shields.io/badge/unit%20tests-73%20passing-success)
![License: MIT](https://img.shields.io/badge/License-MIT-blue)

</div>

---

<p align="center">
  <img src="docs/screenshots/home.png" width="23%" alt="Cruze home screen">
  <img src="docs/screenshots/providers.png" width="23%" alt="Bring your own AI: providers and fallback order">
  <img src="docs/screenshots/add-provider.png" width="23%" alt="Add a provider">
  <img src="docs/screenshots/modes.png" width="23%" alt="Voice, speed and modes settings">
</p>

<details>
<summary><b>Onboarding screens</b></summary>
<p align="center">
  <img src="docs/screenshots/unwrap.png" width="23%" alt="Unwrap animation">
  <img src="docs/screenshots/welcome.png" width="23%" alt="Hi, I'm Cruze">
  <img src="docs/screenshots/byok.png" width="23%" alt="Bring your own AI">
  <img src="docs/screenshots/apps.png" width="23%" alt="Works with any app">
</p>
<p align="center"><img src="docs/screenshots/controls.png" width="23%" alt="Cruze Controls accessibility service"></p>
</details>

## Table of contents

- [Why Cruze](#why-cruze)
- [Features](#features)
- [Install](#install)
- [Quick start](#quick-start)
- [Supported providers](#supported-providers)
- [How it works](#how-it-works)
- [Privacy and safety](#privacy-and-safety)
- [Build from source](#build-from-source)
- [Testing on an emulator](#testing-on-an-emulator)
- [Project structure](#project-structure)
- [Roadmap](#roadmap)
- [Contributing](#contributing)
- [Credits and license](#credits-and-license)

## Why Cruze

Most phone agents only work with one paid subscription. Cruze works with **any OpenAI-compatible API**. You can use free tiers from Gemini, Groq, OpenRouter or NVIDIA NIM, or a model running on your own computer. Add several providers, and when one hits a rate limit or runs out of quota, Cruze moves to the next one and finishes the task.

## Features

| | |
| --- | --- |
| **Hands-free voice** | Tap **Start** and just talk. No text box and no Google popup: Cruze listens in the background, does the task while its cursor moves and taps, says the result out loud, then listens for the next request |
| **Whole-screen recording** | Like the original Joyride, Cruze asks once per session to share your entire screen. Frames come straight from a 512 px recording buffer in a few milliseconds, instead of slow, rate-limited screenshots |
| **Nothing over your screen** | No captions, banners or bubbles are drawn over your apps. The only thing you see is the touch cursor. Status lives in the notification and the voice reply |
| **Plan-ahead steps** | One look at the screen returns up to 4 actions (for example open WhatsApp → tap Search → type "Rahul" → tap the chat). Later steps are matched by label on the fresh element list, with no extra model call. A new screen is sent only when something unexpected appears |
| **Hedged requests** | If your first provider hasn't answered in 1.2 s, the next one is asked in parallel and the first valid reply wins |
| **Voice with your own key** | Speech is transcribed with Groq Whisper, OpenAI or Gemini audio using your key, with fallback to the next key and then to the phone's own speech service |
| **Bring your own key** | Gemini, Groq, OpenRouter, NVIDIA NIM, OpenAI, Ollama, LM Studio or any `/v1/chat/completions` endpoint |
| **Smart auto-fallback** | On `429`, `401/403`, quota errors, `5xx` or timeouts, Cruze retries the same screen on the next provider, key or model |
| **Fast loop (Mode 1)** | Sends a compact UI skeleton (up to 90 elements), like `[1] Button "Send" at (940, 2100)`, and gets back a strict JSON plan: no sentences, capped at 320 output tokens, temperature 0, minimal reasoning |
| **Text-first vision** | Sends a 512 px WebP at quality 50 (usually under 30 KB) with numbered Set-of-Mark boxes, only when the screen has no readable elements or when **Always Vision** is on |
| **Event-driven waits** | Listens for window changes and moves on after 150 ms of quiet instead of fixed sleeps |
| **Gemini Live Mode (Mode 2)** | A real-time WebSocket session (`BidiGenerateContent`) that streams screen frames at 1–2 FPS plus optional mic audio. Gemini acts through function calls |
| **Live → fast loop fallback** | If Live runs out of quota, the task continues in the fast loop with your other providers |
| **Launch anywhere** | Start from the app, a home screen widget, Quick Settings or by voice |
| **Universal APK** | One APK for ARM phones and x86_64 emulators |

## Install

1. Download **[Cruze.apk](https://github.com/jangidpranshu1989-create/Cruze/releases/latest/download/Cruze.apk)** from the [latest release](https://github.com/jangidpranshu1989-create/Cruze/releases/latest).
2. Open it on your phone and allow installs from your browser or file manager when Android asks.
3. Requires **Android 13 or later**.

> Android 13+ blocks Accessibility for sideloaded apps at first. If **Cruze Controls** is greyed out, open **Settings → Apps → Cruze → ⋮ → Allow restricted settings**, then try again. The app shows a short animation of these steps.

## Quick start

1. Open Cruze and tap **Add API keys**.
2. Pick a provider, paste your key, choose a model and save. Add more providers for fallback and reorder them with **Up / Down**.
3. Tap **Enable app access** and turn on **Cruze Controls** in Accessibility settings.
4. Tap **Start** and choose **Entire screen** when Android asks to share your screen. Cruze goes to your home screen and starts listening. If you decline, it still works with accessibility screenshots, just a little slower.
5. Just say what you want, for example "Open Settings and turn on dark mode". Cruze does the task, tells you what it did, and listens again.

The session ends when you say **"stop"** or **"bas"**, after two quiet turns, after 10 minutes, or when you tap **Stop** in the app or the notification. You can change providers any time from **••• → AI providers & fallback**.

### How voice works

| Step | What happens |
| --- | --- |
| Listen | Cruze records the mic itself and stops when you pause for about 0.65 s, so there's no popup |
| Transcribe | Your Groq, OpenAI or Gemini key turns speech into text. If one fails (429, quota, error), the next key is tried, then the phone's own speech service |
| Act | The text goes to the agent (fast loop or Gemini Live). The cursor flies to each tap so you can follow along |
| Reply | The result is spoken aloud (and shown in the app and notification, never over your screen), then Cruze listens for the next request |

**Free keys to get started**

| Provider | Get a key | Good default model |
| --- | --- | --- |
| Google Gemini | [aistudio.google.com/apikey](https://aistudio.google.com/apikey) | `gemini-3.8-flash` (also unlocks Gemini Live) |
| Groq | [console.groq.com/keys](https://console.groq.com/keys) | `qwen/qwen3.8-27b` |
| OpenRouter | [openrouter.ai/keys](https://openrouter.ai/keys) | any `:free` model |
| NVIDIA NIM | [build.nvidia.com](https://build.nvidia.com) | any hosted chat model |

## Supported providers

Any server that speaks the OpenAI Chat Completions API works. Built-in presets fill in the base URL for you:

```
Google Gemini   https://generativelanguage.googleapis.com/v1beta/openai
Groq            https://api.groq.com/openai/v1
OpenRouter      https://openrouter.ai/api/v1
NVIDIA NIM      https://integrate.api.nvidia.com/v1
OpenAI          https://api.openai.com/v1
Ollama (local)  http://<your-pc-ip>:11434/v1
Custom          any OpenAI-compatible base URL
```

Each provider can hold several keys and several models. Cruze tries them in order. A provider that fails gets a cooldown and comes back automatically once it recovers. See [docs/PROVIDERS.md](docs/PROVIDERS.md) for the full fallback rules.

## How it works

```mermaid
flowchart LR
    A[Your task] --> B{Gemini Live on?}
    B -- yes --> L[Mode 2: Live WebSocket<br/>frames + function calls]
    L -- quota / error --> F
    B -- no --> F[Mode 1: Fast loop]
    F --> O[Read UI tree<br/>screenshot only if needed]
    O --> R[Fallback router]
    R --> P1[Provider 1]
    R -. 429 / 5xx / timeout .-> P2[Provider 2]
    R -. still failing .-> P3[Provider 3]
    R -. no reply in 1.2 s .-> P2
    P1 & P2 & P3 --> J[Strict JSON plan<br/>up to 4 actions]
    J --> D[Tap / type / swipe<br/>via Accessibility]
    D --> W[Wait for screen to settle<br/>150 ms debounce]
    W --> M{Next planned step<br/>found on screen?}
    M -- yes --> D
    M -- no / plan done --> O
```

**Mode 1 (fast loop).** `UiTreeParser` turns the accessibility tree into short numbered lines. The model replies with a plan of up to four actions. The first uses a `node_id` from the current screen; later ones name the `label` they expect to find on screens not seen yet:

```json
{"actions": [
  {"action": "open_app", "text": "WhatsApp"},
  {"action": "tap", "label": "Search"},
  {"action": "type", "label": "Search", "text": "Rahul"},
  {"action": "tap", "label": "Rahul"}
]}
```

Before each planned step Cruze re-reads the element list (no model call, a few milliseconds) and finds the label. If the label isn't there, for example because a popup appeared, the plan stops and the new screen is sent to the model.

**Where the time goes.** A typical step is roughly 50–150 ms to read the screen, 250–900 ms for a fast provider such as Groq to reply, and 150–400 ms for the tap and the screen to settle. Planning means most tasks need one or two model calls in total. Real numbers depend on your network and provider; Cruze logs every step as `observe=…ms llm=…ms`.

The supported actions are `tap`, `long_press`, `type`, `swipe`, `scroll`, `back`, `home`, `enter`, `open_app`, `wait` and `done`.

**Mode 2 (Gemini Live).** Cruze keeps a Live session open, sends frames only when the screen changes, runs each `toolCall` on the device and replies with the result and the fresh element list.

The full design, timings and logs are in [docs/ENGINE.md](docs/ENGINE.md).

## Privacy and safety

- Your API keys stay on your phone, in app-private storage.
- Each step sends only the visible screen elements, plus a small screenshot when needed, to the provider **you** chose. There is no Cruze server.
- Password fields are never read or typed. Permission and install screens are off-limits.
- Gemini Live streams the microphone only when **Live mic** is on.
- Sessions end automatically after 10 minutes, and **Stop** ends control at any time.

## Build from source

**Requirements:** JDK 21, Android SDK 37 (Build Tools 37.0.0 or 36.0.0) and Node 24+ for the JS tests.

```sh
git clone https://github.com/jangidpranshu1989-create/Cruze.git
cd Cruze
export JAVA_HOME=/path/to/jdk-21 ANDROID_HOME=/path/to/android-sdk

./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # 73 unit tests
node --test tests/*.test.mjs
```

Debug builds install as **Cruze Dev** (`inc.fun.cruze.debug`), so they can sit next to a release build.

## Testing on an emulator

Debug builds include x86_64 libraries and a hook for adding providers over adb:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put secure enabled_accessibility_services \
  inc.fun.cruze.debug/inc.fun.cruze.skydive.SkydiveWindows
adb shell settings put secure accessibility_enabled 1

adb shell am broadcast -n inc.fun.cruze.debug/inc.fun.cruze.agent.DebugProviders \
  --es json '[{"id":"g","preset":"gemini","label":"Gemini","baseUrl":"https://generativelanguage.googleapis.com/v1beta/openai","apiKeys":["YOUR_KEY"],"models":["gemini-3.8-flash"]}]' \
  --es task "Open Settings and show Display settings"
```

- Add `--ez live true` to test Gemini Live Mode.
- The emulator has no real microphone. Push a WAV into the app's files folder and add `--es voice_wav /data/data/inc.fun.cruze.debug/files/cmd.wav --ez voice true` to start a voice session that hears that clip.
- `http://10.0.2.2:PORT/v1` reaches a server on your computer, such as Ollama.
- `scripts/mock_llm.py` runs fake providers that return 429, quota and Live errors, so you can test fallback without real keys.
- Watch each step with `adb logcat -s Cruze`.

## Project structure

```
app/src/main/java/inc/fun/cruze/
├── agent/
│   ├── AgentService.kt       # Voice session loop, task runs, stop handling
│   ├── VoiceInput.kt         # Popup-free listening, Whisper/Gemini transcription, fallback
│   ├── UiTreeParser.kt       # Accessibility tree → numbered element list
│   ├── ScreenStream.kt       # whole-screen recording (MediaProjection, 512 px)
│   ├── ScreenWatcher.kt      # 150 ms debounced screen-change waits
│   ├── LlmClient.kt          # OpenAI-compatible client, strict JSON
│   ├── FallbackRouter.kt     # Provider/key/model fallback and cooldowns
│   ├── GeminiLive.kt         # BidiGenerateContent WebSocket client
│   ├── LiveAgent.kt          # Mode 2 loop and fallback to Mode 1
│   ├── DeviceControl.kt      # Tap, type, swipe, scroll, open app
│   ├── Providers.kt          # Provider presets and models
│   ├── ProviderStore.kt      # Keystore-encrypted API keys and order
│   └── ProvidersActivity.kt  # Providers, Speed & modes UI
├── art/                      # Cruze mascot, setup animations, renderers
├── MainActivity.kt           # Onboarding and home screen
├── StartTile.kt              # Quick Settings tile
└── StartWidget.kt            # Home screen widget
kernel/service/               # Accessibility service, overlays, voice session
docs/                         # ENGINE.md, PROVIDERS.md, benchmark
scripts/mock_llm.py           # Mock providers for fallback testing
```

## Roadmap

- [ ] Signed release builds with in-app update checks
- [ ] Per-app memory for repeated tasks
- [ ] On-device model support
- [ ] Hindi and other Indian language prompts
- [ ] Wake word to start a session without touching the phone

## Contributing

Issues and pull requests are welcome.

1. Fork the repo and create a branch: `git checkout -b feature/my-change`.
2. Run `./gradlew testDebugUnitTest` before you push.
3. Open a pull request with a short description and, for UI changes, a screenshot.

## Credits and license

Cruze is built on top of [Joyride](https://github.com/fundotinc/joyride) by Thomas Dimson and contributors ([fun.inc](https://fun.inc/)), used under the MIT License. This version adds bring-your-own-key providers, smart fallback, the dual-mode engine and a popup-free voice loop.

Released under the [MIT License](LICENSE). Maintained by [Pranshu Jangid](https://github.com/jangidpranshu1989-create). Not affiliated with OpenAI or Google.
