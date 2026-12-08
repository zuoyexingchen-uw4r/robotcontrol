"""spaa.rx_aux — 雷达点云 / 主控遥测 / 视觉结果 / 设置快照（非图传流）。

v0.7 起不再自己开 8768 / 31001 两个 socket，统一走 `netstack.NetLink`：
本机监听 UDP 48000 + TCP 49000，手机主动连；一条流里按 60B 槽的帧头分流。

- 雷达帧：`55 AA` + 60B，16 点 × (距离 u16 mm + 强度 u8)
- 主控帧：`AA 55 | type | seq(2 LE) | 16×int16 LE | crc16(2 LE)` = 39B（槽里补零到 60B）
  - 上行 type=0x01（遥测），**下行 type=0x02（指令）**，见 [build_master_down]
- 视觉结果 / 设置快照：长帧 JSON，`{t:"vision"|"settings", ...}`

界面只读 `snapshot()`，所有解析都在收包线程完成。

## 2026-12 补齐：上位机 → 主控 的下行指令

`window.py` 里"装填 / 起落架 / 重启 / 断电"四个动作原来只有 TODO 和 toast，
一条指令都没真下发。这里补上帧构造与发送封装：

- 帧格式与固件参考实现 `firmware/esp32_laser_bridge_reference.ino` 的
  `parse_master_down()` 逐字节一致（`AA 55 | 0x02 | seq | 16×i16 | crc16`），
  指令位放在 **fields[1]**（固件 `apply_command()` 就是这么读的：f[1]=cmd）。
- 下发通道是 `FA 5B` 原始字节槽（手机 `UartSlot.uartDown` → 写 CH343），
  不需要为每条指令新增网络类型（见 NETSTACK.md §2）。
- 指令位（与 `spaa/README.md`、PROTOCOL.md 同步）：

  | bit | 含义 | 备注 |
  |---|---|---|
  | 2 | 装填弹药（reload） | 脉冲，单次 |
  | 3 | 起落架放下 | 与 bit4 互斥 |
  | 4 | 起落架收起 | |
  | 5 | 重启电控（restart） | **上位机侧必须长按确认**，见 window.py |
  | 6 | 断开车辆电源（power_off） | **上位机侧必须长按确认** |

  长按门槛只存在于上位机（`cfg["hold"]["restart_ms"/"power_off_ms"]`）：
  这里不做二次确认，但**不接受单次调用之外的批量/连发**，调用点必须保持长按。
"""
from __future__ import annotations

import collections
import struct
import threading
import time

from netstack.link import NetLink
# CRC16 只有一份实现（netstack.proto，查表版）。这里原来是复制粘贴的逐位版本，
# 两处一旦改动不同步，就会出现"上位机算的 CRC 和固件/Kotlin 不一致"的诡异问题。
from netstack.proto import H_LIDAR, H_MCU_UP, crc16

MASTER_FRAME_LEN = 39
LIDAR_FRAME_LEN = 60

LIDAR_HDR = b"\x55\xaa"
MASTER_HDR = b"\xaa\x55"

# 主控帧类型（与固件 MASTER_UP / MASTER_DOWN 一致）
MASTER_UP_TYPE = 0x01
MASTER_DOWN_TYPE = 0x02

# 下行指令位（fields[1]）
CMD_RELOAD = 1 << 2        # 装填弹药（脉冲）
CMD_GEAR_DOWN = 1 << 3     # 起落架放下
CMD_GEAR_UP = 1 << 4       # 起落架收起
CMD_RESTART = 1 << 5       # 重启电控（长按确认后下发）
CMD_POWER_OFF = 1 << 6     # 断开车辆电源（长按确认后下发）
CMD_ALL = CMD_RELOAD | CMD_GEAR_DOWN | CMD_GEAR_UP | CMD_RESTART | CMD_POWER_OFF

UP_FIELD_NAMES = [
    "seq", "status", "voltage_mv", "current_ma", "temp_0_1c",
    "rpm_l", "rpm_r", "wheel_l_mm", "wheel_r_mm", "imu_yaw_0_1",
    "imu_pitch_0_1", "imu_roll_0_1", "tof_mm", "lidar_health",
    # 14/15 原为 res*，上位机侧启用：档位（PWM 占空比上限）与真实车速
    "gear", "speed_mmps",
]


# 预编译 Struct：主控帧/雷达帧每秒几十次解析，避免每次调用都解析格式串
_U16_LE = struct.Struct("<H")
_I16x16 = struct.Struct("<16h")
_I16 = struct.Struct("<h")


def parse_master(frame: bytes):
    if len(frame) != MASTER_FRAME_LEN or frame[:2] != MASTER_HDR:
        return None
    if crc16(frame, 2, 37) != _U16_LE.unpack_from(frame, 37)[0]:
        return None
    return (
        frame[2],
        _U16_LE.unpack_from(frame, 3)[0],
        list(_I16x16.unpack_from(frame, 5)),
    )


