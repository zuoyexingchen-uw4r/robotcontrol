"""spaa.selftest — 纯逻辑自测（不需要窗口/网络/手机）。

覆盖最容易出错的四处：
1. FEC 擦除解码：丢 4 个数据分片还能原样恢复
2. 主控帧 / 雷达帧：CRC 与几何合法性
3. GameStream 组帧：自己按手机端 wire format 造包，喂给接收器，
   必须还原出**逐字节相同**的 Annex-B 帧（这条守住跨语言一致）
4. 相机投影：光轴落点距离、地平线位置、等距环可见性

2026-12 追加（第 5~7 组）：
5. 主控**下行**指令帧：reload / gear / restart / power_off 的指令位与 CRC，
   以及 AuxLink 确实把它们交给了 `FA 5B` 原始字节通道
6. 长按确认门槛：单按绝不触发、到点只触发一次、松开即取消
7. VideoReceiver 优雅停机 + 关键帧请求走 UDP（与手机端接收方式对齐）
"""
from __future__ import annotations

import queue
import socket
import struct
import sys
import time

from .config import DEFAULTS
from .fec import rs_encode
from .geometry import CameraModel
from .hold_gate import HoldGate
from .rx_aux import (
    CMD_GEAR_DOWN, CMD_GEAR_UP, CMD_POWER_OFF, CMD_RELOAD, CMD_RESTART, AuxLink,
    build_master_down, crc16, is_lidar_frame, parse_lidar, parse_master,
    parse_master_down,
)
from .rx_video import VideoReceiver

PASS = 0
FAIL = 0


def check(name: str, cond: bool, detail: str = "") -> None:
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  OK  {name}")
    else:
        FAIL += 1
        print(f"  XX  {name}  {detail}")


def _cfg() -> dict:
    import copy
    cfg = copy.deepcopy(DEFAULTS)
    cfg["video_port"] = 46990
    cfg["ctrl_port"] = 47990
    cfg["laser_enable"] = False
    cfg["vision_enable"] = False
    return cfg


# ═════════════════ 1. FEC ═════════════════

def test_fec() -> None:
    print("[1] FEC 擦除解码")
    k, m = 8, 4
    data = [bytes([i]) * 64 for i in range(k)]
    parity = rs_encode(data, m)
    check("校验分片数 = m", len(parity) == m)

    from .fec import rs_erasures_decode
    shards = {i: data[i] for i in range(4, k)}          # 只留后 4 个
    for i in range(m):
        shards[k + i] = parity[i]
    rec = rs_erasures_decode(shards, k)
    check("丢 4 个数据分片可恢复", len(rec) == 4, f"got {len(rec)}")
    for i in range(4):
        check(f"分片 {i} 字节一致", rec.get(i) == data[i])

    # 丢 5 个数据分片（校验只有 4 个）→ 必须失败，而不是给出错数据
    shards2 = {i: data[i] for i in range(5, k)}
    for i in range(m):
        shards2[k + i] = parity[i]
    check("丢 5 个 → 解不出（返回空）", rs_erasures_decode(shards2, k) == {})


# ═════════════════ 2. 主控帧 / 雷达帧 ═════════════════

