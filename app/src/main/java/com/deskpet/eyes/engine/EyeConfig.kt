package com.deskpet.eyes.engine

import org.json.JSONObject

/** 三套基础造型。几何比例以屏幕高度为基准，保证不同分辨率下观感一致。 */
enum class EyeStyle(val id: String, val label: String) {
    A("A", "圆润竖向"),
    B("B", "柔和圆角"),
    C("C", "眼睑曲线");

    companion object {
        fun from(value: String): EyeStyle =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) } ?: A
    }
}

/**
 * 造型几何预设（相对屏幕高度 H 的比例）。
 * @param squareness 方圆度：仅 oval 形态使用，2=椭圆，数值越大越接近圆角矩形
 * @param domeTop 上眼睑中段拱起强度（oval 形态）
 * @param domeBot 下眼睑中段拱起强度（oval 形态）
 * @param taper 上下宽窄差：负值上宽下窄（可爱），0 对称
 * @param almond 是否使用杏仁形（左右收尖的拟人眼形）
 * @param tipSharpness 杏仁形的眼角尖锐度（0.5=圆，1=尖）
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
) {
    companion object {
        fun of(style: EyeStyle): StylePreset = when (style) {
            // 竖向圆润、下窄上圆，偏向可爱
            EyeStyle.A -> StylePreset(0.195f, 0.345f, 0.415f, 2.20f, 0.12f, 0.06f, -0.07f, false, 0f, 0.5f)
            // 柔和圆角矩形，偏科技
            EyeStyle.B -> StylePreset(0.250f, 0.295f, 0.435f, 3.90f, 0.10f, 0.08f, 0f, false, 0f, 0.5f)
            // 横向杏仁形 + 上缘强弧线，偏拟人情绪
            EyeStyle.C -> StylePreset(0.360f, 0.245f, 0.470f, 2.60f, 0.55f, 0.15f, 0f, true, 0.80f, 0.45f)
        }
    }
}

/** 运行时可变参数，全部可通过调试通道实时修改。 */
class EyeConfig {
    var style: EyeStyle = EyeStyle.A

    /** >0 时覆盖造型比例（单位 px） */
    var widthPx: Float = 0f
    var heightPx: Float = 0f
    var spacingPx: Float = 0f
    var centerYRatio: Float = 0.5f

    /** >0 时覆盖方圆度（2=椭圆，数值越大越接近圆角矩形） */
    var squareness: Float = 0f

    /** 眼睑弧线强度倍率（1=造型默认） */
    var curvature: Float = 1f

    var color: Int = 0xFF8FE9EA.toInt()
    var brightness: Float = 1f

    var blinkMinSec: Float = 2.5f
    var blinkMaxSec: Float = 7f
    var animSpeed: Float = 1f
    var gazeScale: Float = 1f
    var idleEnabled: Boolean = true
    var oledDrift: Boolean = true

    fun copyFrom(other: EyeConfig) {
        style = other.style
        widthPx = other.widthPx
        heightPx = other.heightPx
        spacingPx = other.spacingPx
        centerYRatio = other.centerYRatio
        squareness = other.squareness
        curvature = other.curvature
        color = other.color
        brightness = other.brightness
        blinkMinSec = other.blinkMinSec
        blinkMaxSec = other.blinkMaxSec
        animSpeed = other.animSpeed
        gazeScale = other.gazeScale
        idleEnabled = other.idleEnabled
        oledDrift = other.oledDrift
    }

    fun reset() {
        copyFrom(EyeConfig())
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("style", style.id)
        put("eye_width", widthPx.toDouble())
        put("eye_height", heightPx.toDouble())
        put("eye_spacing", spacingPx.toDouble())
        put("center_y", centerYRatio.toDouble())
        put("squareness", squareness.toDouble())
        put("curvature", curvature.toDouble())
        put("color", String.format("#%06X", color and 0xFFFFFF))
        put("brightness", brightness.toDouble())
        put("blink_min", blinkMinSec.toDouble())
        put("blink_max", blinkMaxSec.toDouble())
        put("anim_speed", animSpeed.toDouble())
        put("gaze_scale", gazeScale.toDouble())
        put("idle", idleEnabled)
        put("oled_drift", oledDrift)
    }

    fun apply(json: JSONObject) {
        if (json.has("style")) style = EyeStyle.from(json.optString("style", style.id))
        if (json.has("eye_width")) widthPx = json.optDouble("eye_width", widthPx.toDouble()).toFloat()
        if (json.has("eye_height")) heightPx = json.optDouble("eye_height", heightPx.toDouble()).toFloat()
        if (json.has("eye_spacing")) spacingPx = json.optDouble("eye_spacing", spacingPx.toDouble()).toFloat()
        if (json.has("center_y")) centerYRatio = json.optDouble("center_y", centerYRatio.toDouble()).toFloat()
        if (json.has("squareness")) squareness = json.optDouble("squareness", squareness.toDouble()).toFloat()
        if (json.has("curvature")) curvature = json.optDouble("curvature", curvature.toDouble()).toFloat()
        if (json.has("color")) parseColor(json.optString("color"))?.let { color = it }
        if (json.has("brightness")) brightness = json.optDouble("brightness", brightness.toDouble()).toFloat()
        if (json.has("blink_min")) blinkMinSec = json.optDouble("blink_min", blinkMinSec.toDouble()).toFloat()
        if (json.has("blink_max")) blinkMaxSec = json.optDouble("blink_max", blinkMaxSec.toDouble()).toFloat()
        if (json.has("anim_speed")) animSpeed = json.optDouble("anim_speed", animSpeed.toDouble()).toFloat()
        if (json.has("gaze_scale")) gazeScale = json.optDouble("gaze_scale", gazeScale.toDouble()).toFloat()
        if (json.has("idle")) idleEnabled = json.optBoolean("idle", idleEnabled)
        if (json.has("oled_drift")) oledDrift = json.optBoolean("oled_drift", oledDrift)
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
    var tipSharpness = 0.8f
    var midBias = 0.5f

    fun update(cfg: EyeConfig, screenW: Int, screenH: Int) {
        val preset = StylePreset.of(cfg.style)
        val h = screenH.toFloat()
        val w = screenW.toFloat()
        eyeW = if (cfg.widthPx > 0f) cfg.widthPx else h * preset.widthRatio
        eyeH = if (cfg.heightPx > 0f) cfg.heightPx else h * preset.heightRatio
        spacing = if (cfg.spacingPx > 0f) cfg.spacingPx else h * preset.spacingRatio
        squareness = if (cfg.squareness > 0f) cfg.squareness else preset.squareness
        domeTop = preset.domeTop * cfg.curvature
        domeBot = preset.domeBot * cfg.curvature
        taper = preset.taper
        almond = preset.almond
        tipSharpness = (preset.tipSharpness * cfg.curvature).coerceIn(0.5f, 1.1f)
        midBias = preset.midBias
        cy = h * cfg.centerYRatio
        cxLeft = w * 0.5f - spacing * 0.5f
        cxRight = w * 0.5f + spacing * 0.5f
    }
}
