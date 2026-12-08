package com.robomaster.control.vision.track

import com.robomaster.control.vision.detect.TargetDetector

/**
 * 双目标（高地靶 / 基地靶）追踪状态登记表：**每类目标各一套 age / missedFrames / 滤波器**。
 *
 * ## 为什么要拆开
 *
 * v0.9.2 之前 [com.robomaster.control.vision.VisionPipeline] 只有一个 `trackedAge`，
 * 两类目标共用：本帧选中高地靶就 `trackedAge++`，下一帧选中基地靶继续在同一个计数上
 * 累加。后果有两个，都是联调时才暴露的：
 *
 * 1. **age 骗人**：HUD 上"跟踪 N 帧"在两类目标之间来回跳时一直涨，看不出是刚切过去的；
 * 2. **协方差陈旧**：某一类目标连续 N 帧没出现，它的卡尔曼协方差 P 却在 `predict()`
 *    里被推着长大（过程噪声一直在加），切回来时新观测与"膨胀过的预测"差得很远，
 *    被 NIS 软门控当成离群降权 —— 明明是真目标，却被按误检处理。
 *
 * 所以：命中谁，只推进谁；没命中的那一路累计 `missedFrames`，超过阈值直接 `reset()`
 * 清掉协方差，下次重新以新观测初始化（宁可从零起，也不带着陈旧协方差误判）。
 *
 * 纯 Kotlin、无 Android 依赖，可直接用 kotlinc 自测（见 `SelftestVisionFix.kt`）。
 */
class TargetTrackRegistry(
    /** 连续多少帧没命中就清空该路滤波器 */
    private val missedResetFrames: Int = DEFAULT_MISSED_RESET,
    /** 默认帧间隔（秒）；未显式给 dt 时使用 */
    private val defaultDtSec: Double = 0.1
) {

    /** 一次更新的结果（位置/速度已滤波，age 为**该类型自己**的帧数） */
    data class State(
        val type: TargetDetector.Target.Type,
        val cx: Double,
        val cy: Double,
        val vx: Double,
        val vy: Double,
        val age: Int,
        /** 本帧观测被 NIS 判为离群（已降权） */
        val nisGated: Boolean,
        /** 滤波后位置标准差（px） */
        val sigmaPx: Double,
        /** 本帧观测是否被滤波器接受（首次观测恒为 true） */
        val accepted: Boolean
    )

    private val filters = HashMap<TargetDetector.Target.Type, KalmanFilterCV>(2)
    private val ages = HashMap<TargetDetector.Target.Type, Int>(2)
    private val missed = HashMap<TargetDetector.Target.Type, Int>(2)

    /** 该类目标当前跟踪帧数（未跟踪为 0） */
    fun ageOf(type: TargetDetector.Target.Type): Int = ages[type] ?: 0

    /** 该类目标已连续多少帧没命中 */
    fun missedFrames(type: TargetDetector.Target.Type): Int = missed[type] ?: 0

    /** 该类目标滤波器是否已初始化（有有效轨迹） */
    fun isTracking(type: TargetDetector.Target.Type): Boolean =
        filters[type]?.initialized == true

    private fun filterOf(type: TargetDetector.Target.Type): KalmanFilterCV =
        filters.getOrPut(type) { KalmanFilterCV(dt = defaultDtSec) }

    /**
     * 喂一条本帧观测：先按 [dtSec] 预测，再用观测校正。
     *
     * @param dtSec 距上一次**有效处理帧**的真实秒数（由调用方用 nanoTime 量得）
     * @return 滤波后的状态；观测是非有限值（NaN/Inf）时按漏检处理并返回 null，
     *   调用方据此跳过本帧的目标输出（绝不能把 0,0 当成真实位置画出去）
     */
    fun update(
        type: TargetDetector.Target.Type,
        mx: Double,
        my: Double,
        dtSec: Double
    ): State? {
        // 防御：非有限观测（几何退化时可能出现 NaN）不能喂进卡尔曼——一条 NaN 观测会让
        // 该路滤波器的协方差永久变成 NaN，之后所有 update 都失效且不会自愈。
        // 按"这一帧没看到"处理，走 miss() 的漏检计数，超阈值后自动 reset。
        if (!mx.isFinite() || !my.isFinite()) {
            miss(type)
            return null
        }
        val kf = filterOf(type)
        kf.predict(dtSec)
        val accepted = kf.update(mx, my)
        val (px, py) = kf.position()
        val (vx, vy) = kf.velocity()
        val age = (ages[type] ?: 0) + 1
        ages[type] = age
        missed[type] = 0
        return State(
            type = type,
            cx = px, cy = py,
            vx = vx, vy = vy,
            age = age,
            nisGated = !accepted,
            sigmaPx = kf.positionSigma(),
            accepted = accepted
        )
    }

    /**
     * 本帧没命中该类目标：累计漏检，超过 [missedResetFrames] 就清空该路轨迹。
     *
     * @return 清空后的漏检帧数（=0 表示刚刚被 reset）
     */
    fun miss(type: TargetDetector.Target.Type): Int {
        val n = (missed[type] ?: 0) + 1
        ages[type] = 0
        if (n > missedResetFrames) {
            filters[type]?.reset()
            filters.remove(type)
            missed[type] = 0
            return 0
        }
        missed[type] = n
        return n
    }

    /** 清空全部状态（[VisionPipeline.reset] 调用） */
    fun reset() {
        filters.values.forEach { it.reset() }
        filters.clear()
        ages.clear()
        missed.clear()
    }

    companion object {
        /** 默认漏检阈值：连续 5 帧（≈0.3~0.5s）没命中就重来 */
        const val DEFAULT_MISSED_RESET = 5
    }
}
