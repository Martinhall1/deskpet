package com.deskpet.eyes.engine

import org.json.JSONObject

/** 四套基础造型。D 为 Phase 1.5 新增主视觉（贝塞尔参数化眼睑）。 */
enum class EyeStyle(val id: String, val label: String) {
    A("A", "圆润竖向"),
    B("B", "柔和圆角"),
    C("C", "眼睑曲线"),
    D("D", "主视觉·贝塞尔");

    companion object {
        fun from(value: String): EyeStyle =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) } ?: D
    }
}

/** 颜色预设：清澈、低饱和倾向，避免霓虹感。 */
enum class ColorPreset(val id: String, val label: String, val rgb: Int) {
    ICE_BLUE("ice_blue", "Ice Blue", 0x83E8FF),
    CYAN("cyan", "Cyan", 0x63E6F4),
    MINT("mint", "Mint", 0x8EF5D2),
    WARM_WHITE("warm_white", "Warm White", 0xFFF1D6);

    companion object {
        val DEFAULT = ICE_BLUE

        fun from(value: String?): ColorPreset? {
            val v = value?.trim() ?: return null
            return entries.firstOrNull { it.id.equals(v, true) || it.name.equals(v, true) }
        }
    }
}

/** 渲染模式：纯色 / 极轻渐变 / 极轻渐变 + 边缘柔光。 */
enum class RenderMode(val id: String, val label: String) {
    SOLID("solid", "纯色"),
    GRADIENT("gradient", "极轻渐变"),
    GLOW("glow", "渐变+柔光");

    companion object {
        fun from(value: String?): RenderMode {
            val v = value?.trim() ?: return GLOW
            return entries.firstOrNull { it.id.equals(v, true) || it.name.equals(v, true) } ?: GLOW
        }
    }
}

/**
 * 瞳孔风格（Phase 1.6）。
 * - NONE：B1 无瞳孔，保留原有极简发光眼睛。
 * - NEGATIVE：B2 负空间瞳孔，亮色眼睛内部用纯黑圆形/椭圆瞳孔。
 * - LIVELY：B3 灵动瞳孔，在 B2 上增加极简高光点，瞳孔可随情绪缩放。
 */
enum class PupilMode(val id: String, val label: String) {
    NONE("none", "B1 无瞳孔"),
    NEGATIVE("negative", "B2 负空间瞳孔"),
    LIVELY("lively", "B3 灵动瞳孔");

    companion object {
        val DEFAULT = LIVELY

        fun from(value: String?): PupilMode {
            val v = value?.trim() ?: return DEFAULT
            return entries.firstOrNull { it.id.equals(v, true) || it.name.equals(v, true) } ?: DEFAULT
        }
    }
}

/**
 * 造型几何预设。
 *
 * @param widthRatio 眼宽比例（默认以屏幕高度为基准；D 造型以屏幕宽度为基准）
 * @param heightRatio 眼高比例（以屏幕高度为基准）
 * @param spacingRatio 双眼中心距比例（D 造型以屏幕宽度为基准）
 * @param squareness 方圆度：2=椭圆，数值越大越接近圆角矩形
 * @param domeTop / domeBot 上下眼睑中段拱起强度
 * @param taper 上下宽窄差：负值上宽下窄（可爱）
 * @param almond 是否使用杏仁形（A/B/C 用；D 走贝塞尔路径）
 * @param widthBasisW 宽度/间距是否以屏幕宽度为基准（而不是高度）
 * @param bezier 是否使用贝塞尔参数化轮廓（D）
 * @param lidSkew 上眼睑左右倾斜基准（正=右高左低）
 * @param centerY 眼睛垂直中心占屏高比例
 */
