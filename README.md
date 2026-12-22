# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride

An Android phone agent that works with **your own API key** from any OpenAI-compatible provider. **[Install Here](https://github.com/fundotinc/joyride/releases/latest)**

No ChatGPT subscription is required. Add a key from Google Gemini, Groq, OpenRouter, NVIDIA NIM, OpenAI, a local Ollama/LM Studio server or any other `/v1/chat/completions` endpoint. Add several and Joyride falls back automatically when one hits a rate limit, runs out of quota or goes down. See [docs/PROVIDERS.md](docs/PROVIDERS.md).

Two engines are built in. The **fast loop** sends a compact list of on-screen elements and gets back one strict JSON action per step, with a screenshot only when the screen has no readable elements. **Gemini Live Mode** keeps a real-time WebSocket session open, streams the screen and lets Gemini call device actions directly. If Live runs out of quota it falls back to the fast loop automatically. See [docs/ENGINE.md](docs/ENGINE.md).

The original voice mode, a port of OpenAI's Skydive, is still available as an option for **ChatGPT Pro** users in [supported regions](https://openai.com/index/meet-skydive/).

The same APK works on ARM phones and x86_64 emulators running **Android 13 or later**.

[![Discord](https://img.shields.io/discord/1544483755685585028?label=Discord&logo=discord&logoColor=white&color=5865F2)](https://discord.gg/qYBbGmwBhr)

https://github.com/user-attachments/assets/b813320c-8d24-4f45-96f4-c1636f3f0c61

[Install the latest APK](https://github.com/fundotinc/joyride/releases/latest)

## How to use

1. Unpack the Joyride package.
2. Tap **Add API keys**, pick a provider, paste your key and save. Add more providers for fallback and order them with **Up/Down**. (Or tap **Sign in with ChatGPT Pro instead** for the original voice mode.)
3. Tap **Enable app access**, then turn on [**Joyride Controls**](docs/controls.jpg) in Android’s Accessibility settings.
4. Tap **Start**, type or speak what you want done, and tap **Start** again.

While a task runs, a status pill shows what Joyride is doing. Tap it, the notification's **Stop** action, or Joyride's **Stop** button to end the task. Manage keys any time from **••• → AI providers & fallback**.

On Samsung Galaxy, go to **Accessibility → Installed apps → Joyride Controls** and turn on the top switch.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the Joyride tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose [**Add Widget to Home**](docs/widget.png). Tap Joy in the widget to start a session. The widget stays empty until the session ends and Joy returns.

In API mode, each step sends the on-screen elements (and a small screenshot when needed) to the provider you configured, and nothing else. Gemini Live Mode streams screen frames, and microphone audio only if you turn on **Live mic**. Password fields are never read or typed, and permission and install screens are off-limits. In ChatGPT mode, Joyride shares your screen and microphone audio with OpenAI. Return to Joyride and tap **Stop** to end sharing. Sessions end automatically after 10 minutes.

Choose **••• → Mute microphone** in Joyride while connecting or during a call. Screen sharing and remote control continue. Choose **Unmute microphone** in the same menu to speak again.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build, run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.
Look for **Joyride Dev** and **Joyride Controls (Dev)** when testing alongside the release app.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The [device benchmark](docs/benchmark.md) runs locally without a ChatGPT account.

### Test API mode on an emulator

Debug builds include `x86_64` libraries and a test hook for seeding providers over adb:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put secure enabled_accessibility_services inc.fun.joyride.debug/inc.fun.joyride.skydive.SkydiveWindows
adb shell settings put secure accessibility_enabled 1
adb shell am broadcast -n inc.fun.joyride.debug/inc.fun.joyride.agent.DebugProviders \
  --es json '[{"id":"g","preset":"gemini","label":"Gemini","baseUrl":"https://generativelanguage.googleapis.com/v1beta/openai","apiKeys":["YOUR_KEY"],"models":["gemini-3.8-flash"]}]' \
  --es task "Open Settings and show Display settings"
```

`http://10.0.2.2:PORT/v1` reaches a server on your computer, e.g. Ollama. Add `--ez live true` for Gemini Live Mode. `scripts/mock_llm.py` provides fake providers for testing fallback without keys (see [docs/ENGINE.md](docs/ENGINE.md#testing-without-real-keys)).

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Point `SKYDROID_KEY_DIR` (default `~/.local/share/skydroid`) at the original `release.p12` (alias `skydroid`) and its one-line `password` file.

Run `./scripts/release.sh` to test, sign, and verify. Attach `joyride.apk` and `joyride.apk.sha256` from `app/build/outputs/apk/release/` to a private GitHub Release.

---

[MIT License](LICENSE). Made by [fun.inc](https://fun.inc/). Not affiliated with OpenAI.
