from __future__ import annotations

import os
import pathlib
import secrets
from dataclasses import dataclass, field

BASE_DIR = pathlib.Path(__file__).resolve().parent.parent


def _load_env_file(path: pathlib.Path) -> None:
    """读取简单 KEY=VALUE 的 .env 文件；不覆盖已存在的环境变量。"""
    if not path.exists():
        return
    try:
        for raw in path.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            key = key.strip()
            value = value.strip().strip('"').strip("'")
            if key and key not in os.environ:
                os.environ[key] = value
    except Exception:
        pass


def _env_str(name: str, default: str = "") -> str:
    return (os.environ.get(name) or default).strip()


def _env_int(name: str, default: int) -> int:
    try:
        return int(_env_str(name, str(default)))
    except ValueError:
        return default


def _env_float(name: str, default: float) -> float:
    try:
        return float(_env_str(name, str(default)))
    except ValueError:
        return default


def _env_bool(name: str, default: bool = False) -> bool:
    raw = _env_str(name).lower()
    if not raw:
        return default
    return raw in ("1", "true", "yes", "on")


@dataclass
class Settings:
    host: str = "127.0.0.1"
    port: int = 8787
    db_path: str = ""
    timezone: str = "Asia/Shanghai"
    admin_token: str = ""
    data_dir: str = ""
    qwen_api_key: str = ""
    qwen_workspace: str = ""
    qwen_region: str = "beijing"
    qwen_search_model: str = "qwen-plus"
    qwen_base_url: str = ""
    provider_mode: str = "auto"  # auto | qwen | mock
    search_timeout_sec: float = 8.0
    weather_cache_ttl_sec: int = 600
    news_cache_ttl_sec: int = 300
    market_cache_ttl_sec: int = 60
    stable_cache_ttl_sec: int = 86400
    default_cache_ttl_sec: int = 300
    scheduler_tick_sec: float = 0.2
    preplan_lead_sec: int = 86400
    alarm_grace_sec: int = 600
    reminder_grace_sec: int = 3600
    ws_heartbeat_timeout_sec: int = 90
    version: str = "0.1.0"
    extra: dict = field(default_factory=dict)

    @property
    def database_file(self) -> pathlib.Path:
        if self.db_path:
            return pathlib.Path(self.db_path)
        return pathlib.Path(self.data_dir) / "xiaoqi.db"

    @property
    def data_directory(self) -> pathlib.Path:
        if self.data_dir:
            return pathlib.Path(self.data_dir)
        return self.database_file.parent

    def qwen_endpoint(self) -> str:
        if self.qwen_base_url:
            return self.qwen_base_url.rstrip("/")
        if self.qwen_workspace:
            suffix = "ap-southeast-1.maas.aliyuncs.com" if self.qwen_region == "singapore" else "cn-beijing.maas.aliyuncs.com"
            return f"https://{self.qwen_workspace}.{suffix}"
        return "https://dashscope.aliyuncs.com"


def load_settings(env_file: str | pathlib.Path | None = None) -> Settings:
    """从环境变量 / .env 加载配置。测试可显式传 env_file 或自行构造 Settings。"""
    env_path = pathlib.Path(env_file) if env_file else pathlib.Path(
        os.environ.get("XIAOQI_ENV_FILE", str(BASE_DIR / ".env"))
    )
    _load_env_file(env_path)
    data_dir = _env_str("XIAOQI_DATA_DIR", str(BASE_DIR / "data"))
    os.makedirs(data_dir, exist_ok=True)
    admin_token = _env_str("XIAOQI_ADMIN_TOKEN")
    token_file = pathlib.Path(data_dir) / "admin_token.txt"
    if not admin_token:
        if token_file.exists():
            admin_token = token_file.read_text(encoding="utf-8").strip()
        if not admin_token:
            admin_token = secrets.token_urlsafe(24)
            token_file.write_text(admin_token + "\n", encoding="utf-8")
            try:
                os.chmod(token_file, 0o600)
            except Exception:
                pass
    s = Settings(
        host=_env_str("XIAOQI_HOST", "127.0.0.1"),
        port=_env_int("XIAOQI_PORT", 8787),
        db_path=_env_str("XIAOQI_DB_PATH", str(pathlib.Path(data_dir) / "xiaoqi.db")),
        timezone=_env_str("XIAOQI_TIMEZONE", "Asia/Shanghai"),
        admin_token=admin_token,
        data_dir=data_dir,
        qwen_api_key=_env_str("XIAOQI_QWEN_API_KEY") or _env_str("DASHSCOPE_API_KEY"),
        qwen_workspace=_env_str("XIAOQI_QWEN_WORKSPACE") or _env_str("DASHSCOPE_WORKSPACE"),
        qwen_region=_env_str("XIAOQI_QWEN_REGION", "beijing"),
        qwen_search_model=_env_str("XIAOQI_QWEN_SEARCH_MODEL", "qwen-plus"),
        qwen_base_url=_env_str("XIAOQI_QWEN_BASE_URL"),
        provider_mode=_env_str("XIAOQI_PROVIDER_MODE", "auto").lower(),
        search_timeout_sec=_env_float("XIAOQI_SEARCH_TIMEOUT_SEC", 8.0),
        weather_cache_ttl_sec=_env_int("XIAOQI_WEATHER_CACHE_TTL_SEC", 600),
        news_cache_ttl_sec=_env_int("XIAOQI_NEWS_CACHE_TTL_SEC", 300),
        market_cache_ttl_sec=_env_int("XIAOQI_MARKET_CACHE_TTL_SEC", 60),
        stable_cache_ttl_sec=_env_int("XIAOQI_STABLE_CACHE_TTL_SEC", 86400),
        default_cache_ttl_sec=_env_int("XIAOQI_DEFAULT_CACHE_TTL_SEC", 300),
        scheduler_tick_sec=_env_float("XIAOQI_SCHEDULER_TICK_SEC", 0.2),
        preplan_lead_sec=_env_int("XIAOQI_PREPLAN_LEAD_SEC", 86400),
        alarm_grace_sec=_env_int("XIAOQI_ALARM_GRACE_SEC", 600),
        reminder_grace_sec=_env_int("XIAOQI_REMINDER_GRACE_SEC", 3600),
        ws_heartbeat_timeout_sec=_env_int("XIAOQI_WS_HEARTBEAT_TIMEOUT_SEC", 90),
        version=_env_str("XIAOQI_VERSION", "0.1.0"),
    )
    # 仅本地开发便利：允许从项目 secrets.properties 读取 Key（不复制、不写日志）
    secrets_file = _env_str("XIAOQI_SECRETS_FILE")
    if not s.qwen_api_key and secrets_file and pathlib.Path(secrets_file).exists():
        try:
            for raw in pathlib.Path(secrets_file).read_text(encoding="utf-8").splitlines():
                line = raw.strip()
                if line.startswith("qwen.apiKey"):
                    s.qwen_api_key = line.split("=", 1)[1].strip()
        except Exception:
            pass
    return s
