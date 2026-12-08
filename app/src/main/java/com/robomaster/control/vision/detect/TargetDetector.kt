package com.robomaster.control.vision.detect

import com.robomaster.control.vision.preprocess.VNormalize
import com.robomaster.control.vision.solve.Pinhole
import kotlin.math.abs

/**
 * 目标检测主管线（纯 Kotlin，无 OpenCV）。
 *
 * 流程（参考 rm_selection task1 灯条检测 + 课件小目标检测）：
 *   颜色分割(HSV) → 形态学去噪 → 连通域标记 → 几何分析(minAreaRect)
 *   → 目标判定（矩形度/圆形度/空间关系）→ 针孔测距测角
 *
 * 支持两类目标（第四届狼牙规则）：
 * - 高地靶：4 面板绿色标靶板（2 大 @5 分 + 2 小 @10 分）
 * - 基地靶：红色圆靶（3 固定 @15 分 + 1 移动 @45 分）
 *
 * 相机参数默认按典型手机广角估算（hFov=65°），可在 [CameraParams] 调整。
 *
 * ## 2026-10 公开数据集驱动的改进（rmcv/armor 9123 张真实赛场图评测）
 *
 * | 改进 | 依据 | 实测（公开数据红/蓝装甲板，GT 覆盖率口径） |
 * |---|---|---|
 * | V 通道 CLAHE 归一化（[VNormalize]，默认开） | 暗光目标 V 掉到 0.1~0.3 被阈值滤掉 | 红 3.9%→55.9%，蓝 20%→86% |
 * | 红色掩码 345-15/S0.40/V0.30 → 345-40/S0.45/V0.12 | 真实暗红偏橙 H 20-40°、V 0.10-0.25 | 同上 |
 * | 几何过滤改用最小外接矩形（旋转卡壳） | 轴对齐外接框把倾斜目标长边估大 8-15% | 尺寸误差 8.4%→6.9%（红）/ 5.2%→3.5%（蓝） |
 * | 基地靶检测增加闭运算 | 断裂/孔洞掩码被圆形度判据误拒 | 合成断裂圆目标从不检出到检出 |
 * | minArea 随分辨率缩放 | 固定 30 在 1440×1080 上漏检远处小目标 | 大图 77 / 小图 30 |
 *
 * 灰灭灯板误燃率保持 0%（红掩码）/ 0.5%（蓝掩码）。
 *
 * ## 2026-11 数学基础驱动的改进（《传统视觉与深度学习视觉的数学基础》）
 *
 * | 改进 | 依据 | 解决什么 |
 * |---|---|---|
 * | 面板/圆靶尺寸亚像素精定位（[SubpixelRect]） | §10.4 三点抛物线拟合 + §4.7.1 先平滑再差分 | 整数矩形 ±0.5~1px 量化 → 7.5px 小目标上 7~13% 测距误差 |
 * | 同色重叠框 NMS（[Nms]） | §11.2 IoU 贪心抑制 | 反光把圆靶切成多块时，卡尔曼在多观测间跳变 |
 * | 组朝向双角平均（[StructureTensor]） | §7.5.3 角度周期 180°，算术平均会在 ±90° 跳变 | 4 面板朝向平均失真 |
 */
object TargetDetector {

    /**
     * 相机参数。
     *
     * 三个几何量都做成可调并**随设置页持久化**（[com.robomaster.control.ui.VisionSettings]）：
     * 换手机、换镜头、或者裁判给的靶标尺寸跟规则版本不一致时，只要改数字，
     * 不用重新编译。默认值仍是「典型手机广角 + 规则书尺寸」的估值。
     *
     * @param hFovDeg 水平视场角（度），焦距 focalPx 由它换算
     * @param highlandPanelMm 高地靶单块面板边长（mm）
     * @param baseTargetMm 基地靶圆靶直径（mm）
     * @param focalPx 焦距（像素）；不传则按 hFovDeg 换算（棋盘格标定后可直接给实测值）
     */
    data class CameraParams(
        val imageWidth: Int,
        val imageHeight: Int,
        val hFovDeg: Double = DEFAULT_HFOV_DEG,
        val highlandPanelMm: Double = DEFAULT_HIGHLAND_PANEL_MM,
        val baseTargetMm: Double = DEFAULT_BASE_TARGET_MM,
        val focalPx: Double = Pinhole.focalFromFov(imageWidth, hFovDeg)
    )

    /** 检测到的目标 */
    data class Target(
        val type: Type,
        val cx: Double,          // 图像中心（像素）
        val cy: Double,
        val pixelSize: Double,   // 目标尺寸（像素，长边）
        val distanceMm: Double,  // 测距（mm，-1=无效）
        val yawDeg: Double,      // 相对光轴偏航角（度，右为正）
        val pitchDeg: Double,    // 相对光轴俯仰角（度，上为正）
        val confidence: Double,  // 0-1
        val orientationDeg: Double = 0.0  // 目标朝向（度，模 180°；高地为面板长边方向）
    ) {
        enum class Type { HIGHLAND, BASE }
    }

