"""spaa.rx_video — GameStream 图传接收（UDP + RS-FEC）。

与手机端 `video/GameStreamSender.kt` 的 wire format 逐字节对齐：

    UDP 包 = [RTP 12B][reserved 4B][NV_VIDEO_PACKET 16B][payload <= 1008B]

解析要点（都是踩过的坑，别改）：
- NV 头从偏移 **16** 读；偏移 12 是 reserved，误读会把 streamPacketIndex
  当成 frameIndex，每包都变 → 永远凑不齐分片。
- fecInfo 的 pktIdx 是**块内**分片序号（0..k-1 数据，k..k+m-1 校验）。
- 短帧头在「重建出的数据流」头部，不是 UDP 包头部；SOF 包丢了也能靠 FEC 恢复后读。
- 已输出过的帧，迟到包必须丢弃，否则会重组出幽灵帧重复输出。

本模块只负责「收包 → 组帧 → 得到 Annex-B 帧」，解码交给 decoder.py。
"""
from __future__ import annotations

import queue
import socket
import struct
import sys
import threading
import time

from .fec import rs_erasures_decode

RTP_HDR = struct.Struct(">BBHII")            # 12B
NV_HDR = struct.Struct(">IIBBBBi")           # 16B
PAYLOAD_BLOCK = 1008

# 热路径用的最小 Struct：只解需要的字段（见 _on_packet 注释）
_U16 = struct.Struct(">H")                   # RTP sequenceNumber @2
_U32 = struct.Struct(">I")                   # RTP timestamp @4 / frameIndex @20 / fecInfo @28
_U16_LE = struct.Struct("<H")                # 短帧头：frameProcessingLatency @1、lastPayloadLen @4

FLAG_PIC_DATA = 0x01
FLAG_EOF = 0x02
FLAG_SOF = 0x04


