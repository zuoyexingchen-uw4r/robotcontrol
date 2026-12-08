package com.robomaster.control.vision

import com.robomaster.control.vision.decide.FireController
import com.robomaster.control.vision.detect.Components
import com.robomaster.control.vision.detect.TargetDetector
import com.robomaster.control.vision.preprocess.VNormalize
import com.robomaster.control.vision.solve.Pinhole
import com.robomaster.control.vision.track.KalmanFilterCV
import com.robomaster.control.vision.track.TargetTrackRegistry
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 2026-12 视觉修复项自测（纯 Kotlin，无 Android 依赖）。
 *
 * 覆盖这一轮改动的五个点：
 * 1. **变帧率 dt**：卡尔曼按真实帧间隔推进后，速度估计不再被系统性缩放；
 * 2. **双目标切换 + 超时重置**：两类目标的 age / missedFrames 互不污染，
 *    漏检超阈值只 reset 自己那一路；
 * 3. **45° 旋转高地靶测距**：旋转跨度替代轴对齐外接框，误差 < 10%；
 * 4. **线性 / 2×2 面板传递聚类**：星形贪心会拆散的两组布局，现在归成一组；
 * 5. **双目标同开时 CLAHE 只跑一次**。
 *
 * 编译运行：见仓库 README §4「自测」里的第 4 组命令（把 vision 下的
 * preprocess / detect / solve / track / decide / nav 与本文件一起用 kotlinc 编译，
 * 期望末行 `vision-fix selftest: N/N`）。
 * 注意 KDoc 里不能出现 "斜杠+星号" 的路径通配写法，Kotlin 的块注释可嵌套。
 */
object SelftestVisionFix {

    private var passed = 0
    private var failed = 0

    private const val W = 480
    private const val H = 360

    @JvmStatic
    fun main(args: Array<String>) {
        dtTests()
        trackRegistryTests()
        clusterTests()
        rotatedRangeTests()
        claheTests()
        robustnessTests()
        println("vision-fix selftest: $passed/${passed + failed}")
        if (failed > 0) kotlin.system.exitProcess(1)
    }

    private fun check(name: String, ok: Boolean, detail: String = "") {
        if (ok) {
            passed++
            println("PASS  $name  $detail")
        } else {
            failed++
            println("FAIL  $name  $detail")
        }
    }

    // ═══════════ 1. 变帧率 dt ═══════════

    private fun dtTests() {
        // 真实运动：15fps（dt=1/15s），每帧前进 10px → 速度 150 px/s。
        // 老实现（F/Q 固定 dt=0.1）会把速度算成 10px/0.1s=100px/s，低估 33%。
        val kf = KalmanFilterCV(dt = 0.1, processNoise = 1.0, measurementNoise = 1.0)
        var x = 0.0
        val dt = 1.0 / 15.0
        for (i in 0 until 40) {
            kf.predict(dt)
            kf.update(x, 50.0)
            x += 10.0
        }
        val (vx, _) = kf.velocity()
        val err = abs(vx - 150.0) / 150.0
        check("dt-15fps 速度估计", err < 0.15, "v=${"%.1f".format(vx)}px/s（真值 150，误差 ${"%.1f".format(err * 100)}%）")

        // 同样 40 帧，但帧间隔从 1/30 渐变到 1/10：目标保持 150px/s 匀速，
        // 位置观测 interval×150。速度估计仍应接近 150（时基随帧率而变）。
        val kf2 = KalmanFilterCV(dt = 0.1, processNoise = 1.0, measurementNoise = 1.0)
        var xx = 0.0
        for (i in 0 until 45) {
            val d = 1.0 / 30.0 + (1.0 / 10.0 - 1.0 / 30.0) * (i / 44.0)
            kf2.predict(d)
            kf2.update(xx, 50.0)
            xx += 150.0 * d
        }
        val (vx2, _) = kf2.velocity()
        val err2 = abs(vx2 - 150.0) / 150.0
        check("dt-变帧率速度估计", err2 < 0.15, "v=${"%.1f".format(vx2)}px/s（真值 150，误差 ${"%.1f".format(err2 * 100)}%）")

        // 钳位：过小/过大的 dt 不能把协方差打爆
        kf.predict(0.0)
        check("dt-下限钳位", kf.dtSec == KalmanFilterCV.DT_MIN, "dtSec=${kf.dtSec}")
        kf.predict(99.0)
        check("dt-上限钳位", kf.dtSec == KalmanFilterCV.DT_MAX, "dtSec=${kf.dtSec}")

        // 无参 predict() 兼容：沿用上一次建模的 dt
        kf.predict(0.2)
        kf.predict()
        check("dt-无参 predict 兼容", abs(kf.dtSec - 0.2) < 1e-12, "dtSec=${kf.dtSec}")

        // 位置外推也用真实 dt：高期货预测 1 步 ≈ 150px/s × dt
        val kf3 = KalmanFilterCV(dt = 0.1, processNoise = 1.0, measurementNoise = 1.0)
        var x3 = 0.0
        for (i in 0 until 30) {
            kf3.predict(0.05)
            kf3.update(x3, 0.0)
            x3 += 7.5     // 150px/s × 0.05
        }
        val ahead = kf3.predictAhead(2).first - kf3.position().first
        check("dt-提前量用真实 dt", abs(ahead - 15.0) < 2.0,
            "2 步外推 ${"%.1f".format(ahead)}px（期望 15.0）")
    }

