package com.dsh.photobak.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class StatusCardTextTest {

    @Test
    fun `no tasks prompts to add one`() {
        val (title, detail) = StatusCardText.noHistory(0)
        assertEquals("尚未备份", title)
        assertEquals("先添加一个备份任务", detail)
    }

    @Test
    fun `tasks configured but no history does not prompt to add task`() {
        val (title, detail) = StatusCardText.noHistory(7)
        assertEquals("尚未备份", title)
        assertEquals("已配置 7 个任务，连上备份服务器后会自动执行", detail)
        assert(!detail.contains("添加")) { "有任务时不该再提示添加任务：$detail" }
    }

    @Test
    fun `single task uses singular wording`() {
        val detail = StatusCardText.noHistory(1).second
        assertEquals("已配置 1 个任务，连上备份服务器后会自动执行", detail)
    }
}
