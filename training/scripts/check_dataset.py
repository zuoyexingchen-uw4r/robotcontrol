"""数据集体检：训练前跑一遍，确认 train/val 没有"同图不同名"的泄漏。

用法：
    python training/scripts/check_dataset.py            # 检查 training/data/yolo
    python training/scripts/check_dataset.py <yolo目录>

退出码：0 = 干净；1 = 有问题（有同内容图片跨 split / 图缺标注 / 标注缺图）。

为什么单独一个脚本：prepare_dataset.py 只在"重新生成数据集"时跑，而现场往往是
手工往里塞图、或者复制粘贴目录。切分脚本管不到这些，训练前用这个脚本兜底。
"""
from __future__ import annotations

import hashlib
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "data" / "yolo"


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main(argv: list[str]) -> int:
    dst = Path(argv[1]) if len(argv) > 1 else DEFAULT
    if not dst.is_dir():
        print(f"[check] 目录不存在：{dst}")
        return 1

    problems = 0
    per_split: dict[str, dict[str, str]] = {}
    for split in ("train", "val"):
        idir = dst / "images" / split
        ldir = dst / "labels" / split
        imgs = sorted(idir.glob("*.jpg")) if idir.is_dir() else []
        per_split[split] = {sha256(p): p.name for p in imgs}
        print(f"[check] {split}: {len(imgs)} 张图")

        if not imgs:
            print(f"  !! {split} 为空（训练/验证集至少要有图）")
            problems += 1
            continue
        for img in imgs:
            if not (ldir / (img.stem + ".txt")).is_file():
                print(f"  !! 缺标注：{img.relative_to(dst)}")
                problems += 1
        if ldir.is_dir():
            for lab in sorted(ldir.glob("*.txt")):
                if not (idir / (lab.stem + ".jpg")).is_file():
                    print(f"  !! 标注无对应图：{lab.relative_to(dst)}")
                    problems += 1

    train, val = per_split.get("train", {}), per_split.get("val", {})
    leak = set(train) & set(val)
    for digest in leak:
        print(f"  !! 内容重复（train∩val）：{train[digest]}  ==  {val[digest]}")
    problems += len(leak)

    total = len(train) + len(val)
    print(f"[check] 合计 {total} 张，跨 split 同图 {len(leak)} 张，问题 {problems} 处")
    if problems:
        print("[check] 失败：先修数据再训练（否则验证指标不可信）")
        return 1
    print("[check] 通过：train/val 无内容泄漏")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