    // ═══════════ 2. 双目标状态隔离 ═══════════

    private fun trackRegistryTests() {
        val reg = TargetTrackRegistry(missedResetFrames = 5)
        val high = TargetDetector.Target.Type.HIGHLAND
        val base = TargetDetector.Target.Type.BASE

        repeat(3) { i -> reg.update(high, 100.0 + i, 100.0, 0.1) }
        check("双目标-高地靶 age 独立计数", reg.ageOf(high) == 3, "age=${reg.ageOf(high)}")

        val st = reg.update(base, 300.0, 200.0, 0.1)!!
        check("双目标-切到基地靶 age 从 1 起", st.age == 1 && reg.ageOf(base) == 1,
            "age=${st.age}")
        check("双目标-切目标不污染另一类 age", reg.ageOf(high) == 3, "高地 age=${reg.ageOf(high)}")
        check("双目标-首次观测即接受", st.accepted, "accepted=${st.accepted}")

        // 高地靶连续漏检 5 帧：不清算（还在阈值内），但 age 归零
        repeat(5) { reg.miss(high) }
        check("双目标-5 帧漏检未清算", reg.isTracking(high) && reg.missedFrames(high) == 5,
            "missed=${reg.missedFrames(high)} tracking=${reg.isTracking(high)}")
        check("双目标-漏检后 age 归零", reg.ageOf(high) == 0, "age=${reg.ageOf(high)}")
        check("双目标-基地靶不受漏检影响", reg.ageOf(base) == 1 && reg.isTracking(base),
            "base age=${reg.ageOf(base)}")

        // 第 6 帧超过阈值 → 只 reset 高地靶那一路
        reg.miss(high)
        check("双目标-超阈值清算该路协方差", !reg.isTracking(high) && reg.missedFrames(high) == 0,
            "tracking=${reg.isTracking(high)}")
        check("双目标-清算不影响另一路", reg.isTracking(base), "base tracking=${reg.isTracking(base)}")

        // 重新捕获：age 从 1 重新开始（不携带旧计数）
        val again = reg.update(high, 120.0, 120.0, 0.1)!!
        check("双目标-重捕获 age 重置", again.age == 1, "age=${again.age}")

        reg.reset()
        check("双目标-reset 清空全部", !reg.isTracking(high) && !reg.isTracking(base) &&
            reg.ageOf(base) == 0, "全部清空")
    }

    // ═══════════ 3. 面板传递聚类 ═══════════

