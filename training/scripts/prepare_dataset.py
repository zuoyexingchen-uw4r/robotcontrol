"""把 auto_label 产出的图片+txt 整理成 YOLOv8 目录结构，并按 8:2 分训练/验证集。

输入： training/data/solidworks/{highland,base}/*.jpg + *.txt
输出： training/data/yolo/images/{train,val}/*.jpg
       training/data/yolo/labels/{train,val}/*.txt
       training/data/yolo/dataset.yaml
"""
from __future__ import annotations

import random
import shutil
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "data" / "solidworks"
DST = ROOT / "data" / "yolo"
SEED = 42


def main():
    random.seed(SEED)
    items: list[tuple[Path, Path]] = []
    for kind in ("highland", "base"):
        folder = SRC / kind
        for img in sorted(folder.glob("*.jpg")):
            txt = img.with_suffix(".txt")
            if txt.exists():
                items.append((img, txt))
    random.shuffle(items)
    n_val = max(1, int(len(items) * 0.2))
    splits = {"val": items[:n_val], "train": items[n_val:]}

    for split, pairs in splits.items():
        idir = DST / "images" / split
        ldir = DST / "labels" / split
        idir.mkdir(parents=True, exist_ok=True)
        ldir.mkdir(parents=True, exist_ok=True)
        for i, (img, txt) in enumerate(pairs):
            # 用 kind_序号 命名，避免不同目录同名冲突
            name = f"{img.parent.name}_{i:04d}"
            shutil.copy2(img, idir / f"{name}.jpg")
            shutil.copy2(txt, ldir / f"{name}.txt")
        print(f"{split}: {len(pairs)} 张")

    yaml = DST / "dataset.yaml"
    # 路径一律写**相对**形式：`path: .` 表示"dataset.yaml 自己所在的目录"，
    # Ultralytics 以 yaml 位置为基准解析。写绝对路径的话，换台机器 clone 下来
    # 训练脚本第一行就报 "Dataset images not found"，还得手改 yaml。
    yaml.write_text(
        "path: .\n"
        "train: images/train\n"
        "val: images/val\n"
        "nc: 2\n"
        "names:\n"
        "  0: highland\n"
        "  1: base\n",
        encoding="utf-8",
    )
    print(f"数据集就绪：{yaml}（path=. 相对路径，可在任意机器直接训练）")


if __name__ == "__main__":
    main()
