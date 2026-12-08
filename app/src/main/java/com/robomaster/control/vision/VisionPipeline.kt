package com.robomaster.control.vision

import com.robomaster.control.ui.VisionSettings
import com.robomaster.control.vision.decide.FireController
import com.robomaster.control.vision.detect.TargetDetector
import com.robomaster.control.vision.nav.Navigation
import com.robomaster.control.vision.preprocess.Deblur
import com.robomaster.control.vision.preprocess.Deglare
import com.robomaster.control.vision.preprocess.GuidedFilter
import com.robomaster.control.vision.preprocess.Smoothing
import com.robomaster.control.vision.preprocess.VNormalize
import com.robomaster.control.vision.track.KalmanFilterCV
import com.robomaster.control.vision.track.TargetTrackRegistry

/**
 * 视觉主管线：串联 预处理 → 检测 → 追踪 → 决策。
 *
 * 输入 RGB 帧（来自 Camera2 ImageReader），按 [VisionSettings] 的开关
 * 选择性启用各模块，输出检测/追踪/开火结果。
 *
 * 性能预算（640×480）：
 * - 预处理（双边+去辉光）：~10-20ms
 * - 检测（HSV+形态学+连通域）：~15-30ms
 * - 追踪（卡尔曼）：<1ms
 * - 按 detectEveryNFrames 节流（默认每 3 帧），整体 ~10fps 处理
 *
 * 线程模型：由调用方在后台线程调用 [process]，结果经回调回主线程更新 UI。
 * 因此内部缓冲可以按"单线程"假设懒分配复用（见 [grayBuf] / [rgbBuf] / [normBuf]）。
 *
 * ## 2026-12 修复（三项都是联调暴露的）
 *
 * 1. **动态 dt**：滤波器按 `System.nanoTime()` 量出的真实帧间隔推进。
 *    `detectEveryNFrames` 从 3 改成 1、或图传降帧时，固定 dt=0.1 会让速度状态
 *    按错误时基换算（速度系统性偏差），Q 也跟着不对。
 * 2. **双目标状态隔离**：see [TargetTrackRegistry]——两类目标各有 age / missedFrames，
 *    互不污染，漏检超阈值各自 reset。
 * 3. **单次 CLAHE**：两类目标同开时，归一化只在检测前做一次（原来两个检测器
 *    各自跑一遍全图 CLAHE，白烧一倍 CPU 且结果逐像素相同）。
 */
class VisionPipeline(private val settings: VisionSettings) {

    /** 管线输出结果 */
    data class Result(
        val targets: List<TargetDetector.Target> = emptyList(),
        val trackedTarget: TrackedTarget? = null,
        val fireCommand: FireController.FireCommand? = null,
        val navState: Navigation.State = Navigation.State.IDLE,
        val preprocessMs: Long = 0,
        val detectMs: Long = 0,
        val totalMs: Long = 0,
        /** false 表示本帧因节流复用旧结果，禁止再次执行开火等副作用。 */
        val processed: Boolean = true
    )

    /** 追踪中的目标（卡尔曼滤波后） */
    data class TrackedTarget(
        val type: TargetDetector.Target.Type,
        val cx: Double,
        val cy: Double,
        val vx: Double,       // 像素/秒
        val vy: Double,
        val distanceMm: Double,
        val yawDeg: Double,
        val pitchDeg: Double,
        val age: Int,         // 该类型目标自己的跟踪帧数
        val pixelSize: Double = 0.0,     // 像素尺寸（亚像素精定位后）
        val orientationDeg: Double = 0.0,// 目标朝向（模 180°）
        val nisGated: Boolean = false,   // 本帧观测被 NIS 判为离群（已降权）
        val trackSigmaPx: Double = 0.0   // 滤波后位置标准差（px，跟踪质量）
    )

    // 双目标追踪状态（每类目标独立的 age / missedFrames / 卡尔曼）
    private val trackers = TargetTrackRegistry()

    private var frameCounter = 0

    /** 上一次**有效处理帧**的时刻（nanoTime）；0 = 还没处理过 */
    private var lastFrameNanos = 0L

    // ── 按 w*h 懒分配的可复用缓冲（单后台线程调用，不需要加锁）──
    private var grayBuf: ByteArray? = null
    private var rgbBuf: ByteArray? = null
    private var normBuf: ByteArray? = null

    /** 最近一次结果（UI 读取） */
    @Volatile
    var lastResult: Result? = null
        private set