    private fun clusterTests() {
        // 2×2：中心相距 44px，面板 20×14（平均尺寸 17 → 邻接阈值 51）。
        // 对角相距 62px > 阈值 → 星形贪心只能从种子吃下 2 个邻居，对角那块单独成组被丢。
        val quad = renderPanels(listOf(
            Pair(-22.0, -22.0), Pair(22.0, -22.0), Pair(-22.0, 22.0), Pair(22.0, 22.0)
        ), 0.0, 20.0, 14.0)
        val t1 = TargetDetector.detectHighland(quad, W, H, cam(), normalizeV = false)
        check("聚类-2×2 归成一组", t1.size == 1, "检测到 ${t1.size} 个高地靶")
        check("聚类-2×2 置信度=4/4", t1.firstOrNull()?.let { abs(it.confidence - 1.0) < 1e-9 } == true,
            "conf=${t1.firstOrNull()?.confidence}")

        // 线性排列：相邻 44px（连通）、首尾 88px（不连通）→ 必须靠传递性串起来
        val line = renderPanels(listOf(
            Pair(-66.0, 0.0), Pair(-22.0, 0.0), Pair(22.0, 0.0), Pair(66.0, 0.0)
        ), 0.0, 20.0, 14.0)
        val t2 = TargetDetector.detectHighland(line, W, H, cam(), normalizeV = false)
        check("聚类-线性排布归成一组", t2.size == 1, "检测到 ${t2.size} 个高地靶")
        check("聚类-线性排布置信度=4/4",
            t2.firstOrNull()?.let { abs(it.confidence - 1.0) < 1e-9 } == true,
            "conf=${t2.firstOrNull()?.confidence}")

        // 相距很远的两个靶：不能被错误地并成一组
        val apart = renderPanels(listOf(
            Pair(-120.0, -60.0), Pair(-76.0, -60.0), Pair(76.0, 60.0), Pair(120.0, 60.0)
        ), 0.0, 20.0, 14.0)
        val t3 = TargetDetector.detectHighland(apart, W, H, cam(), normalizeV = false)
        check("聚类-远距两组不合并", t3.size == 2, "检测到 ${t3.size} 个高地靶")
        check("聚类-远距两组各 2 块", t3.all { abs(it.confidence - 0.5) < 1e-9 },
            "conf=${t3.map { it.confidence }}")
    }

    // ═══════════ 4. 45° 旋转测距 ═══════════

    private fun rotatedRangeTests() {
        val focal = cam().focalPx
        val panelMm = 120.0

        fun measure(angleDeg: Double): Double {
            val img = renderPanels(listOf(
                Pair(-22.0, -22.0), Pair(22.0, -22.0), Pair(-22.0, 22.0), Pair(22.0, 22.0)
            ), angleDeg, 20.0, 14.0)
            val ts = TargetDetector.detectHighland(img, W, H, cam(), normalizeV = false)
            return ts.firstOrNull()?.distanceMm ?: -1.0
        }

        val d0 = measure(0.0)
        val d45 = measure(45.0)
        check("旋转测距-0° 可检出", d0 > 0, "d=${"%.0f".format(d0)}mm")
        check("旋转测距-45° 可检出", d45 > 0, "d=${"%.0f".format(d45)}mm")

        // 同一个物理靶，只是转了个身：测距不该随旋转角变化。
        // 轴对齐外接框在 45° 时跨度约 ×√2 → 距离偏小 ~29~41%，这条会直接红。
        val relDiff = abs(d45 - d0) / d0
        check("旋转测距-0° 与 45° 一致", relDiff < 0.10,
            "0°=${"%.0f".format(d0)}mm 45°=${"%.0f".format(d45)}mm 差 ${"%.1f".format(relDiff * 100)}%")

        // 与"真实几何"对账：把画出来的角点按 45° 主轴投影，得到真实跨度
        val trueSpan = trueRotatedSpan(45.0, 22.0, 20.0, 14.0)
        val expected = Pinhole.distance(trueSpan, panelMm * 2, focal)
        val err = abs(d45 - expected) / expected
        check("旋转测距-45° 误差 < 10%", err < 0.10,
            "实测=${"%.0f".format(d45)}mm 期望=${"%.0f".format(expected)}mm 误差=${"%.1f".format(err * 100)}%")

        val trueSpan0 = trueRotatedSpan(0.0, 22.0, 20.0, 14.0)
        val expected0 = Pinhole.distance(trueSpan0, panelMm * 2, focal)
        val err0 = abs(d0 - expected0) / expected0
        check("旋转测距-0° 误差 < 10%", err0 < 0.10,
            "实测=${"%.0f".format(d0)}mm 期望=${"%.0f".format(expected0)}mm 误差=${"%.1f".format(err0 * 100)}%")

        // 尺寸参数化：面板 200mm 时距离应按比例放大（120→200 是 1.667 倍）
        val img = renderPanels(listOf(
            Pair(-22.0, -22.0), Pair(22.0, -22.0), Pair(-22.0, 22.0), Pair(22.0, 22.0)
        ), 0.0, 20.0, 14.0)
        val dBig = TargetDetector.detectHighland(
            img, W, H, cam(panelMm = 200.0), normalizeV = false
        ).firstOrNull()?.distanceMm ?: -1.0
        check("标定参数-面板尺寸生效", dBig > 0 && abs(dBig / d0 - 200.0 / 120.0) < 0.02,
            "d(120mm)=${"%.0f".format(d0)} d(200mm)=${"%.0f".format(dBig)} 比=${"%.3f".format(dBig / d0)}")

        // 视场角参数化：hFov 变宽 → 焦距变短 → 同一像素跨度对应更近的距离
        val dWide = TargetDetector.detectHighland(
            img, W, H, cam(hFov = 90.0), normalizeV = false
        ).firstOrNull()?.distanceMm ?: -1.0
        check("标定参数-hFov 生效", dWide > 0 && dWide < d0,
            "hFov65=${"%.0f".format(d0)}mm hFov90=${"%.0f".format(dWide)}mm")
    }