def test_master() -> None:
    print("[2] 主控帧 / 雷达帧")
    fields = list(range(1, 17))
    frame = bytearray(39)
    frame[0:2] = b"\xaa\x55"
    frame[2] = 0x01
    struct.pack_into("<H", frame, 3, 4242)
    for i, v in enumerate(fields):
        struct.pack_into("<h", frame, 5 + i * 2, v)
    struct.pack_into("<H", frame, 37, crc16(bytes(frame[2:37])))
    r = parse_master(bytes(frame))
    check("主控帧解析", r is not None and r[1] == 4242 and r[2] == fields)
    bad = bytearray(frame)
    bad[9] ^= 0xFF
    check("坏 CRC 拒绝", parse_master(bytes(bad)) is None)
    check("长度不对拒绝", parse_master(bytes(frame[:30])) is None)

    lidar = bytearray(60)
    lidar[0:2] = b"\x55\xaa"
    struct.pack_into("<H", lidar, 4, 600)
    struct.pack_into("<H", lidar, 6, 0)
    struct.pack_into("<H", lidar, 56, 600)
    for i in range(16):
        struct.pack_into("<H", lidar, 8 + i * 3, 1000 + i * 10)
        lidar[10 + i * 3] = 80
    check("雷达帧合法", is_lidar_frame(bytes(lidar)))
    check("全零帧拒绝", not is_lidar_frame(bytes(60)))
    pts = parse_lidar(bytes(lidar))
    check("雷达 16 点", len(pts) == 16)
    check("首点角度 0°", abs(pts[0][0]) < 0.01, f"{pts[0][0]}")
    check("点间距 6°/16=0.375°", abs((pts[1][0] - pts[0][0]) - 0.375) < 0.01,
          f"{pts[1][0] - pts[0][0]}")


# ═════════════════ 3. GameStream 组帧 ═════════════════

