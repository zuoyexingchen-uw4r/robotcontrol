package com.robomaster.control.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 视觉功能设置（SharedPreferences "vision_prefs"）。
 *
 * 对应设置界面的开关组：图像预处理（去模糊/平滑/去辉光）、目标检测
 * （高地靶/基地靶）、目标追踪（卡尔曼）、自动开火（弹道解算/摩擦轮速率）、
 * 导航（占位）。所有开关默认关闭，由用户在设置界面按需开启。
 *
 * 与 [Settings]（图传/桥接配置）分开存放，互不影响。
 */
class VisionSettings private constructor(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("vision_prefs", Context.MODE_PRIVATE)

    // ─────────── 图像预处理 ───────────

    /** 去模糊（维纳反卷积，周期性在低分辨率上跑） */
    var deblurEnabled: Boolean
        get() = sp.getBoolean("deblur", false)
        set(v) = sp.edit { putBoolean("deblur", v) }

    /** 图像平滑（双边滤波，保边去噪） */
    var smoothingEnabled: Boolean
        get() = sp.getBoolean("smoothing", false)
        set(v) = sp.edit { putBoolean("smoothing", v) }

    /**
     * 平滑算子选择：true = 导向滤波（O(1)，无光晕），false = 双边滤波。
     *
     * 依据（数学基础 §4.4/§4.5）：双边滤波非线性非移变、不能 FFT 加速，
     * 且强边缘旁有梯度反转光晕；导向滤波用局部线性模型，O(1)/像素与半径无关。
     * 预算紧张时保持开启。
     */
    var guidedFilterEnabled: Boolean
        get() = sp.getBoolean("guided_filter", true)
        set(v) = sp.edit { putBoolean("guided_filter", v) }

    /** 去辉光（强光干扰抑制：高光检测 + 修复） */
    var deglareEnabled: Boolean
        get() = sp.getBoolean("deglare", false)
        set(v) = sp.edit { putBoolean("deglare", v) }

    /**
     * V 通道 CLAHE 归一化（颜色分割前提亮暗目标）。
     * 2026-10 公开数据集实测：暗光下不做归一化红色掩码覆盖率仅 3.9%，
     * 开启后 55.9%。默认开启。
     */
    var vNormalizeEnabled: Boolean
        get() = sp.getBoolean("v_normalize", true)
        set(v) = sp.edit { putBoolean("v_normalize", v) }

    // ─────────── 相机与靶标标定（2026-12 起可配，换镜头/换规则版本不用改代码）───────────

    /**
     * 水平视场角（度）：针孔测距里 focal_px = (w/2) / tan(hFov/2)。
     * 默认 65°（典型手机广角的后摄）；棋盘格标定后可填实测值。
     */
    var hFovDeg: Float
        get() = sp.getFloat("h_fov_deg", DEFAULT_HFOV_DEG)
        set(v) = sp.edit { putFloat("h_fov_deg", v.coerceIn(MIN_HFOV_DEG, MAX_HFOV_DEG)) }

    /** 高地靶单块面板边长（mm）：规则书 2 大 + 2 小，这里按大板边长计 */
    var highlandPanelMm: Float
        get() = sp.getFloat("highland_panel_mm", DEFAULT_HIGHLAND_PANEL_MM)
        set(v) = sp.edit { putFloat("highland_panel_mm", v.coerceIn(MIN_SIZE_MM, MAX_SIZE_MM)) }

    /** 基地靶圆靶直径（mm） */
    var baseTargetMm: Float
        get() = sp.getFloat("base_target_mm", DEFAULT_BASE_TARGET_MM)
        set(v) = sp.edit { putFloat("base_target_mm", v.coerceIn(MIN_SIZE_MM, MAX_SIZE_MM)) }

    // ─────────── 目标检测 ───────────

    /** 高地靶检测（4 面板绿框标靶板） */
    var highlandTargetEnabled: Boolean
        get() = sp.getBoolean("detect_highland", false)
        set(v) = sp.edit { putBoolean("detect_highland", v) }

    /** 基地靶检测（红圆靶：3 固定 + 1 移动） */
    var baseTargetEnabled: Boolean
        get() = sp.getBoolean("detect_base", false)
        set(v) = sp.edit { putBoolean("detect_base", v) }

    /**
     * 检测处理频率：每 N 帧跑一次视觉管线（1=每帧）。
     * 手机算力有限，640×480 全管线约 30-50ms/帧，默认每 3 帧一次（≈10fps 处理）。
     */
    var detectEveryNFrames: Int
        get() = sp.getInt("detect_every_n", 3)
        set(v) = sp.edit { putInt("detect_every_n", v.coerceIn(1, 30)) }

    // ─────────── 目标追踪 ───────────

    /** 卡尔曼滤波追踪（CV 模型：匀速直线） */
    var trackingEnabled: Boolean
        get() = sp.getBoolean("tracking", false)
        set(v) = sp.edit { putBoolean("tracking", v) }

    // ─────────── 自动开火 ───────────

    /** 自动开火（弹道解算 + 摩擦轮速率输出；红外雷达数据接入后生效） */
    var autoFireEnabled: Boolean
        get() = sp.getBoolean("auto_fire", false)
        set(v) = sp.edit { putBoolean("auto_fire", v) }

    // ─────────── 导航 ───────────

    /** 导航（占位：等机械组完成机器人框架后开工） */
    var navigationEnabled: Boolean
        get() = sp.getBoolean("navigation", false)
        set(v) = sp.edit { putBoolean("navigation", v) }

    /**
     * HUD 设置快照；键名与 pc_hud/warhud/protocol.py 保持一致。
     *
     * 2026-12 追加三个标定键（h_fov_deg / highland_panel_mm / base_target_mm）：
     * **只增不改**，老键名与类型原样保留，老上位机读到这里多出来的键直接忽略即可。
     * 数值统一用 Double 传出——JSONObject.put 遇到 Float 会抛
     * "cannot be converted to JSONObject"，这是条容易踩的暗坑。
     */
    fun snapshot(): Map<String, Any> = mapOf(
        "deblur" to deblurEnabled,
        "smoothing" to smoothingEnabled,
        "deglare" to deglareEnabled,
        "highland" to highlandTargetEnabled,
        "base" to baseTargetEnabled,
        "tracking" to trackingEnabled,
        "autofire" to autoFireEnabled,
        "navigation" to navigationEnabled,
        "guided_filter" to guidedFilterEnabled,
        "v_normalize" to vNormalizeEnabled,
        "detect_every_n" to detectEveryNFrames,
        "h_fov_deg" to hFovDeg.toDouble(),
        "highland_panel_mm" to highlandPanelMm.toDouble(),
        "base_target_mm" to baseTargetMm.toDouble(),
    )

    /** 应用 HUD 远程设置。只接受白名单键和正确类型，返回是否实际接受。 */
    fun applyRemote(key: String, value: Any?): Boolean {
        when (key) {
            "deblur" -> if (value is Boolean) deblurEnabled = value else return false
            "smoothing" -> if (value is Boolean) smoothingEnabled = value else return false
            "deglare" -> if (value is Boolean) deglareEnabled = value else return false
            "highland" -> if (value is Boolean) highlandTargetEnabled = value else return false
            "base" -> if (value is Boolean) baseTargetEnabled = value else return false
            "tracking" -> if (value is Boolean) trackingEnabled = value else return false
            "autofire" -> if (value is Boolean) autoFireEnabled = value else return false
            "navigation" -> if (value is Boolean) navigationEnabled = value else return false
            "guided_filter" -> if (value is Boolean) guidedFilterEnabled = value else return false
            "v_normalize" -> if (value is Boolean) vNormalizeEnabled = value else return false
            "detect_every_n" -> if (value is Number) {
                detectEveryNFrames = value.toInt()
            } else return false
            "h_fov_deg" -> if (value is Number) {
                hFovDeg = value.toFloat()
            } else return false
            "highland_panel_mm" -> if (value is Number) {
                highlandPanelMm = value.toFloat()
            } else return false
            "base_target_mm" -> if (value is Number) {
                baseTargetMm = value.toFloat()
            } else return false
            else -> return false
        }
        return true
    }

    companion object {
        /** 与 TargetDetector.* 默认值保持一致（同源：规则书估值，待实测标定） */
        const val DEFAULT_HFOV_DEG = 65.0f
        const val DEFAULT_HIGHLAND_PANEL_MM = 120.0f
        const val DEFAULT_BASE_TARGET_MM = 150.0f

        private const val MIN_HFOV_DEG = 20.0f
        private const val MAX_HFOV_DEG = 150.0f
        private const val MIN_SIZE_MM = 10.0f
        private const val MAX_SIZE_MM = 2000.0f

        @Volatile private var inst: VisionSettings? = null

        fun get(context: Context): VisionSettings =
            inst ?: synchronized(this) { inst ?: VisionSettings(context).also { inst = it } }
    }
}