    /** 4 块面板（2×2、中心距 ±22）整体旋转 angle 后，沿主轴的真实跨度 */
    private fun trueRotatedSpan(
        angleDeg: Double, offset: Double, panelLen: Double, panelWid: Double
    ): Double {
        val a = Math.toRadians(angleDeg)
        val ux = cos(a); val uy = sin(a)
        val vx = -uy; val vy = ux
        val hl = panelLen / 2.0; val hw = panelWid / 2.0
        var minU = Double.MAX_VALUE; var maxU = -Double.MAX_VALUE
        var minV = Double.MAX_VALUE; var maxV = -Double.MAX_VALUE
        for (sx in intArrayOf(-1, 1)) {
            for (sy in intArrayOf(-1, 1)) {
                // 面板中心（相对组中心，先按未旋转的 2×2 摆放，再整体旋转）
                val cxBase = sx * offset
                val cyBase = sy * offset
                val cx = cxBase * cos(a) - cyBase * sin(a)
                val cy = cxBase * sin(a) + cyBase * cos(a)
                for (su in intArrayOf(-1, 1)) {
                    for (sv in intArrayOf(-1, 1)) {
                        // 面板四角（面板自身也随组旋转 → 与 u/v 同向）
                        val dx = cx + su * hl * ux + sv * hw * vx
                        val dy = cy + su * hl * uy + sv * hw * vy
                        val u = dx * ux + dy * uy
                        val v = dx * vx + dy * vy
                        if (u < minU) minU = u
                        if (u > maxU) maxU = u
                        if (v < minV) minV = v
                        if (v > maxV) maxV = v
                    }
                }
            }
        }
        return maxOf(maxU - minU, maxV - minV)
    }

    // ═══════════ 5. CLAHE 单次执行 ═══════════

    private fun claheTests() {
        val img = renderPanels(listOf(
            Pair(-22.0, -22.0), Pair(22.0, -22.0), Pair(-22.0, 22.0), Pair(22.0, 22.0)
        ), 0.0, 20.0, 14.0)
        val c = cam()

        // 老路径：两个检测器各自归一化 → 同一帧两遍全图 CLAHE
        VNormalize.resetCalls()
        TargetDetector.detectHighland(img, W, H, c, normalizeV = true)
        TargetDetector.detectBase(img, W, H, c, normalizeV = true)
        check("CLAHE-旧路径确认跑了两遍", VNormalize.claheCalls == 2L,
            "calls=${VNormalize.claheCalls}")

        // 新路径：先判计划，再统一归一化一次，检测器收 normalizeV=false
        val plan = TargetDetector.planPreNormalize(
            highlandEnabled = true, baseEnabled = true, normalizeV = true
        )
        check("CLAHE-双目标同开需要预归一化", plan)
        VNormalize.resetCalls()
        val normalized = VNormalize.claheVCopy(img, W, H, null)
        TargetDetector.detectHighland(normalized, W, H, c, normalizeV = false)
        TargetDetector.detectBase(normalized, W, H, c, normalizeV = false)
        check("CLAHE-双目标同开只跑一次", VNormalize.claheCalls == 1L,
            "calls=${VNormalize.claheCalls}")

        // 只开一个 / 关掉归一化时不需要预归一化（检测器自己决定）
        check("CLAHE-单目标不预归一化",
            !TargetDetector.planPreNormalize(true, false, true) &&
                !TargetDetector.planPreNormalize(false, true, true))
        check("CLAHE-归一化关闭不预跑",
            !TargetDetector.planPreNormalize(true, true, false))

        // 结果一致性：预归一化一次 == 各检测器自己归一化（同一份 CLAHE 输出）
        VNormalize.resetCalls()
        val a = VNormalize.claheVCopy(img, W, H, null)
        val b = VNormalize.claheVCopy(img, W, H, null)
        check("CLAHE-确定性一致", a.contentEquals(b), "两次输出逐字节相同")

        // 复用缓冲：传进去的数组被原地写，且结果与新分配一致
        val reuse = ByteArray(W * H * 3)
        val c1 = VNormalize.claheVCopy(img, W, H, reuse)
        check("CLAHE-复用缓冲原地写", c1 === reuse && c1.contentEquals(a), "同一对象且结果一致")

        // 尺寸不匹配时必须新分配（不能越界写）
        val small = ByteArray(16)
        val c2 = VNormalize.claheVCopy(img, W, H, small)
        check("CLAHE-缓冲尺寸不符则新分配", c2 !== small && c2.contentEquals(a),
            "size=${c2.size}")
    }

