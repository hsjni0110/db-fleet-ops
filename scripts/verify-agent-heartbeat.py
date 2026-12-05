#!/usr/bin/env python3
"""Stop only the coupon fixture Agent A, verify console status, and always restart it."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import subprocess
import time
from urllib.request import build_opener, ProxyHandler

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ["docker", "compose", "-f", str(ROOT / "infra/mysql/coupon/compose.yml")]
CLI = str(Path.home() / ".codex/skills/playwright/scripts/playwright_cli.sh")
HTTP = build_opener(ProxyHandler({}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)

    def now():
        return datetime.now(timezone.utc).isoformat()

    def save(name, value):
        (args.out / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")

    def get(path):
        with HTTP.open("http://127.0.0.1:8080/api/v1" + path, timeout=10) as response:
            value = json.load(response)
            with (args.out / "api.jsonl").open("a") as log:
                log.write(json.dumps(dict(at=now(), path=path, httpStatus=response.status,
                                          response=value), ensure_ascii=False) + "\n")
            return value

    def observe():
        agents = get("/agents")
        a = next(x for x in agents if x["agentName"] == "coupon-game-a")
        b = next(x for x in agents if x["agentName"] == "coupon-game-b")
        detail = get(f'/agents/{a["agentId"]}')["agent"]
        return dict(at=now(), a=a, b=b, detail=detail)

    def capture(page, label):
        filename = f"output/playwright/agent-heartbeat-{args.out.name}-{label}.png"
        for command in (["goto", "http://localhost:5173" + page], ["snapshot"],
                        ["screenshot", "--filename", filename, "--full-page"]):
            subprocess.run([CLI, "-s=coupon"] + command, cwd=ROOT, check=True,
                           stdout=subprocess.DEVNULL, timeout=45)
        return filename

    initial = observe()
    assert initial["a"]["status"] == initial["b"]["status"] == "ONLINE", initial
    save("before.json", initial)
    screenshots = []
    try:
        subprocess.run(COMPOSE + ["stop", "-t", "1", "agent-a"], check=True)
        print("Agent A 정지. heartbeat 60초 만료와 Agent B의 ONLINE 유지를 확인합니다.", flush=True)
        deadline = time.monotonic() + 100
        while True:
            stopped = observe()
            assert stopped["b"]["status"] == "ONLINE", stopped
            if stopped["a"]["heartbeatDelaySeconds"] >= 60:
                assert stopped["a"]["status"] == stopped["detail"]["status"] == "OFFLINE", stopped
                break
            assert time.monotonic() < deadline, "heartbeat 만료를 관측하지 못했습니다."
            time.sleep(3)
        save("offline.json", stopped)
        screenshots.append(capture("/agents", "offline-list"))
        screenshots.append(capture(f'/agents/{stopped["a"]["agentId"]}', "offline-detail"))
        print("목록·상세 API 모두 OFFLINE. 실제 콘솔 두 화면을 저장했습니다.", flush=True)
    finally:
        subprocess.run(COMPOSE + ["start", "agent-a"], check=True)

    deadline = time.monotonic() + 45
    while True:
        recovered = observe()
        if recovered["a"]["status"] == recovered["detail"]["status"] == "ONLINE":
            assert recovered["a"]["lastHeartbeatAt"] > initial["a"]["lastHeartbeatAt"]
            assert recovered["b"]["status"] == "ONLINE"
            break
        assert time.monotonic() < deadline, "재시작 후 ONLINE 복귀 실패"
        time.sleep(2)
    save("recovered.json", recovered)
    screenshots.append(capture("/agents", "recovered-list"))
    source_paths = ["scripts/verify-agent-heartbeat.py",
                    "src/main/java/com/dbfleetops/agent/dto/AgentConsoleResponse.java",
                    "db-fleetops-console/src/components/AgentHeartbeatHelp.vue"]
    save("result.json", dict(passed=True, endedAt=now(), screenshots=screenshots,
         explanation="Agent A를 정지한 뒤 목록·상세 API의 OFFLINE을 확인했습니다. Agent B는 ONLINE을 유지했고, A는 재시작 후 새 heartbeat로 ONLINE에 복귀했습니다.",
         sourceSha256={p: hashlib.sha256((ROOT / p).read_bytes()).hexdigest() for p in source_paths}))
    print("PASS: Agent A OFFLINE → ONLINE, Agent B ONLINE 유지", flush=True)


if __name__ == "__main__":
    main()
