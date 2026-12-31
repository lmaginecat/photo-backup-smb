package com.dsh.photobak.domain.path

import com.dsh.photobak.domain.model.Layout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 远端目录与文件名的计算规则。
 *
 * 这些值直接决定文件落在 NAS 的哪个位置、叫什么名字，算错一次就是
 * 几百个文件散在错误目录里，所以用固定时区做断言，避免跟随机器时区漂。
 */
class RemotePathTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val sample = ZonedDateTime.of(2021, 6, 27, 12, 30, 0, 0, zone)
        .toInstant().toEpochMilli()

    @Test
    fun `平铺不产生子目录`() {
        assertEquals("", RemotePath.subDir(Layout.FLAT, sample, zone))
    }

    @Test
    fun `按年保存`() {
        assertEquals("2021", RemotePath.subDir(Layout.YEAR, sample, zone))
    }

    @Test
    fun `按年月保存`() {
        assertEquals("2021/06", RemotePath.subDir(Layout.YEAR_MONTH, sample, zone))
    }

    @Test
    fun `按年月日保存补零`() {
        assertEquals("2021/06/27", RemotePath.subDir(Layout.YEAR_MONTH_DAY, sample, zone))
    }

    @Test
    fun `跨年边界按拍摄时间而不是当前时间`() {
        val newYearEve = ZonedDateTime.of(2019, 12, 31, 23, 59, 0, 0, zone)
            .toInstant().toEpochMilli()
        assertEquals("2019/12/31", RemotePath.subDir(Layout.YEAR_MONTH_DAY, newYearEve, zone))
    }

    @Test
    fun `时间缺失时退化为当前时间也不崩`() {
        val dir = RemotePath.subDir(Layout.YEAR, 0L, zone)
        assertTrue(dir.matches(Regex("\\d{4}")))
    }

    @Test
    fun `路径拼接去掉多余斜杠与空段`() {
        assertEquals("库/图片/phone", RemotePath.join("/库/", "", "图片/", "/phone/"))
        assertEquals("", RemotePath.join("", "/", "  "))
        assertEquals("a/2021/06", RemotePath.join("a", "2021/06"))
    }

    @Test
    fun `文件名清洗保留原名去掉非法字符`() {
        assertEquals("IMG_0001.jpg", RemotePath.sanitize("IMG_0001.jpg"))
        assertEquals("a_b_c.jpg", RemotePath.sanitize("a:b*c.jpg"))
        assertEquals("report_.pdf", RemotePath.sanitize("report?.pdf"))
        // Windows/SMB 不接受结尾的点和空格
        assertEquals("photo", RemotePath.sanitize("photo...  "))
        assertEquals("unnamed", RemotePath.sanitize("   "))
    }

    @Test
    fun `超长文件名截断并保留扩展名`() {
        val long = "x".repeat(300) + ".jpg"
        val safe = RemotePath.sanitize(long)
        assertEquals(180, safe.length)
        assertTrue(safe.endsWith(".jpg"))
    }

    @Test
    fun `重命名后缀插在扩展名之前`() {
        assertEquals("IMG_0001 (1).jpg", RemotePath.withSuffix("IMG_0001.jpg", 1))
        assertEquals("IMG_0001 (12).jpg", RemotePath.withSuffix("IMG_0001.jpg", 12))
        assertEquals("noext (3)", RemotePath.withSuffix("noext", 3))
        // 隐藏文件（以点开头）按无扩展名处理，避免变成 " (1).nomedia"
        assertEquals(".nomedia (1)", RemotePath.withSuffix(".nomedia", 1))
    }

    @Test
    fun `默认落点路径按目标目录加保存结构拼接`() {
        val local = ZonedDateTime.of(2021, 6, 27, 12, 0, 0, 0, ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        assertEquals(
            "备份/Camera/IMG_0001.jpg",
            RemotePath.destination("/备份/Camera/", Layout.FLAT, local, "IMG_0001.jpg"),
        )
        assertEquals(
            "备份/Camera/2021/06/IMG_0001.jpg",
            RemotePath.destination("备份/Camera", Layout.YEAR_MONTH, local, "IMG_0001.jpg"),
        )
        // 与上传一致：非法字符会被清洗
        assertEquals(
            "a/x_y.jpg",
            RemotePath.destination("a", Layout.FLAT, local, "x:y.jpg"),
        )
    }
}