def build_master_down(cmd: int, seq: int = 0,
                      values: dict[int, int] | None = None) -> bytes:
    """构造主控**下行**帧（39B，type=0x02）。

    帧格式与固件 `build_master(MASTER_DOWN, ...)` / `parse_master_down()` 完全对应：

    | off | len | 字段 | 说明 |
    |---|---|---|---|
    | 0 | 2 | `AA 55` | 帧头 |
    | 2 | 1 | type | `0x02` = 下行 |
    | 3 | 2 | seq | 小端 u16，下行自增 |
    | 5 | 32 | fields[16] | i16 小端；**fields[1] = cmd 位** |
    | 37 | 2 | crc16 | 对 `frame[2:37]`（type..payload）算 MODBUS CRC |

    @param cmd 指令位（[CMD_RELOAD] / [CMD_GEAR_DOWN] / ...）
    @param seq 帧序号（0..65535）
    @param values 其余字段覆盖，如 `{2: vx_mmps, 3: wz_0_01, 6: fire_rpm}`
    """
    fields = [0] * 16
    fields[0] = seq & 0xFFFF
    fields[1] = cmd & 0xFFFF
    for idx, v in (values or {}).items():
        if 2 <= idx < 16:          # 0/1 由本函数管理（seq / cmd），禁止调用方覆盖
            fields[idx] = int(v)
    frame = bytearray(MASTER_FRAME_LEN)
    frame[0:2] = MASTER_HDR
    frame[2] = MASTER_DOWN_TYPE
    _U16_LE.pack_into(frame, 3, seq & 0xFFFF)
    _I16x16.pack_into(frame, 5, *[max(-32768, min(32767, v)) for v in fields])
    _U16_LE.pack_into(frame, 37, crc16(frame, 2, 37))
    return bytes(frame)


def parse_master_down(frame: bytes) -> tuple[int, int, list[int]] | None:
    """解析下行帧 → (type, seq, fields)；非法/CRC 错返回 None（自测与日志排障用）。"""
    if len(frame) != MASTER_FRAME_LEN or frame[:2] != MASTER_HDR:
        return None
    if frame[2] != MASTER_DOWN_TYPE:
        return None
    if crc16(frame, 2, 37) != _U16_LE.unpack_from(frame, 37)[0]:
        return None
    return (
        frame[2],
        _U16_LE.unpack_from(frame, 3)[0],
        list(_I16x16.unpack_from(frame, 5)),
    )


def is_lidar_frame(frame: bytes) -> bool:
    if len(frame) != LIDAR_FRAME_LEN or frame[:2] != LIDAR_HDR:
        return False
    start = _U16_LE.unpack_from(frame, 6)[0]
    end = _U16_LE.unpack_from(frame, 56)[0]
    if start >= 36000 or end >= 36000:
        return False
    span = (end - start) % 36000
    if span == 0 or span > 9000:
        return False
    if start == 0 and not any(frame[8:56]):
        return False
    return True


def parse_lidar(frame: bytes) -> list[tuple[float, int, int]]:
    """→ [(角度°, 距离 mm, 强度)]，角度以雷达自身 0° 为基准。"""
    if not is_lidar_frame(frame):
        return []
    start = _U16_LE.unpack_from(frame, 6)[0] / 100.0
    end = _U16_LE.unpack_from(frame, 56)[0] / 100.0
    diff = end - start
    if diff < 0:
        diff += 360.0
    pts = []
    step = diff / 16.0
    for i in range(16):
        off = 8 + i * 3
        dist = _U16_LE.unpack_from(frame, off)[0]
        inten = frame[off + 2]
        ang = (start + i * step) % 360.0
        pts.append((ang, dist, inten))
    return pts


