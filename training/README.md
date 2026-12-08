# 靶子 YOLO 训练流程

## 现状（重要）

当前提供的两段视频是 **SolidWorks 渲染画面**（`training/data/solidworks/`）：
- 视频1：高地靶（4 块绿色面板），48 帧
- 视频2：基地靶（4 个红色圆靶），31 帧

已用 `auto_label.py` 自动标注（纯色靶子 + 白/灰背景，颜色阈值即可得到高质量框）：
- 高地靶：整组 1 个框（cls 0）
- 基地靶：每个红圆 1 个框（cls 1）

**这批数据的局限**：SolidWorks 是纯色、无纹理、无真实光照/阴影/复杂背景的渲染图。
用它训出的模型能吃透「靶子的几何结构」，但**直接拿到赛场实景会失效**
（域差异太大：真实靶面有反光、纹理、阴影、遮挡、远景小目标）。

## 两阶段策略

### 阶段 1：SolidWorks 预训练（本次已做）

```bash
python training/scripts/auto_label.py     # 生成 YOLO txt 标注
python training/scripts/prepare_dataset.py # 整理 train/val 目录（按 sha256 去重 + 分组切分）
python training/scripts/check_dataset.py   # 体检：跨 split 同图 / 图缺标注 / 标注缺图，退出码 0=干净
python training/scripts/train.py          # 训练 + 导出 TFLite
```

目的：验证「标注 → 训练 → 导出 TFLite → 手机端推理」整条链路能跑通。

### 阶段 2：实景微调（拿到真实照片后必做）

1. 用手机拍真实靶子（见下「采集清单」），放到 `training/data/real/{highland,base}/`
2. 标注：
   - 若已有 SolidWorks 预训练模型，可用它做**预标注**，再人工微调框（省 80% 时间）
   - 或用 labelImg / CVAT 手动标
3. 微调：
   ```bash
   # 用阶段 1 的 best.pt 作为起点，而不是 COCO 的 yolov8n.pt
   python training/scripts/train.py --init training/runs/targets_solidworks/weights/best.pt
   ```
4. 对比 YOLO 与传统 HSV 的检出率，确认提升后再设为默认。

## 实景采集清单（按优先级）

| 优先级 | 维度 | 要拍什么 |
|---|---|---|
| P0 | 距离 | 1-2m / 3-5m / 6-10m（远距小目标最关键） |
| P0 | 光照 | 正常 / 强光直射 / 逆光 / 暗光 / 阴天 |
| P1 | 角度 | 正面 / 倾斜 20-40° / 大角度 60°+ |
| P1 | 阴影 | 靶面被局部遮挡（树影/机身）、整体在阴影里 |
| P1 | 背景 | 纯色墙、赛场复杂背景、相似颜色干扰物（绿垫/红贴纸） |
| P2 | 清晰度 | 正常 / 运动模糊 / 轻微失焦 |

视频比照片好：每段 20-30 秒，边走边拍不同距离角度，再抽帧。

## 输出

- 权重：`training/weights/targets_best.pt`（200 轮训练完成，6.2MB；
  原始 run 在 `training/runs/targets_solidworks/`）
- TFLite：**Windows 上导出受阻**——ultralytics 8.4.83+ 把 `tflite` 更名为 `litert`，
  且 `LiteRT export only supported on Linux x86 and macOS`。三种解决办法：
  1. **WSL2**（推荐）：在 Ubuntu 子系统中 `pip install ultralytics`，
     用同一份 `best.pt` 执行 `yolo export model=best.pt format=tflite imgsz=640`
  2. **Google Colab**：colab 是 Linux，上传 best.pt 后导出
  3. **降级 ultralytics** 到 8.4.82 以前：`pip install ultralytics==8.3.x`，
     老版本 `format=tflite` 在 Windows 可用
- 手机端部署：把 tflite 放进 `app/src/main/assets/`，由 `YoloDetector` 加载（接入中）

## 当前模型实测（SolidWorks 预训练，仅验证链路）

| 类别 | mAP50 | 备注 |
|---|---|---|
| base 红圆靶 | 0.80 | 4 个圆检出稳定 |
| highland 绿面板 | 0.48 | 从零训练 + 48 帧样本偏少，置信度低 |
| 整体 | 0.98 | 被 base 高分拉高，参考意义有限 |

**结论**：这个模型不能直接用于比赛，必须等实景数据微调。
要提升 highland，可增加样本/训练轮数，或用 COCO 预训练权重迁移学习。

## 置信度说明

HUD/预览上的置信度 = 检测模型输出 probability（0-1）× 100，显示为百分比。
传统 HSV 检测的 confidence 原本用填充比，可能算出 >1 的值（已 clamp 修复）。
