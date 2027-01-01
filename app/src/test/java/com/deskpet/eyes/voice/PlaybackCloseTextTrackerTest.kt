package com.deskpet.eyes.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCloseTextTrackerTest {
    @Test
    fun `最终转录完成后播放期候选仍能识别自身复述`() {
        val tracker = PlaybackCloseTextTracker()
        tracker.beginResponse()
        tracker.append("好，")
        tracker.append("我先停下。")
        tracker.finish("你可以说闭嘴，但这是在复述一个口令，不是真的让你闭嘴，也不是让你别说了。")
        assertTrue(tracker.contains("闭嘴"))
        assertTrue(tracker.contains("别说了"))
        assertFalse(tracker.contains("住口"))
    }

    @Test
    fun `最终转录前到达的候选使用流式文本且空最终文本保留前文`() {
        val tracker = PlaybackCloseTextTracker()
        tracker.beginResponse()
        tracker.append("你可以说闭嘴，但这是在复述口令。")
        assertTrue(tracker.contains("闭嘴"))
        tracker.finish("")
        assertTrue(tracker.contains("闭嘴"))
    }

    @Test
    fun `只有明确关闭口令可以进入quiet其他KWS文本必须拒绝`() {
        assertTrue(isPlaybackCloseCommand("闭嘴"))
        assertTrue(isPlaybackCloseCommand("别说了"))
        assertFalse(isPlaybackCloseCommand("朵朵你好呀"))
        assertFalse(isPlaybackCloseCommand("你好呀朵朵，很高兴认识你"))
        assertFalse(isPlaybackCloseCommand(""))
    }

    @Test
    fun `下一回复不会继承上一回复的关闭词`() {
        val tracker = PlaybackCloseTextTracker()
        tracker.beginResponse()
        tracker.finish("上一回复包含闭嘴")
        tracker.beginResponse()
        tracker.append("新的普通回答")
        assertFalse(tracker.contains("闭嘴"))
    }
}
