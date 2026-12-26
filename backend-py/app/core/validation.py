"""登录/注册凭据校验（纯标准库，零第三方依赖，可单测）。

以前接口只声明 username/password 是 str，空用户名、1 位密码、
带空格的用户名都能注册成功，问题要拖到登录/查库时才暴露。
这里把校验规则收在一处，schemas 层调用，错误消息直接给用户看。
"""

import re

_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")

USERNAME_MIN = 3
USERNAME_MAX = 32
PASSWORD_MIN = 6
PASSWORD_MAX = 128


def clean_username(username: str) -> str:
    name = (username or "").strip()
    if not name:
        raise ValueError("用户名不能为空")
    if any(ch.isspace() for ch in name):
        raise ValueError("用户名不能包含空格")
    if not USERNAME_MIN <= len(name) <= USERNAME_MAX:
        raise ValueError(f"用户名长度应在 {USERNAME_MIN}~{USERNAME_MAX} 个字符之间")
    return name


def validate_password(password: str, *, require_min_length: bool = False) -> str:
    """校验密码。注册时 require_min_length=True；登录只查非空，
    避免老用户（历史短密码）被新规则挡在门外。密码不做 strip，
    首尾空格可能是用户有意设置的。"""
    if not password or not password.strip():
        raise ValueError("密码不能为空")
    if require_min_length and len(password) < PASSWORD_MIN:
        raise ValueError(f"密码至少 {PASSWORD_MIN} 位，请换一个更长的密码")
    if len(password) > PASSWORD_MAX:
        raise ValueError(f"密码不能超过 {PASSWORD_MAX} 位")
    return password


def clean_email(email: str | None) -> str | None:
    if email is None or not email.strip():
        return None
    addr = email.strip()
    if not _EMAIL_RE.match(addr):
        raise ValueError("邮箱格式不正确，请检查后重新输入")
    return addr


def validate_credentials(
    username: str,
    password: str,
    email: str | None = None,
    *,
    require_min_length: bool = False,
) -> dict:
    """一次校验并清洗登录/注册入参，返回清洗后的 dict。"""
    return {
        "username": clean_username(username),
        "password": validate_password(
            password, require_min_length=require_min_length),
        "email": clean_email(email),
    }