class StylePreset(
    val widthRatio: Float,
    val heightRatio: Float,
    val spacingRatio: Float,
    val squareness: Float,
    val domeTop: Float,
    val domeBot: Float,
    val taper: Float,
    val almond: Boolean,
    val tipSharpness: Float,
    val midBias: Float,
    val widthBasisW: Boolean = false,
    val bezier: Boolean = false,
    val lidSkew: Float = 0f,
    val centerY: Float = 0.5f,
) {
    companion object {
        fun of(style: EyeStyle): StylePreset = when (style) {
            // 竖向圆润、下窄上圆，偏向可爱
            EyeStyle.A -> StylePreset(0.195f, 0.345f, 0.415f, 2.20f, 0.12f, 0.06f, -0.07f, false, 0f, 0.5f)
            // 柔和圆角矩形，偏科技
            EyeStyle.B -> StylePreset(0.250f, 0.295f, 0.435f, 3.90f, 0.10f, 0.08f, 0f, false, 0f, 0.5f)
            // 横向杏仁形 + 上缘强弧线，偏拟人情绪
            EyeStyle.C -> StylePreset(0.360f, 0.245f, 0.470f, 2.60f, 0.55f, 0.15f, 0f, true, 0.80f, 0.45f)
            // 主视觉 D：圆润饱满、高略大于宽、连续平滑、支持非对称眼睑
            // 眼宽 14.5% 屏宽 / 眼高 37.5% 屏高 / 中心距 31.5% 屏宽 / 垂直中心 49% 屏高
            // 上缘略宽、下缘更饱满（轻微水滴感），避免"标准椭圆"的呆板
            EyeStyle.D -> StylePreset(
                widthRatio = 0.145f,
                heightRatio = 0.375f,
                spacingRatio = 0.315f,
                squareness = 2.36f,
                domeTop = 0.17f,
                domeBot = 0.14f,
                taper = -0.055f,
                almond = false,
                tipSharpness = 0f,
                midBias = 0.5f,
                widthBasisW = true,
                bezier = true,
                lidSkew = 0f,
                centerY = 0.49f,
            )
        }
    }
}

/** 运行时可变参数，全部可通过调试通道实时修改。 */
class EyeConfig {
    var style: EyeStyle = EyeStyle.D

    /** >0 时覆盖造型比例（单位 px） */
    var widthPx: Float = 0f
    var heightPx: Float = 0f
    var spacingPx: Float = 0f

    /** >0 时覆盖垂直中心；0 表示用造型预设 */
    var centerYRatio: Float = 0f

    /** >0 时覆盖方圆度（2=椭圆，数值越大越接近圆角矩形） */
    var squareness: Float = 0f

    /** 眼睑弧线强度倍率（1=造型默认） */
    var curvature: Float = 1f

    /** 眼睑曲率调速：控制闭合/睁开弧线的圆润程度（0.4=平直，1=默认，1.8=明显拱起） */
    var lidCurve: Float = 1f

    /** 左右眼睑非对称强度（0=完全对称，1=默认） */
    var lidAsym: Float = 1f

    var color: Int = 0xFF83E8FF.toInt()
    var colorPreset: String = ColorPreset.DEFAULT.id
    var renderMode: RenderMode = RenderMode.GLOW
    var gradientStrength: Float = 0.42f
    var glowStrength: Float = 0.40f
    var brightness: Float = 1f

    var blinkMinSec: Float = 2.6f
    var blinkMaxSec: Float = 6.4f
    var animSpeed: Float = 1f
    var gazeScale: Float = 1f
    var idleEnabled: Boolean = true
    var oledDrift: Boolean = true

    /** 自主小动作 / 意图行为频率倍率：0.3=很安静，2=活跃 */
    var behaviorRate: Float = 1f

    // ---------------- Phase 1.6：面部表情系统 ----------------

    /** 瞳孔风格与参数 */
    var pupilMode: PupilMode = PupilMode.DEFAULT
    var pupilSize: Float = 0.40f
    var pupilGain: Float = 1f
    var pupilAlpha: Float = 1f
    var highlightSize: Float = 0.34f

    /** 各面部元素的可见度倍率（0 = 完全关闭，便于对比测试） */
    var noseShow: Float = 1f
    var cheekShow: Float = 1f
    var browShow: Float = 1f
    var auxShow: Float = 1f

