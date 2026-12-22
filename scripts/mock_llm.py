"""Mock AI providers for emulator testing. Not used by the app at runtime.

OpenAI-compatible REST (Mode 1, strict JSON replies):
  8001 "limited": always 429 rate limit      -> forces fallback
  8002 "good":    scripted agent that opens Settings, finds Display, then finishes
  8003 "quota":   429 insufficient_quota
  /v1/audio/transcriptions: 8001 returns 429, 8002 returns "Open display settings" (voice tests)
Gemini Live WebSocket (Mode 2, BidiGenerateContent):
  8004 "live":       setupComplete, then drives the phone with toolCall messages
  8005 "live-quota": closes with 1011 RESOURCE_EXHAUSTED right after setup
Every request is logged to /tmp/mock.log.
"""
import asyncio, json, re, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import websockets

LOG = open('/tmp/mock.log', 'a', buffering=1)


def reply_json(obj):
    return {"id": "x", "object": "chat.completion", "choices": [{"index": 0, "finish_reason": "stop", "message": {
        "role": "assistant", "content": json.dumps(obj)}}]}


def find_display(text):
    m = re.search(r'\[(\d+)\] \w+ "[^"]*Display', text)
    return int(m.group(1)) if m else None


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"  # keep-alive, like real providers

    def log_message(self, *a): pass

    def send(self, code, obj, headers=None):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header('Content-Type', 'application/json')
        for k, v in (headers or {}).items(): self.send_header(k, v)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def do_GET(self):
        LOG.write(f"{self.server.server_port} GET {self.path}\n")
        self.send(200, {"object": "list", "data": [{"id": "mock-fast"}]})

    def do_POST(self):
        n = int(self.headers.get('Content-Length', 0)); raw = self.rfile.read(n)
        port = self.server.server_port
        if self.path.endswith('/audio/transcriptions'):
            model = re.search(rb'name="model"\r\n\r\n([^\r]+)', raw)
            LOG.write(f"{port} POST transcribe model={model.group(1).decode() if model else '?'} bytes={n}\n")
            if port == 8001:
                return self.send(429, {"error": {"message": "Rate limit reached for audio", "type": "rate_limit"}}, {"Retry-After": "20"})
            return self.send(200, {"text": "Open display settings"})
        req = json.loads(raw or b'{}')
        user = req["messages"][1]["content"]
        has_image = isinstance(user, list)
        text = user if isinstance(user, str) else user[0]["text"]
        app = re.search(r"App: (.*)", text)
        app = app.group(1) if app else ""
        LOG.write(f"{port} POST model={req.get('model')} tools={'tools' in req} json={'response_format' in req} "
                  f"image={has_image} mime={(user[1]['image_url']['url'][5:15] if has_image else '-')} "
                  f"max_tokens={req.get('max_tokens')} temp={req.get('temperature')} app={app} chars={len(text)} conn={self.headers.get('Connection')}\n")
        if 'Say OK' in text:
            return self.send(200, {"choices": [{"message": {"role": "assistant", "content": "OK"}}]})
        if port == 8001:
            return self.send(429, {"error": {"message": "Rate limit reached for requests per minute", "type": "rate_limit"}}, {"Retry-After": "30"})
        if port == 8003:
            return self.send(429, {"error": {"message": "You exceeded your current quota", "code": "insufficient_quota"}})
        if "Settings" not in app:
            # One look, whole plan: open the app, tap a label on a screen not seen yet, finish.
            return self.send(200, reply_json({"actions": [
                {"action": "open_app", "text": "Settings"},
                {"action": "tap", "label": "Display"},
                {"action": "done", "text": "Opened Display settings (planned in one call)."}]}))
        node = find_display(text)
        if node and "tap " not in text:
            return self.send(200, reply_json({"thought": "Open Display", "action": "tap", "node_id": node, "x": 0, "y": 0, "text": ""}))
        if "tap " not in text:
            return self.send(200, reply_json({"thought": "Look for Display", "action": "scroll", "direction": "down"}))
        return self.send(200, reply_json({"thought": "Done", "action": "done", "text": "Opened Display settings (fast loop)."}))


async def live(ws):
    port = ws.local_address[1]
    setup = json.loads(await ws.recv())
    LOG.write(f"{port} WS setup model={setup['setup']['model']} tools={len(setup['setup']['tools'][0]['functionDeclarations'])}\n")
    if port == 8005:
        await ws.send(json.dumps({"setupComplete": {}}))
        await asyncio.sleep(0.3)
        LOG.write(f"{port} WS closing 1011 quota\n")
        await ws.close(1011, "RESOURCE_EXHAUSTED: You exceeded your current quota")
        return
    await ws.send(json.dumps({"setupComplete": {}}).encode())  # binary frame, like the real API
    frames = 0
    state = "start"
    async for raw in ws:
        msg = json.loads(raw)
        rt = msg.get("realtimeInput", {})
        if "video" in rt:
            frames += 1
            LOG.write(f"{port} WS frame #{frames} bytes={len(rt['video']['data'])}\n")
            continue
        if "text" in rt and state == "start":
            LOG.write(f"{port} WS task text chars={len(rt['text'])}\n")
            state = "opening"
            await ws.send(json.dumps({"serverContent": {"outputTranscription": {"text": "Opening Settings."}}}))
            await ws.send(json.dumps({"toolCall": {"functionCalls": [{"id": "c1", "name": "open_app", "args": {"text": "Settings"}}]}}))
            continue
        if "toolResponse" in msg:
            r = msg["toolResponse"]["functionResponses"][0]
            screen = r["response"].get("screen", "")
            LOG.write(f"{port} WS toolResponse {r['name']} -> {r['response'].get('result')} app={r['response'].get('app')}\n")
            node = find_display(screen)
            if state in ("opening", "scrolling") and node:
                state = "tapped"
                call = {"id": "c3", "name": "tap", "args": {"node_id": node}}
            elif state in ("opening", "scrolling"):
                state = "scrolling"
                call = {"id": "c2", "name": "scroll", "args": {"direction": "down"}}
            else:
                LOG.write(f"{port} WS done after {frames} frames\n")
                call = {"id": "c4", "name": "done", "args": {"text": "Opened Display settings over Gemini Live.", "success": True}}
            await ws.send(json.dumps({"toolCall": {"functionCalls": [call]}}))


async def ws_main():
    async with websockets.serve(live, "0.0.0.0", 8004, max_size=None), websockets.serve(live, "0.0.0.0", 8005, max_size=None):
        await asyncio.Future()


for port in (8001, 8002, 8003):
    s = ThreadingHTTPServer(('0.0.0.0', port), H)
    threading.Thread(target=s.serve_forever, daemon=True).start()
print("ready", flush=True)
asyncio.run(ws_main())
