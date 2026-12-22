# AI providers and smart fallback

Joyride talks to any server that implements the OpenAI Chat Completions API (`POST {base}/chat/completions`). You don't need a ChatGPT subscription. Add one or more providers under **••• → AI providers & fallback**.

## Presets

| Provider | Base URL | Default model | Get a key |
| --- | --- | --- | --- |
| Google Gemini | `https://generativelanguage.googleapis.com/v1beta/openai` | `gemini-3.8-flash` | [AI Studio](https://aistudio.google.com/apikey) |
| Groq | `https://api.groq.com/openai/v1` | `qwen/qwen3.8-27b` | [Groq console](https://console.groq.com/keys) |
| OpenRouter | `https://openrouter.ai/api/v1` | `openrouter/free` | [OpenRouter](https://openrouter.ai/keys) |
| NVIDIA NIM | `https://integrate.api.nvidia.com/v1` | `nvidia/nemotron-3.5-super-vl-120b-a12b` | [build.nvidia.com](https://build.nvidia.com/settings/api-keys) |
| OpenAI | `https://api.openai.com/v1` | `gpt-6.1-terra` | [OpenAI platform](https://platform.openai.com/api-keys) |
| Ollama (local) | `http://10.0.2.2:11434/v1` | `qwen3-vl` | none |
| Custom | any `…/v1` URL | your choice | — |

Model IDs change often. Tap **Load models from server** while editing a provider to pick from the provider's live `/models` list. Free tiers change too, so check each provider's current limits.

Joyride sends a compact list of on-screen elements first, so fast text-only models work well. It adds a small screenshot with numbered boxes only when the screen has no readable elements, when the agent gets stuck, or when **Always Vision** is on. If a model rejects images, Joyride drops the screenshot automatically. For the real-time Gemini Live mode, see [ENGINE.md](ENGINE.md).

## How fallback works

Each provider can hold several API keys (one per line) and several models (comma separated). Joyride expands them into routes in this order: provider 1 key 1 model 1, provider 1 key 1 model 2, …, provider 2 …

For every step of a task, Joyride uses the first route that isn't cooling down. When a request fails it classifies the error and moves on immediately, without stopping the task:

| What happened | What Joyride does |
| --- | --- |
| `429` rate limit | Cools down that route for `Retry-After` (or 20 s, doubling up to 10 min) and uses the next one |
| `402`, or `429`/`403` mentioning quota, credits, billing or a daily limit | Cools down every model behind that key for an hour (or the provider's retry hint) |
| `401`/`403` | Treats the key as invalid and skips it until you edit it |
| `404` or "model not found / decommissioned" | Skips that model for 6 hours |
| Model rejects images | Retries the same route with text only, and remembers that |
| Model rejects `response_format` or tools | Retries the same route in plain JSON, and remembers that |
| Prompt too long | Retries without the screenshot |
| `5xx`, `408`, `409`, `529`, timeouts, network errors | Short cooldown, next route |
| Unusable reply | One retry in JSON mode, then next route |

When the cooldown of a higher-priority route expires, Joyride goes back to it. If every route is cooling down and the shortest wait is under 45 seconds, Joyride waits and continues; otherwise it stops with a summary of each provider's status. Long cooldowns (quota, invalid keys) are remembered across app restarts. **Reset cooldowns** clears them.

Each step is a self-contained request (task, recent actions, current screen), so switching providers mid-task doesn't lose context.

## Privacy

API keys are encrypted with an Android Keystore key and never leave the device except in the `Authorization` header to the provider they belong to. App backups are disabled. Each step sends the task, visible screen elements and, when needed, a small screenshot to the selected provider. Password fields are never read or typed, and Joyride won't act on permission or package-installer screens or while the phone is locked.

Cleartext HTTP is only allowed for `10.0.2.2`, `localhost` and `127.0.0.1`, for local servers.
