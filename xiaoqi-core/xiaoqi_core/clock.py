from __future__ import annotations

import time


class Clock:
    """可注入时钟：测试使用 FakeClock 精确控制跨天/跨月/跨年与调度。"""

    def now_ms(self) -> int:
        return int(time.time() * 1000)

    def now_sec(self) -> float:
        return time.time()


class FakeClock(Clock):
    def __init__(self, start_ms: int):
        self._now = int(start_ms)

    def now_ms(self) -> int:
        return self._now

    def now_sec(self) -> float:
        return self._now / 1000.0

    def set_ms(self, value: int) -> None:
        self._now = int(value)

    def advance_ms(self, delta_ms: int) -> int:
        self._now += int(delta_ms)
        return self._now

    def advance_sec(self, delta_sec: float) -> int:
        self._now += int(delta_sec * 1000)
        return self._now
