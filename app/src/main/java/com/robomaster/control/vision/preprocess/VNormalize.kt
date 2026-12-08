package com.robomaster.control.vision.preprocess

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * V 通道 CLAHE 归一化（纯 Kotlin，无 native 依赖）。
 *
 * 动机（2026-10 公开数据集实测，rmcv/armor 9123 张真实赛场图）：
 * 真实暗光/过曝环境下，目标颜色载体的 V 会掉到 0.1~0.3、色相偏 20~40°，
 * Kotlin 原版 HSV 阈值（红 S>=0.40/V>=0.30）在真实图上掩码覆盖率仅 3.9%。
 * 对 V 通道做 CLAHE（对比度受限自适应直方图均衡）后，同一阈值覆盖率
 * 提升至 55.9%（红）/ 86.0%（蓝）。全局百分位拉伸只有 36.2%，不够，
 * 所以用 CLAHE。
 *
 * 算法（标准 CLAHE）：
 *   1. V = max(R,G,B)（与 HSV 的 V 一致）
 *   2. 8x8 分块，每块统计 V 直方图；clip limit = 2.0 倍均值，超出部分均摊回放
 *   3. 每块由 CDF 建立 0..255 映射表
 *   4. 像素值 = 4 个邻近块映射表的双线性插值
 *   5. 按 V 的缩放比例同步缩放 R/G/B（保持色度 H/S 不变）
 *
 * 性能（640x480，估计）：~2 遍像素扫描 + 每像素 4 次查表，
 * 纯 Kotlin 约 10~20ms；检测管线每 3 帧跑一次（默认），预算内。
 */
object VNormalize {

    /** 分块数（8x8=64 块） */
    private const val TILES = 8

    /** clip limit 系数（相对块内均值的倍数） */
    private const val CLIP = 2.0

    private val calls = java.util.concurrent.atomic.AtomicLong()

    /**
     * 累计执行次数（诊断/自测用）。
     *
     * 用途有两个：现场日志可以确认"一帧到底跑了几遍 CLAHE"；自测里可以精确断言
     * 双目标同开时只跑一次（见 `SelftestVisionFix`）。
     */
    val claheCalls: Long get() = calls.get()

    /** 清零计数（自测用） */
    fun resetCalls() {
        calls.set(0)
    }

