from pydantic import BaseModel, model_validator
from datetime import datetime

from ..core.validation import validate_credentials


class LoginRequest(BaseModel):
    username: str
    password: str

    @model_validator(mode="after")
    def _check_credentials(self):
        # 登录只查非空与用户名格式，不套新密码长度规则，避免老用户被挡
        cleaned = validate_credentials(self.username, self.password)
        self.username = cleaned["username"]
        return self


class RegisterRequest(BaseModel):
    username: str
    password: str
    email: str | None = None

    @model_validator(mode="after")
    def _check_credentials(self):
        cleaned = validate_credentials(
            self.username, self.password, self.email,
            require_min_length=True,
        )
        self.username = cleaned["username"]
        self.email = cleaned["email"]
        return self


class UserVO(BaseModel):
    id: int
    username: str
    email: str | None = None
    avatar: str | None = None
    createdAt: datetime | None = None

    class Config:
        from_attributes = True

    @model_validator(mode="before")
    @classmethod
    def map_fields(cls, data):
        if hasattr(data, "created_at"):
            # SQLAlchemy 对象：将 created_at 映射到 createdAt
            return {
                "id": data.id,
                "username": data.username,
                "email": data.email,
                "avatar": data.avatar,
                "createdAt": data.created_at,
            }
        if isinstance(data, dict) and "created_at" in data and "createdAt" not in data:
            data["createdAt"] = data.pop("created_at")
        return data


class LoginVO(BaseModel):
    token: str
    user: UserVO
