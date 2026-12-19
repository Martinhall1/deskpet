package com.deskpet.eyes.engine.character

import java.util.Locale

/**
 * 三种独立的视觉方向（Phase 1.5 补充需求）。
 *
 * - EYES：方案A，保留并沿用现有的贝塞尔主视觉眼睛。
 * - FACE：方案B，极简完整面部（眼睛 + 小嘴 + 眉毛 + 必要时耳朵 + 少量情绪辅助元素）。
 * - PUPPY：方案C，极简全身小狗（大头小身体、可动耳尾、短小四肢）。
 */
enum class CharacterKind(val id: String, val label: String, val short: String) {
    EYES("a", "方案A 极简眼睛", "A"),
    FACE("b", "方案B 极简面部", "B"),
    PUPPY("c", "方案C 极简小狗", "C");

    companion object {
        val DEFAULT = EYES

        fun from(value: String?): CharacterKind? {
            val v = value?.trim()?.lowercase(Locale.US) ?: return null
            return entries.firstOrNull { it.id == v || it.name.lowercase(Locale.US) == v }
        }
    }
}

/**
 * 角色姿态 / 动作。方案C 的每个姿态都是一组参数目标，由弹簧阻尼平滑过渡；
 * 方案A/B 复用同一套姿态指令，映射为对应的表情与微动效（保持行为语义一致）。
 */
enum class PetPose(val id: String, val label: String) {
    IDLE("idle", "自然待机"),
    SIT("sit", "安静坐着"),
    LISTEN("listen", "聆听"),
    HAPPY("happy", "开心"),
    TILT("tilt", "歪头观察"),
    WAG("wag", "摇尾巴"),
    PERK("perk", "竖起耳朵"),
    LIE("lie", "趴下休息"),
    PAW("paw", "抬起小爪子"),
    HOP("hop", "开心蹦一下"),
    PEEK("peek", "左右探头"),
    LEAN("lean", "凑近屏幕"),
    STRETCH("stretch", "伸懒腰"),
    YAWN("yawn", "打哈欠"),
    CURL("curl", "蜷缩"),
    STARTLE("startle", "突然清醒"),
    SHY("shy", "害羞躲开"),
    APPROACH("approach", "好奇靠近"),
    SLEEP("sleep", "睡觉");

    companion object {
        fun from(value: String?): PetPose? {
            val v = value?.trim()?.lowercase(Locale.US) ?: return null
            return entries.firstOrNull { it.id == v || it.name.lowercase(Locale.US) == v }
        }
    }
}
