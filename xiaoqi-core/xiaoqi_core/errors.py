from __future__ import annotations


class ApiError(Exception):
    """统一业务错误：REST/WS/Tool 都转为结构化错误，不泄露堆栈。"""

    def __init__(self, code: str, message: str = "", status: int = 400, extra: dict | None = None):
        super().__init__(message or code)
        self.code = code
        self.message = message or code
        self.status = status
        self.extra = extra or {}

    def to_dict(self) -> dict:
        out = {"ok": False, "error": self.code, "message": self.message}
        out.update(self.extra)
        return out