    // ═══════════ 6. 健壮性（非法输入 / NaN 污染）═══════════

    /**
     * 视觉链路最容易被打死的方式不是"算错"，而是**上游给了一个不合法的帧**：
     * 切分辨率/旋转/重连的瞬间，回调里可能拿到上一路的短缓冲；几何退化时
     * 也可能算出 NaN。这两类输入必须被挡在检测/滤波/决策的入口，不能抛异常，
     * 更不能把 NaN 写进滤波器状态（一旦写进去，后续所有更新都失效且不会自愈）。
     */
    private fun robustnessTests() {
        val short = ByteArray(16)      // 远小于 W*H*3

        // 检测器：短缓冲 → 空结果，不抛异常
        val highOk = runCatching {
            TargetDetector.detectHighland(short, W, H, cam(), normalizeV = false)
        }
        check("健壮-高地靶短缓冲不抛", highOk.isSuccess && highOk.getOrThrow().isEmpty(),
            "result=${highOk.getOrNull()?.size}")

        val baseOk = runCatching {
            TargetDetector.detectBase(short, W, H, cam(), normalizeV = false)
        }
        check("健壮-基地靶短缓冲不抛", baseOk.isSuccess && baseOk.getOrThrow().isEmpty(),
            "result=${baseOk.getOrNull()?.size}")

        // 尺寸非法（0/负）同样直接返回空
        check("健壮-零尺寸帧返回空",
            TargetDetector.detectHighland(ByteArray(0), 0, 0, cam()).isEmpty())

        // 连通域：短掩码不再 AIOOBE
        val lbl = runCatching { Components.label(short, W, H, minArea = 1) }
        check("健壮-连通域短掩码返回空", lbl.isSuccess && lbl.getOrThrow().isEmpty(),
            "result=${lbl.getOrNull()?.size}")

        // CLAHE：短缓冲原样返回（不制造半黑图），且不越界
        val same = VNormalize.claheVCopy(short, W, H, null)
        check("健壮-CLAHE 短缓冲原样返回", same === short, "same=${same === short}")
        check("健壮-CLAHE 零尺寸不崩",
            runCatching { VNormalize.claheVCopy(ByteArray(0), 0, 0, null) }.isSuccess)

        // 卡尔曼 / 追踪登记：NaN 观测 → 返回 null（按漏检处理），不污染滤波器
        val reg = TargetTrackRegistry(missedResetFrames = 5)
        val high = TargetDetector.Target.Type.HIGHLAND
        reg.update(high, 100.0, 100.0, 0.1)
        val nanState = reg.update(high, Double.NaN, 100.0, 0.1)
        check("健壮-NaN 观测返回 null", nanState == null)
        check("健壮-NaN 观测计入漏检", reg.missedFrames(high) == 1 && reg.ageOf(high) == 0,
            "missed=${reg.missedFrames(high)} age=${reg.ageOf(high)}")
        // 滤波器没被污染：下一次正常观测仍能拿到有限值
        val recovered = reg.update(high, 110.0, 100.0, 0.1)
        check("健壮-NaN 后仍能跟踪", recovered != null &&
            recovered.cx.isFinite() && recovered.cy.isFinite(),
            "cx=${recovered?.cx}")

        // 开火决策：NaN 距离/角度 → 拒绝击发、角度清零、rpm 0
        val nanCmd = FireController.compute(
            distanceMm = Double.NaN, yawDeg = 0.0, pitchDeg = 0.0,
            nowMs = 1_000, pixelSize = 30.0, pixelSigmaPx = 0.2
        )
        check("健壮-NaN 距离拒绝击发", !nanCmd.shouldFire && nanCmd.frictionWheelRpm == 0,
            "reason=${nanCmd.reason}")
        check("健壮-NaN 距离角度清零",
            nanCmd.yawDeg == 0.0 && nanCmd.pitchDeg == 0.0 && nanCmd.pitchDeg.isFinite(),
            "yaw=${nanCmd.yawDeg} pitch=${nanCmd.pitchDeg}")
        val nanAng = FireController.compute(
            distanceMm = 3000.0, yawDeg = Double.NaN, pitchDeg = 0.0,
            nowMs = 2_000, pixelSize = 30.0, pixelSigmaPx = 0.2
        )
        check("健壮-NaN 角度拒绝击发", !nanAng.shouldFire && nanAng.pitchDeg.isFinite(),
            "reason=${nanAng.reason}")
        // 串口帧不能被 NaN 编成 0 度"合法"指令
        val frame = FireController.serialize(nanCmd)
        check("健壮-串口帧仍为 10B 且 fire=0",
            frame.size == 10 && frame[8].toInt() == 0 && frame[0].toInt() == 0xFA.toByte().toInt(),
            "len=${frame.size} fire=${frame[8]}")

        // 正常输入不受影响（回归）
        val ok = FireController.compute(
            distanceMm = 3000.0, yawDeg = 0.2, pitchDeg = 0.2,
            nowMs = 9_000_000, pixelSize = 30.0, pixelSigmaPx = 0.2
        )
        check("健壮-正常输入仍可击发", ok.shouldFire, "reason=${ok.reason}")
        FireController.resetCooldown()
    }

