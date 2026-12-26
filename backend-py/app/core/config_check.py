"""后端配置体检（纯标准库，零第三方依赖，可单测）。

为什么需要它：backend-py 以前配置缺失时静默带病运行——没配模型
API Key 要等用户点生成才报错、JWT 用的是源码里写死的默认密钥、
数据库用默认口令，健康检查却永远回 success。运维和第一次部署的
人都无从知道哪里没配好。

这里只做检查与人话提示，绝不把任何配置值（密钥/口令/连接串）
放进结果里，健康检查接口可以直接对外返回。
"""

from collections.abc import Mapping
from typing import Any

# 与 app/config.py 中的开发默认值保持一致，仅用于识别"还在用默认值"
DEFAULT_JWT_SECRET = "PaperAI-Default-Secret-Key-2026-For-Dev"
_DEFAULT_DB_PASSWORD_MARKER = ":123456@"


def _get(settings: Any, name: str, default: Any = None) -> Any:
    if isinstance(settings, Mapping):
        return settings.get(name, default)
    return getattr(settings, name, default)


def _issue(code: str, level: str, message: str) -> dict:
    return {"code": code, "level": level, "message": message}


def check_settings(settings: Any) -> list[dict]:
    """检查关键配置，返回问题清单（空清单 = 配置健康）。

    每条含 code（机器可读）、level（warning/error）、message（人话，
    说清缺什么、影响什么、去哪改）。不包含任何配置原值。
    """
    issues: list[dict] = []

    if not str(_get(settings, "mimo_api_key", "") or "").strip():
        issues.append(_issue(
            "mimo_api_key_missing", "warning",
            "未配置 MIMO_API_KEY：AI 生成/对话功能不可用，"
            "请在 backend-py/.env 中填写后重启后端",
        ))

    jwt_secret = str(_get(settings, "jwt_secret", "") or "")
    if jwt_secret == DEFAULT_JWT_SECRET or len(jwt_secret) < 32:
        issues.append(_issue(
            "jwt_secret_weak", "warning",
            "JWT_SECRET 仍是开发默认值或过短：登录令牌可被伪造，"
            "部署前请在 backend-py/.env 中换成 32 位以上随机串",
        ))

    database_url = str(_get(settings, "database_url", "") or "")
    if _DEFAULT_DB_PASSWORD_MARKER in database_url:
        issues.append(_issue(
            "database_default_password", "warning",
            "DATABASE_URL 仍在使用默认数据库口令，"
            "部署前请改成你自己的数据库账号口令",
        ))

    expire_hours = _get(settings, "jwt_expire_hours", 24)
    if not isinstance(expire_hours, (int, float)) or not 0 < expire_hours <= 168:
        issues.append(_issue(
            "jwt_expire_hours_invalid", "error",
            "JWT_EXPIRE_HOURS 应在 1~168 小时之间，"
            "当前取值会导致令牌立即过期或长期不过期",
        ))

    threshold = _get(settings, "rag_similarity_threshold", 0.5)
    if not isinstance(threshold, (int, float)) or not 0 <= threshold <= 1:
        issues.append(_issue(
            "rag_threshold_invalid", "error",
            "RAG_SIMILARITY_THRESHOLD 应在 0~1 之间，"
            "当前取值会让知识库检索结果异常",
        ))

    vector_top_k = _get(settings, "rag_vector_top_k", 20)
    final_top_k = _get(settings, "rag_final_top_k", 5)
    if (isinstance(vector_top_k, (int, float))
            and isinstance(final_top_k, (int, float))
            and final_top_k > vector_top_k):
        issues.append(_issue(
            "rag_top_k_inconsistent", "warning",
            "RAG_FINAL_TOP_K 大于 RAG_VECTOR_TOP_K："
            "重排后保留条数不可能超过召回条数，请检查配置",
        ))

    return issues


def health_payload(settings: Any, version: str = "1.0.0") -> dict:
    """组装 /health 返回体：配置有问题时 status=degraded 并说明原因。"""
    checks = check_settings(settings)
    return {
        "status": "degraded" if checks else "ok",
        "service": "PaperAI Python Backend",
        "version": version,
        "checks": checks,
    }
