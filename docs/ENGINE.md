# Dual-mode engine

API mode runs one of two engines. Both use the same providers, the same safety rules and the same device actions.

| | Mode 1: Fast loop | Mode 2: Gemini Live |
| --- | --- | --- |
| Providers | Any OpenAI-compatible API: Groq, NVIDIA NIM, OpenRouter, Gemini REST, OpenAI, Ollama… | Gemini API keys only |
| Transport | One small HTTPS request per step (keep-alive) | One WebSocket session (`BidiGenerateContent`) |
| Screen input | Compact accessibility node list. A screenshot only when needed | JPEG frames (max 2 FPS, only when the screen changes) plus the node list after each action |
| Output | Strict JSON action | Function calls (`tap`, `type`, `swipe`, `scroll`, `back`, `home`, `open_app`, `wait`, `done`, …) |
| Turn it on | Default | **••• → AI providers & fallback → Speed & modes → Gemini Live Mode (Real-Time)** |

## Mode 1: fast loop

Each step runs observe → decide → act → wait for the screen to settle.

1. **Node tree first** (`UiTreeParser.kt`). Cruze walks the accessibility tree and keeps visible nodes that are clickable, editable, scrollable, checkable or carry text. It sends them as one line each, with real screen-pixel centres:

   ```
   [1] Button "Send" at (940, 2100)
   [2] Input "Message" at (480, 2100) {editable, focused}
   [3] Switch "Wi-Fi" at (980, 640) {checked}
   ```

   Clickable rows absorb their children's text, so a Settings row shows up as one tappable item. The list is capped at 150 nodes.

2. **Screenshot only when needed.** Cruze attaches a 512 px wide, 60 % quality JPEG with numbered boxes only when the tree has nothing actionable (WebViews, games, images), after two repeated actions that didn't change the screen, or when **Always Vision** is on. Text-only models never get images.

3. **Strict JSON.** The system prompt asks for exactly one object, and the request sets `response_format: {"type":"json_object"}` when the provider supports it:

   ```json
   {"thought": "short reason", "action": "tap", "node_id": 1, "x": 540, "y": 1200, "text": ""}
   ```

   Actions: `tap`, `long_press`, `type`, `swipe`, `scroll`, `back`, `home`, `enter`, `open_app`, `wait`, `done`. When `node_id` is valid Cruze taps that node's centre. Otherwise it falls back to `x`/`y`. Providers that reject `response_format` are retried without it, and Cruze remembers that.

4. **Event-driven waits** (`ScreenWatcher.kt`). Instead of sleeping a fixed time after each action, Cruze listens for `TYPE_WINDOW_STATE_CHANGED` and `TYPE_WINDOW_CONTENT_CHANGED` and continues as soon as the screen has been quiet for 150 ms. It waits at most 0.6 s for the first event and 2 s overall. Content-change events are only subscribed to while a task runs.

5. **Fallback.** On `429`, `401`/`403`, quota errors, `5xx` or a timeout (25 s per request), the same prompt for the same screen goes to the next route right away. See [PROVIDERS.md](PROVIDERS.md).

Logcat (`adb logcat -s Cruze`) shows a timing line for every step:

```
Step 3 via NIM · m: tap #9 (nodes=16 image=false observe=310ms llm=640ms)
```

## Mode 2: Gemini Live

Turn on **Gemini Live Mode (Real-Time)** once a Gemini key is saved. Cruze opens

```
wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=…
```

and sends a setup message with the model (default `gemini-live-1`, editable under **Live model**), the system prompt and the device actions as function declarations. Then it:

- streams screen frames as `realtimeInput.video` JPEGs, at most 2 per second and only when the screen changes, with a keep-alive frame every 30 s;
- streams 16 kHz PCM microphone audio when **Live mic** is on, and plays Gemini's spoken replies;
- runs each `toolCall` on the device, waits for the screen to settle, and answers with a `toolResponse` that contains the result, the current app and the fresh node list;
- nudges the model if it goes quiet without acting, and gives up after 60 s without progress.

### Live → fast loop fallback

If the Live session fails, the task keeps going in Mode 1 with the actions done so far:

| Live failure | What happens |
| --- | --- |
| Close `1011` with quota / `RESOURCE_EXHAUSTED` | Try the next Gemini key, then fall back. Live is paused for 1 hour |
| Rate limit | Next key, then fall back. Live is paused for 60 s |
| Close `1008` (invalid key, model not found) | Next key, then fall back |
| Network error, stall | Fall back |

Cruze switches keys only before the first action, so a task never repeats steps on a new session. The **Speed & modes** subtitle shows when Live is paused.

## Testing without real keys

`scripts/mock_llm.py` runs local fake providers:

| Port | Behaviour |
| --- | --- |
| 8001 | REST, always `429` |
| 8002 | REST, good strict-JSON replies (Settings → Display) |
| 8003 | REST, quota exhausted |
| 8004 | Gemini Live WebSocket, scripted function calls |
| 8005 | Gemini Live WebSocket, closes with `1011 RESOURCE_EXHAUSTED` |

```sh
python3 scripts/mock_llm.py &
# Mode 1: 429 → quota → good provider
adb shell "am broadcast -p inc.fun.cruze.debug -a inc.fun.cruze.debug.PROVIDERS \
  --es json '[{\"id\":\"g\",\"preset\":\"groq\",\"baseUrl\":\"http://10.0.2.2:8001/v1\",\"apiKeys\":[\"k\"],\"models\":[\"m\"]},
             {\"id\":\"o\",\"preset\":\"openrouter\",\"baseUrl\":\"http://10.0.2.2:8003/v1\",\"apiKeys\":[\"k\"],\"models\":[\"m\"]},
             {\"id\":\"n\",\"preset\":\"nim\",\"baseUrl\":\"http://10.0.2.2:8002/v1\",\"apiKeys\":[\"k\"],\"models\":[\"m\"]}]' \
  --ez live false --es task 'Open Settings and show Display settings'"
# Mode 2: preset gemini with baseUrl http://10.0.2.2:8004/v1beta/openai and --ez live true
# Live quota fallback: gemini baseUrl http://10.0.2.2:8005/v1beta/openai plus the REST mocks above
```

The debug hook also accepts `--ez vision true` (Always Vision) and `--es liveModel NAME`. The phone must be unlocked.

## Speed path (0.1.29)

- **Screen recording.** With the user's consent Cruze records the whole screen through MediaProjection into a 512 px `ImageReader` (`ScreenStream.kt`). A frame is pulled only when a step needs vision. Without consent it falls back to accessibility screenshots.
- **WebP + Set-of-Mark.** Vision frames are 512 px WebP at quality 50 with numbered boxes that match node ids. Gemini Live still receives JPEG.
- **Plan ahead.** The model returns `{"actions":[...]}` with up to 4 steps. Step 1 uses a `node_id`; later steps carry a `label`, which is matched on a fresh node list (exact, prefix, then contains; editable/clickable win ties). If a label isn't found after two short settles, the plan stops and the new screen goes to the model.
- **Minimal output.** `max_tokens` 320 (`max_completion_tokens` on OpenAI), `temperature` 0 and low or no `reasoning_effort` where supported. A switch a provider rejects with a 4xx is dropped for that route and never sent again.
- **Hedged requests.** If the first route hasn't answered in 1.2 s, the next ready route is asked in parallel and the first valid reply wins.
- **No overlay text.** Only the touch cursor is drawn. Status goes to the notification and the app; results are spoken.
