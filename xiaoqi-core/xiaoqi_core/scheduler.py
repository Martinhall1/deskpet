from __future__ import annotations

import asyncio
import logging
import time
from collections import deque

from .clock import Clock
from .config import Settings
from .tasks import TaskService

log = logging.getLogger("xiaoqi.scheduler")


class Scheduler:
    """轻量 DB 驱动调度器：每 tick 扫描到期任务，事务 + 唯一幂等键保证不重复触发。"""

    def __init__(self, tasks: TaskService, clock: Clock, settings: Settings):
        self.tasks = tasks
        self.clock = clock
        self.settings = settings
        self._task: asyncio.Task | None = None
        self.running = False
        self._lock = asyncio.Lock()
        self.started_at: int | None = None
        self.last_tick_at: int | None = None
        self.ticks = 0
        self.errors = 0
        self.last_fired = 0
        self.last_error = ""
        self.tick_ms: deque[int] = deque(maxlen=200)
        self.fire_count = 0

    async def start(self) -> None:
        if self._task is not None:
            return
        self.running = True
        self.started_at = self.clock.now_ms()
        self._task = asyncio.create_task(self._loop(), name="xiaoqi-scheduler")

    async def stop(self) -> None:
        self.running = False
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except (asyncio.CancelledError, Exception):
                pass
            self._task = None

    async def _loop(self) -> None:
        while self.running:
            try:
                await self.tick()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                self.errors += 1
                self.last_error = type(exc).__name__
                log.exception("scheduler_tick_error")
            await asyncio.sleep(max(0.02, self.settings.scheduler_tick_sec))

    async def tick(self) -> int:
        async with self._lock:
            started = time.perf_counter()
            now = self.clock.now_ms()
            fired = await self.tasks.dispatch_due(now)
            elapsed = int((time.perf_counter() - started) * 1000)
            self.ticks += 1
            self.last_tick_at = self.clock.now_ms()
            self.last_fired = fired
            self.fire_count += fired
            self.tick_ms.append(elapsed)
            return fired

    def status(self) -> dict:
        now = self.clock.now_ms()
        ticks = list(self.tick_ms)
        avg = sum(ticks) / len(ticks) if ticks else 0
        mx = max(ticks) if ticks else 0
        return {
            "running": self.running,
            "started_at": self.started_at,
            "uptime_ms": (now - self.started_at) if self.started_at else 0,
            "last_tick_at": self.last_tick_at,
            "ticks": self.ticks,
            "errors": self.errors,
            "last_error": self.last_error,
            "last_fired": self.last_fired,
            "fire_count": self.fire_count,
            "tick_ms_avg": round(avg, 2),
            "tick_ms_max": mx,
            "tick_interval_ms": int(self.settings.scheduler_tick_sec * 1000),
        }
