package com.deskpet.eyes.debug

import android.util.Base64
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.engine.BehaviorState
import com.deskpet.eyes.engine.BlinkType
import com.deskpet.eyes.engine.ColorPreset
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeConfig
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.EyeStyle
import com.deskpet.eyes.engine.GazeIntent
import com.deskpet.eyes.engine.MicroAction
import com.deskpet.eyes.engine.RenderMode
import com.deskpet.eyes.engine.PupilMode
import com.deskpet.eyes.engine.VoiceVisualState
import com.deskpet.eyes.engine.character.CharacterKind
import com.deskpet.eyes.engine.character.PetPose
import org.json.JSONObject
import java.util.Locale

/**
 * 调试命令解析。命令通过 adb 广播 "cmd" 字符串传入，返回单行 JSON 结果（写入 logcat）。
 *
 * 命令一览（Phase 1.5 扩充）：
 *   style A|B|C|D
 *   char a|b|c|d                                      A 眼睛 / B 面部 / C 小狗 / D BoopFace
 *   boop status | skin <id|0> | shape <name> | view <2d|3d>
 *   pose <idle|sit|listen|happy|tilt|wag|perk|lie|paw|hop|peek|lean|stretch|yawn|curl|startle|shy|approach|sleep>
 *   action <同上> [durationMs]                        一次性动作，到期回到基础姿态
 *   color ice_blue|cyan|mint|warm_white|#RRGGBB
 *   render solid|gradient|glow
 *   emotion <name> [intensity 0..1] [durationMs]     共 14 种
 *   look <x> <y>            x/y 归一化 -1..1
 *   blink [normal|slow|double|half] | wink <left|right>
 *   micro <idea|bored|glance|cross|one_big|struggle|doze_wake|focus_user|relax_blink>
 *   intent <observe_left|observe_right|observe_around|notice|think|daze|none>
 *   voice_state <CONNECTING|LISTENING|THINKING|SPEAKING|ERROR|NONE>
 *   blinklog [windowMs]                最近眨眼记录（默认 60s）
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

                "char" -> {
                    val arg = args.getOrNull(1)
                    if (arg.equals("d", true) || arg.equals("boop", true)) {
                        val switch = EngineHolder.setVisualMode ?: return err("activity_not_ready")
                        switch("d")
                        return JSONObject().put("ok", true).put("character", "d").toString()
                    }
                    val kind = CharacterKind.from(arg) ?: return err("unknown_character")
                    val switch = EngineHolder.setVisualMode
                    if (switch != null) switch(kind.id) else engine.setCharacter(kind)
                    ok(engine)
                }

                "boop" -> {
                    val view = EngineHolder.boop ?: return err("boop_not_active")
                    when (args.getOrNull(1)?.lowercase(Locale.US)) {
                        "status", null -> view.statusJson()
                        "skin" -> {
                            val id = args.getOrNull(2)?.toIntOrNull() ?: return err("invalid_skin")
                            if (id < 0) return err("invalid_skin")
                            view.setSkin(id)
                            view.statusJson()
                        }
                        "shape" -> {
                            val shape = args.getOrNull(2) ?: return err("missing_shape")
                            if (!view.setHeadShape(shape)) return err("unknown_shape")
                            view.statusJson()
                        }
                        "view" -> {
                            val mode = args.getOrNull(2) ?: return err("missing_view")
                            if (!view.setViewMode(mode)) return err("unknown_view")
                            view.statusJson()
                        }
                        "gaze" -> {
                            when (args.getOrNull(2)?.lowercase(Locale.US)) {
                                "on" -> view.setIdleGaze(true)
                                "off" -> view.setIdleGaze(false)
                                else -> return err("unknown_gaze")
                            }
                            view.statusJson()
                        }
                        "scale" -> {
                            val scale = args.getOrNull(2)?.toFloatOrNull() ?: return err("invalid_scale")
                            if (!view.setSizeScale(scale)) return err("scale_range_1.0_1.35")
                            view.statusJson()
                        }
                        "pupil" -> {
                            when (args.getOrNull(2)?.lowercase(Locale.US)) {
                                "size" -> {
                                    val size = args.getOrNull(3)?.toIntOrNull() ?: return err("invalid_pupil_size")
                                    if (!view.setPupilSize(size)) return err("pupil_sizes_40_55_70")
                                }
                                "highlight" -> when (args.getOrNull(3)?.lowercase(Locale.US)) {
                                    "on" -> view.setPupilHighlight(true)
                                    "off" -> view.setPupilHighlight(false)
                                    else -> return err("unknown_highlight")
                                }
                                "gaze" -> if (!view.setPupilGaze(args.getOrNull(3) ?: "auto")) return err("unknown_pupil_gaze")
                                else -> return err("unknown_pupil_command")
                            }
                            view.statusJson()
                        }
                        else -> err("unknown_boop_command")
                    }
                }

                "pose" -> {
                    val pose = PetPose.from(args.getOrNull(1)) ?: return err("unknown_pose")
                    engine.setPose(pose)
                    ok(engine)
                }

                "action" -> {
                    val pose = PetPose.from(args.getOrNull(1)) ?: return err("unknown_pose")
                    val dur = args.getOrNull(2)?.toLongOrNull() ?: 900L
                    engine.playPoseAction(pose, dur)
                    ok(engine)
                }

                "pupil" -> {
                    engine.config.pupilMode = PupilMode.from(args.getOrNull(1))
                    ok(engine)
                }

                "mouth" -> {
                    val v = args.getOrNull(1) ?: "auto"
                    engine.config.mouthOverride = if (v == "auto") "" else v.uppercase(Locale.US)
                    ok(engine)
                }

                "nose" -> {
                    engine.config.noseShape = args.getOrNull(1) ?: "tri"
                    ok(engine)
                }

                "aux" -> {
                    val v = args.getOrNull(1) ?: "none"
                    engine.config.auxOverride = if (v == "none") "" else v
                    ok(engine)
                }

                "lipdemo" -> {
                    engine.startLipDemo(args.getOrNull(1)?.toLongOrNull() ?: 8000L)
                    ok(engine)
                }

                "color" -> {
                    val arg = args.getOrNull(1) ?: return err("missing_color")
                    val preset = ColorPreset.from(arg)
                    if (preset != null) {
                        engine.setColorPreset(preset)
                    } else {
                        EyeConfig.parseColor(arg)?.let { engine.config.color = it }
                    }
                    ok(engine)
                }

                "render" -> {
                    engine.config.renderMode = RenderMode.from(args.getOrNull(1))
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
                    engine.blink(parseBlinkType(args.getOrNull(1)))
                    ok(engine)
                }

                "wink" -> {
                    engine.wink(parseSide(args.getOrNull(1)))
                    ok(engine)
                }

                "micro" -> {
                    val a = MicroAction.from(args.getOrNull(1)) ?: return err("unknown_micro")
                    engine.playMicroForDebug(a)
                    ok(engine)
                }

                "intent" -> {
                    val name = args.getOrNull(1)?.lowercase(Locale.US) ?: "none"
                    val it = GazeIntent.entries.firstOrNull { g -> g.id == name || g.name.equals(name, true) }
                        ?: GazeIntent.NONE
                    engine.playIntentForDebug(it)
                    ok(engine)
                }

                "voice_state" -> {
                    engine.setVoiceState(VoiceVisualState.from(args.getOrNull(1)))
                    ok(engine)
                }

                "blinklog" -> {
                    val window = args.getOrNull(1)?.toLongOrNull() ?: 60_000L
                    val limit = args.getOrNull(2)?.toIntOrNull() ?: 20
                    "{\"ok\":true,\"blink\":" + engine.blinkLogJson(window, limit) + "}"
                }

                "frames" -> {
                    engine.frameReset?.invoke()
                    "{\"ok\":true,\"frames\":${engine.frameStatsProvider?.invoke() ?: "{\"n\":0}"}}"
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
            "lid_curve" -> c.lidCurve = value.toFloat()
            "lid_asym" -> c.lidAsym = value.toFloat()
            "color" -> EyeConfig.parseColor(value)?.let { c.color = it }
            "color_preset" -> {
                ColorPreset.from(value)?.let { c.applyColorPreset(it) } ?: run {
                    throw IllegalArgumentException("unknown_preset:$value")
                }
            }
            "render_mode" -> c.renderMode = RenderMode.from(value)
            "gradient" -> c.gradientStrength = value.toFloat()
            "glow" -> c.glowStrength = value.toFloat()
            "brightness" -> c.brightness = value.toFloat()
            "blink_min" -> c.blinkMinSec = value.toFloat()
            "blink_max" -> c.blinkMaxSec = value.toFloat()
            "anim_speed" -> c.animSpeed = value.toFloat()
            "gaze_scale" -> c.gazeScale = value.toFloat()
            "behavior_rate" -> c.behaviorRate = value.toFloat()
            "idle" -> c.idleEnabled = asBool(value)
            "oled_drift" -> c.oledDrift = asBool(value)
            // Phase 1.6 面部表情系统
            "pupil_mode" -> c.pupilMode = PupilMode.from(value)
            "pupil_size" -> c.pupilSize = value.toFloat()
            "pupil_gain" -> c.pupilGain = value.toFloat()
            "pupil_alpha" -> c.pupilAlpha = value.toFloat()
            "highlight" -> c.highlightSize = value.toFloat()
            "nose_show" -> c.noseShow = value.toFloat()
            "cheek_show" -> c.cheekShow = value.toFloat()
            "brow_show" -> c.browShow = value.toFloat()
            "aux_show" -> c.auxShow = value.toFloat()
            "mouth_scale" -> c.mouthScale = value.toFloat()
            "mouth_gap" -> c.mouthGap = value.toFloat()
            "brow_gap" -> c.browGap = value.toFloat()
            "nose_gap" -> c.noseGap = value.toFloat()
            "eye_gap" -> c.eyeGap = value.toFloat()
            "face_scale" -> c.faceScale = value.toFloat()
            "motion_scale" -> c.motionScale = value.toFloat()
            "lip_sync" -> c.lipSync = value.toFloat()
            "nose_shape" -> c.noseShape = value
            "mouth_override" -> c.mouthOverride = if (value == "auto") "" else value
            "mouth_open" -> c.mouthOpenOverride = value.toFloat()
            "aux_override" -> c.auxOverride = if (value == "none") "" else value
            else -> throw IllegalArgumentException("unknown_key:$key")
        }
        engine.refreshLayout()
    }

    private fun parseBlinkType(v: String?): BlinkType = when (v?.lowercase(Locale.US)) {
        "slow" -> BlinkType.SLOW
        "double" -> BlinkType.DOUBLE
        "half" -> BlinkType.HALF
        "wink" -> BlinkType.WINK
        else -> BlinkType.NORMAL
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