    // 几何参数默认值（估值，待实测标定；可经 [CameraParams] 覆盖）
    const val DEFAULT_HFOV_DEG = 65.0
    const val DEFAULT_HIGHLAND_PANEL_MM = 120.0
    const val DEFAULT_BASE_TARGET_MM = 150.0

    // ─────────── 几何判据（公开数据评测后维持，但改用旋转矩形计算）───────────
    private const val RECTNESS_MIN = 0.55   // 矩形度阈值（area / 最小外接矩形面积）
    private const val ASPECT_TOL = 0.4      // 圆形度判据的宽高比容差
    private const val FILL_MIN = 0.55       // 圆形度（填充比）阈值

    /** 聚类邻接判据：两面板间距 < 两面板平均尺寸 × 该系数即连通 */
    private const val NEIGHBOR_SIZE_FACTOR = 3.0

    /**
     * 本帧是否应该在调用检测器之前**统一做一次** V 通道 CLAHE。
     *
     * 两个检测器各自都带 `normalizeV` 入口，同时开启时会对同一帧做两遍全图
     * CLAHE（640×480 约 2×15ms）。调用方先按本函数归一化一次，再把
     * `normalizeV = false` 传给两个检测器即可，结果逐像素相同。
     */
    fun planPreNormalize(
        highlandEnabled: Boolean,
        baseEnabled: Boolean,
        normalizeV: Boolean
    ): Boolean = normalizeV && highlandEnabled && baseEnabled

    /**
     * 输入帧合法性：尺寸为正且 RGB 缓冲至少有 w*h*3 字节。
     *
     * 为什么要在检测器入口检查：视觉帧来自 Camera2 回调，切分辨率/旋转/断连重连的
     * 瞬间可能拿到上一路的短缓冲。不检查的话第一个越界读就是 AIOOBE，会打断整条
     * 视觉后台线程（之后表现为"视觉再也不更新"）。
     */
    private fun validFrame(rgb: ByteArray, w: Int, h: Int): Boolean =
        w > 0 && h > 0 && rgb.size >= w * h * 3