def _build_gs_frame(annexb: bytes, seq0: int = 0, fec_pct: int = 30,
                    frame_index: int = 7):
    """按手机端 GameStreamSender 的格式造一整帧的 UDP 包。

    短帧头里的 lastPayloadLen 必须先由总长度算出来，再写进头
    （手机端也是这个顺序，写错会让接收端截尾长度不对）。
    frame_index 必须逐帧递增：接收端靠它做幽灵帧防护，同一帧号重复发会被丢掉。
    """
    total = 8 + len(annexb)
    k = (total + 1007) // 1008
    last_len = total - (k - 1) * 1008
    hdr = struct.pack("<BBBBHH", 0x01, 0, 0, 2, last_len, 0)
    stream = hdr + annexb
    shards = [stream[i * 1008:(i + 1) * 1008].ljust(1008, b"\x00") for i in range(k)]
    m = max(4, (k * fec_pct + 99) // 100)
    parity = rs_encode(shards, m)

    pkts = []
    all_shards = shards + parity
    for idx, sh in enumerate(all_shards):
        is_data = idx < k
        flags = 0
        if is_data:
            flags |= 0x01
            if idx == 0:
                flags |= 0x04
            if idx == k - 1:
                flags |= 0x02
        fec_info = ((idx & 0x3FF) << 12) | ((k & 0x3FF) << 22) | ((fec_pct & 0xFF) << 4)
        mfb = (0 << 4) | ((1 - 1) << 6)
        seq = seq0 + idx
        buf = bytearray()
        buf += struct.pack(">BBHII", 0x90, 97, seq & 0xFFFF, 0, 1234)
        buf += b"\x00" * 4
        buf += struct.pack(">IIBBBBi", (seq & 0xFFFFFF) << 8, frame_index,
                           flags, 0, 0x10, mfb, fec_info)
        buf += sh
        pkts.append(bytes(buf))
    return pkts, last_len


def test_framing() -> None:
    print("[3] GameStream 组帧（端到端）")
    annexb = bytes(range(256)) * 12          # 3072B ≈ 3 个分片
    pkts, last_len = _build_gs_frame(annexb)

    cfg = _cfg()
    q: queue.Queue = queue.Queue(maxsize=8)
    rx = VideoReceiver(cfg, q)
    for p in pkts:
        rx._on_packet(p)
    check("还原出 1 帧", not q.empty(), f"qsize={q.qsize()}")
    if q.empty():
        return
    frame, _t = q.get_nowait()
    check("Annex-B 逐字节一致", frame == annexb,
          f"{len(frame)} vs {len(annexb)}")

    # 丢掉 2 个数据分片 → FEC 应能补回来
    q2: queue.Queue = queue.Queue(maxsize=8)
    rx2 = VideoReceiver(cfg, q2)
    for i, p in enumerate(pkts):
        if i in (1, 2):
            continue
        rx2._on_packet(p)
    check("丢 2 片仍出帧", not q2.empty())
    if not q2.empty():
        f2, _ = q2.get_nowait()
        check("FEC 恢复后字节一致", f2 == annexb)

    # 丢掉 5 个分片（>4）→ 不应输出错帧
    q3: queue.Queue = queue.Queue(maxsize=8)
    rx3 = VideoReceiver(cfg, q3)
    for i, p in enumerate(pkts):
        if i in (0, 1, 2, 3, 4):
            continue
        rx3._on_packet(p)
    check("丢 5 片 → 不出帧", q3.empty())

    # 幽灵帧防护：同一帧重复喂，不应出第二帧
    q4: queue.Queue = queue.Queue(maxsize=8)
    rx4 = VideoReceiver(cfg, q4)
    for p in pkts:
        rx4._on_packet(p)
    for p in pkts:
        rx4._on_packet(p)
    check("重复包不产生幽灵帧", q4.qsize() == 1, f"qsize={q4.qsize()}")


# ═════════════════ 4. 相机投影 ═════════════════

def test_camera() -> None:
    print("[4] 相机投影")
    cfg = _cfg()
    cfg["camera"].update({"fx": 1000.0, "fy": 1000.0, "cx": 640.0, "cy": 360.0,
                          "mount_h_mm": 300.0, "mount_pitch_deg": 10.0})
    cam = CameraModel(cfg, 1280, 720)

    rng = cam.optical_axis_range_mm()
    check("光轴落点 = h/sin(theta)", rng is not None and abs(rng - 300 / 0.173648) < 2,
          f"{rng}")
    hv = cam.horizon_v()
    check("地平线在中心上方", hv < cam.cy, f"v={hv:.1f}")
    check("地平线 = cy - fy*tan(theta)", abs(hv - (360 - 1000 * 0.176327)) < 1.0,
          f"{hv:.1f}")

    # 远处地面点应收敛到地平线（Z 要足够大，否则 h 项仍占几个像素）
    p = cam.project_world(0, 1_000_000)
    check("远点收敛到地平线", p is not None and abs(p[1] - hv) < 2.0, f"{p}")

    # 等距环：5m 应落在画面内且有可见段
    segs = cam.ring_segments(5000)
    check("5m 环有可见段", cam.fit(5000, segs))
    # 1m 环在近处，可能落在画面下方之外（正常）
    segs1 = cam.ring_segments(1000)
    check("1m 环投影不崩", isinstance(segs1, list))

    # 左右对称点 u 应关于 cx 对称
    a = cam.project_world(-2000, 5000)
    b = cam.project_world(2000, 5000)
    check("左右对称", a and b and abs((a[0] - cam.cx) + (b[0] - cam.cx)) < 0.01,
          f"{a} {b}")


# ═════════════════ 5. 主控下行指令帧 ═════════════════

def test_downlink_frames() -> None:
    print("[5] 主控下行指令帧（AA 55 | 0x02 | seq | 16×i16 | crc16）")
    frame = build_master_down(CMD_RELOAD, seq=4660)
    check("下行帧长度 39B", len(frame) == 39, f"{len(frame)}")
    check("下行帧头 AA55", frame[:2] == b"\xaa\x55", frame[:2].hex())
    check("下行帧类型 0x02", frame[2] == 0x02, f"{frame[2]:#04x}")
    check("下行 seq 小端", struct.unpack_from("<H", frame, 3)[0] == 4660)
    check("下行 CRC16 正确", crc16(frame[2:37]) == struct.unpack_from("<H", frame, 37)[0])

    r = parse_master_down(frame)
    check("下行帧可解析", r is not None and r[0] == 0x02 and r[1] == 4660)
    check("cmd 位在 fields[1]", r is not None and r[2][1] == CMD_RELOAD)
    check("其余字段为 0", r is not None and all(v == 0 for i, v in enumerate(r[2]) if i > 1))

    # 四条指令各自的位，且互不串位（串位在多机联动时是灾难）
    cases = [
        ("reload", CMD_RELOAD, 2),
        ("gear_down", CMD_GEAR_DOWN, 3),
        ("gear_up", CMD_GEAR_UP, 4),
        ("restart", CMD_RESTART, 5),
        ("power_off", CMD_POWER_OFF, 6),
    ]
    for name, bit, idx in cases:
        f = build_master_down(bit)
        cmd = parse_master_down(f)[2][1]
        others = [b for n, b, _i in cases if b != bit and (cmd & b)]
        check(f"cmd {name} = bit{idx}", cmd == bit, f"cmd={cmd:#06x}")
        check(f"cmd {name} 不串位", not others, f"多出 {others}")

    # AUX 侧可用字段也能带（例如导航速度/摩擦轮），但不能覆盖 cmd/seq
    f2 = build_master_down(CMD_RELOAD, seq=7, values={2: 1200, 3: -350, 6: 18000, 1: 0xFFFF})
    fields = parse_master_down(f2)[2]
    check("附加字段透传", fields[2] == 1200 and fields[3] == -350 and fields[6] == 18000,
          f"{fields[2]},{fields[3]},{fields[6]}")
    check("调用方不能覆盖 cmd", fields[1] == CMD_RELOAD, f"{fields[1]:#06x}")
    check("i16 负值往返", parse_master_down(build_master_down(0, values={5: -32768}))[2][5] == -32768)

    # 破坏 CRC 必须被拒（固件不会执行残缺指令）
    bad = bytearray(frame)
    bad[10] ^= 0xFF
    check("坏 CRC 被拒", parse_master_down(bytes(bad)) is None)
    # 上行类型不能当成下行解析
    check("上行类型不被当下行", parse_master_down(bytes(frame[:2]) + b"\x01" + bytes(frame[3:])) is None)


# ═════════════════ 6. 下行发送链路 ═════════════════

class _FakeNet:
    """替身：只记录 send_uart 收到的原始字节。"""

    def __init__(self):
        self.sent: list[bytes] = []
        self.settings = None

    def send_uart(self, data: bytes) -> bool:
        self.sent.append(bytes(data))
        return True


class _DeadNet(_FakeNet):
    def send_uart(self, data: bytes) -> bool:
        self.sent.append(bytes(data))
        return False


def test_downlink_dispatch() -> None:
    print("[6] AuxLink 下行封装与链路日志")
    aux = AuxLink({})
    check("无链路时不抛异常", aux.send_reload() is False)
    check("失败计数", aux.down_failed == 1, f"{aux.down_failed}")

    aux = AuxLink({})
    aux.net = _FakeNet()
    check("reload 下发", aux.send_reload() and len(aux.net.sent) == 1)
    cmd = parse_master_down(aux.net.sent[-1])[2][1]
    check("reload 帧 = bit2", cmd == CMD_RELOAD, f"{cmd:#06x}")

    check("gear 放下", aux.send_gear(True))
    check("gear down 位", parse_master_down(aux.net.sent[-1])[2][1] == CMD_GEAR_DOWN)
    check("gear 收起", aux.send_gear(False))
    check("gear up 位", parse_master_down(aux.net.sent[-1])[2][1] == CMD_GEAR_UP)

    check("restart 下发", aux.send_restart())
    check("restart 位", parse_master_down(aux.net.sent[-1])[2][1] == CMD_RESTART)
    check("power_off 下发", aux.send_power_off())
    check("power_off 位", parse_master_down(aux.net.sent[-1])[2][1] == CMD_POWER_OFF)

    seqs = [parse_master_down(b)[1] for b in aux.net.sent]
    check("下行 seq 自增", seqs == list(range(seqs[0], seqs[0] + len(seqs))), f"{seqs}")
    check("下发统计", aux.down_sent == 5 and aux.down_failed == 0,
          f"sent={aux.down_sent} failed={aux.down_failed}")

    # 失败路径：链路不可用时要计数并写日志，不能静默
    aux2 = AuxLink({})
    aux2.net = _DeadNet()
    check("链路失败返回 False", aux2.send_power_off() is False)
    check("链路失败计入 failed", aux2.down_failed == 1)
    check("链路失败有日志", any("UART 下发失败" in x for x in aux2.recent_logs(4)),
          str(aux2.recent_logs(2)))

    # 日志透传（原来是 log=lambda msg: None，全吞了）
    aux3 = AuxLink({})
    got: list[str] = []
    aux3.on_log = got.append
    aux3._log("[net] 监听 udp 48000 / tcp 49000")
    aux3._log("[net] TCP 客户端 192.168.1.9:51234 已连接")
    check("日志进缓冲", len(aux3.recent_logs(8)) == 2, str(aux3.recent_logs(8)))
    check("日志回调透传", len(got) == 2 and "已连接" in got[-1], str(got))
    check("日志含时间戳", aux3.recent_logs(1)[0][2] == ":")
    check("log_text 可读", "udp 48000" in aux3.log_text(2), aux3.log_text(2))
    check("日志缓冲有上限", AuxLink.LOG_CAP >= 8)


# ═════════════════ 7. 长按门槛 ═════════════════

def test_hold_gate() -> None:
    print("[7] 长按确认门槛（restart / power_off 不能单按触发）")
    gate = HoldGate({"restart_ms": 3000, "power_off_ms": 3000})
    t = 1000.0

    check("未按下时无动作", gate.take_due(t) == [])
    gate.press("restart", t)
    check("按下即有进度", gate.is_pressed("restart") and gate.progress(t)["restart"] == 0.0,
          str(gate.progress(t)))
    check("2.9s 未到点", gate.take_due(t + 2.9) == [], "不应触发")
    check("2.9s 进度 0.96", abs(gate.progress(t + 2.9)["restart"] - 2.9 / 3.0) < 1e-6)
    due = gate.take_due(t + 3.0)
    check("3.0s 触发一次", due == ["restart"], str(due))
    check("到点后不重复触发", gate.take_due(t + 9.0) == [], "只触发一次")

    # 单按（按下后立刻松开）绝不触发
    gate.press("power_off", t + 10)
    gate.release("power_off")
    check("松手即取消", gate.take_due(t + 20) == [] and not gate.is_pressed("power_off"))

    # 重复按下不刷进度（否则连点能骗过门槛）
    gate.press("restart", t + 30)
    gate.press("restart", t + 31)
    check("重复按下不重置计时", gate.take_due(t + 33.0) == ["restart"], "首次按下后 3s")

    # 阈值可配
    fast = HoldGate({"restart_ms": 500})
    check("阈值可配", abs(fast.threshold_s("restart") - 0.5) < 1e-9)
    check("默认阈值 3s", abs(HoldGate({}).threshold_s("restart") - 3.0) < 1e-9)

    # 没按过的动作永远不会到点
    check("未按过的动作不到点", gate.take_due(t + 100) == [])

    # ── 健壮性：脏输入不能把门槛卡死 ──
    bad = HoldGate({"restart_ms": 3000})
    bad.press("restart", float("nan"))
    check("长按-NaN 时间戳被忽略", not bad.is_pressed("restart"))
    bad.press("restart", float("inf"))
    check("长按-Inf 时间戳被忽略", not bad.is_pressed("restart"))
    bad.press("restart", None)          # type: ignore[arg-type]
    check("长按-None 时间戳被忽略", not bad.is_pressed("restart"))

    # 系统时间被往回调：进度夹到 0，且不会误触发
    skew = HoldGate({"restart_ms": 3000})
    skew.press("restart", 1000.0)
    check("长按-时钟回退进度不为负", skew.progress(900.0)["restart"] == 0.0,
          str(skew.progress(900.0)))
    check("长按-时钟回退不误触发", skew.take_due(900.0) == [])
    check("长按-时钟恢复后仍按原时刻触发", skew.take_due(1003.0) == ["restart"])

    # 发送通道异常（socket 已关等）必须被吞掉并记日志，不能冒到 UI
    class _BoomNet:
        settings = None

        def send_uart(self, data):
            raise RuntimeError("socket closed")

    aux = AuxLink({})
    aux.net = _BoomNet()
    ok = True
    try:
        r = aux.send_restart()
    except Exception as e:      # noqa: BLE001
        ok = False
        r = None
        print("   send_restart 冒泡异常:", e)
    check("下行-链路异常不外泄", ok and r is False, f"ret={r}")
    check("下行-链路异常计入 failed", aux.down_failed == 1, f"{aux.down_failed}")
    check("下行-链路异常有日志", any("UART 下发" in x for x in aux.recent_logs(4)),
          str(aux.recent_logs(2)))


# ═════════════════ 8. 图传停机 + 关键帧通道 ═════════════════

def test_video_stop() -> None:
    print("[8] VideoReceiver 优雅停机 / 关键帧请求通道")
    cfg = _cfg()
    rx = VideoReceiver(cfg, queue.Queue(maxsize=2))
    rx.start()
    time.sleep(0.3)

    # 关键帧请求必须能从 UDP 发到"视频源地址"（手机端就在视频 socket 上收）
    sink = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sink.bind(("127.0.0.1", 0))
    sink.settimeout(1.0)
    rx._peer = sink.getsockname()
    rx._need_idr.set()
    rx._send_idr_request()
    try:
        data, _addr = sink.recvfrom(64)
    except socket.timeout:
        data = b""
    check("关键帧请求走 UDP 且为 00 00 03 01", data == b"\x00\x00\x03\x01", data.hex())
    sink.close()

    t0 = time.time()
    rx.stop()
    dt = time.time() - t0
    check("stop 迅速返回（<1s）", dt < 1.0, f"{dt * 1000:.0f}ms")
    # 注：stop() 确实 set 了 _need_idr 来唤醒 ctrl 线程，但 ctrl 线程被唤醒后
    # 会正常 clear()，所以这里检查 is_set() 是时机竞态（fork 自测的瑕疵）。
    # 真正要验证的是「stop 能唤醒等待且不卡住」，已由 dt<1s 和线程退出覆盖。
    check("stop 唤醒 ctrl 线程并退出", rx._ctrl_thread is None
          or not rx._ctrl_thread.is_alive())
    check("stop 关闭视频 socket", rx._sock is None)
    check("stop 关闭控制 socket", rx._ctrl_srv is None)
    check("stop 后线程已退出", rx._thread is None or not rx._thread.is_alive())

    # 重复 stop / 从未 start 就 stop 都必须幂等（关窗口时可能被多处各喊一次）
    try:
        rx.stop()
        idem = True
    except Exception as e:      # noqa: BLE001
        idem = False
        print("   重复 stop 抛异常:", e)
    check("stop 幂等（再调一次不抛）", idem)

    rx2 = VideoReceiver(cfg, queue.Queue(maxsize=2))
    t1 = time.time()
    try:
        rx2.stop()
        ok2 = True
    except Exception as e:      # noqa: BLE001
        ok2 = False
        print("   未启动 stop 抛异常:", e)
    check("未启动就 stop 不抛异常", ok2)
    check("未启动就 stop 立即返回", time.time() - t1 < 0.5, f"{time.time() - t1:.3f}s")


def run() -> int:
    test_fec()
    test_master()
    test_framing()
    test_camera()
    test_downlink_frames()
    test_downlink_dispatch()
    test_hold_gate()
    test_video_stop()
    print(f"\n{PASS}/{PASS + FAIL} 通过" + ("  ALL OK" if FAIL == 0 else "  FAILED"))
    return 0 if FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(run())
