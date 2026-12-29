"""Run against the local demo profile and synthetic data only. Python 3.9+."""
import json
import secrets
import sys
import time
from html import escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from urllib.request import Request, build_opener, ProxyHandler

TURNS = {"我想挂号": {"intent": "BOOK"}, "内科": {"deptName": "内科"},
         "张三": {"doctorName": "张三"}, "明天上午": {"time": "明天上午"}}


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        if (self.path != "/v1/chat/completions" or
                self.headers.get("Authorization") != "Bearer local-test"):
            self.send_error(400)
            return
        self.connection.settimeout(5)
        payload = bytearray()
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            while True:
                size = int(self.rfile.readline(100).split(b";")[0], 16)
                if not size:
                    break
                check(0 < size <= 1048576 - len(payload), "Chunk size")
                payload.extend(self.rfile.read(size))
                check(self.rfile.read(2) == b"\r\n", "Chunk delimiter")
        else:
            size = int(self.headers["Content-Length"])
            check(0 < size <= 1048576, "Request size")
            payload.extend(self.rfile.read(size))
        prompt = json.loads(payload)["messages"][-1]["content"]
        if prompt not in TURNS:
            self.send_error(400)
            return
        self.server.turns.append(prompt)
        call = {"id": "t1", "type": "function", "function": {
            "name": "querySchedule", "arguments": json.dumps(TURNS[prompt])}}
        message = {"role": "assistant", "tool_calls": [call]}
        body = json.dumps({"id": "chatcmpl-test", "object": "chat.completion",
                           "created": 1730000000, "model": "test-model",
                           "choices": [{"index": 0, "message": message,
                                        "finish_reason": "tool_calls"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def check(condition, label):
    if not condition:
        raise RuntimeError(label)


def demo(port, turns):
    base = f"http://127.0.0.1:{port}/api"
    headers = {"Content-Type": "application/json"}
    client = build_opener(ProxyHandler({}))

    def post(path, **fields):
        req = Request(base + path, json.dumps(fields).encode(), headers)
        with client.open(req, timeout=15) as response:
            result = json.load(response)
        if path.startswith("/auth/"):
            return result["token"]
        check(result.get("code") == 0, f"{path} failed ({result.get('code')})")
        return result["data"]

    user = secrets.randbelow(1000000000) + 1000000
    headers["Authorization"] = "Bearer " + post(f"/auth/dev-token?userId={user}")
    session, rows = {}, []
    for prompt in TURNS:
        reply = post("/agent/chat", message=prompt, **session)
        session["conversationId"] = reply["conversationId"]
        rows.append((prompt, reply["kind"], reply["answer"]))
    check(turns == list(TURNS), "Check the local model URL and demo settings")
    slot = next(s for s in reply["schedules"] if "09:00" in s["slotStart"])
    check(slot["doctorName"] == "张三" and slot["deptName"] == "内科", "Unexpected fixture")
    preview = post("/agent/booking/select", offerId=reply["offerId"],
                   scheduleId=slot["scheduleId"], **session)
    fields = dict(session, token=preview["token"], confirmed=True)
    held = post("/agent/booking/confirm", **fields)
    order = "/booking/appointments/" + held["appointmentNo"]
    try:
        check(held["status"] == "PENDING", "Missing hold")
        time.sleep(1.1)  # Retry after the per-user rate limit window.
        retry = post("/agent/booking/confirm", **fields)
        check(retry["replayed"] and retry["appointmentNo"] == held["appointmentNo"], "Replay")
        done = post(order + "/confirm")
        check(done["status"] == "CONFIRMED", "Confirmation")
    finally:
        cancelled = post(order + "/cancel")
        check(cancelled["status"] == "CANCELLED", "Cancellation")
    report(rows, slot, [held["status"], done["status"], cancelled["status"]])


def report(rows, slot, states):
    table = "".join(f"<tr><th>{p}</th><td>{escape(a)}</td><td><code>{escape(k)}</code></td></tr>"
                    for p, k, a in rows)
    timeline = "　→　".join(states)
    output = Path("target/agent-demo.html")
    output.parent.mkdir(exist_ok=True)
    output.write_text(f"""<!doctype html><html lang="zh"><meta charset="utf-8">
<title>预约接口联调记录</title>
<style>
body{{background:#edf3f6;color:#193451;margin:0;padding:38px 52px;font:20px 'Microsoft YaHei',sans-serif}}
header,footer{{display:flex;align-items:center;justify-content:space-between}}
header{{font:bold 16px Arial;letter-spacing:2px;color:#126d68}}
span{{background:#d2eee8;padding:9px 16px;border-radius:7px;letter-spacing:0}}
h1{{font-size:36px;margin:12px 0 24px}}
section{{background:white;border-radius:16px;padding:12px 28px;margin-bottom:20px}}
table{{border-collapse:collapse;width:100%;font-size:19px;text-align:left}}
th,td{{padding:15px 0;border-bottom:1px solid #e2eaef}}
th{{width:16%}}td:last-child{{text-align:right;width:14%}}
thead,small{{color:#576e83;font-size:16px}}
code{{color:#096c68;font-weight:bold}}
footer{{padding:18px 0 8px}}
article{{border-radius:16px;background:#153956;color:white;padding:22px 28px}}
article b{{font: bold 24px Consolas,monospace;color:#91efdc}}
p{{margin:12px 0 0;font-size:17px}}
</style>
<header>SMART APPOINTMENT AGENT　 /　 HTTP <span>本地模拟模型 · 合成数据</span></header>
<h1>从多轮查号到取消预约</h1>
<section><table><thead><tr><th>用户输入</th><td>后端响应</td><td>响应类型</td></tr></thead>
{table}</table><footer><b>内科　张三　·　明天上午 09:00</b>
<small>查询时余号 {int(slot['remain'])} 个　 /　挂号费 ¥{float(slot['price']):.2f}</small></footer></section>
<article><b>{timeline}</b><p>占号后重复提交，返回同一订单。随后确认预约并取消。</p></article>
<p>接口实测报告　·　仅模拟模型的工具调用，查号与订单操作由本地后端执行。</p></html>""", encoding="utf-8")
    print("PASS", output.resolve())


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 39882), Model) as model:
        model.turns = []
        Thread(target=model.serve_forever, daemon=True).start()
        try:
            demo(int(sys.argv[1]) if len(sys.argv) > 1 else 8081, model.turns)
        finally:
            model.shutdown()