    /** 五官布局与动作幅度 */
    var mouthScale: Float = 1f
    var mouthGap: Float = 1f
    var browGap: Float = 1f
    var noseGap: Float = 1f
    var eyeGap: Float = 1f
    var faceScale: Float = 1f
    var motionScale: Float = 1f
    var lipSync: Float = 1f

    /** 调试用强制形态（空 = 交给情绪表决定） */
    var mouthOverride: String = ""
    var noseShape: String = "tri"
    var auxOverride: String = ""

    /** 调试用强制张嘴度（<0 = 跟随情绪/语音） */
    var mouthOpenOverride: Float = -1f

    fun copyFrom(other: EyeConfig) {
        style = other.style
        widthPx = other.widthPx
        heightPx = other.heightPx
        spacingPx = other.spacingPx
        centerYRatio = other.centerYRatio
        squareness = other.squareness
        curvature = other.curvature
        lidCurve = other.lidCurve
        lidAsym = other.lidAsym
        color = other.color
        colorPreset = other.colorPreset
        renderMode = other.renderMode
        gradientStrength = other.gradientStrength
        glowStrength = other.glowStrength
        brightness = other.brightness
        blinkMinSec = other.blinkMinSec
        blinkMaxSec = other.blinkMaxSec
        animSpeed = other.animSpeed
        gazeScale = other.gazeScale
        idleEnabled = other.idleEnabled
        oledDrift = other.oledDrift
        behaviorRate = other.behaviorRate
        pupilMode = other.pupilMode
        pupilSize = other.pupilSize
        pupilGain = other.pupilGain
        pupilAlpha = other.pupilAlpha
        highlightSize = other.highlightSize
        noseShow = other.noseShow
        cheekShow = other.cheekShow
        browShow = other.browShow
        auxShow = other.auxShow
        mouthScale = other.mouthScale
        mouthGap = other.mouthGap
        browGap = other.browGap
        noseGap = other.noseGap
        eyeGap = other.eyeGap
        faceScale = other.faceScale
        motionScale = other.motionScale
        lipSync = other.lipSync
        mouthOverride = other.mouthOverride
        noseShape = other.noseShape
        auxOverride = other.auxOverride
        mouthOpenOverride = other.mouthOpenOverride
    }

    fun reset() {
        copyFrom(EyeConfig())
    }

    /** 应用颜色预设（同时写入 color 与 preset id）。 */
    fun applyColorPreset(preset: ColorPreset) {
        colorPreset = preset.id
        color = 0xFF000000.toInt() or preset.rgb
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("style", style.id)
        put("eye_width", widthPx.toDouble())
        put("eye_height", heightPx.toDouble())
        put("eye_spacing", spacingPx.toDouble())
        put("center_y", centerYRatio.toDouble())
        put("squareness", squareness.toDouble())
        put("curvature", curvature.toDouble())
        put("lid_curve", lidCurve.toDouble())
        put("lid_asym", lidAsym.toDouble())
        put("color", String.format("#%06X", color and 0xFFFFFF))
        put("color_preset", colorPreset)
        put("render_mode", renderMode.id)
        put("gradient", gradientStrength.toDouble())
        put("glow", glowStrength.toDouble())
        put("brightness", brightness.toDouble())
        put("blink_min", blinkMinSec.toDouble())
        put("blink_max", blinkMaxSec.toDouble())
        put("anim_speed", animSpeed.toDouble())
        put("gaze_scale", gazeScale.toDouble())
        put("idle", idleEnabled)
        put("oled_drift", oledDrift)
        put("behavior_rate", behaviorRate.toDouble())
        put("pupil_mode", pupilMode.id)
        put("pupil_size", pupilSize.toDouble())
        put("pupil_gain", pupilGain.toDouble())
        put("pupil_alpha", pupilAlpha.toDouble())
        put("highlight", highlightSize.toDouble())
        put("nose_show", noseShow.toDouble())
        put("cheek_show", cheekShow.toDouble())
        put("brow_show", browShow.toDouble())
        put("aux_show", auxShow.toDouble())
        put("mouth_scale", mouthScale.toDouble())
        put("mouth_gap", mouthGap.toDouble())
        put("brow_gap", browGap.toDouble())
        put("nose_gap", noseGap.toDouble())
        put("eye_gap", eyeGap.toDouble())
        put("face_scale", faceScale.toDouble())
        put("motion_scale", motionScale.toDouble())
        put("lip_sync", lipSync.toDouble())
        put("nose_shape", noseShape)
    }

