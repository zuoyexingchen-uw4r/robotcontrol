"""spaa.window — 主窗口：GL 视频纹理 + HUD 叠加 + 快捷键。

渲染路径（为什么这么绕）：
    ffmpeg 解码 → rgb24 内存帧 → glTexSubImage2D 上传 → 全屏 quad 绘制
    → QPainter 在同一块 GL 画布上画 HUD
ffplay 做不到这一点：它独占窗口，叠加层没法跟画面严格对齐。

快捷键补充：0 = 配对二维码，F2 = 设置（IP / 端口 / 槽位）。
"""
from __future__ import annotations

import os
import queue
import sys
import time

from OpenGL import GL as gl
from PyQt5.QtCore import QRectF, Qt, QTimer
from PyQt5.QtGui import QColor, QImage, QPainter
from PyQt5.QtWidgets import QDialog, QMainWindow, QOpenGLWidget

from netstack import ipcfg, pairing
from netstack.ipwatch import IpWatcher

from . import config as cfgmod
from .decoder import VideoDecoder
from .game_state import GameState, MockSource
from .geometry import CameraModel
from .hold_gate import HoldGate
from .hud import SpaaHud
from .qr_dialog import QrDialog
from .rx_aux import AuxLink
from .rx_video import VideoReceiver
from .settings_dialog import SettingsDialog