    /**
     * 就地归一化 RGB 图的 V 通道（CLAHE）。
     *
     * 2026-12：两个循环都改成 **y/x 双层**。老实现是单层 `while (i < n)`，每个像素
     * 都要算 `i % w`（取模）和 `i / w`（除法）来还原行列号——640×480 上就是每帧
     * 两遍 30 万次除法+取模。双层循环里行号是天然的循环变量，块的行索引
     * `ty / ty0 / ty1 / wy` 全部外提到外层，内层只剩一次列方向换算。
     *
     * @param rgb w*h*3，行优先 R,G,B
     * @param w 宽
     * @param h 高
     */
    fun claheVInPlace(rgb: ByteArray, w: Int, h: Int) {
        val n = w * h
        // 防御：尺寸非法或缓冲不够（换分辨率的瞬间可能拿到短缓冲）时直接跳过。
        // 这里原本会在逐像素访问处抛 AIOOBE，把视觉后台线程整条打死。
        if (n <= 0 || rgb.size < n * 3) return
        calls.incrementAndGet()

        // 块尺寸（含边缘不足一块的余量，按浮点块坐标处理）
        val tw = w.toDouble() / TILES
        val th = h.toDouble() / TILES

        // ── 1) 每块直方图 + clip + CDF 映射表 ──
        val hists = Array(TILES * TILES) { IntArray(256) }
        val tileOfX = IntArray(w) { x -> min(TILES - 1, (x / tw).toInt()) }
        for (y in 0 until h) {
            val ty = min(TILES - 1, (y / th).toInt())
            val tileRow = ty * TILES
            val rowBase = y * w
            for (x in 0 until w) {
                val i3 = (rowBase + x) * 3
                val v = maxOf(
                    rgb[i3].toInt() and 0xFF,
                    rgb[i3 + 1].toInt() and 0xFF,
                    rgb[i3 + 2].toInt() and 0xFF
                )
                hists[tileRow + tileOfX[x]][v]++
            }
        }

        val maps = Array(TILES * TILES) { IntArray(256) }
        for (t in 0 until TILES * TILES) {
            val hist = hists[t]
            var total = 0
            for (v in 0..255) total += hist[v]
            if (total == 0) {
                for (v in 0..255) maps[t][v] = v
                continue
            }
            // clip: 每 bin 上限 = CLIP * total/256，超出量均摊到所有 bin
            val limit = max(1, (CLIP * total / 256.0).roundToInt())
            var excess = 0
            for (v in 0..255) {
                if (hist[v] > limit) {
                    excess += hist[v] - limit
                    hist[v] = limit
                }
            }
            val add = excess / 256
            val rem = excess - add * 256
            for (v in 0..255) hist[v] += add
            for (v in 0 until rem) hist[v] += 1
            // CDF → 映射
            var cdf = 0
            val scale = 255.0 / total
            for (v in 0..255) {
                cdf += hist[v]
                maps[t][v] = min(255, (cdf * scale).roundToInt())
            }
        }

        // ── 2) 逐像素：双线性插值 4 个邻近块的映射，再按比例缩放 RGB ──
        // 列方向的块坐标/权重与行无关，提前算一次
        val tx0Of = IntArray(w)
        val tx1Of = IntArray(w)
        val wxOf = DoubleArray(w)
        for (x in 0 until w) {
            val fx = x / tw - 0.5
            val tx0 = fx.toInt().coerceIn(0, TILES - 1)
            tx0Of[x] = tx0
            tx1Of[x] = (tx0 + 1).coerceIn(0, TILES - 1)
            wxOf[x] = (fx - tx0).coerceIn(0.0, 1.0)
        }

        for (y in 0 until h) {
            // 行常量全部外提：老实现每个像素都要重算
            val fy = y / th - 0.5
            val ty0 = fy.toInt().coerceIn(0, TILES - 1)
            val ty1 = (ty0 + 1).coerceIn(0, TILES - 1)
            val wy = (fy - ty0).coerceIn(0.0, 1.0)
            val mapBaseTop = ty0 * TILES
            val mapBaseBot = ty1 * TILES
            val rowBase = y * w
            for (x in 0 until w) {
                val i3 = (rowBase + x) * 3
                val r = rgb[i3].toInt() and 0xFF
                val g = rgb[i3 + 1].toInt() and 0xFF
                val b = rgb[i3 + 2].toInt() and 0xFF
                val v = maxOf(r, g, b)
                // 4 块映射插值（列块号已预算）
                val tx0 = tx0Of[x]
                val tx1 = tx1Of[x]
                val m00 = maps[mapBaseTop + tx0][v]
                val m10 = maps[mapBaseTop + tx1][v]
                val m01 = maps[mapBaseBot + tx0][v]
                val m11 = maps[mapBaseBot + tx1][v]
                val wx = wxOf[x]
                val top = m00 + (m10 - m00) * wx
                val bot = m01 + (m11 - m01) * wx
                val vNew = (top + (bot - top) * wy).roundToInt()
                if (vNew != v && v > 0) {
                    val s = vNew.toDouble() / v
                    rgb[i3] = clamp255((r * s).roundToInt()).toByte()
                    rgb[i3 + 1] = clamp255((g * s).roundToInt()).toByte()
                    rgb[i3 + 2] = clamp255((b * s).roundToInt()).toByte()
                }
            }
        }
    }

    /** 非就地版本：返回新数组 */
    fun claheVCopy(rgb: ByteArray, w: Int, h: Int): ByteArray = claheVCopy(rgb, w, h, null)

    /**
     * 非就地版本（复用缓冲）：[reuse] 尺寸正好是 w*h*3 时直接写进去，避免每帧
     * 再分配一个 640×480×3 = 900KB 的数组（视觉管线单线程调用，可安全复用）。
     *
     * 尺寸不合法（w/h ≤ 0 或 rgb 比 w*h*3 短）时**原样返回 rgb**：宁可这一帧不归一化，
     * 也不要交回一张尾部半黑的图给检测器（那会伪装成"暗光噪声"污染 HSV 结果）。
     */
    fun claheVCopy(rgb: ByteArray, w: Int, h: Int, reuse: ByteArray?): ByteArray {
        val need = w * h * 3
        if (need <= 0 || rgb.size < need) return rgb
        val out = if (reuse != null && reuse.size == need) reuse else ByteArray(need)
        System.arraycopy(rgb, 0, out, 0, need)
        claheVInPlace(out, w, h)
        return out
    }

    private fun clamp255(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v
}
