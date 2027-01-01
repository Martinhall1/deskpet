package com.deskpet.eyes.platform.wakeword

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordKeywordTest {
    @Test
    fun onlyExactOfficialWakeKeywordsAreAccepted() {
        assertTrue(isOfficialWakeKeyword("你好朵朵"))
        assertTrue(isOfficialWakeKeyword("朵朵你好"))
        assertFalse(isOfficialWakeKeyword("朵朵你好呀"))
        assertFalse(isOfficialWakeKeyword("你好呀朵朵"))
        assertFalse(isOfficialWakeKeyword("__REJECT_HALUO"))
        assertFalse(isOfficialWakeKeyword("闭嘴"))
        assertFalse(isOfficialWakeKeyword(""))
    }
}
