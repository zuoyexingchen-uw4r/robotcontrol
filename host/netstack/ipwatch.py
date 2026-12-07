"""ipwatch — 监视本机"对手机可见 IP"变化，根治虚拟网卡/IP 漂移导致的数据流中断。

问题背景：
  手机 App 里的目标 IP 是扫码时写死的。电脑 DHCP 续租 / WiFi 重连 /
  Watt Toolkit、Radmin VPN 等装虚拟网卡后，IP 会变或默认路由会切到 VPN，
  手机继续往旧 IP 发 UDP → 电脑收不到，且没有任何提示（极具迷惑性）。

本模块：
  - effective_ip(): 返回当前"真实可达"出口 IP，排除 VPN / 169.254 链路本地地址
  - IpWatcher: 周期采样，IP 变化时通过回调通知上层弹提示

用法（上位机 _tick 里）:
    self.ipwatch = IpWatcher(on_change=self._on_ip_changed)
    self.ipwatch.start()
    ...
    self.ipwatch.poll()   # 主线程每帧调一次，非阻塞
"""
from __future__ import annotations

import ipaddress
import socket
import threading
import time


def _is_lan_ip(text: str) -> bool:
    """是否是可作为手机热点的局域网 IP（排除回环/APIPA/VPN 保留段）。"""
    try:
        ip = ipaddress.ip_address(text)
    except ValueError:
        return False
    if ip.is_loopback or ip.is_link_local:      # 127.* / 169.254.*
        return False
    if isinstance(ip, ipaddress.IPv6Address):
        return False
    # Radmin VPN 26.x / Hamachi 5.x / ZeroTier 100.x 等常见 VPN 段
    if ipaddress.ip_address(text) in ipaddress.ip_network("26.0.0.0/8"):
        return False
    return True


def effective_ip(probe: str = "8.8.8.8") -> str:
    """当前默认路由出口 IP。UDP connect 不真发包，只让内核选路。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((probe, 80))
        ip = s.getsockname()[0]
        return ip if _is_lan_ip(ip) else ""
    except OSError:
        return ""
    finally:
        s.close()


def candidate_ips() -> list[str]:
    """所有可用局域网 IP 候选（用于二维码下拉框），主 IP 排最前。"""
    out: list[str] = []
    main = effective_ip()
    if main:
        out.append(main)
    try:
        import psutil
        for name, addrs in psutil.net_if_addrs().items():
            for a in addrs:
                if a.family != socket.AF_INET:
                    continue
                ip = a.address
                if _is_lan_ip(ip) and ip not in out:
                    out.append(ip)
    except ImportError:
        pass
    return out


class IpWatcher:
    """后台线程周期采样出口 IP；变化立刻通过回调通知（回调在采样线程执行，勿碰 UI）。"""

    def __init__(self, on_change=None, interval: float = 2.0):
        self.on_change = on_change
        self.interval = interval
        self._ip = effective_ip()
        self._lock = threading.Lock()
        self._running = False
        self._thread: threading.Thread | None = None
        self._dirty = False
        self._new_ip = ""

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        self._thread = threading.Thread(target=self._loop, name="ip-watch", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._running = False
        if self._thread:
            self._thread.join(timeout=1.0)
            self._thread = None

    def _loop(self) -> None:
        while self._running:
            time.sleep(self.interval)
            now = effective_ip()
            with self._lock:
                old = self._ip
                if now and now != old:
                    self._ip = now
                    self._dirty = True
                    self._new_ip = now
                    cb = self.on_change
                else:
                    cb = None
            if cb:
                try:
                    cb(old, now)
                except Exception:
                    pass

    def poll(self) -> tuple[bool, str]:
        """主线程每帧调用，返回 (是否有变化, 新 IP)。"""
        with self._lock:
            if self._dirty:
                self._dirty = False
                return True, self._new_ip
            return False, ""

    @property
    def ip(self) -> str:
        with self._lock:
            return self._ip
