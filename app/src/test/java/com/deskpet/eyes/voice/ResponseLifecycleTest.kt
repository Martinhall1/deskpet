package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponseLifecycleTest {
    @Test
    fun `工具结果在活动回答期间等待done后再创建`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolFinished("c1")

        assertFalse(state.requestResponse("tool:c1"))
        val done = state.onResponseDone("r1")

        assertTrue(done.accept)
        assertEquals("tool:c1", done.createSource)
        assertTrue(state.isActive.not())
    }

    @Test
    fun `多工具只创建一次且等待最后工具结果`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolStarted("c2")
        state.onToolFinished("c1")

        assertFalse(state.requestResponse("tool:c1"))
        assertEquals(null, state.onResponseDone("r1").createSource)
        state.onToolFinished("c2")
        assertTrue(state.requestResponse("tool:c2"))

        state.onResponseCreated("r2")
        assertEquals(null, state.onResponseDone("r2").createSource)
    }

    @Test
    fun `创建在途时重复请求不并发发送`() {
        val state = ResponseLifecycle()
        assertTrue(state.requestResponse("inject:1"))
        assertFalse(state.requestResponse("inject:2"))

        state.onResponseCreated("r1")
        assertEquals(null, state.onResponseDone("r1").createSource)
    }

    @Test
    fun `迟到done不能释放新回答`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r2")

        val late = state.onResponseDone("r1")

        assertFalse(late.accept)
        assertTrue(state.isActive)
        assertEquals(null, late.createSource)
    }

    @Test
    fun `创建在途时旧done不能取消新请求`() {
        val state = ResponseLifecycle()
        assertTrue(state.requestResponse("tool:new"))

        val late = state.onResponseDone("old")

        assertFalse(late.accept)
        state.onResponseCreated("new")
        assertTrue(state.isActive)
    }

    @Test
    fun `取消会清除已排队创建`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        assertFalse(state.requestResponse("inject:old"))

        state.cancelPendingResponse()
        val done = state.onResponseDone("r1")

        assertTrue(done.accept)
        assertEquals(null, done.createSource)
    }

    @Test
    fun `发送失败允许后续重试且重连清空旧状态`() {
        val state = ResponseLifecycle()
        assertTrue(state.requestResponse("tool:c1"))
        state.responseCreateFailed("tool:c1")
        assertTrue(state.requestResponse("tool:c1"))

        state.onResponseCreated("r1")
        state.onToolStarted("c2")
        state.reset()
        assertFalse(state.isActive)
        assertTrue(state.requestResponse("inject:new"))
    }
}