    fun apply(json: JSONObject) {
        if (json.has("style")) style = EyeStyle.from(json.optString("style", style.id))
        if (json.has("eye_width")) widthPx = json.optDouble("eye_width", widthPx.toDouble()).toFloat()
        if (json.has("eye_height")) heightPx = json.optDouble("eye_height", heightPx.toDouble()).toFloat()
        if (json.has("eye_spacing")) spacingPx = json.optDouble("eye_spacing", spacingPx.toDouble()).toFloat()
        if (json.has("center_y")) centerYRatio = json.optDouble("center_y", centerYRatio.toDouble()).toFloat()
        if (json.has("squareness")) squareness = json.optDouble("squareness", squareness.toDouble()).toFloat()
        if (json.has("curvature")) curvature = json.optDouble("curvature", curvature.toDouble()).toFloat()
        if (json.has("lid_curve")) lidCurve = json.optDouble("lid_curve", lidCurve.toDouble()).toFloat()
        if (json.has("lid_asym")) lidAsym = json.optDouble("lid_asym", lidAsym.toDouble()).toFloat()
        if (json.has("color_preset")) {
            ColorPreset.from(json.optString("color_preset"))?.let { applyColorPreset(it) }
        }
        if (json.has("color")) parseColor(json.optString("color"))?.let { color = it }
        if (json.has("render_mode")) renderMode = RenderMode.from(json.optString("render_mode"))
        if (json.has("gradient")) gradientStrength = json.optDouble("gradient", gradientStrength.toDouble()).toFloat()
        if (json.has("glow")) glowStrength = json.optDouble("glow", glowStrength.toDouble()).toFloat()
        if (json.has("brightness")) brightness = json.optDouble("brightness", brightness.toDouble()).toFloat()
        if (json.has("blink_min")) blinkMinSec = json.optDouble("blink_min", blinkMinSec.toDouble()).toFloat()
        if (json.has("blink_max")) blinkMaxSec = json.optDouble("blink_max", blinkMaxSec.toDouble()).toFloat()
        if (json.has("anim_speed")) animSpeed = json.optDouble("anim_speed", animSpeed.toDouble()).toFloat()
        if (json.has("gaze_scale")) gazeScale = json.optDouble("gaze_scale", gazeScale.toDouble()).toFloat()
        if (json.has("idle")) idleEnabled = json.optBoolean("idle", idleEnabled)
        if (json.has("oled_drift")) oledDrift = json.optBoolean("oled_drift", oledDrift)
        if (json.has("behavior_rate")) behaviorRate = json.optDouble("behavior_rate", behaviorRate.toDouble()).toFloat()
        if (json.has("pupil_mode")) pupilMode = PupilMode.from(json.optString("pupil_mode"))
        if (json.has("pupil_size")) pupilSize = json.optDouble("pupil_size", pupilSize.toDouble()).toFloat()
        if (json.has("pupil_gain")) pupilGain = json.optDouble("pupil_gain", pupilGain.toDouble()).toFloat()
        if (json.has("pupil_alpha")) pupilAlpha = json.optDouble("pupil_alpha", pupilAlpha.toDouble()).toFloat()
        if (json.has("highlight")) highlightSize = json.optDouble("highlight", highlightSize.toDouble()).toFloat()
        if (json.has("nose_show")) noseShow = json.optDouble("nose_show", noseShow.toDouble()).toFloat()
        if (json.has("cheek_show")) cheekShow = json.optDouble("cheek_show", cheekShow.toDouble()).toFloat()
        if (json.has("brow_show")) browShow = json.optDouble("brow_show", browShow.toDouble()).toFloat()
        if (json.has("aux_show")) auxShow = json.optDouble("aux_show", auxShow.toDouble()).toFloat()
        if (json.has("mouth_scale")) mouthScale = json.optDouble("mouth_scale", mouthScale.toDouble()).toFloat()
        if (json.has("mouth_gap")) mouthGap = json.optDouble("mouth_gap", mouthGap.toDouble()).toFloat()
        if (json.has("brow_gap")) browGap = json.optDouble("brow_gap", browGap.toDouble()).toFloat()
        if (json.has("nose_gap")) noseGap = json.optDouble("nose_gap", noseGap.toDouble()).toFloat()
        if (json.has("eye_gap")) eyeGap = json.optDouble("eye_gap", eyeGap.toDouble()).toFloat()
        if (json.has("face_scale")) faceScale = json.optDouble("face_scale", faceScale.toDouble()).toFloat()
        if (json.has("motion_scale")) motionScale = json.optDouble("motion_scale", motionScale.toDouble()).toFloat()
        if (json.has("lip_sync")) lipSync = json.optDouble("lip_sync", lipSync.toDouble()).toFloat()
        if (json.has("nose_shape")) noseShape = json.optString("nose_shape", noseShape)
    }

