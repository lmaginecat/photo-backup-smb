package com.dsh.photobak.domain.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触发条件的生效范围：仅自动触发检查 Wi-Fi / 充电条件，手动执行一律忽略。
 */
class TriggerPolicyTest {

    @Test
    fun `手动执行来源全部识别为手动`() {
        listOf(
            TriggerPolicy.TRIGGER_MANUAL,        // 立即执行
            TriggerPolicy.TRIGGER_MANUAL_FULL,   // 上传全部文件
            TriggerPolicy.TRIGGER_RUN_ALL,       // 一键执行
        ).forEach { trigger ->
            assertTrue("应识别为手动：$trigger", TriggerPolicy.isManual(trigger))
            assertFalse("手动时不检查条件：$trigger", TriggerPolicy.shouldCheckConditions(TriggerPolicy.isManual(trigger)))
        }
    }

    @Test
    fun `自动触发来源仍然检查条件`() {
        listOf(
            "打开 App",
            "开启自动执行",
            "网络恢复",
            "定时检查-网络可达",
            "定时任务",
            "网络可用",
            "Wi-Fi 已连接",
            "相册有新内容",
            "延迟补跑",
            TriggerPolicy.TRIGGER_CONTINUE,
            TriggerPolicy.TRIGGER_QUEUED,
        ).forEach { trigger ->
            assertFalse("应识别为自动：$trigger", TriggerPolicy.isManual(trigger))
            assertTrue("自动时检查条件：$trigger", TriggerPolicy.shouldCheckConditions(TriggerPolicy.isManual(trigger)))
        }
    }

    @Test
    fun `条件检查开关与手动标记严格取反`() {
        assertTrue(TriggerPolicy.shouldCheckConditions(manual = false))
        assertFalse(TriggerPolicy.shouldCheckConditions(manual = true))
    }

    @Test
    fun `一键执行标签保持历史文案`() {
        assertEquals("一键执行", TriggerPolicy.TRIGGER_RUN_ALL)
    }
}