    /**
     * 处理一帧。
     *
     * @param rgb RGB 帧（w×h×3）
     * @param w 宽
     * @param h 高
     * @return 处理结果（节流帧返回 lastResult 的副本或空结果）
     */
    fun process(rgb: ByteArray, w: Int, h: Int): Result {
        // 防御：帧尺寸非法或缓冲不够（切分辨率/重连瞬间会拿到上一路的短缓冲）时
        // 直接按"本帧没处理"返回，不扣帧计数、不动 lastFrameNanos、不产生任何副作用。
        // 否则后面的逐像素访问就是 AIOOBE，会把视觉后台线程整条打死。
        if (w <= 0 || h <= 0 || rgb.size < w * h * 3) {
            return (lastResult ?: Result()).copy(processed = false)
        }
        frameCounter++
        val everyN = settings.detectEveryNFrames
        if (frameCounter % everyN != 0) {
            return (lastResult ?: Result()).copy(processed = false)
        }

        val nowNanos = System.nanoTime()
        val dtSec = frameDtSec(nowNanos)
        lastFrameNanos = nowNanos

        val t0 = nowNanos
        var img = rgb

        // ── 预处理 ──
        val tPre = System.nanoTime()
        if (settings.deblurEnabled || settings.smoothingEnabled || settings.deglareEnabled) {
            val nPix = w * h
            // 预处理需要灰度图：从 RGB 提取（复用缓冲，避免每帧 300KB 分配）
            var gray = grayBuf
            if (gray == null || gray.size != nPix) {
                gray = ByteArray(nPix)
                grayBuf = gray
            }
            var p = 0
            var i3 = 0
            while (p < nPix) {
                val r = rgb[i3].toInt() and 0xFF
                val g = rgb[i3 + 1].toInt() and 0xFF
                val b = rgb[i3 + 2].toInt() and 0xFF
                gray[p] = ((r * 30 + g * 59 + b * 11) / 100).toByte()
                p++
                i3 += 3
            }
            var processed = gray
            if (settings.deblurEnabled) {
                // 维纳反卷积周期性跑（每 5 个处理帧一次，降低开销）
                if (frameCounter % (everyN * 5L) == 0L) {
                    processed = Deblur.wienerDeconvolve(processed, w, h, kernelLength = 3, eta = 0.01)
                }
            }
            if (settings.smoothingEnabled) {
                // 导向滤波 O(1)/像素、与半径无关、无梯度反转光晕（§4.5）；
                // 关掉时退回双边滤波（保边更"硬"但代价随半径线性增长）
                processed = if (settings.guidedFilterEnabled) {
                    GuidedFilter.filter(processed, w, h, radius = 4, eps = 0.01)
                } else {
                    Smoothing.bilateral(processed, w, h, radius = 2)
                }
            }
            if (settings.deglareEnabled) {
                processed = Deglare.process(processed, w, h)
            }
            // 将亮度处理结果以增量方式回填 RGB，保留原有色差供 HSV 检测。
            // 直接丢弃 processed 会让三个预处理开关只耗算力、不影响检测结果。
            var work = rgbBuf
            if (work == null || work.size != rgb.size) {
                work = ByteArray(rgb.size)
                rgbBuf = work
            }
            var idx = 0
            while (idx < rgb.size) {
                val px = idx / 3
                val delta = (processed[px].toInt() and 0xFF) - (gray[px].toInt() and 0xFF)
                work[idx] = ((rgb[idx].toInt() and 0xFF) + delta).coerceIn(0, 255).toByte()
                idx++
            }
            img = work
        }
        val preprocessMs = (System.nanoTime() - tPre) / 1_000_000

        // ── 检测 ──
        val tDet = System.nanoTime()
        val cam = TargetDetector.CameraParams(
            imageWidth = w,
            imageHeight = h,
            hFovDeg = settings.hFovDeg.toDouble(),
            highlandPanelMm = settings.highlandPanelMm.toDouble(),
            baseTargetMm = settings.baseTargetMm.toDouble()
        )
        // 两类目标同开时归一化只做一次：两个检测器都收到 normalizeV=false，
        // 否则同一帧会被 CLAHE 处理两遍（结果相同，纯浪费 CPU）。
        val preNormalize = TargetDetector.planPreNormalize(
            highlandEnabled = settings.highlandTargetEnabled,
            baseEnabled = settings.baseTargetEnabled,
            normalizeV = settings.vNormalizeEnabled
        )
        if (preNormalize) {
            var nb = normBuf
            if (nb == null || nb.size != img.size) {
                nb = ByteArray(img.size)
                normBuf = nb
            }
            nb = VNormalize.claheVCopy(img, w, h, nb)
            normBuf = nb
            img = nb
        }
        val normalizeInDetector = settings.vNormalizeEnabled && !preNormalize
        val targets = ArrayList<TargetDetector.Target>()
        if (settings.highlandTargetEnabled) {
            targets.addAll(
                TargetDetector.detectHighland(img, w, h, cam, normalizeV = normalizeInDetector)
            )
        }
        if (settings.baseTargetEnabled) {
            targets.addAll(
                TargetDetector.detectBase(img, w, h, cam, normalizeV = normalizeInDetector)
            )
        }
        val detectMs = (System.nanoTime() - tDet) / 1_000_000

        // ── 追踪（双目标状态隔离）──
        var tracked: TrackedTarget? = null
        if (settings.trackingEnabled) {
            var bestDet: TargetDetector.Target? = null
            var bestState: TargetTrackRegistry.State? = null
            for (type in TRACK_TYPES) {
                val det = targets.filter { it.type == type }.maxByOrNull { it.confidence }
                if (det == null) {
                    // 本帧没选中这一类：只累计它自己的漏检，绝不动另一类
                    trackers.miss(type)
                    continue
                }
                val st = trackers.update(type, det.cx, det.cy, dtSec) ?: continue
                val cur = bestDet
                if (cur == null || det.confidence > cur.confidence) {
                    bestDet = det
                    bestState = st
                }
            }
            val det = bestDet
            val st = bestState
            if (det != null && st != null) {
                tracked = TrackedTarget(
                    type = det.type,
                    cx = st.cx, cy = st.cy,
                    vx = st.vx, vy = st.vy,
                    distanceMm = det.distanceMm,
                    yawDeg = det.yawDeg,
                    pitchDeg = det.pitchDeg,
                    age = st.age,
                    pixelSize = det.pixelSize,
                    orientationDeg = det.orientationDeg,
                    nisGated = st.nisGated,
                    trackSigmaPx = st.sigmaPx
                )
            }
        }

        // ── 开火决策 ──
        var fireCmd: FireController.FireCommand? = null
        if (settings.autoFireEnabled && tracked != null && tracked.distanceMm > 0) {
            fireCmd = FireController.compute(
                distanceMm = tracked.distanceMm,
                yawDeg = tracked.yawDeg,
                pitchDeg = tracked.pitchDeg,
                // 亚像素精定位后像素尺寸标准差约 0.2px（整数矩形为 0.5px）
                pixelSize = tracked.pixelSize,
                pixelSigmaPx = 0.2
                // radarDistanceMm 待红外雷达接入后传入
            )
        }

        // ── 导航（占位） ──
        val navState = if (settings.navigationEnabled) Navigation.update().state
        else Navigation.State.IDLE

        val totalMs = (System.nanoTime() - t0) / 1_000_000
        val result = Result(
            targets = targets,
            trackedTarget = tracked,
            fireCommand = fireCmd,
            navState = navState,
            preprocessMs = preprocessMs,
            detectMs = detectMs,
            totalMs = totalMs
        )
        lastResult = result
        return result
    }

