package com.dsh.photobak.domain.path

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 远端文件名索引：必须与原「逐目标编译正则 + 全目录扫描」的判定完全等价，
 * 同时把复杂度从 O(目标数 × 目录项数) 降到接近 O(1)。
 */
class RemoteNameIndexTest {

    @Test
    fun `原名大小写不敏感命中`() {
        val index = RemoteNameIndex(listOf("IMG_0001.JPG", "a.png"))
        assertEquals("img_0001.jpg", index.exactMatch("img_0001.jpg"))
        assertEquals("img_0001.jpg", index.exactMatch("IMG_0001.jpg"))
        assertTrue(index.contains("img_0001.JPG"))
        assertNull(index.exactMatch("missing.jpg"))
        assertFalse(index.contains("missing.jpg"))
    }

    @Test
    fun `重命名副本命中且不污染原名查询`() {
        val index = RemoteNameIndex(listOf("a.jpg", "a (1).jpg", "a (2).jpg", "a (10).jpg", "b.jpg"))
        assertEquals(listOf("a (1).jpg", "a (10).jpg", "a (2).jpg"), index.renamedMatches("A.JPG"))
        assertTrue(index.contains("A.jpg"))
        assertTrue(index.renamedMatches("b.jpg").isEmpty())
        assertTrue(index.contains("b.jpg"))
        assertFalse(index.contains("c.jpg"))
    }

    @Test
    fun `名字本身带括号时多层副本仍可识别`() {
        val index = RemoteNameIndex(listOf("IMG (1) (2).jpg", "IMG (1).jpg"))
        // `IMG (1) (2).jpg` 是 `IMG (1).jpg` 被再重命名一次的结果
        assertTrue(index.contains("IMG (1).jpg"))
        // 目录里有 `IMG (1).jpg` 时，原名 `IMG.jpg` 也判为存在——它是旧正则的同款语义：
        // 重命名副本同样证明这份内容已上传过
        assertTrue(index.contains("IMG.jpg"))
        // 但 `IMG (1) (2).jpg` 只算 `IMG (1).jpg` 的副本，不会让不相干的原名命中
        assertFalse(index.contains("IMG (2).jpg"))
    }

    @Test
    fun `无空格或非纯数字后缀不算重命名副本`() {
        val index = RemoteNameIndex(listOf("img(1).jpg", "img (a).jpg", "img (1)x.jpg", "img ().jpg"))
        // 这些名字自身能精确命中
        assertTrue(index.contains("img(1).jpg"))
        // 但都不能当作 `img.jpg` 的重命名副本
        assertFalse(index.contains("img.jpg"))
        assertFalse(RemoteNameIndex(listOf("img (a).jpg")).contains("img.jpg"))
        assertFalse(RemoteNameIndex(listOf("img (1)x.jpg")).contains("img.jpg"))
        assertFalse(RemoteNameIndex(listOf("img ().jpg")).contains("img.jpg"))
    }

    @Test
    fun `stripRenameSuffix 只剥一层末尾数字后缀`() {
        assertEquals("img.jpg", RemoteNameIndex.stripRenameSuffix("img (1).jpg"))
        assertEquals("img.jpg", RemoteNameIndex.stripRenameSuffix("img (0).jpg"))
        assertEquals("img.jpg", RemoteNameIndex.stripRenameSuffix("img (123).jpg"))
        assertEquals("img", RemoteNameIndex.stripRenameSuffix("img (2)"))
        assertEquals("img (1).jpg", RemoteNameIndex.stripRenameSuffix("img (1) (2).jpg"))
        assertNull(RemoteNameIndex.stripRenameSuffix("img.jpg"))
        assertNull(RemoteNameIndex.stripRenameSuffix("img(1).jpg"))
        assertNull(RemoteNameIndex.stripRenameSuffix("img (a).jpg"))
        assertNull(RemoteNameIndex.stripRenameSuffix(" (1).jpg"))
    }

    @Test
    fun `空目录任何查询都不命中`() {
        val index = RemoteNameIndex(emptyList())
        assertFalse(index.contains("a.jpg"))
        assertFalse(index.contains("a (1).jpg"))
        assertTrue(index.renamedMatches("a.jpg").isEmpty())
    }

    /**
     * 等价性回归：3000 个目录项 × 一批目标（含原名、重命名副本、大小写变体、
     * 多层括号、非后缀场景），与旧的正则实现逐条比对结果必须一致。
     */
    @Test
    fun `与旧正则实现逐条等价`() {
        val names = ArrayList<String>()
        for (i in 0 until 1000) {
            names += "IMG_$i.jpg"
            if (i % 3 == 0) names += "IMG_$i (1).jpg"
            if (i % 7 == 0) names += "IMG_$i (2).JPG"
            if (i % 11 == 0) names += "img_$i (1) (2).jpg"
            if (i % 13 == 0) names += "IMG_$i (1)x.jpg"
            if (i % 17 == 0) names += "MOV_$i.mp4"
        }
        names += "weird(name).png"
        names += "weird(name) (1).png"
        names += "trailing (9)"
        names += "trailing (9) (1)"
        val index = RemoteNameIndex(names)
        val lowerNames = names.map { it.lowercase(Locale.US) }.toSet()

        val targets = ArrayList<String>()
        for (i in 0 until 1200) {
            targets += "IMG_$i.jpg"
            targets += "img_$i.JPG"
            targets += "IMG_$i (1).jpg"
            if (i % 5 == 0) targets += "IMG_$i (3).jpg"
            if (i % 11 == 0) targets += "IMG_$i (1) (2).jpg"
            if (i % 17 == 0) targets += "MOV_$i.mp4"
        }
        targets += listOf(
            "weird(name).png", "weird(name) (1).png", "weird(name) (2).png",
            "trailing (9)", "trailing (9) (1)", "trailing (9) (2)", "trailing",
        )
        for (t in targets) {
            assertEquals("目标 $t 的判定与旧实现不一致", oldPresent(lowerNames, t), index.contains(t))
        }
    }

    /** 旧实现的判定逻辑（原样拷贝自 RemoteVerifier.present / BackupVerify.matches）。 */
    private fun oldPresent(names: Set<String>, original: String): Boolean {
        val lower = original.lowercase(Locale.US)
        if (names.contains(lower)) return true
        val dot = lower.lastIndexOf('.')
        val stem = if (dot > 0) lower.substring(0, dot) else lower
        val ext = if (dot > 0) lower.substring(dot) else ""
        val pattern = Regex(
            "^" + Regex.escape(stem) + " \\(\\d+\\)" + Regex.escape(ext) + "$",
            RegexOption.IGNORE_CASE,
        )
        return names.any { pattern.matches(it) }
    }
}
