package com.dsh.photobak.util

import com.dsh.photobak.data.BackupRecord
import com.dsh.photobak.data.BackupStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryFilteringTest {

    private fun record(
        status: BackupStatus = BackupStatus.SUCCESS,
        id: String = "r",
        uploaded: Int = 0,
        failed: Int = 0,
    ) = BackupRecord(
        id = id,
        profileId = "p",
        profileName = "测试任务",
        sourceLabel = "DCIM",
        targetPath = "\\\\host\\share\\dir",
        trigger = "手动",
        startedAt = 1_000L,
        status = status,
        uploaded = uploaded,
        failed = failed,
    )

    @Test
    fun allShowsEverythingIncludingSkipped() {
        val all = BackupStatus.values().map { record(it, it.name) }
        assertEquals(all, HistoryFiltering.apply(all, HistoryFilter.ALL))
    }

    @Test
    fun successOnlyKeepsRecordsWithUploadedFilesRegardlessOfStatus() {
        val successWithUpload = record(BackupStatus.SUCCESS, "s", uploaded = 3)
        val failedWithUpload = record(BackupStatus.FAILED, "f", uploaded = 1, failed = 2)
        val runningWithUpload = record(BackupStatus.RUNNING, "r", uploaded = 5)
        val successWithoutUpload = record(BackupStatus.SUCCESS, "empty")

        val result = HistoryFiltering.apply(
            listOf(successWithUpload, failedWithUpload, runningWithUpload, successWithoutUpload),
            HistoryFilter.SUCCESS,
        )
        assertEquals(
            setOf("s", "f", "r"),
            result.map { it.id }.toSet(),
        )
    }

    @Test
    fun failedOnlyKeepsRecordsWithFailedFilesRegardlessOfStatus() {
        val failedWithFailures = record(BackupStatus.FAILED, "f", failed = 2)
        val successWithFailures = record(BackupStatus.SUCCESS, "s", uploaded = 3, failed = 1)
        val failedWithoutFailures = record(BackupStatus.FAILED, "no-fail", uploaded = 1)

        val result = HistoryFiltering.apply(
            listOf(failedWithFailures, successWithFailures, failedWithoutFailures),
            HistoryFilter.FAILED,
        )
        assertEquals(setOf("f", "s"), result.map { it.id }.toSet())
    }

    @Test
    fun partialRecordMatchesBothFilters() {
        val partial = record(BackupStatus.PARTIAL, "p", uploaded = 2, failed = 1)
        assertTrue(HistoryFiltering.matches(HistoryFilter.SUCCESS, partial))
        assertTrue(HistoryFiltering.matches(HistoryFilter.FAILED, partial))
    }

    @Test
    fun recordsWithoutUploadResultOnlyAppearInAll() {
        val skipped = record(BackupStatus.SKIPPED, "skipped", uploaded = 0, failed = 0)
        val idleSuccess = record(BackupStatus.SUCCESS, "no-new", uploaded = 0, failed = 0)
        val interrupted = record(BackupStatus.FAILED, "no-files", uploaded = 0, failed = 0)

        val all = listOf(skipped, idleSuccess, interrupted)
        assertEquals(all, HistoryFiltering.apply(all, HistoryFilter.ALL))
        assertTrue(HistoryFiltering.apply(all, HistoryFilter.SUCCESS).isEmpty())
        assertTrue(HistoryFiltering.apply(all, HistoryFilter.FAILED).isEmpty())
    }

    @Test
    fun statusAndInterruptionDoNotAffectFilter() {
        // 失败状态但没有失败文件 → 不进「仅失败」；成功状态但有失败文件 → 进「仅失败」
        assertFalse(HistoryFiltering.matches(HistoryFilter.FAILED, record(BackupStatus.FAILED, failed = 0)))
        assertTrue(HistoryFiltering.matches(HistoryFilter.FAILED, record(BackupStatus.SUCCESS, failed = 1)))
        // 筛选 API 不再接受中断标记；中断只影响列表展示文案，不影响筛选口径
        assertFalse(HistoryFiltering.matches(HistoryFilter.SUCCESS, record(BackupStatus.SUCCESS, uploaded = 0)))
    }

    @Test
    fun emptyTextDiffersByFilter() {
        assertEquals("还没有备份记录", HistoryFiltering.emptyText(HistoryFilter.ALL))
        assertTrue(HistoryFiltering.emptyText(HistoryFilter.SUCCESS).contains("成功上传"))
        assertTrue(HistoryFiltering.emptyText(HistoryFilter.FAILED).contains("上传失败"))
    }
}