    /**
     * 真实帧间隔（秒）：用上一帧的 nanoTime 量，钳位到
     * [KalmanFilterCV.DT_MIN]..[KalmanFilterCV.DT_MAX]。
     *
     * 为什么不用 detectEveryNFrames 反推：节流值会被下拉菜单随时改，相机的实际
     * 出帧间隔也会随 AE / 曝光时间浮动（暗光下 15fps 掉到 8fps 很常见）。只有
     * 时间戳是"实际发生了什么"的唯一可信来源。
     */
    private fun frameDtSec(nowNanos: Long): Double {
        val prev = lastFrameNanos
        if (prev == 0L) return DEFAULT_DT_SEC
        val raw = (nowNanos - prev) / 1_000_000_000.0
        // 非有限值（极端情况下 nanoTime 回绕/注入的脏数据）也退化成默认 dt，
        // 不能把 NaN/Inf 传进卡尔曼——那会让协方差矩阵永久变成 NaN。
        if (!raw.isFinite()) return DEFAULT_DT_SEC
        return raw.coerceIn(KalmanFilterCV.DT_MIN, KalmanFilterCV.DT_MAX)
    }

    /** 重置追踪状态（切换目标类型/重新启动时调用） */
    fun reset() {
        frameCounter = 0
        lastFrameNanos = 0L
        lastResult = null
        trackers.reset()
        // 冷却也要清：重启视觉后第一帧就该能打，而不是等上一轮的 500ms 冷却走完
        FireController.resetCooldown()
    }

    companion object {
        /** 首次进帧（还没量过间隔）时用的默认 dt：≈ 10fps 处理节奏 */
        private const val DEFAULT_DT_SEC = 0.1

        private val TRACK_TYPES = arrayOf(
            TargetDetector.Target.Type.HIGHLAND,
            TargetDetector.Target.Type.BASE
        )
    }
}
