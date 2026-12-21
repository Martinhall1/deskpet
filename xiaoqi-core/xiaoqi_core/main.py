from __future__ import annotations

import logging
import pathlib
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse

from . import __version__
from .api import router as api_router
from .clock import Clock
from .config import Settings, load_settings
from .db import Database
from .devices import DeviceService
from .errors import ApiError
from .memory import SqliteMemoryProvider
from .notifications import NotificationHub
from .providers import SearchProvider, create_search_provider
from .scheduler import Scheduler
from .tasks import TaskService
from .tools import ToolExecutor
from .ws import router as ws_router

log = logging.getLogger("xiaoqi")

ADMIN_HTML = pathlib.Path(__file__).resolve().parent / "admin" / "index.html"


class Container:
    def __init__(
        self,
        settings: Settings | None = None,
        *,
        clock: Clock | None = None,
        provider: SearchProvider | None = None,
    ):
        self.settings = settings or load_settings()
        self.clock = clock or Clock()
        self.db = Database(self.settings.database_file)
        self.hub = NotificationHub(self.clock)
        self.devices = DeviceService(self.db, self.clock, self.settings, self.hub)
        self.devices.seed_defaults()
        self.memory = SqliteMemoryProvider(self.db, self.clock)
        self.tasks = TaskService(self.db, self.clock, self.settings, self.devices, self.hub)
        self.provider = provider or create_search_provider(self.settings, self.clock)
        self.tools = ToolExecutor(
            self.db, self.clock, self.settings, self.devices, self.tasks, self.memory, self.provider, self.hub
        )
        self.scheduler = Scheduler(self.tasks, self.clock, self.settings)


def create_app(container: Container | None = None, settings: Settings | None = None) -> FastAPI:
    c = container or Container(settings)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        c.devices.mark_all_offline()
        await c.scheduler.start()
        log.info(
            "xiaoqi-core started version=%s provider=%s db=%s",
            __version__, type(c.provider).__name__, c.settings.database_file,
        )
        try:
            yield
        finally:
            await c.scheduler.stop()
            close = getattr(c.provider, "close", None)
            if close is not None:
                try:
                    await close()
                except Exception:
                    pass
            c.db.close()

    app = FastAPI(title="xiaoqi-core", version=__version__, lifespan=lifespan)
    app.state.container = c

    @app.exception_handler(ApiError)
    async def _api_error(request: Request, exc: ApiError):
        return JSONResponse(status_code=exc.status, content=exc.to_dict())

    @app.exception_handler(RequestValidationError)
    async def _validation_error(request: Request, exc: RequestValidationError):
        return JSONResponse(
            status_code=422,
            content={"ok": False, "error": "validation_error", "message": "请求参数格式错误", "detail": exc.errors()[:5]},
        )

    @app.exception_handler(Exception)
    async def _unhandled(request: Request, exc: Exception):
        log.exception("unhandled_error path=%s", request.url.path)
        return JSONResponse(status_code=500, content={"ok": False, "error": "internal_error", "message": "服务器内部错误"})

    app.include_router(api_router)
    app.include_router(ws_router)

    @app.get("/healthz")
    async def healthz():
        return {
            "status": "ok",
            "ok": True,
            "version": __version__,
            "time": c.clock.now_ms(),
            "timezone": c.settings.timezone,
            "provider": type(c.provider).__name__,
            "qwen_configured": bool(c.settings.qwen_api_key),
            "devices_online": len(c.hub.online_device_ids()),
            "scheduler": c.scheduler.status(),
        }

    @app.get("/admin")
    async def admin_page():
        return FileResponse(str(ADMIN_HTML), media_type="text/html; charset=utf-8")

    @app.get("/")
    async def root():
        return RedirectResponse(url="/admin")

    return app


app = create_app()


def run() -> None:
    import uvicorn

    settings = load_settings()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    uvicorn.run("xiaoqi_core.main:app", host=settings.host, port=settings.port, log_level="info")