    // ═══════════ 工具 ═══════════

    private fun cam(hFov: Double = 65.0, panelMm: Double = 120.0): TargetDetector.CameraParams =
        TargetDetector.CameraParams(
            imageWidth = W,
            imageHeight = H,
            hFovDeg = hFov,
            highlandPanelMm = panelMm,
            baseTargetMm = 150.0
        )

    /**
     * 在 W×H 深色背景上画若干个绿色面板（抗锯齿，4×4 超采样）。
     *
     * 绿色取 (30, 200, 60)：H≈130°、S≈0.85、V≈0.78，落在 greenMask 色相带内。
     * 面板整体绕图像中心旋转 [angleDeg]，面板自身长边也沿同一角度。
     */
    private fun renderPanels(
        centers: List<Pair<Double, Double>>,
        angleDeg: Double,
        panelLen: Double,
        panelWid: Double
    ): ByteArray {
        val img = ByteArray(W * H * 3)
        // 背景：暗灰（H/S 都不落在绿色带内）
        for (i in 0 until W * H) {
            img[i * 3] = 20
            img[i * 3 + 1] = 24
            img[i * 3 + 2] = 22
        }
        val a = Math.toRadians(angleDeg)
        val ux = cos(a); val uy = sin(a)
        val vx = -uy; val vy = ux
        val hl = panelLen / 2.0; val hw = panelWid / 2.0
        val cxImg = W / 2.0
        val cyImg = H / 2.0
        val ss = 4
        for (c in centers) {
            val rx = c.first * cos(a) - c.second * sin(a) + cxImg
            val ry = c.first * sin(a) + c.second * cos(a) + cyImg
            val x0 = (rx - hl - hw - 1).toInt().coerceAtLeast(0)
            val x1 = (rx + hl + hw + 1).toInt().coerceAtMost(W - 1)
            val y0 = (ry - hl - hw - 1).toInt().coerceAtLeast(0)
            val y1 = (ry + hl + hw + 1).toInt().coerceAtMost(H - 1)
            for (y in y0..y1) {
                for (x in x0..x1) {
                    var hit = 0
                    for (sy in 0 until ss) {
                        for (sx in 0 until ss) {
                            val px = x + (sx + 0.5) / ss - rx
                            val py = y + (sy + 0.5) / ss - ry
                            val u = px * ux + py * uy
                            val v = px * vx + py * vy
                            if (abs(u) <= hl && abs(v) <= hw) hit++
                        }
                    }
                    if (hit == 0) continue
                    val cov = hit.toDouble() / (ss * ss)
                    // 覆盖率线性混合到绿色，边缘保留中间色但仍在绿色带内足够深
                    if (cov < 0.5) continue
                    val i = (y * W + x) * 3
                    img[i] = 30.toByte()
                    img[i + 1] = 200.toByte()
                    img[i + 2] = 60.toByte()
                }
            }
        }
        return img
    }
}