class SpaaView(QOpenGLWidget):

    def __init__(self, win: "MainWindow"):
        super().__init__(win)
        self.win = win
        self.setMinimumSize(960, 540)
        self.setAttribute(Qt.WA_OpaquePaintEvent, True)
        self._frame: bytes | None = None
        self._seq = -1
        self._tex = 0
        self._tex_wh = (0, 0)
        # v0.9.0：只有新帧到达时才上传纹理。paintGL 以 60fps 触发，但解码只有
        # 30fps，旧实现每次都 glTexSubImage2D 上传 2.76MB → 165MB/s 的无谓拷贝，
        # 是上位机卡顿的主因。这里记住上次上传的帧号，无新帧就复用 GPU 上已有纹理。
        self._uploaded_seq = -1

    # ─────────── GL ───────────

    def initializeGL(self) -> None:
        gl.glDisable(gl.GL_DEPTH_TEST)
        gl.glEnable(gl.GL_TEXTURE_2D)
        self._tex = gl.glGenTextures(1)
        gl.glBindTexture(gl.GL_TEXTURE_2D, self._tex)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_MIN_FILTER, gl.GL_LINEAR)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_MAG_FILTER, gl.GL_LINEAR)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_WRAP_S, gl.GL_CLAMP_TO_EDGE)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_WRAP_T, gl.GL_CLAMP_TO_EDGE)

    def resizeGL(self, w: int, h: int) -> None:
        dpr = self.devicePixelRatioF()
        gl.glViewport(0, 0, int(w * dpr), int(h * dpr))

    def set_frame(self, data: bytes, seq: int) -> None:
        self._frame = data
        self._seq = seq

    def invalidate_texture(self) -> None:
        """解码器换分辨率/重启后调用，强制下一帧重新 glTexImage2D。"""
        self._uploaded_seq = -1
        self._tex_wh = (0, 0)

    def video_rect(self) -> QRectF:
        """保持视频宽高比的居中矩形（letterbox）。宽高取解码器探测到的真实尺寸。"""
        W, H = self.width(), self.height()
        dw, dh = self.win.dec.size()
        dw, dh = float(dw), float(dh)
        if W <= 0 or H <= 0 or dw <= 0 or dh <= 0:
            return QRectF(0, 0, W, H)
        ar = dw / dh
        if W / H > ar:
            h = H
            w = h * ar
        else:
            w = W
            h = w / ar
        return QRectF((W - w) / 2, (H - h) / 2, w, h)

    def paintGL(self) -> None:
        p = QPainter(self)
        p.beginNativePainting()

        gl.glClearColor(0.035, 0.045, 0.055, 1.0)
        gl.glClear(gl.GL_COLOR_BUFFER_BIT)

        w, h = self.win.dec.size()
        # v0.9.0：纹理上传节流。只有「新帧 + 没上传过」才搬 2.76MB 到 GPU；
        # 60fps 重绘的其余帧直接复用已有纹理，CPU/PCIe 带宽砍掉一半。
        upload = self._frame is not None and self._seq != self._uploaded_seq
        if upload and (w <= 0 or h <= 0 or len(self._frame) != w * h * 3):
            # 解码器刚换分辨率/重启，这一帧长度对不上：跳过，别上传错纹理
            upload = False
        if upload:
            # 每帧都要显式开启：上一帧收尾时为了不让 Qt 的字形纹理错绑，关掉了它
            gl.glEnable(gl.GL_TEXTURE_2D)
            gl.glBindTexture(gl.GL_TEXTURE_2D, self._tex)
            if self._tex_wh != (w, h):
                gl.glTexImage2D(gl.GL_TEXTURE_2D, 0, gl.GL_RGB, w, h, 0,
                                gl.GL_RGB, gl.GL_UNSIGNED_BYTE, self._frame)
                self._tex_wh = (w, h)
            else:
                gl.glTexSubImage2D(gl.GL_TEXTURE_2D, 0, 0, 0, w, h,
                                   gl.GL_RGB, gl.GL_UNSIGNED_BYTE, self._frame)
            self._uploaded_seq = self._seq

        # 有纹理就画（包括复用上一帧的），首次上传失败时 _tex_wh 仍为 (0,0) 不画
        if self._tex_wh == (w, h) and w > 0 and h > 0:
            gl.glEnable(gl.GL_TEXTURE_2D)
            gl.glBindTexture(gl.GL_TEXTURE_2D, self._tex)
            r = self.video_rect()
            W = max(1, self.width())
            H = max(1, self.height())
            x0, x1 = r.left() / W, r.right() / W
            y0, y1 = r.top() / H, r.bottom() / H

            gl.glMatrixMode(gl.GL_PROJECTION)
            gl.glLoadIdentity()
            gl.glOrtho(0.0, 1.0, 1.0, 0.0, -1.0, 1.0)   # y 向下，和窗口坐标一致
            gl.glMatrixMode(gl.GL_MODELVIEW)
            gl.glLoadIdentity()
            gl.glColor4f(1.0, 1.0, 1.0, 1.0)

            gl.glBegin(gl.GL_QUADS)
            # 屏幕顶部顶点取 v=0，画面才是正的：
            # glTexImage2D 的第一个像素对应纹理坐标 (0,0)（OpenGL 视它在底部），
            # 所以 v=0 是图像的**第一行**。这里若写成 v=1，整幅画面会上下颠倒。
            gl.glTexCoord2f(0.0, 0.0); gl.glVertex2f(x0, y0)
            gl.glTexCoord2f(1.0, 0.0); gl.glVertex2f(x1, y0)
            gl.glTexCoord2f(1.0, 1.0); gl.glVertex2f(x1, y1)
            gl.glTexCoord2f(0.0, 1.0); gl.glVertex2f(x0, y1)
            gl.glEnd()

        # 必须复位：QPainter 随后画 HUD 时，Qt 会给字形缓存绑自己的纹理。
        # 留着我们的视频纹理绑定 + GL_TEXTURE_2D 启用，字形就会采样错纹理，
        # 中文整片变方块（英文/数字因为走另一条路径不受影响）。
        gl.glBindTexture(gl.GL_TEXTURE_2D, 0)
        gl.glDisable(gl.GL_TEXTURE_2D)
        gl.glPixelStorei(gl.GL_UNPACK_ALIGNMENT, 4)

        p.endNativePainting()
        self.win.hud.paint(p, self.width(), self.height())
        p.end()


