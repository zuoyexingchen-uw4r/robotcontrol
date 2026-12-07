"""狼牙视觉 · 图传上位机（SPAA 布局）。

入口：
    python host/spaa_host.py            # 启动界面
    python host/spaa_host.py --selftest # 纯逻辑自测（不开窗口）
    python -m host.spaa.selftest        # 仓库根目录直接跑自测（见下面的 sys.path 引导）
    cd host && python -m spaa.selftest  # 等价写法
"""
import os as _os
import sys as _sys

# 子模块（rx_aux.py / window.py / selftest.py）用绝对导入
# `from netstack.link import ...`，要求 host/ 在 sys.path 上。
# spaa_host.py 自己会插 path，但 `python -m host.spaa.selftest` 不会，
# 所以这里在两个包的 __init__ 里统一挂一次。
_HOST_DIR = _os.path.dirname(_os.path.dirname(_os.path.abspath(__file__)))
if _HOST_DIR not in _sys.path:
    _sys.path.insert(0, _HOST_DIR)

__version__ = "0.1.0"