    /**
     * 高地靶检测：绿色面板 → 几何过滤 → 4 面板聚类。
     *
     * 判定：连通域为近似矩形（最小外接矩形矩形度 > 0.55），长边 >= 8px，
     * 且多个面板在空间上聚集（2×2 或线性排列）。
     *
     * @param normalizeV 是否先做 V 通道 CLAHE 归一化（默认 true，暗光必须开）
     * @param panelMm 单块面板边长（mm）；默认取 [CameraParams.highlandPanelMm]
     */
    fun detectHighland(
        rgb: ByteArray, w: Int, h: Int, cam: CameraParams,
        normalizeV: Boolean = true,
        panelMm: Double = cam.highlandPanelMm
    ): List<Target> {
        if (!validFrame(rgb, w, h)) return emptyList()
        val img = if (normalizeV) VNormalize.claheVCopy(rgb, w, h) else rgb
        val mask = Hsv.greenMask(img, w, h)
        val cleaned = Morphology.open(mask, w, h)
        val minArea = scaledMinArea(w, h)
        val blobs = Components.label(cleaned, w, h, minArea = minArea)

        // 几何过滤：近似矩形的面板（用最小外接矩形，旋转不变）
        // 2026-11：通过判据后用 SubpixelRect 把长/宽精定位到亚像素（§10.4），
        //          尺寸相对误差 ≈ 测距相对误差，是弹道补偿能否可用的前提。
        val panels = ArrayList<Components.Blob>()
        val rectMap = HashMap<Int, MinAreaRect.Rect>(blobs.size)
        for (b in blobs) {
            val rect0 = rectOf(b) ?: continue
            if (rect0.length < 8 || rect0.width < 8) continue
            val rectness = b.area.toDouble() / (rect0.length * rect0.width)
            if (rectness > RECTNESS_MIN) {
                panels.add(b)
                rectMap[b.label] = SubpixelRect.refine(img, w, h, rect0)
            }
        }
        if (panels.isEmpty()) return emptyList()

        // 空间聚类：面板中心互相靠近（间距 < 两面板平均尺寸的 3 倍）归为一组
        val groups = clusterPanels(panels)
        val targets = ArrayList<Target>()
        for (g in groups) {
            if (g.size < 2) continue  // 至少 2 个面板才算高地靶
            // 组中心
            var sx = 0.0; var sy = 0.0
            for (b in g) { sx += b.cx; sy += b.cy }
            val cx = sx / g.size
            val cy = sy / g.size
            // 组朝向：面板长边方向的双角平均（§7.5.3，角度是周期量，不能算术平均）
            val angles = DoubleArray(g.size) { i ->
                rectMap[g[i].label]?.angleDeg ?: 0.0
            }
            val orient = StructureTensor.meanOrientationPeriodPi(angles)
            // ── 组尺寸：沿**目标自身主轴**投影，而不是轴对齐外接框 ──
            // 轴对齐框取 max(Δx, Δy)：4 面板整体转 45° 时，同一个靶的 Δx、Δy 都会被
            // 放大到 √2 倍，测距随之系统性偏近 41%（d = f·W/p，p 偏大 → d 偏小）。
            // 把角点投到 (cosθ, sinθ) / (-sinθ, cosθ) 上再取跨度，等于在目标自己的
            // 坐标系里量尺寸，与旋转角无关。
            val orientRad = Math.toRadians(orient)
            val ux = Math.cos(orientRad); val uy = Math.sin(orientRad)
            val vx = -uy; val vy = ux
            var minU = Double.MAX_VALUE; var maxU = -Double.MAX_VALUE
            var minV = Double.MAX_VALUE; var maxV = -Double.MAX_VALUE
            var corners = 0
            for (b in g) {
                val rect = rectMap[b.label] ?: continue
                forEachCorner(rect) { x, y ->
                    val pxc = x - cx; val pyc = y - cy
                    val u = pxc * ux + pyc * uy
                    val v = pxc * vx + pyc * vy
                    if (u < minU) minU = u
                    if (u > maxU) maxU = u
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                    corners++
                }
            }
            if (corners == 0) continue
            val pixelSize = maxOf(maxU - minU, maxV - minV)
            if (pixelSize <= 0) continue
            // 一组 2×2 面板横跨两块面板边长，所以真实尺寸按 panelMm×2 计
            val dist = Pinhole.distance(pixelSize, panelMm * 2, cam.focalPx)
            val dx = cx - w / 2.0
            val dy = cy - h / 2.0
            val (yaw, pitch) = Pinhole.angles(dx, dy, cam.focalPx)
            targets.add(Target(
                type = Target.Type.HIGHLAND,
                cx = cx, cy = cy,
                pixelSize = pixelSize,
                distanceMm = dist,
                yawDeg = yaw, pitchDeg = pitch,
                confidence = (g.size / 4.0).coerceAtMost(1.0),
                orientationDeg = orient
            ))
        }
        return Nms.greedy(targets, Nms.DEFAULT_IOU, { it.confidence }, ::boxOf)
    }

    /**
     * 基地靶检测：红色圆靶 → 圆形度过滤。
     *
     * 判定：连通域近似圆形（填充比 = 面积/最小外接矩形面积 > 0.55，
     * 宽高比接近 1），直径 >= 10px。
     *
     * 2026-10: 增加闭运算（先开后闭）——公开数据集上断裂/带孔洞的红色掩码
     * 会被圆形度判据误拒，闭运算可合并碎片、填补孔洞。
     *
     * @param normalizeV 是否先做 V 通道 CLAHE 归一化（默认 true）
     * @param targetMm 圆靶直径（mm）；默认取 [CameraParams.baseTargetMm]
     */
    fun detectBase(
        rgb: ByteArray, w: Int, h: Int, cam: CameraParams,
        normalizeV: Boolean = true,
        targetMm: Double = cam.baseTargetMm
    ): List<Target> {
        if (!validFrame(rgb, w, h)) return emptyList()
        val img = if (normalizeV) VNormalize.claheVCopy(rgb, w, h) else rgb
        val mask = Hsv.redMask(img, w, h)
        // 圆目标用 开+闭：去噪同时合并断裂碎片、填补孔洞
        val cleaned = Morphology.close(Morphology.open(mask, w, h), w, h)
        val minArea = scaledMinArea(w, h)
        val blobs = Components.label(cleaned, w, h, minArea = minArea)

        val targets = ArrayList<Target>()
        for (b in blobs) {
            val rect0 = rectOf(b) ?: continue
            // 填充比 = 像素面积 / 最小外接矩形面积。旋转矩形的 length×width 是
            // 近似值，亚像素 refine 还会再缩边，因此这个比值可能 >1（实测见过
            // 1.2），传到 HUD 显示成 conf*100 就出现「置信度 120%」。
            // 语义上它必须落在 [0,1]，先在这里 clamp，双端再兜底一次。
            val fill = (b.area.toDouble() / (rect0.length * rect0.width)).coerceIn(0.0, 1.0)
            val aspect = rect0.length / rect0.width
            if (fill > FILL_MIN && abs(aspect - 1.0) < ASPECT_TOL && rect0.length >= 10) {
                // 亚像素精定位（§10.4）：圆靶两条边都是强梯度，长/宽都可信，取均值降噪
                val rect = SubpixelRect.refine(img, w, h, rect0)
                val pixelSize = (rect.length + rect.width) / 2.0
                val dist = Pinhole.distance(pixelSize, targetMm, cam.focalPx)
                val dx = rect.cx - w / 2.0
                val dy = rect.cy - h / 2.0
                val (yaw, pitch) = Pinhole.angles(dx, dy, cam.focalPx)
                targets.add(Target(
                    type = Target.Type.BASE,
                    cx = rect.cx, cy = rect.cy,
                    pixelSize = pixelSize,
                    distanceMm = dist,
                    yawDeg = yaw, pitchDeg = pitch,
                    confidence = fill,
                    orientationDeg = rect.angleDeg
                ))
            }
        }
        return Nms.greedy(targets, Nms.DEFAULT_IOU, { it.confidence }, ::boxOf)
    }

