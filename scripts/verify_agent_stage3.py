"""Local-only Java -> Python -> fake model smoke test, without installing packages."""

import argparse
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


ROOT = Path(__file__).resolve().parents[1]
LOOPBACK = "127.0.0.1"
PASSWORD = "SyntheticStage3Review123!"
FAKE_PROVIDER_KEY = "jwzz-smoke-local-only"


class FakeProvider(ThreadingHTTPServer):
    def __init__(self):
        super().__init__((LOOPBACK, 0), FakeHandler)
        self.requests = []
        self.reply = "valid"


class FakeHandler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        if self.path != "/v1/chat/completions" or self.headers.get("Authorization") != f"Bearer {FAKE_PROVIDER_KEY}":
            self.send_error(403)
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(body)
        if self.server.reply == "limited":
            self.send_error(429)
            return
        if self.server.reply.startswith("tools-"):
            following = "APPROVED_KNOWLEDGE" if self.server.reply == "tools-valid" else "SUBMIT_CONSULTATION"
            selection = {"tools": ["CURRENT_REPORT", following, "COMPARABLE_HISTORY", "PREPARATION_CHECKLIST"]}
        else:
            selection = (
                {"opening": "DIRECT", "topics": ["COMPARE_RECORDS", "FOLLOW_UP"]}
                if self.server.reply == "valid"
                else {"opening": "DIRECT", "topics": ["COMPARE_RECORDS", "FOLLOW_UP"], "draft": "untrusted prose"}
            )
        content = json.dumps({"choices": [{"message": {"content": json.dumps(selection)}, "finish_reason": "stop"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)


def free_port():
    with socket.socket() as listener:
        listener.bind((LOOPBACK, 0))
        return listener.getsockname()[1]


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def start_process(stack, args, env):
    process = subprocess.Popen(args, cwd=ROOT, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    stack.callback(stop_process, process)
    return process


def wait_ready(url, process, service):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"{service} exited before startup (code {process.returncode}); start it manually to inspect startup errors.")
        try:
            with opener.open(url, timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.4)
    raise RuntimeError(f"{service} health endpoint did not become ready.")


class Client:
    def __init__(self, base):
        self.base = base
        self.opener = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar())
        )

    def request(self, path, body=None, *, form=False, expected=200, method=None):
        headers, data = {}, None
        method = method or ("POST" if body is not None else "GET")
        if method != "GET":
            headers["X-XSRF-TOKEN"] = self.request("/api/auth/csrf")["token"]
        if body is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded" if form else "application/json"
            data = (urllib.parse.urlencode(body) if form else json.dumps(body)).encode()
        request = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            response = self.opener.open(request, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            if response.status != expected:
                raise AssertionError(f"{path} returned {response.status}; expected {expected}")
            result = response.read()
            return json.loads(result) if result and expected < 400 else None


def reading(client, date, systolic, diastolic):
    return client.request("/api/indicators", {
        "category": "BP", "measuredAt": date, "context": "HOME", "ageYears": 22, "pregnant": False,
        "values": {"systolic_bp": {"value": systolic, "unit": "mmHg"}, "diastolic_bp": {"value": diastolic, "unit": "mmHg"}},
    }, expected=201)["entryId"]


def check_model_flow(client, fake):
    email = f"agent-stage3-smoke-{uuid.uuid4().hex}@example.invalid"
    client.request("/api/auth/register", {"email": email, "name": "第三阶段虚构用户", "password": PASSWORD, "role": "USER"}, expected=201)
    client.request("/api/auth/login", {"email": email, "password": PASSWORD}, form=True)
    reading(client, "2026-01-02T09:00:00", 122.25, 78)
    entry_id = reading(client, "2026-01-05T09:00:00", 129.5001, 76)
    report_id = client.request("/api/reports", {"entryId": entry_id})["id"]
    endpoint = f"/api/reports/{report_id}/assistant"
    request = {"action": "PREPARE_CONSULTATION", "focus": "COMPARISON"}

    opted_out = client.request(endpoint, request)
    assert (opted_out["mode"], opted_out["modelStatus"]) == ("TEMPLATE", "NOT_REQUESTED")
    assert not fake.requests
    print("PASS opt-out does not call Python/provider")

    request["useModel"] = True
    model = client.request(endpoint, request)
    assert (model["mode"], model["modelStatus"]) == ("MODEL", "USED")
    assert len(model["questions"]) == 2 and model["draft"]
    assert len(fake.requests) == 1
    provider_body = fake.requests[0]
    assert provider_body["response_format"] == {"type": "json_object"}
    assert json.loads(provider_body["messages"][-1]["content"]) == {
        "context": "HOME", "hasComparableHistory": True, "focus": "COMPARISON",
    }
    serialized = json.dumps(provider_body, ensure_ascii=False)
    for private_value in (email, PASSWORD, "第三阶段虚构用户", entry_id, "122.25", "129.5001", "2026-01-05"):
        assert private_value not in serialized, "Raw fixture information reached the provider"
    print("PASS real Java/Python HTTP chain renders validated model choices; raw fixture stays local")

    for response in ("invalid", "limited"):
        fake.reply = response
        fallback = client.request(endpoint, request)
        assert (fallback["mode"], fallback["modelStatus"]) == ("TEMPLATE", "UNAVAILABLE")
        assert fallback["draft"] and "untrusted prose" not in fallback["draft"]
    assert len(fake.requests) == 3, "Provider errors should not be retried"
    assert client.request("/api/consultations") == []
    assert client.request(f"/api/reports/{report_id}/grants") == []
    print("PASS invalid model output and 429 fall back without retry, grant or consultation")
    check_consultation_flow(client, report_id, fallback["draft"], fake)


def check_consultation_flow(patient, report_id, fallback_draft, fake):
    doctor = Client(patient.base)
    doctor_email = f"agent-stage3-doctor-{uuid.uuid4().hex}@example.invalid"
    doctor.request("/api/auth/register", {
        "email": doctor_email, "name": "咨询回归虚构医生", "password": PASSWORD,
        "role": "DOCTOR", "specialty": "GENERAL",
    }, expected=201)
    doctor.request("/api/auth/login", {"email": doctor_email, "password": PASSWORD}, form=True)
    grants = f"/api/reports/{report_id}/grants"
    doctor_id = patient.request(grants, {"doctorEmail": doctor_email})["doctorId"]
    try:
        assert patient.request("/api/consultations") == []
        assert doctor.request("/api/doctor/consultations") == []
        print("PASS explicit report authorization does not submit a consultation")

        # Model failure must not prevent the patient from editing and submitting a template draft.
        question = f"【用户补充：请先核对测量条件。】\n{fallback_draft}"
        created = patient.request("/api/consultations", {
            "reportId": report_id, "doctorId": doctor_id, "question": question,
        }, expected=201)
        consultation_id = created["id"]
        conversation = f"/api/messages/conversations/{consultation_id}"
        assert any(item["id"] == consultation_id for item in doctor.request("/api/doctor/consultations"))
        doctor.request(conversation, expected=404)
        doctor.request(f"/api/doctor/consultations/{consultation_id}/claim", {})
        assert doctor.request(conversation)["messages"][0]["body"] == question
        reply = "收到，我看到你补充的测量条件问题了。"
        doctor.request(conversation, {"body": reply}, expected=201)
        assert [message["body"] for message in patient.request(conversation)["messages"]] == [question, reply]
        assert len(fake.requests) == 3, "Authorization and messaging must not call the model"
        print("PASS edited fallback draft reaches the doctor only after submit; doctor reply reaches the patient")
    finally:
        patient.request(f"{grants}/{doctor_id}", expected=204, method="DELETE")
    assert not any(item["id"] == consultation_id for item in doctor.request("/api/messages/conversations"))
    doctor.request(conversation, expected=404)
    doctor.request(conversation, {"body": "撤权后不应发送"}, expected=404)
    print("PASS report revocation removes doctor chat access and rejects further replies")


def check_tools_flow(client, fake):
    email = f"agent-tools-smoke-{uuid.uuid4().hex}@example.invalid"
    client.request("/api/auth/register", {"email": email, "name": "工具链虚构用户", "password": PASSWORD, "role": "USER"}, expected=201)
    client.request("/api/auth/login", {"email": email, "password": PASSWORD}, form=True)
    reading(client, "2026-01-01T09:00:00", 122.25, 78)
    entry = reading(client, "2026-01-04T09:00:00", 129.5001, 76)
    report = client.request("/api/reports", {"entryId": entry})["id"]
    path = f"/api/reports/{report}/assistant/tools"
    calls_before = len(fake.requests)
    local = client.request(path, {"focus": "RECORDS", "useModel": False})
    assert local["planner"] == "LOCAL" and local["history"]["previous"]["systolic"] == 122.25
    assert len(fake.requests) == calls_before
    fake.reply = "tools-valid"
    result = client.request(path, {"focus": "RECORDS", "useModel": True})
    assert result["planner"] == "MODEL"
    assert [step["tool"] for step in result["steps"]] == [
        "CURRENT_REPORT", "APPROVED_KNOWLEDGE", "COMPARABLE_HISTORY", "PREPARATION_CHECKLIST",
    ]
    assert result["knowledge"]["passages"] and result["checklist"]
    payload = fake.requests[-1]
    assert json.loads(payload["messages"][1]["content"]) == {"focus": "RECORDS"}
    for private_value in (email, PASSWORD, entry, "122.25", "129.5001", "2026-01-04"):
        assert private_value not in json.dumps(payload)
    fake.reply = "tools-invalid"
    fallback = client.request(path, {"focus": "RECORDS", "useModel": True})
    assert fallback["planner"] == "UNAVAILABLE"
    assert [step["tool"] for step in fallback["steps"]] == ["CURRENT_REPORT", "COMPARABLE_HISTORY", "PREPARATION_CHECKLIST"]
    assert len(fake.requests) == calls_before + 2
    assert client.request("/api/consultations") == []
    assert client.request(f"/api/reports/{report}/grants") == []
    print("PASS controlled tool selection, private evidence stays local, forbidden tool falls back without any business write")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, default=ROOT / "server" / "target" / "server-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--check-tools", action="store_true", help="also verify the controlled report tool flow")
    args = parser.parse_args()
    db_url = os.environ.get("DB_URL", "")
    if not db_url.startswith("jdbc:mysql://") or urllib.parse.urlsplit(db_url[5:]).hostname not in (LOOPBACK, "localhost", "::1"):
        raise SystemExit("Load server/.env.local.ps1 with a local MySQL DB_URL before running.")
    jar = args.jar.resolve()
    if not jar.is_file():
        raise SystemExit("Package the stage-three backend before running.")

    shared_token = secrets.token_urlsafe(36)
    with ExitStack() as stack:
        fake = stack.enter_context(FakeProvider())
        threading.Thread(target=fake.serve_forever, daemon=True).start()
        stack.callback(fake.shutdown)
        ai_port, java_port = free_port(), free_port()
        while java_port == ai_port:
            java_port = free_port()
        worker_url = f"http://{LOOPBACK}:{ai_port}"
        worker_env = {key: value for key, value in os.environ.items()
                      if not key.startswith(("DB_", "DEMO_DOCTOR_", "SPRING_DATASOURCE_")) and key != "MYSQL_PWD"}
        worker = start_process(stack, [sys.executable, "-m", "ai_service"], {
            **worker_env, "JWZZ_AI_PORT": str(ai_port), "JWZZ_AGENT_SHARED_TOKEN": shared_token,
            "JWZZ_AI_API_KEY": FAKE_PROVIDER_KEY, "JWZZ_AI_BASE_URL": f"http://{LOOPBACK}:{fake.server_port}/v1",
            "JWZZ_AI_MODEL": "local-smoke-model", "JWZZ_AI_ALLOW_LOCAL_PROVIDER": "true", "JWZZ_AI_TIMEOUT_SECONDS": "3",
        })
        wait_ready(worker_url + "/health", worker, "Python gateway")
        # Java gets the internal token only, even if this shell contains a real provider key.
        java_env = {key: value for key, value in os.environ.items() if not key.startswith("JWZZ_AI_")}
        java_env.update(JWZZ_AGENT_MODEL_ENABLED="true", JWZZ_AGENT_URL=worker_url + "/v1/report-draft",
                        JWZZ_AGENT_SHARED_TOKEN=shared_token, JWZZ_REDIS_ENABLED="false",
                        DEMO_DOCTOR_EMAIL="", DEMO_DOCTOR_PASSWORD="")
        backend = start_process(stack, ["java", "-jar", str(jar), "--spring.profiles.active=dev",
            f"--server.address={LOOPBACK}", f"--server.port={java_port}",
            "--app.notifications.dispatch-enabled=false", "--app.followups.dispatch-enabled=false"], java_env)
        base = f"http://{LOOPBACK}:{java_port}"
        wait_ready(base + "/api/health", backend, "Java backend")
        check_model_flow(Client(base), fake)
        if args.check_tools:
            check_tools_flow(Client(base), fake)
    print("Local agent integration passed; no external API contacted.")


if __name__ == "__main__":
    main()
