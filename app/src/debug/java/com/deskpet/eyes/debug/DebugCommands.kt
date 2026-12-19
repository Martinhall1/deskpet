package com.deskpet.eyes.debug

import android.util.Base64
import com.deskpet.eyes.engine.BehaviorState
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeConfig
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.EyeStyle
import org.json.JSONObject
import java.util.Locale

/**
 * 调试命令解析。命令通过 adb 广播 "cmd" 字符串传入，返回单行 JSON 结果（写入 logcat）。
 *
 * 命令一览：
 *   style A|B|C
 *   emotion <name> [intensity 0..1] [durationMs]
 *   look <x> <y>            x/y 归一化 -1..1
 *   blink | wink <left|right>
 *   sleep | wake
 *   tap <screenX> <screenY>
 *   cfg <key> <value>
 *   import <base64-json> | export | state | reset
 */
object DebugCommands {

    fun handle(engine: EyeEngine, raw: String): String {
        val args = raw.trim().split(Regex("\\s+"))
        val cmd = args[0].lowercase(Locale.US)
        return try {
            when (cmd) {
                "style" -> {
                    val arg = args.getOrNull(1)
                    if (arg != null) engine.setStyle(EyeStyle.from(arg))
                    ok(engine)
                }

                "emotion" -> {
                    val name = args.getOrNull(1) ?: return err("missing_emotion")
                    val intensity = args.getOrNull(2)?.toFloatOrNull() ?: 1f
                    val duration = args.getOrNull(3)?.toLongOrNull() ?: 0L
                    engine.setEmotion(Emotion.from(name), intensity, duration)
                    ok(engine)
                }

                "look" -> {
                    engine.lookAt(args[1].toFloat(), args[2].toFloat())
                    ok(engine)
                }

                "blink" -> {
                    engine.blink()
                    ok(engine)
                }

                "wink" -> {
                    engine.wink(parseSide(args.getOrNull(1)))
                    ok(engine)
                }

                "sleep" -> {
                    engine.sleep()
                    ok(engine)
                }

                "wake" -> {
                    engine.wakeUp()
                    ok(engine)
                }

                "tap" -> {
                    val x = args[1].toFloat()
                    val y = args[2].toFloat()
                    val side = engine.hitTest(x, y)
                    if (side >= 0) engine.tapEye(side) else engine.lookAtScreen(x, y)
                    ok(engine)
                }

                "cfg" -> {
                    applyConfig(engine, args[1], args[2])
                    ok(engine)
                }

                "reset" -> {
                    engine.resetAll()
                    ok(engine)
                }

                "export" -> JSONObject()
                    .put("ok", true)
                    .put("config", engine.config.toJson())
                    .toString()

                "import" -> {
                    val text = String(Base64.decode(args[1], Base64.DEFAULT), Charsets.UTF_8)
                    engine.config.apply(JSONObject(text))
                    engine.refreshLayout()
                    ok(engine)
                }

                "state" -> engine.stateJson()

                "behavior" -> {
                    engine.setBehavior(
                        BehaviorState.entries.firstOrNull {
                            it.name.equals(args.getOrNull(1), ignoreCase = true)
                        } ?: BehaviorState.IDLE
                    )
                    ok(engine)
                }

                else -> err("unknown_command")
            }
        } catch (e: Exception) {
            err(e.javaClass.simpleName + ":" + (e.message ?: ""))
        }
    }

    private fun applyConfig(engine: EyeEngine, key: String, value: String) {
        val c = engine.config
        when (key) {
            "eye_width" -> c.widthPx = value.toFloat()
            "eye_height" -> c.heightPx = value.toFloat()
            "eye_spacing" -> c.spacingPx = value.toFloat()
            "eye_y" -> c.centerYRatio = value.toFloat()
            "squareness" -> c.squareness = value.toFloat()
            "curvature" -> c.curvature = value.toFloat()
            "color" -> EyeConfig.parseColor(value)?.let { c.color = it }
            "brightness" -> c.brightness = value.toFloat()
            "blink_min" -> c.blinkMinSec = value.toFloat()
            "blink_max" -> c.blinkMaxSec = value.toFloat()
            "anim_speed" -> c.animSpeed = value.toFloat()
            "gaze_scale" -> c.gazeScale = value.toFloat()
            "idle" -> c.idleEnabled = asBool(value)
            "oled_drift" -> c.oledDrift = asBool(value)
            else -> throw IllegalArgumentException("unknown_key:$key")
        }
        engine.refreshLayout()
    }

    private fun asBool(v: String): Boolean =
        v == "1" || v.equals("true", ignoreCase = true) || v.equals("on", ignoreCase = true)

    private fun parseSide(side: String?): Int = when {
        side == null -> 0
        side.equals("left", true) || side == "0" -> 0
        side.equals("right", true) || side == "1" -> 1
        else -> 0
    }

    /** 把 state JSON 提升为带 ok 字段的结果。 */
    private fun ok(engine: EyeEngine): String {
        val state = engine.stateJson()
        return "{\"ok\":true," + state.substring(1)
    }

    private fun err(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()
}
