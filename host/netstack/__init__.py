"""netstack — 狼牙视觉上位机非图传流（协议见仓库根 `NETSTACK.md`）。

模块：
- proto.py     60B 槽 / 16B 包头 / CRC16
- fec.py       5+1 Reed-Solomon（20%）
- link.py      UDP 48000 + TCP 49000 端点，去重 / 合块 / KA 回显 / 长帧
- ipcfg.py     四个固定终端 IP + DHCP，netsh 应用与提权
- pairing.py   扫码配对内容与二维码图像

调用方式（两种都支持，见下面的 sys.path 引导）：
    cd host && python -m netstack.selftest
    python -m host.netstack.selftest          # 仓库根目录
"""
import os as _os
import sys as _sys

# 子模块（如 spaa/rx_aux.py、netstack/selftest.py）用的是绝对导入
# `from netstack.link import ...`，这要求 host/ 在 sys.path 上。
# 历史上只有 `cd host && python -m ...` 和 host/spaa_host.py（它自己插了 path）满足，
# 而任务书/README 里写的 `python -m host.netstack.selftest` 会 ModuleNotFoundError。
# 两个包的 __init__ 在最前面把 host/ 挂上，使两种调用方式等价。
_HOST_DIR = _os.path.dirname(_os.path.dirname(_os.path.abspath(__file__)))
if _HOST_DIR not in _sys.path:
    _sys.path.insert(0, _HOST_DIR)

from .proto import (  # noqa: F401,E402
    H_KA, H_LIDAR, H_MCU_UP, H_UART_DOWN, SLOT, TCP_PORT, UDP_PORT, VIDEO_PORT,
    Packet, crc16, local_op, uart_down, uart_payload,
)
