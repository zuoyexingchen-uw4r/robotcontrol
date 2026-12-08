"""spaa.hold_gate — 长按确认门槛（纯逻辑，无 Qt 依赖，可单测）。

为什么单独抽出来：`window.py` 里"重启电控 / 断电"这两个不可逆动作必须先长按
`cfg["hold"]["{act}_ms"]`（默认 3000ms）走满才执行。原来的实现是 QMainWindow 上
一个 `self._hold: dict[str, float]`，按下记时刻、`_tick` 里算进度、超时执行——
逻辑本身没错，但它和 Qt 事件循环绑死，任何单元测试都跑不动，改一行就得靠人肉点鼠标。
这里把"按下 / 松开 / 进度 / 到点"抽成纯状态机，`window.py` 只做转发。

语义（这几条是安全底线，改之前想清楚）：

1. **单按绝不触发**：`press()` 只记录时刻，`take_due()` 只在按住时间达到阈值后
   返回该动作，并且**只返回一次**（返回即出队）。
2. **松开即取消**：`release()` 清掉按下状态，进度归零。
3. **到点后必须重新按下**：`take_due()` 出队后不会自动重新计时，避免长按卡住时
   反复下发不可逆指令。
"""
from __future__ import annotations


class HoldGate:

    def __init__(self, thresholds_ms: dict, default_ms: int = 3000):
        # 只接受 "<act>_ms" 形式的键，值统一转成正整数毫秒
        self._thresholds: dict[str, int] = {}
        for k, v in (thresholds_ms or {}).items():
            if not str(k).endswith("_ms"):
                continue
            try:
                ms = int(v)
            except (TypeError, ValueError):
                continue
            self._thresholds[str(k)[:-3]] = max(1, ms)
        self._default_ms = max(1, int(default_ms))
        self._pressed: dict[str, float] = {}
        self._fired: set[str] = set()

    # ─────────── 配置 ───────────

    def threshold_s(self, act: str) -> float:
        return self._thresholds.get(act, self._default_ms) / 1000.0

    # ─────────── 事件 ───────────

    def press(self, act: str, now: float) -> None:
        """按下：开始计时（重复按下不重置，避免连点刷进度）。"""
        # 非有限时间戳（系统时间被改/传入 None 转 float）直接忽略：宁可不响应，
        # 也不要让 NaN 进 _pressed，否则该动作永远到不了点也永远清不掉。
        try:
            t = float(now)
        except (TypeError, ValueError):
            return
        if t != t or t in (float("inf"), float("-inf")):   # NaN / ±Inf
            return
        if act not in self._pressed:
            self._pressed[act] = t
            self._fired.discard(act)

    def release(self, act: str) -> None:
        """松开：取消计时。"""
        self._pressed.pop(act, None)
        self._fired.discard(act)

    def is_pressed(self, act: str) -> bool:
        return act in self._pressed

    # ─────────── 查询 ───────────

    def progress(self, now: float) -> dict[str, float]:
        """各按住中动作的进度（0..1），供 HUD 画进度条。"""
        out: dict[str, float] = {}
        for act, t0 in self._pressed.items():
            dur = self.threshold_s(act)
            if dur <= 0:
                out[act] = 1.0
            else:
                # 系统时间被往回调时 (now-t0) 为负 → 夹到 0，进度条不会倒着跑
                out[act] = min(1.0, max(0.0, (now - t0) / dur))
        return out

    def take_due(self, now: float) -> list[str]:
        """返回本次到点的动作（并从按下表移除，保证只触发一次）。"""
        due: list[str] = []
        for act in list(self._pressed):
            if now - self._pressed[act] >= self.threshold_s(act):
                self._pressed.pop(act, None)
                if act not in self._fired:
                    self._fired.add(act)
                    due.append(act)
        return due

    def reset(self) -> None:
        self._pressed.clear()
        self._fired.clear()
