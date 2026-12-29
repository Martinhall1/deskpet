package com.deskpet.eyes

import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.voice.VoiceSession

/**
 * 引擎实例持有者，供 Debug 版本的广播控制通道使用。
 * 正式版（release）不包含任何调试入口：接收器只声明在 debug 源集中。
 */
object EngineHolder {
    @Volatile
    var engine: EyeEngine? = null

    @Volatile
    var view: EyeView? = null

    @Volatile
    var boop: BoopFaceView? = null

    @Volatile
    var setVisualMode: ((String) -> Unit)? = null

    @Volatile
    var visualMode: String = "d"

    @Volatile
    var voice: VoiceSession? = null

    @Volatile
    var presence: com.deskpet.eyes.platform.camera.PresenceController? = null

    @Volatile
    var power: com.deskpet.eyes.platform.power.PowerModeManager? = null

    @Volatile
    var alarm: com.deskpet.eyes.server.AlarmController? = null

    /** P4.7 人格成长与情绪连续性 */
    @Volatile
    var persona: com.deskpet.eyes.core.persona.PersonaEngine? = null

    /** P4.8 主动关怀与交流 */
    @Volatile
    var proactive: com.deskpet.eyes.core.proactive.ProactiveManager? = null
}