    companion object {
        /** 支持 "#RRGGBB" / "RRGGBB" / 十六进制整数 */
        fun parseColor(text: String?): Int? {
            if (text == null) return null
            val t = text.trim().removePrefix("#")
            return try {
                val rgb = t.toLong(16).toInt() and 0xFFFFFF
                0xFF000000.toInt() or rgb
            } catch (e: NumberFormatException) {
                null
            }
        }
    }
}

/** 由屏幕尺寸 + 配置解析出的实际几何。每帧只更新数值，不产生对象。 */
class EyeLayout {
    var eyeW = 0f
    var eyeH = 0f
    var spacing = 0f
    var cxLeft = 0f
    var cxRight = 0f
    var cy = 0f
    var squareness = 2.2f
    var domeTop = 0.2f
    var domeBot = 0.2f
    var taper = 0f
    var almond = false
    var bezier = false
    var tipSharpness = 0.8f
    var midBias = 0.5f
    var lidCurve = 1f
    var lidAsym = 1f
    var lidSkew = 0f

    fun update(cfg: EyeConfig, screenW: Int, screenH: Int) {
        val preset = StylePreset.of(cfg.style)
        val h = screenH.toFloat()
        val w = screenW.toFloat()
        // A/B/C 以高度为宽度基准（保持 Phase 1 观感不变）；D 以宽度为基准（符合设计比例）
        val basisW = if (preset.widthBasisW) w else h
        eyeW = if (cfg.widthPx > 0f) cfg.widthPx else basisW * preset.widthRatio
        eyeH = if (cfg.heightPx > 0f) cfg.heightPx else h * preset.heightRatio
        spacing = if (cfg.spacingPx > 0f) cfg.spacingPx else basisW * preset.spacingRatio
        squareness = if (cfg.squareness > 0f) cfg.squareness else preset.squareness
        domeTop = preset.domeTop * cfg.curvature
        domeBot = preset.domeBot * cfg.curvature
        taper = preset.taper
        almond = preset.almond
        bezier = preset.bezier
        tipSharpness = (preset.tipSharpness * cfg.curvature).coerceIn(0.5f, 1.1f)
        midBias = preset.midBias
        lidCurve = cfg.lidCurve.coerceIn(0.3f, 2.5f)
        lidAsym = cfg.lidAsym.coerceIn(0f, 2f)
        lidSkew = preset.lidSkew
        val cyRatio = if (cfg.centerYRatio > 0f) cfg.centerYRatio else preset.centerY
        cy = h * cyRatio
        cxLeft = w * 0.5f - spacing * 0.5f
        cxRight = w * 0.5f + spacing * 0.5f
    }
}
