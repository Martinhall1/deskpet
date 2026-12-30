package com.deskpet.eyes.core.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PendingSpeakerBackfillTest {
    @Test
    fun `turn insert失败或抛异常不消费pending`() {
        val pending = PendingSpeakerBackfill<String>()
        pending.put("s1_t1", 100L, "owner_male")

        assertFalse(pending.commit("s1_t1") { false })
        assertEquals("owner_male", pending.peek("s1_t1"))
        try {
            pending.commit("s1_t1") { throw IllegalStateException("insert failed") }
            fail("exception should propagate")
        } catch (_: IllegalStateException) {
        }
        assertEquals("owner_male", pending.peek("s1_t1"))

        assertTrue(pending.commit("s1_t1") { speaker ->
            assertEquals("owner_male", speaker)
            true
        })
        assertNull(pending.peek("s1_t1"))
    }

    @Test
    fun `turn update失败不消费pending且成功只消费同一快照`() {
        val pending = PendingSpeakerBackfill<String>()
        pending.put("s2_t3", 100L, "owner_female")

        assertFalse(pending.commit("s2_t3") { speaker ->
            assertEquals("owner_female", speaker)
            false
        })
        assertEquals("owner_female", pending.peek("s2_t3"))
        assertTrue(pending.commit("s2_t3") { true })
        assertNull(pending.peek("s2_t3"))
    }
}
