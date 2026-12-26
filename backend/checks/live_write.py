"""Opt-in integration check against a local test deployment. Creates a paper."""
import json
import os
import uuid
from urllib.request import Request, urlopen

if __name__ == "__main__":
    if os.getenv("ALLOW_LIVE_MODEL") != "1" or not os.getenv("PAPER_TEST_TOKEN"):
        raise SystemExit("需显式允许模型费用并设置本地测试用户令牌")
    topic = "测试稿 " + uuid.uuid4().hex[:12] + " 介绍队列的先进先出原则"
    body = {"topic": topic, "flowId": "write_only", "sections": ["定义"], "requirements": "限100字。"}
    req = Request("http://127.0.0.1:" + str(int(os.getenv("PAPER_PORT", "8080"))) + "/api/paper/write",
                  data=json.dumps(body).encode(), headers={"Content-Type": "application/json",
                  "Authorization": "Bearer " + os.environ["PAPER_TEST_TOKEN"]})
    with urlopen(req, timeout=300) as response:
        result = json.load(response)
    data = result.get("data") or {}
    if (result.get("code") != 200 or data.get("status") != "COMPLETED"
            or not (data.get("finalDraft") or "").strip() or not data.get("steps")):
        raise SystemExit("写作联调失败，请查看测试服务日志")
    print("写作成功，步骤数", len(data["steps"]), "稿件长度", len(data["finalDraft"]))
