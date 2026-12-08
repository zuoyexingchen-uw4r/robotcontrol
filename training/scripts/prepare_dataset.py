"""把 auto_label 产出的图片+txt 整理成 YOLOv8 目录结构，并按 8:2 分训练/验证集。

输入： training/data/solidworks/{highland,base}/*.jpg + *.txt
输出： training/data/yolo/images/{train,val}/*.jpg
       training/data/yolo/labels/{train,val}/*.txt
       training/data/yolo/dataset.yaml

2026-12 加固：**按图片内容（sha256）去重 + 分组切分**。
原来只按文件名 8:2 切，一旦源目录里存在同一张图的两份拷贝（换名、重复截图、
不同目录各放一份），它会同时落进 train 和 val，验证指标会虚高——这种问题在
训练脚本里几乎看不出来，只能靠数据侧兜底。
"""
from __future__ import annotations

import hashlib
import random
import shutil
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "data" / "solidworks"
DST = ROOT / "data" / "yolo"
SEED = 42


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def collect() -> tuple[list[tuple[Path, Path]], int]:
    """收集 (图, 标注) 对，按图片内容去重。返回 (唯一图片对, 丢弃的重复数)。"""
    seen: dict[str, Path] = {}
    items: list[tuple[Path, Path]] = []
    dropped = 0
    for kind in ("highland", "base"):
        folder = SRC / kind
        if not folder.is_dir():
            continue
        for img in sorted(folder.glob("*.jpg")):
            txt = img.with_suffix(".txt")
            if not txt.exists():
                continue
            digest = _sha256(img)
            if digest in seen:
                dropped += 1
                print(f"  跳过重复图：{img.relative_to(ROOT)} == {seen[digest].relative_to(ROOT)}")
                continue
            seen[digest] = img
            items.append((img, txt))
    return items, dropped


def main():
    random.seed(SEED)
    items, dropped = collect()
    if not items:
        print(f"没有可用样本：{SRC} 下没有 jpg+txt 对")
        return
    random.shuffle(items)
    n_val = max(1, int(len(items) * 0.2))
    splits = {"val": items[:n_val], "train": items[n_val:]}

    # 清掉上一轮的产物：否则样本减少/重命名后会残留旧文件，train/val 会悄悄混入
    # 上一次切分的图（这也是"训练集里出现验证集同图"的常见来源之一）。
    for sub in ("images", "labels"):
        base = DST / sub
        if base.is_dir():
            shutil.rmtree(base, ignore_errors=True)

    for split, pairs in splits.items():
        idir = DST / "images" / split
        ldir = DST / "labels" / split
        idir.mkdir(parents=True, exist_ok=True)
        ldir.mkdir(parents=True, exist_ok=True)
        for i, (img, txt) in enumerate(pairs):
            # 用 kind_序号 命名；序号按 split 内递增，不同 kind 之间不会撞名
            name = f"{img.parent.name}_{i:04d}"
            shutil.copy2(img, idir / f"{name}.jpg")
            shutil.copy2(txt, ldir / f"{name}.txt")
        print(f"{split}: {len(pairs)} 张")

    # 自检：切分后 train/val 之间不允许存在同内容图片
    digests: dict[str, str] = {}
    clash = 0
    for split in ("train", "val"):
        for img in (DST / "images" / split).glob("*.jpg"):
            d = _sha256(img)
            if d in digests and digests[d] != split:
                clash += 1
                print(f"  !! 泄漏：{img.name}({split}) 与 {split} 外的图内容相同")
            digests[d] = split
    print(f"去重丢弃 {dropped} 张；train/val 内容重复 {clash} 张"
          + ("（正常）" if clash == 0 else "（异常，请检查源数据）"))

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
