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
        val tool = state.onToolFinished("c1", outputSent = true, source = "tool:c1")

        assertTrue(tool.accept)
        assertEquals(null, tool.createSource)
        val done = state.onResponseDone("r1")

        assertTrue(done.accept)
        assertEquals("tool:c1", done.createSource)
        assertTrue(state.isActive.not())
    }

    @Test
    fun `多工具同时返回且done交错只创建一次`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolStarted("c2")

        // c2 先发送成功，c1 尚未发送时收到 done。
        assertEquals(null, state.onToolFinished("c2", true, "tool:c2").createSource)
        assertEquals(null, state.onResponseDone("r1").createSource)
        val last = state.onToolFinished("c1", true, "tool:c1")
        assertTrue(last.accept)
        assertEquals("tool:c1", last.createSource)

        assertFalse(state.onToolFinished("c1", true, "tool:c1").accept)
        assertFalse(state.onResponseDone("r1").accept)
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

    @Test
    fun `最后工具结果发送前done不能提前创建`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolStarted("c2")
        assertEquals(null, state.onToolFinished("c1", true, "tool:c1").createSource)

        // c2 的结果尚未 send，done 只能结束 r1，不能消费 c1 排队的续答。
        val done = state.onResponseDone("r1")
        assertTrue(done.accept)
        assertEquals(null, done.createSource)

        val last = state.onToolFinished("c2", true, "tool:c2")
        assertTrue(last.accept)
        assertEquals("tool:c2", last.createSource)
    }

    @Test
    fun `工具结果发送失败不会沿用其它工具排队回答且可恢复`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolStarted("c2")
        assertEquals(null, state.onToolFinished("c1", true, "tool:c1").createSource)

        val failed = state.onToolFinished("c2", outputSent = false, source = "tool:c2")
        assertTrue(failed.accept)
        assertEquals(null, failed.createSource)
        assertEquals(null, state.onResponseDone("r1").createSource)

        // 失败不卡死生命周期；新的用户/注入请求可以显式创建，不自动重放旧工具请求。
        assertTrue(state.requestResponse("inject:after-failure"))
    }

    @Test
    fun `工具先失败其它工具后成功也不自动续答`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        state.onToolStarted("c2")
        assertTrue(state.onToolFinished("c1", false, "tool:c1").accept)
        assertEquals(null, state.onResponseDone("r1").createSource)

        val lateSuccess = state.onToolFinished("c2", true, "tool:c2")
        assertTrue(lateSuccess.accept)
        assertEquals(null, lateSuccess.createSource)
        assertTrue(state.requestResponse("inject:after-failure"))
    }

    @Test
    fun `取消后迟到工具不能重新排队回答`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        state.onToolStarted("c1")
        assertFalse(state.requestResponse("inject:old"))
        state.cancelPendingResponse()

        val late = state.onToolFinished("c1", true, "tool:c1")
        assertFalse(late.accept)
        assertEquals(null, late.createSource)
        assertEquals(null, state.onResponseDone("r1").createSource)
        assertTrue(state.requestResponse("inject:new"))
    }

    @Test
    fun `重连后旧工具和done不能触发新回答`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("old-response")
        state.onToolStarted("old-call")
        state.reset()
        assertTrue(state.requestResponse("inject:new"))

        val lateTool = state.onToolFinished("old-call", true, "tool:old-call")
        assertFalse(lateTool.accept)
        assertEquals(null, lateTool.createSource)
        assertFalse(state.onResponseDone("old-response").accept)

        state.onResponseCreated("new-response")
        assertTrue(state.isActive)
    }

    @Test
    fun `同id迟到done允许补用量但不创建新回答`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        assertTrue(state.onResponseDone("r1").accept)

        val duplicate = state.onResponseDone("r1")

        assertTrue(duplicate.accept)
        assertEquals(null, duplicate.createSource)
        assertFalse(state.isActive)
    }

    @Test
    fun `续答在途时旧id重复done只补用量`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        assertFalse(state.requestResponse("follow_up"))
        assertEquals("follow_up", state.onResponseDone("r1").createSource)

        val duplicate = state.onResponseDone("r1")

        assertFalse(duplicate.accept)
        assertTrue(duplicate.metadataOnly)
        assertEquals(null, duplicate.createSource)
    }

    @Test
    fun `重复done不能在创建发送失败后偷偷重试`() {
        val state = ResponseLifecycle()
        state.onResponseCreated("r1")
        assertFalse(state.requestResponse("inject:1"))
        assertEquals("inject:1", state.onResponseDone("r1").createSource)
        state.responseCreateFailed("inject:1")

        val duplicate = state.onResponseDone("r1")

        assertFalse(duplicate.accept)
        assertEquals(null, duplicate.createSource)
        assertTrue(state.requestResponse("inject:1"))
        state.onResponseCreated("r2")
        assertEquals(null, state.onResponseDone("r2").createSource)
    }
}