    /**
     * 面板空间聚类：**连通分量（并查集）传递聚类**，不是"以首个种子画圆"。
     *
     * 老实现是星形贪心：每个未分配面板当种子，只把**离种子本身**够近的面板收进来。
     * 一旦靶面在画面里拉开（例如 2×2 排布、或线性排在一条斜线上的 4 块板），
     * 第 3、4 块到第 1 块的距离就超过了 3 倍面板尺寸 —— 它们落进另一组，
     * 每组只有 1~2 块面板，被 `g.size < 2` 丢掉，整靶漏检。
     *
     * 改成"两两距离 < 两面板平均尺寸 × [NEIGHBOR_SIZE_FACTOR] 即连边"，
     * 再用并查集取连通分量：只要链条上相邻的两块够近，整串就归一组。
     * 判据与老实现同量纲（尺寸倍数），不引入新的调参。
     */
    private fun clusterPanels(panels: List<Components.Blob>): List<List<Components.Blob>> {
        val n = panels.size
        if (n == 0) return emptyList()
        if (n == 1) return listOf(panels.toList())

        val parent = IntArray(n) { it }
        fun find(a0: Int): Int {
            var a = a0
            while (parent[a] != a) {
                parent[a] = parent[parent[a]]   // 路径减半
                a = parent[a]
            }
            return a
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val si = (panels[i].width + panels[i].height) / 2.0
                val sj = (panels[j].width + panels[j].height) / 2.0
                val maxDist = (si + sj) / 2.0 * NEIGHBOR_SIZE_FACTOR
                val dx = panels[j].cx - panels[i].cx
                val dy = panels[j].cy - panels[i].cy
                if (dx * dx + dy * dy < maxDist * maxDist) union(i, j)
            }
        }

        // 按根聚合；LinkedHashMap 保证组内顺序仍是"面积降序"（panels 已排序）
        val groups = LinkedHashMap<Int, MutableList<Components.Blob>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { ArrayList(4) }.add(panels[i])
        }
        return groups.values.toList()
    }

    /** 取 blob 的最小外接矩形（旋转卡壳）；像素被截断（巨型连通域）时返回 null */
    private fun rectOf(b: Components.Blob): MinAreaRect.Rect? {
        val px = b.pixels ?: return null
        // pixels 在巨型连通域（area > PIXEL_CAP）时被截断——此时 rect 不准，弃用
        if (b.area > Components.PIXEL_CAP) return null
        return MinAreaRect.compute(px)
    }

    /** 遍历最小外接矩形的 4 个角点（亚像素，用于组尺寸并集） */
    private inline fun forEachCorner(rect: MinAreaRect.Rect, action: (Double, Double) -> Unit) {
        val ang = Math.toRadians(rect.angleDeg)
        val ux = Math.cos(ang); val uy = Math.sin(ang)
        val vx = -uy; val vy = ux
        val hl = rect.length / 2.0
        val hw = rect.width / 2.0
        for (su in intArrayOf(-1, 1)) {
            for (sv in intArrayOf(-1, 1)) {
                val x = rect.cx + su * hl * ux + sv * hw * vx
                val y = rect.cy + su * hl * uy + sv * hw * vy
                action(x, y)
            }
        }
    }

    /** 目标近似轴对齐框（NMS 用）：以检测中心为心、边长=pixelSize 的正方形 */
    private fun boxOf(t: Target): IntArray {
        val half = (t.pixelSize / 2.0).toInt()
        val x = t.cx.toInt()
        val y = t.cy.toInt()
        return intArrayOf(x - half, y - half, x + half, y + half)
    }

    /**
     * 最小连通域面积随分辨率缩放：640×480 → 30，1440×1080 → 77。
     * 固定值在大图上会把远处小目标当噪点滤掉，在小图上让噪点通过。
     */
    fun scaledMinArea(w: Int, h: Int): Int =
        maxOf(30, w * h / 20000)
}