class VideoReceiver:
    """收包线程 + 关键帧请求线程；组好的帧进 out_q。"""

    def __init__(self, cfg: dict, out_q: "queue.Queue[tuple[bytes, float]]"):
        self.cfg = cfg
        self.out_q = out_q
        self.running = False
        self._sock: socket.socket | None = None
        self._ctrl_srv: socket.socket | None = None
        # 关键帧请求实际走 **UDP 回发视频源地址**（与手机端实现对齐，见 §关键帧请求）
        self._ctrl_udp: socket.socket | None = None
        self._peer: tuple[str, int] | None = None
        self._ctrl_clients: list[socket.socket] = []
        self._ctrl_lock = threading.Lock()
        self._need_idr = threading.Event()
        self._thread: threading.Thread | None = None
        self._ctrl_thread: threading.Thread | None = None
        self._ctrl_accept_thread: threading.Thread | None = None
        # 录制文件句柄在 rx 线程写、Qt 主线程启停：用锁保护，避免
        # "主线程 close 后 rx 线程还在 write" 抛 ValueError 打死接收线程。
        self._rec_lock = threading.Lock()

        # ── 统计（每秒刷新，界面直接读）──
        self.stat = {
            "rx_fps": 0.0, "kbps": 0.0, "out": 0, "rs": 0, "timeout": 0,
            "gap": 0, "gap_pkts": 0, "buf": 0, "applat_ms": 0.0,
            "idr_periodic": 0, "idr_demand": 0, "real_fps": 0.0,
            "last_frame_t": 0.0, "connected": False, "ctrl_connected": False,
        }
        self._lock = threading.Lock()

        # 组帧状态
        self._frames_buf: dict[tuple[int, int], dict] = {}
        self._emitted: dict[int, bool] = {}
        self._max_frame_seen = -1
        self._last_seq = -1
        self._last_cleanup = time.time()

        # 按秒累计
        self._acc_frames = 0
        self._acc_bytes = 0
        self._acc_applat = 0
        self._acc_applat_n = 0
        self._acc_gap = 0
        self._acc_gap_pkts = 0
        self._acc_rs = 0
        self._acc_timeout = 0
        self._t0 = time.time()

        self._ts_hist: list[int] = []
        self._last_ts = None
        self._last_fi_for_ts = None
        self._first_pkt = False
        self._t_start = time.time()
        self._wait_logged = False

        # 录制（存原始 Annex-B，比转 RGB 小一个数量级）
        self._rec_fp = None
        self._rec_path = ""
        self._rec_t0 = 0.0
        self.rec_bytes = 0

    # ─────────── 生命周期 ───────────

    def start(self) -> None:
        if self.running:
            return
        self.running = True
        self._thread = threading.Thread(target=self._run, name="video-rx", daemon=True)
        self._thread.start()
        self._ctrl_thread = threading.Thread(target=self._ctrl_loop, name="video-ctrl", daemon=True)
        self._ctrl_thread.start()
        self._ctrl_accept_thread = threading.Thread(
            target=self._ctrl_accept_loop, name="video-ctrl-tcp", daemon=True)
        self._ctrl_accept_thread.start()

    def stop(self) -> None:
        """优雅停机：置位 → 唤醒等待 → 关 socket，任何一步都不能少。

        老实现只把 running 置 False：
        * 收包线程卡在 `recvfrom` 上要等满 0.5s 的 settimeout 才回来；
        * 关键帧线程卡在 `_need_idr.wait(timeout=2.0)` 上要等满 2s；
        * 关窗口时 Qt 主线程在这两处合计能堵上两秒多，用户感觉是"点了关闭卡死"。
        现在直接把 event 置位、并把三个 socket 关掉，recvfrom/accept 立即抛错返回。
        """
        self.running = False
        self._need_idr.set()          # 唤醒 _ctrl_loop 里的 wait()
        for s in (self._sock, self._ctrl_srv, self._ctrl_udp):
            try:
                if s is not None:
                    s.close()
            except OSError:
                pass
        self._sock = None
        self._ctrl_srv = None
        self._ctrl_udp = None
        with self._ctrl_lock:
            for cs in self._ctrl_clients:
                try:
                    cs.close()
                except OSError:
                    pass
            self._ctrl_clients.clear()
        # 线程都是 daemon，但等一小会儿让它们自己收尾，避免日志交错
        for t in (self._thread, self._ctrl_thread, self._ctrl_accept_thread):
            if t is not None and t.is_alive():
                t.join(timeout=0.3)

    def request_idr(self) -> None:
        """置位关键帧请求（限流在 ctrl 线程里做）。"""
        self._need_idr.set()

    # ─────────── UDP 收包 ───────────

    def _run(self) -> None:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        # 一帧就是 ~100KB 的突发，Windows 默认 64KB 内核缓冲装不下 → 直接丢包。
        # 大缓冲不增加延迟：收到就消费，只是不让内核丢。
        try:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 << 20)
        except OSError:
            pass
        s.settimeout(0.5)
        try:
            s.bind(("0.0.0.0", self.cfg["video_port"]))
        except OSError as e:
            print(f"[video] UDP {self.cfg['video_port']} 绑定失败：{e}", file=sys.stderr)
            return
        self._sock = s
        print(f"[video] UDP {self.cfg['video_port']} 监听中", file=sys.stderr)

        try:
            while self.running:
                try:
                    pkt, _addr = s.recvfrom(65535)
                except socket.timeout:
                    if (not self._first_pkt and not self._wait_logged
                            and time.time() - self._t_start > 3.0):
                        self._wait_logged = True
                        print(f"[video] 还没收到视频包：确认手机图传端口 = {self.cfg['video_port']}，"
                              f"且推流已启动（手机日志应有「推流中」）", file=sys.stderr)
                    self._flush_stats()
                    continue
                except OSError as e:
                    if self.running:
                        print(f"[video] recv 中断：{e}", file=sys.stderr)
                    break
                self._peer = _addr          # 关键帧请求要发回这个源地址
                self._on_packet(pkt)
                self._flush_stats()
        finally:
            try:
                s.close()
            except OSError:
                pass

    def _on_packet(self, pkt: bytes) -> None:
        if len(pkt) < 32:
            return
        if not self._first_pkt:
            self._first_pkt = True
            print(f"[video] 首包到达 {len(pkt)}B", file=sys.stderr)
        # 热路径：每秒 ~1000 个包。只解析真正要用的字段（原来用 5/7 元组整包解包，
        # 其中 payloadType/ssrc/flags/extraFlags/mff 全被丢掉），并预编译 Struct。
        if (pkt[0] & 0xC0) != 0x80:
            return
        seq = _U16.unpack_from(pkt, 2)[0]
        ts = _U32.unpack_from(pkt, 4)[0]
        frame_index = _U32.unpack_from(pkt, 20)[0]
        multi_fec_blocks = pkt[27]
        fec_info = _U32.unpack_from(pkt, 28)[0]
        payload = pkt[32:]

        last_seq = self._last_seq
        if last_seq >= 0 and seq != (last_seq + 1) & 0xFFFF:
            self._acc_gap += 1
            self._acc_gap_pkts += (seq - last_seq - 1) & 0xFFFF
        self._last_seq = seq
        self.stat["connected"] = True

        # 真实采集帧率：用 RTP ts（90kHz）帧间隔中位数反推
        if frame_index != self._last_fi_for_ts:
            last_ts = self._last_ts
            if last_ts is not None:
                d = (ts - last_ts) & 0xFFFFFFFF
                if 0 < d < 90000:
                    hist = self._ts_hist
                    hist.append(d)
                    if len(hist) > 40:
                        hist.pop(0)
            self._last_ts = ts
            self._last_fi_for_ts = frame_index

        pkt_idx = (fec_info >> 12) & 0x3FF
        k = (fec_info >> 22) & 0x3FF
        block_num = (multi_fec_blocks >> 4) & 0x3
        nblocks = ((multi_fec_blocks >> 6) & 0x3) + 1
        if k <= 0 or k > 255:
            return
        # pkt_idx 是 10bit(0..1023)，但 FEC 用 Cauchy 矩阵约束 k+m<=255，
        # 异常/损坏包若带来 pkt_idx>=255，rs_erasures_decode 里 GF_LOG[a]
        # 会越界抛 IndexError 打死 rx 线程 → 图传永久停死。
        if pkt_idx >= 255:
            return

        # 推流重启（frameIndex 回退）→ 全量重置，否则新流会被当成幽灵帧丢掉
        max_seen = self._max_frame_seen
        if max_seen >= 0 and frame_index < max_seen - 500:
            self._frames_buf.clear()
            self._emitted.clear()
            self._last_seq = -1
            self._need_idr.set()
            max_seen = frame_index
        if frame_index > max_seen:
            max_seen = frame_index
        self._max_frame_seen = max_seen

        if frame_index in self._emitted:
            return

        # 关键优化：原来用 dict.setdefault(key, {...})，默认值会被**无条件求值**，
        # 等于每个包都白白构造一个 dict-of-dict + time.time()（~1000/s）。
        key = (frame_index, block_num)
        fb = self._frames_buf.get(key)
        if fb is None:
            fb = {"shards": {}, "k": k, "nblocks": nblocks, "t0": time.time()}
            self._frames_buf[key] = fb
        else:
            fb["k"] = k
            fb["nblocks"] = nblocks
        fb["shards"].setdefault(pkt_idx, payload)

        if "data" not in fb:
            data = self._block_complete(fb)
            if data is not None:
                fb["data"], used_rs = data
                if used_rs:
                    self._acc_rs += 1
                self._try_emit(frame_index)

    def _block_complete(self, fb: dict):
        shards = fb["shards"]
        k = fb["k"]
        if not k or len(shards) < k:
            return None
        # 一遍扫出缺的数据片（原来 any(...) 之后 rs_erasures_decode 内再扫一遍）。
        # 注意不能只看 len(shards)==k：字典里可能装的是校验片（索引 k..k+m-1），
        # 数据片仍然缺——那样直接 join 会 KeyError。
        missing = [i for i in range(k) if i not in shards]
        if not missing:
            return b"".join([shards[i] for i in range(k)]), False
        recovered = rs_erasures_decode(shards, k)
        if not recovered:
            return None
        shards.update(recovered)
        return b"".join([shards[i] for i in range(k)]), True

    def _try_emit(self, frame_index: int) -> None:
        # 只在**本帧**的块里找（原来每次遍历整个 _frames_buf 再按 fi 过滤）
        buf = self._frames_buf
        blocks = [b for (fi, b) in buf
                  if fi == frame_index and "data" in buf[(fi, b)]]
        if not blocks:
            return
        nblocks = max(buf[(frame_index, b)]["nblocks"] for b in blocks)
        if len(blocks) < nblocks:
            return
        stream = b"".join(buf[(frame_index, b)]["data"] for b in range(nblocks))
        if len(stream) < 8:
            return
        last_len = _U16_LE.unpack_from(stream, 4)[0]
        total_k = sum(buf[(frame_index, b)]["k"] for b in range(nblocks))
        end = (total_k - 1) * PAYLOAD_BLOCK + last_len
        # 截尾长度被损坏时 end 可能超出实际 stream（Python 切片静默截断 → 送半帧
        # 给解码器造成花屏），或 <=8（空帧）。两种都直接丢弃并请求 IDR。
        if end <= 8 or end > len(stream):
            self._acc_timeout += 1
            self._need_idr.set()
            for b in range(nblocks):
                self._frames_buf.pop((frame_index, b), None)
            self._emitted[frame_index] = True
            return
        frame = stream[8:end]

        if frame:
            self._acc_applat += _U16_LE.unpack_from(stream, 1)[0]
            self._acc_applat_n += 1
            self._acc_frames += 1
            self._acc_bytes += len(frame)
            self.stat["last_frame_t"] = time.time()
            self._push_frame(frame)
            self._tap_record(frame)

        for b in range(nblocks):
            self._frames_buf.pop((frame_index, b), None)
        self._emitted[frame_index] = True
        if len(self._emitted) > 512:
            for old in sorted(self._emitted)[:256]:
                self._emitted.pop(old, None)

        # 清理超时未凑齐的帧：缺的分片永远等不到，若它是 IDR 就要立刻补一个
        now = time.time()
        if now - self._last_cleanup >= 0.5:
            self._last_cleanup = now
            for key in list(self._frames_buf.keys()):
                if now - self._frames_buf[key].get("t0", now) > 1.0:
                    self._frames_buf.pop(key, None)
                    self._acc_timeout += 1
                    self._need_idr.set()
            if len(self._frames_buf) > 256:
                for key in list(self._frames_buf.keys())[:64]:
                    self._frames_buf.pop(key, None)
                    self._acc_timeout += 1

    def _push_frame(self, frame: bytes) -> None:
        """只留最新两帧：解码端慢的时候，旧帧到屏幕上也已经过期。"""
        q = self.out_q
        while q.full():
            try:
                q.get_nowait()
            except queue.Empty:
                break
        try:
            q.put_nowait((frame, time.time()))
        except queue.Full:
            pass

    # ─────────── 录制 ───────────

    def start_record(self, path: str) -> str:
        try:
            fp = open(path, "wb")
        except (OSError, ValueError) as e:
            print(f"[record] 无法创建录制文件：{e}", file=sys.stderr)
            return ""
        self.stop_record()
        with self._rec_lock:
            self._rec_fp = fp
        self._rec_path = path
        self._rec_t0 = time.time()
        self.rec_bytes = 0
        return path

    def stop_record(self) -> str:
        # 取句柄与置空在同一把锁内，rx 线程的 write 也在锁内 → 不会出现
        # 取到旧 fp 后被 close 的情形。
        with self._rec_lock:
            fp, self._rec_fp = self._rec_fp, None
        if fp:
            try:
                fp.close()
            except OSError:
                pass
        return self._rec_path

    @property
    def recording(self) -> bool:
        return self._rec_fp is not None

    def record_seconds(self) -> float:
        return time.time() - self._rec_t0 if self._rec_t0 else 0.0

    def _tap_record(self, frame: bytes) -> None:
        # 锁内取句柄并写入：与 stop_record 的 close 互斥。
        with self._rec_lock:
            fp = self._rec_fp
            if not fp:
                return
            try:
                fp.write(frame)
                self.rec_bytes += len(frame)
            except (OSError, ValueError):
                self._rec_fp = None
                try:
                    fp.close()
                except OSError:
                    pass

    # ─────────── 统计 ───────────

    def _flush_stats(self) -> None:
        now = time.time()
        dt = now - self._t0
        if dt < 1.0:
            return
        with self._lock:
            self.stat["rx_fps"] = self._acc_frames / dt
            self.stat["kbps"] = self._acc_bytes * 8 / 1000.0 / dt
            self.stat["out"] = self._acc_frames
            self.stat["rs"] = self._acc_rs
            self.stat["timeout"] = self._acc_timeout
            self.stat["gap"] = self._acc_gap
            self.stat["gap_pkts"] = self._acc_gap_pkts
            self.stat["buf"] = len(self._frames_buf)
            if self._acc_applat_n:
                self.stat["applat_ms"] = self._acc_applat / self._acc_applat_n / 10.0
            if len(self._ts_hist) >= 10:
                med = sorted(self._ts_hist)[len(self._ts_hist) // 2]
                if 0 < med < 450:        # 旧 APK 的 ts 单位 bug：×1000 修正
                    med *= 1000
                self.stat["real_fps"] = 90000.0 / med if med > 0 else 0.0
            if self._acc_gap_pkts >= 20:
                self._need_idr.set()
        self._acc_frames = self._acc_bytes = 0
        self._acc_rs = self._acc_timeout = 0
        self._acc_gap = self._acc_gap_pkts = 0
        self._acc_applat = self._acc_applat_n = 0
        self._t0 = now

    def snapshot(self) -> dict:
        with self._lock:
            s = dict(self.stat)
        # 2 秒没新帧 = 断流
        s["connected"] = bool(s["last_frame_t"]) and \
            (time.time() - s["last_frame_t"] < 2.0)
        s["idr_periodic"] = self.stat["idr_periodic"]
        s["idr_demand"] = self.stat["idr_demand"]
        return s

    # ─────────── 关键帧请求（与手机端对齐：UDP 回发视频源地址）───────────
    #
    # ⚠️ 协议对齐（2026-12 核对后修正）：
    #
    # 手机端 `video/GameStreamSender.kt` 的关键帧请求接收方式是
    #   **在视频 socket 上 `socket.receive()`**，只认 4 字节大端 `00 00 03 01`
    #   （`SS_RFI_REQUEST`），注释写明"上位机把请求发回本 socket 的源地址，
    #   手机不需要监听任何端口"。`CameraStreamer.Config.controlPort` 也已经被标成
    #   `@Deprecated("图传控制已改为 UDP 回发视频源地址")`。
    #
    # 而本文件老实现是**在 TCP 47000 上监听**，等手机来连、连上之后才发 4 字节——
    # 手机端根本没有 TCP 客户端，所以这条链路永远等不到连接，`request_idr()`（K 键、
    # 丢包后自动补帧）在真机上 100% 无效，只是界面上看不出来。
    #
    # 现在以 UDP 为主路径：从本机一个临时 UDP 端口把 `00 00 03 01` 发给最近一次
    # 收到视频包的源地址（= 手机视频 socket），手机 `runRxLoop` 立刻回一个 IDR。
    # TCP 监听**保留**为兼容通道：Moonlight/Sunshine 风格的客户端确实会主动连
    # TCP 找关键帧请求，连着的时候照旧往那条连接上发 4 字节。

    IDR_REQUEST = struct.pack(">I", 0x0301)     # SS_RFI_REQUEST
    IDR_MIN_INTERVAL_S = 0.3                    # IDR 太密会挤掉 P 帧预算
    IDR_KEEPALIVE_S = 2.0                       # 无请求也每 2s 兜底要一个

    def _ctrl_accept_loop(self) -> None:
        """可选的 TCP 兼容通道（手机端不连，Moonlight 风格客户端会连）。"""
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            srv.bind(("0.0.0.0", self.cfg["ctrl_port"]))
            srv.listen(1)
            srv.settimeout(1.0)
            self._ctrl_srv = srv
        except OSError as e:
            # 端口被占不算错误：UDP 主路径照样工作
            print(f"[ctrl] TCP {self.cfg['ctrl_port']} 未监听（UDP 关键帧请求仍生效）：{e}",
                  file=sys.stderr)
            return
        while self.running:
            try:
                cs, _addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            cs.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            with self._ctrl_lock:
                self._ctrl_clients.append(cs)
            self.stat["ctrl_connected"] = True
            print(f"[ctrl] TCP 关键帧通道接入 {_addr[0]}:{_addr[1]}", file=sys.stderr)
        with self._ctrl_lock:
            self.stat["ctrl_connected"] = False

    def _send_idr_request(self) -> None:
        """向手机视频 socket（UDP）+ 任何 TCP 兼容客户端请求一个 IDR。"""
        if self._ctrl_udp is None:
            try:
                self._ctrl_udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            except OSError:
                return
        peer = self._peer
        if peer is not None:
            try:
                self._ctrl_udp.sendto(self.IDR_REQUEST, peer)
            except OSError:
                pass
        with self._ctrl_lock:
            dead = []
            for cs in self._ctrl_clients:
                try:
                    cs.sendall(self.IDR_REQUEST)
                except OSError:
                    dead.append(cs)
            for cs in dead:
                self._ctrl_clients.remove(cs)
                try:
                    cs.close()
                except OSError:
                    pass
            if not self._ctrl_clients:
                self.stat["ctrl_connected"] = False

    def _ctrl_loop(self) -> None:
        last_kf = 0.0
        while self.running:
            # 周期兜底 IDR_KEEPALIVE_S；被事件唤醒则立即发
            self._need_idr.wait(timeout=self.IDR_KEEPALIVE_S)
            if not self.running:
                break
            demand = self._need_idr.is_set()
            now = time.time()
            if now - last_kf < self.IDR_MIN_INTERVAL_S:
                # 限流：IDR 太密会挤掉 P 帧预算，宁可合并这一次请求。
                # 用可被 stop() 打断的小步 sleep：否则关窗口时最坏要等满 0.3s。
                end = last_kf + self.IDR_MIN_INTERVAL_S
                while self.running and time.time() < end:
                    time.sleep(min(0.05, max(0.0, end - time.time())))
                if not self.running:
                    break
                continue
            self._send_idr_request()
            self._need_idr.clear()
            last_kf = time.time()
            with self._lock:
                key = "idr_demand" if demand else "idr_periodic"
                self.stat[key] += 1
