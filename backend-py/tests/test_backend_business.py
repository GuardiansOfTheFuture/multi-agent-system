"""backend-py 后端业务链路最小真实测试（零第三方依赖、不联网）。

覆盖两条主链路的入口校验：
  1. 配置体检 / 健康检查：缺 Key、用默认密钥时要报 degraded，
     且绝不把密钥原值回显出去；
  2. 登录/注册凭据校验：空用户名、短密码、坏邮箱在接口层就拦下。

运行（在仓库根目录）：
    python3 -m unittest discover -s backend-py/tests -v
"""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.core.config_check import check_settings, health_payload
from app.core.validation import validate_credentials

HEALTHY = {
    "mimo_api_key": "test-key-not-real",
    "jwt_secret": "x" * 40,
    "database_url": "mysql+aiomysql://paper:strong-pass@localhost:3306/paper_ai",
    "jwt_expire_hours": 24,
    "rag_similarity_threshold": 0.5,
    "rag_vector_top_k": 20,
    "rag_final_top_k": 5,
}


class TestConfigCheck(unittest.TestCase):
    def test_healthy_config_reports_ok(self):
        payload = health_payload(HEALTHY)
        self.assertEqual(payload["status"], "ok")
        self.assertEqual(payload["checks"], [])

    def test_missing_api_key_and_default_secret_degrade_health(self):
        cfg = dict(HEALTHY, mimo_api_key="",
                   jwt_secret="PaperAI-Default-Secret-Key-2026-For-Dev",
                   database_url="mysql+aiomysql://root:123456@localhost:3306/paper_ai")
        codes = {i["code"] for i in check_settings(cfg)}
        self.assertEqual(codes, {"mimo_api_key_missing", "jwt_secret_weak",
                                 "database_default_password"})
        self.assertEqual(health_payload(cfg)["status"], "degraded")

    def test_health_payload_never_echoes_secret_values(self):
        cfg = dict(HEALTHY, jwt_secret="short")
        rendered = repr(health_payload(cfg))
        self.assertNotIn(HEALTHY["mimo_api_key"], rendered)
        self.assertNotIn("strong-pass", rendered)

    def test_invalid_numeric_config_is_error(self):
        cfg = dict(HEALTHY, jwt_expire_hours=0, rag_similarity_threshold=1.5)
        levels = {i["code"]: i["level"] for i in check_settings(cfg)}
        self.assertEqual(levels["jwt_expire_hours_invalid"], "error")
        self.assertEqual(levels["rag_threshold_invalid"], "error")


class TestCredentialValidation(unittest.TestCase):
    def test_register_accepts_and_cleans_valid_input(self):
        cleaned = validate_credentials(
            "  alice  ", "secret1", " alice@example.com ",
            require_min_length=True)
        self.assertEqual(cleaned["username"], "alice")
        self.assertEqual(cleaned["email"], "alice@example.com")

    def test_empty_or_spaced_username_rejected(self):
        for bad in ("", "   ", "al ice", "ab"):
            with self.assertRaises(ValueError):
                validate_credentials(bad, "secret1", require_min_length=True)

    def test_register_rejects_short_password_but_login_does_not(self):
        with self.assertRaises(ValueError):
            validate_credentials("alice", "123", require_min_length=True)
        # 老用户历史短密码登录不应被新规则挡住
        cleaned = validate_credentials("alice", "123")
        self.assertEqual(cleaned["username"], "alice")

    def test_bad_email_rejected_empty_email_becomes_none(self):
        with self.assertRaises(ValueError):
            validate_credentials("alice", "secret1", "not-an-email",
                                 require_min_length=True)
        cleaned = validate_credentials("alice", "secret1", "  ",
                                       require_min_length=True)
        self.assertIsNone(cleaned["email"])


if __name__ == "__main__":
    unittest.main()