class AuxLink:

    #: 链路日志环形缓冲容量（条）
    LOG_CAP = 64

    def __init__(self, cfg: dict):
        self.cfg = cfg
        self.running = False
        self.net: NetLink | None = None
        self._lock = threading.Lock()

        self.points: list[tuple[float, int, int]] = []
        self.points_t = 0.0
        self.speed_rpm = 0

        self.master: dict | None = None
        self.master_seq = -1
        self.master_t = 0.0
        self.master_lost = 0

        self.vision: dict | None = None
        self.vision_t = 0.0
        self.vision_count = 0

        self.lidar_frames = 0
        self.err = ""
        self.net_stats: dict = {}

        # ── 下行状态 ──
        self._down_seq = 0
        self.down_sent = 0
        self.down_failed = 0
        self.last_down = ""

        # ── 链路日志（透明转发给界面）──
        # 老实现给 NetLink 传的是 `log=lambda msg: None`：断连、端口占用、
        # 绑失败、JSON 解包错误全被吞掉，现场只能看到"没数据"却不知道原因。
        self.logs: collections.deque[tuple[float, str]] = collections.deque(maxlen=self.LOG_CAP)
        self.on_log: "collections.abc.Callable[[str], None] | None" = None

    # ─────────── 启停 ───────────

    def start(self) -> None:
        if self.running:
            return
        if not self.cfg.get("net_enable", True):
            return
        self.running = True
        self.net = NetLink(
            self.cfg,
            on_slot=self._on_slot,
            on_json=self._on_json,
            on_stats=self._on_net_stats,
            log=self._log,
        )
        self.net.start()

    def stop(self) -> None:
        self.running = False
        if self.net:
            self.net.stop()
            self.net = None

    # ─────────── 链路日志透传 ───────────

    def _log(self, msg: str) -> None:
        """收 NetLink 的日志：进环形缓冲，同时回调给界面（线程安全）。"""
        line = f"{time.strftime('%H:%M:%S')} {msg}"
        self.logs.append((time.time(), line))
        cb = self.on_log
        if cb is not None:
            try:
                cb(line)
            except Exception:
                pass            # 界面回调出错不能拖死收包/发送链路

    def recent_logs(self, n: int = 8) -> list[str]:
        """最近 n 条链路日志（新→旧按时间正序），供 HUD/设置页显示。"""
        items = list(self.logs)
        return [line for _t, line in items[-n:]]

    def log_text(self, n: int = 4) -> str:
        return " | ".join(self.recent_logs(n))

    # ─────────── 槽 → 业务 ───────────

    def _on_slot(self, header: int, slot: bytes) -> None:
        if header == H_LIDAR:
            pts = parse_lidar(slot)
            if not pts:
                return
            with self._lock:
                self.points = pts
                self.points_t = time.time()
                self.speed_rpm = _U16_LE.unpack_from(slot, 4)[0]
                self.lidar_frames += 1
            return

        if header == H_MCU_UP:
            r = parse_master(slot[:MASTER_FRAME_LEN])
            if r is None:
                return
            _mtype, seq, fields = r
            with self._lock:
                if self.master_seq >= 0:
                    d = (seq - self.master_seq) & 0xFFFF
                    if d > 1:
                        self.master_lost += d - 1
                self.master_seq = seq
                self.master = dict(zip(UP_FIELD_NAMES, fields))
                self.master_t = time.time()

    def _on_json(self, msg: dict) -> None:
        if msg.get("t") == "vision":
            with self._lock:
                self.vision = msg
                self.vision_t = time.time()
                self.vision_count += 1

    def _on_net_stats(self, st: dict) -> None:
        self.net_stats = st
        if st.get("err"):
            self.err = st["err"]

    # ─────────── 下行：原始字节 / 主控指令帧 ───────────

    def send_uart(self, data: bytes) -> bool:
        """任意原始字节写进手机侧 UART（`FA 5B` 槽，自动分片）。

        链路层抛异常（socket 已关、编码器已停止等）时返回 False 并记日志，
        **不向上抛**：调用点都是 UI 动作，抛出去只会变成一个没人接的异常。
        """
        try:
            ok = bool(self.net and self.net.send_uart(data))
        except Exception as e:      # noqa: BLE001 - 链路层任何异常都不该冒到 UI
            self._log(f"[aux] UART 下发异常：{e}")
            return False
        if not ok:
            self._log("[aux] UART 下发失败（非图传链路未就绪）")
        return ok

    def send_master_down(self, cmd: int, values: dict[int, int] | None = None) -> bool:
        """构造并下发一帧主控下行指令（39B，type=0x02）。

        序号自增（16 位回绕），帧内容与固件 `parse_master_down()` 对齐；
        走 `FA 5B` 原始字节槽，不新增网络类型。
        """
        self._down_seq = (self._down_seq + 1) & 0xFFFF
        frame = build_master_down(cmd, self._down_seq, values)
        ok = self.send_uart(frame)
        if ok:
            self.down_sent += 1
            self.last_down = f"cmd=0x{cmd:02X} seq={self._down_seq} {time.strftime('%H:%M:%S')}"
        else:
            self.down_failed += 1
        return ok

    def send_reload(self) -> bool:
        """装填弹药（cmd bit2，脉冲）。"""
        return self.send_master_down(CMD_RELOAD)

    def send_gear(self, down: bool) -> bool:
        """起落架放下/收起（cmd bit3 / bit4，互斥）。"""
        return self.send_master_down(CMD_GEAR_DOWN if down else CMD_GEAR_UP)

    def send_restart(self) -> bool:
        """重启电控（cmd bit5）。**调用点必须先过长按确认**（见 window.py）。"""
        return self.send_master_down(CMD_RESTART)

    def send_power_off(self) -> bool:
        """断开车辆电源（cmd bit6）。**调用点必须先过长按确认**。"""
        return self.send_master_down(CMD_POWER_OFF)

    # ─────────── 快照 ───────────

    def snapshot(self) -> dict:
        now = time.time()
        with self._lock:
            return {
                "points": self.points,
                "points_age": now - self.points_t if self.points_t else 1e9,
                "speed_rpm": self.speed_rpm,
                "master": dict(self.master) if self.master else None,
                "master_age": now - self.master_t if self.master_t else 1e9,
                "master_lost": self.master_lost,
                "vision": self.vision,
                "vision_age": now - self.vision_t if self.vision_t else 1e9,
                "vision_count": self.vision_count,
                "lidar_frames": self.lidar_frames,
                "net": dict(self.net_stats),
                "settings": (self.net.settings if self.net else None),
                "err": self.err,
                "down_sent": self.down_sent,
                "down_failed": self.down_failed,
                "last_down": self.last_down,
            }