class MainWindow(QMainWindow):

    APP_VERSION = "0.9.3"   # 上位机版本（本次仅改上位机，APK 仍 0.9.2）

    def __init__(self, cfg: dict | None = None):
        super().__init__()
        self.cfg = cfg or cfgmod.load()
        self.setWindowTitle(f"狼牙视觉 · 图传上位机  v{self.APP_VERSION}")
        self.resize(1600, 900)
        self.setMinimumSize(1100, 620)

        self.rx_q: "queue.Queue[tuple[bytes, float]]" = queue.Queue(maxsize=2)
        self.rx = VideoReceiver(self.cfg, self.rx_q)
        self.dec = VideoDecoder(self.cfg, self.rx_q)
        self.aux = AuxLink(self.cfg)
        self.aux.on_log = self._aux_log      # 断连/绑定失败要能被看见，别静默吞掉
        # 分辨率由解码器从码流里探测，先按兜底值建模型；探测出真值后 _tick 里重建
        self._frame_size = self.dec.size()
        self.cam = CameraModel(self.cfg, self._frame_size[0], self._frame_size[1])
        self.hud = SpaaHud(self.cfg, self.cam)

        self.view = SpaaView(self)
        self.setCentralWidget(self.view)
        self.view.setFocusPolicy(Qt.StrongFocus)

        self._last_seq = -1
        self._last_frame_t = 0.0
        self._ammo = int(self.cfg["match"]["ammo_start"])
        self._refill = 0
        self._fullscreen = False
        self._shot_n = 0

        # 赛事状态：默认只接真实数据流，不弹随机演示事件（"命中高地靶"之类）。
        # 需要验证界面时把 ~/.spaa/config.json 的 mock_events 设为 true。
        self.game = GameState()
        self.mock = MockSource(self.game) if self.cfg.get("mock_events", False) else None
        self.toasts: list[tuple[str, str, str, float]] = []
        # 长按确认门槛：纯逻辑状态机（可单测），按下/松开/进度/到点都在它里面。
        # 重启与断电都是不可逆动作，阈值来自 cfg["hold"]，默认 3000ms。
        self.hold = HoldGate(self.cfg.get("hold", {}))
        self._aim_mode = "aim_manual"
        self._gear = False

        # IP 漂移监视：WiFi 重连 / VPN(Watt Toolkit、Radmin) 抢占默认路由后，
        # 手机还在往旧 IP 发 UDP → 数据流静默中断。变化立刻弹提示重扫码。
        self.ipwatch = IpWatcher()
        self.ipwatch.start()
        self._ip_notice = ""

        self.rx.start()
        self.dec.start()
        self.aux.start()

        self.timer = QTimer(self)
        self.timer.timeout.connect(self._tick)
        self.timer.start(16)
        self._t0 = time.time()

    # ─────────── 主循环 ───────────

    def _tick(self) -> None:
        # IP 漂移 → 立刻提示（手机需重新扫码，否则继续往旧 IP 发）
        changed, new_ip = self.ipwatch.poll()
        if changed:
            self._ip_notice = new_ip
            self._toast("IP 已变更", f"电脑现在是 {new_ip}，请按 0 重新扫码", "warn")

        self.dec.maybe_fallback()
        frame, seq = self.dec.latest()
        if seq != self._last_seq and frame:
            self._last_seq = seq
            self.view.set_frame(frame, seq)
            self._last_frame_t = time.time()

        frame_ready = bool(frame) and (time.time() - self._last_frame_t < 1.5)

        # 码流探测到真实分辨率后，重建相机模型与 HUD（测距环、准星都按它算）
        sz = self.dec.size()
        if sz != self._frame_size:
            self._frame_size = sz
            self.cfg["decode_w"], self.cfg["decode_h"] = sz
            self.cam = CameraModel(self.cfg, sz[0], sz[1])
            self.hud = SpaaHud(self.cfg, self.cam)
            self.view.invalidate_texture()   # 新分辨率必须重新 glTexImage2D

        aux = self.aux.snapshot()
        master = aux.get("master")

        now = time.time()
        # 赛事事件 → toast（仅开启 mock_events 时才产生随机演示事件）
        if self.mock is not None:
            for ev in self.mock.poll():
                self.toasts.append((ev.text, ev.detail, ev.tone, now))
        self.toasts = [t for t in self.toasts if now - t[3] < 3.8][-8:]

        # 长按：进度交给 HUD 画，走满就执行（HoldGate 保证只触发一次）
        hold_prog = self.hold.progress(now)
        for act in self.hold.take_due(now):
            self._execute(act)

        state = {
            "frame_ready": frame_ready,
            "local_ip": self.ipwatch.ip,
            "ip_notice": bool(self._ip_notice),
            "vrect": self.view.video_rect(),
            "stats_video": self.rx.snapshot(),
            "stats_dec": self.dec.stats(),
            "dec_fps": self.dec.dec_fps,
            "master": master,
            "master_age": aux["master_age"],
            "master_lost": aux["master_lost"],
            "points": aux["points"],
            "points_age": aux["points_age"],
            "vision": aux["vision"],
            "vision_age": aux["vision_age"],
            "ammo": self._ammo,
            "refill": self._refill,
            "rec_seconds": self.rx.record_seconds() if self.rx.recording else 0,
            "game": self.game,
            "toasts": self.toasts,
            "aim_mode": self._aim_mode,
            "hold": hold_prog,
        }
        self.hud.update(state)
        self.view.update()

    # ─────────── 交互 ───────────

    def _action_for_key(self, num: int) -> str | None:
        for act, v in self.cfg.get("keys", {}).items():
            if int(v) == num:
                return act
        return None

    def keyPressEvent(self, e) -> None:
        if e.isAutoRepeat():
            return
        k = e.key()

        # 武器栏：3~9
        for n in range(3, 10):
            if k == getattr(Qt, f"Key_{n}"):
                act = self._action_for_key(n)
                if act:
                    if act == "restart":
                        self.hold.press("restart", time.time())   # 长按 3s 才发
                    else:
                        self._do_action(act)
                return

        # J 长按断电（不写进武器栏，但按下要能看到进度）
        if k == Qt.Key_J:
            self.hold.press("power_off", time.time())
            return

        # 0 = 配对二维码，F2 = 设置（IP/端口/槽位）
        if k == Qt.Key_0:
            self._show_pairing()
            return
        if k == Qt.Key_F2:
            self._open_settings()
            return

        if k == Qt.Key_F11:
            self._toggle_fullscreen()
        elif k == Qt.Key_Escape and self._fullscreen:
            self._toggle_fullscreen()
        elif k == Qt.Key_R:
            self._toggle_record()
        elif k == Qt.Key_P:
            self._screenshot()
        elif k == Qt.Key_K:
            self.rx.request_idr()
        elif k == Qt.Key_O:
            self.cfg["ui"]["show_rings"] = not self.cfg["ui"].get("show_rings", True)
            cfgmod.save(self.cfg)
        elif k == Qt.Key_Q:
            self.close()
        else:
            super().keyPressEvent(e)

    def keyReleaseEvent(self, e) -> None:
        if e.isAutoRepeat():
            return
        k = e.key()
        if k == Qt.Key_J:
            self.hold.release("power_off")
        for n in range(3, 10):
            if k == getattr(Qt, f"Key_{n}") and self._action_for_key(n) == "restart":
                self.hold.release("restart")
        super().keyReleaseEvent(e)

    def _do_action(self, act: str) -> None:
        names = {
            "aim_manual": "手动瞄准", "auto_high": "自动高地靶",
            "auto_base": "自动基地靶", "auto_move": "自动移动靶",
        }
        if act in names:
            self._aim_mode = act
            self._toast(f"瞄准模式：{names[act]}", "", "info")
        elif act == "reload":
            self._ammo = min(24, self._ammo + 8)
            # 主控下行 cmd bit2（脉冲）：弹药计数只是本地规则计数，
            # 真正的"装填"动作由主控执行，必须真下发，否则界面在骗人。
            ok = self.aux.send_reload()
            self._toast("装填弹药", "+8" if ok else "指令未下发", "good" if ok else "bad")
        elif act == "gear":
            self._gear = not self._gear
            # 主控下行 cmd bit3（放下）/ bit4（收起），两位互斥
            ok = self.aux.send_gear(self._gear)
            self._toast(
                "起落架放下" if self._gear else "起落架收起",
                "" if ok else "指令未下发",
                "info" if ok else "bad",
            )

    def _execute(self, act: str) -> None:
        """长按走满后执行。两个都不可逆：门槛只在长按，**不做单按触发**。"""
        if act == "restart":
            ok = self.aux.send_restart()      # 主控下行 cmd bit5
            self._toast("重启电控已下发" if ok else "重启指令未下发", "", "bad")
        elif act == "power_off":
            ok = self.aux.send_power_off()    # 主控下行 cmd bit6
            self._toast("车辆电源已断开" if ok else "断电指令未下发", "", "bad")

    def _toast(self, text: str, detail: str = "", tone: str = "info") -> None:
        self.toasts.append((text, detail, tone, time.time()))
        self.toasts = self.toasts[-8:]

    def _aux_log(self, line: str) -> None:
        """非图传链路日志（收包线程回调）：终端可见 + 异常转 toast。"""
        print(f"[net] {line}", file=sys.stderr)
        low = line.lower()
        if any(k in low for k in ("失败", "错误", "断开", "占用", "err")):
            self._toast("链路异常", line.split(" ", 1)[-1][:40], "bad")

    # ─────────── 配网 / 配对 ───────────

    def _pairing_ip(self) -> str:
        """二维码里写哪个 IP：必须写电脑"此刻真实可达"的地址，否则手机推流发到空气。

        历史 bug：默认 ip_mode=RR1 会把赛事静态 IP 192.168.1.13 写进二维码，
        但调试时电脑根本没配这个地址 → 手机照着填 → 图传包全丢 → 电脑黑屏，
        而手机本地预览（视觉第二路 YUV，不走网络）照样有画面，极具迷惑性。

        现在按"真实可达"优先：
        1. 显式选了网卡 → 用那块网卡的实际 IP；
        2. 赛事静态 IP 确实配在本机某块网卡上（比赛现场）→ 用它，稳定；
        3. 否则（调试场景）→ 用默认路由出口 IP，这才是手机能连到的地址。
        """
        name = str(self.cfg.get("adapter", "") or "")
        if name:
            ip = ipcfg.adapter_ip(name)
            if ip:
                return ip

        mode_ip = (ipcfg.MODES.get(str(self.cfg.get("ip_mode", "RR1"))) or {}).get("ip")
        if mode_ip:
            try:
                local_ips = {a["ipv4"] for a in ipcfg.list_adapters() if a.get("ipv4")}
            except Exception:
                local_ips = set()
            if mode_ip in local_ips:
                return mode_ip  # 比赛现场真的配了这个静态 IP

        hint = ipcfg.local_ip_hint()
        if hint and hint != "127.0.0.1":
            return hint
        return mode_ip or hint

    def _show_pairing(self) -> None:
        p = pairing.payload(self.cfg, self._pairing_ip())
        self._toast("配对二维码", f"{p['ip']}:{p['port']} · {p['slot']}", "info")
        QrDialog(p, self).exec_()

    def _open_settings(self) -> None:
        old_net = (self.cfg.get("net_udp"), self.cfg.get("net_tcp"))
        dlg = SettingsDialog(self.cfg, self)
        if dlg.exec_() != QDialog.Accepted:
            return
        cfgmod.save(self.cfg)
        if (self.cfg.get("net_udp"), self.cfg.get("net_tcp")) != old_net:
            # 端口变了只能重开监听；图传同理，提示用户重启程序
            self.aux.stop()
            self.aux = AuxLink(self.cfg)
            self.aux.on_log = self._aux_log
            self.aux.start()
            self._toast("端口已更新", "非图传流已重启，图传端口请重启程序", "info")
        else:
            self._toast("设置已保存", "", "good")

    def _toggle_fullscreen(self) -> None:
        if self._fullscreen:
            self.showNormal()
        else:
            self.showFullScreen()
        self._fullscreen = not self._fullscreen

    def _toggle_record(self) -> None:
        if self.rx.recording:
            path = self.rx.stop_record()
            print(f"[rec] 已保存 {path}（{self.rx.rec_bytes / 1e6:.1f} MB）")
            return
        ext = "h265" if self.cfg.get("codec") == "hevc" else "h264"
        name = time.strftime("record_%Y%m%d-%H%M%S.") + ext
        path = os.path.join(os.getcwd(), name)
        self.rx.start_record(path)
        print(f"[rec] 开始录制 → {path}")

    def _screenshot(self) -> None:
        self._shot_n += 1
        name = time.strftime("shot_%Y%m%d-%H%M%S_") + f"{self._shot_n:02d}.png"
        path = os.path.join(os.getcwd(), name)
        img = self.view.grabFramebuffer()
        if img.save(path):
            print(f"[shot] {path}")

    def closeEvent(self, e) -> None:
        self.timer.stop()
        self.ipwatch.stop()
        self.rx.stop()
        self.dec.stop()
        self.aux.stop()
        if self.rx.recording:
            self.rx.stop_record()
        super().closeEvent(e)
