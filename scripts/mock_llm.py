"""Mock OpenAI-compatible providers for emulator testing.

Port 8001 "limited": always 429 (rate limit) -> forces fallback.
Port 8002 "good": a scripted agent that opens Settings, then finishes.
Port 8003 "quota": 429 insufficient_quota.
Every request is logged to /tmp/mock.log.
"""
import json, sys, threading, re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG = open('/tmp/mock.log', 'a', buffering=1)

def reply_tool(name, args):
    return {"id": "x", "object": "chat.completion", "choices": [{"index": 0, "finish_reason": "tool_calls", "message": {
        "role": "assistant", "content": None, "tool_calls": [{"id": "c1", "type": "function", "function": {
            "name": name, "arguments": json.dumps(args)}}]}}]}

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, code, obj, headers=None):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header('Content-Type', 'application/json')
        for k, v in (headers or {}).items(): self.send_header(k, v)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers(); self.wfile.write(body)
    def do_GET(self):
        LOG.write(f"{self.server.server_port} GET {self.path} auth={self.headers.get('Authorization')}\n")
        self.send(200, {"object": "list", "data": [{"id": "mock-vision"}, {"id": "mock-text"}]})
    def do_POST(self):
        n = int(self.headers.get('Content-Length', 0)); req = json.loads(self.rfile.read(n) or b'{}')
        port = self.server.server_port
        user = req["messages"][1]["content"]
        has_image = isinstance(user, list)
        text = user if isinstance(user, str) else user[0]["text"]
        app = re.search(r"Foreground app: (.*)", text)
        LOG.write(f"{port} POST model={req.get('model')} tools={'tools' in req} image={has_image} app={app.group(1) if app else None}\n")
        if 'Say OK' in text:
            return self.send(200, {"choices": [{"message": {"role": "assistant", "content": "OK"}}]}) if port == 8002 else \
                self.send(429, {"error": {"message": "Rate limit reached"}}, {"Retry-After": "30"})
        if port == 8001:
            return self.send(429, {"error": {"message": "Rate limit reached for requests per minute", "type": "rate_limit"}}, {"Retry-After": "30"})
        if port == 8003:
            return self.send(429, {"error": {"message": "You exceeded your current quota", "code": "insufficient_quota"}})
        hist = text.count("\n- ")
        if "Settings" not in (app.group(1) if app else ""):
            if "open_app" in text and "opened" in text and hist >= 2:
                return self.send(200, reply_tool("finish", {"message": "Could not open Settings.", "success": False}))
            return self.send(200, reply_tool("open_app", {"name": "Settings", "thought": "Open Settings"}))
        m = re.search(r'#(\d+) \w+ "[^"]*Display', text)
        if m and "tap #" not in text:
            return self.send(200, reply_tool("tap", {"element": int(m.group(1)), "thought": "Open Display settings"}))
        if "tap #" not in text:
            return self.send(200, reply_tool("scroll", {"direction": "down", "thought": "Look for Display"}))
        return self.send(200, reply_tool("finish", {"message": "Opened Display settings via the fallback provider.", "success": True}))

for port in (8001, 8002, 8003):
    s = ThreadingHTTPServer(('0.0.0.0', port), H)
    threading.Thread(target=s.serve_forever, daemon=True).start()
print("ready", flush=True)
threading.Event().wait()
