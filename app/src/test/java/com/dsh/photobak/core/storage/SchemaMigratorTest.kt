package com.dsh.photobak.core.storage

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SchemaMigratorTest {

    private fun step(from: Int, tag: String) = SchemaStep(from, from + 1) { obj ->
        obj.put(tag, true)
        obj
    }

    @Test
    fun `同版本返回副本 不修改入参`() {
        val source = JSONObject("""{"schemaVersion":3,"a":{"b":1}}""")
        val migrator = SchemaMigrator(3, emptyList())
        val out = migrator.migrate(source)

        assertEquals(3, out.optInt("schemaVersion"))
        assertEquals(1, out.getJSONObject("a").getInt("b"))

        out.put("extra", true)
        out.getJSONObject("a").put("b", 99)
        assertFalse(source.has("extra"))
        assertEquals(1, source.getJSONObject("a").getInt("b"))
    }

    @Test
    fun `缺少schemaVersion按1处理 并逐级升到当前版本`() {
        val source = JSONObject("""{"name":"相册备份"}""")
        val migrator = SchemaMigrator(3, listOf(step(1, "upgraded2"), step(2, "upgraded3")))
        val out = migrator.migrate(source)

        assertEquals(3, out.optInt("schemaVersion"))
        assertEquals("相册备份", out.getString("name"))
        assertTrue(out.getBoolean("upgraded2"))
        assertTrue(out.getBoolean("upgraded3"))
        // 入参不被修改
        assertFalse(source.has("schemaVersion"))
        assertFalse(source.has("upgraded2"))
    }

    @Test
    fun `缺少中间迁移步骤时抛出 SchemaException`() {
        val source = JSONObject("""{"schemaVersion":1}""")
        val migrator = SchemaMigrator(3, listOf(step(1, "upgraded2")))
        val error = assertThrows(SchemaException::class.java) { migrator.migrate(source) }
        assertTrue(error.message!!.contains("2 → 3"))
        assertTrue(error.message!!.contains("v1"))
    }

    @Test
    fun `版本高于当前支持时拒绝读取`() {
        val source = JSONObject("""{"schemaVersion":5}""")
        val migrator = SchemaMigrator(3, emptyList())
        val error = assertThrows(SchemaException::class.java) { migrator.migrate(source) }
        assertTrue(error.message!!.contains("5"))
    }

    @Test
    fun `缺失或非法版本号按1处理`() {
        val migrator = SchemaMigrator(2, listOf(step(1, "upgraded2")))

        val missing = migrator.migrate(JSONObject("{}"))
        assertEquals(2, missing.optInt("schemaVersion"))
        assertTrue(missing.getBoolean("upgraded2"))

        val zero = migrator.migrate(JSONObject("""{"schemaVersion":0}"""))
        assertEquals(2, zero.optInt("schemaVersion"))
        assertTrue(zero.getBoolean("upgraded2"))

        val nonsense = migrator.migrate(JSONObject("""{"schemaVersion":"abc"}"""))
        assertEquals(2, nonsense.optInt("schemaVersion"))
        assertTrue(nonsense.getBoolean("upgraded2"))
    }

    @Test
    fun `对迁移结果再次迁移幂等 不再触发步骤`() {
        val calls = AtomicInteger(0)
        val migrator = SchemaMigrator(
            2,
            listOf(SchemaStep(1, 2) { obj -> calls.incrementAndGet(); obj.put("done", true); obj }),
        )
        val first = migrator.migrate(JSONObject("""{"x":1}"""))
        val second = migrator.migrate(first)

        assertEquals(1, calls.get())
        assertEquals(first.toString(), second.toString())
    }

    @Test
    fun `迁移函数抛出的异常原样传播`() {
        val migrator = SchemaMigrator(
            2,
            listOf(SchemaStep(1, 2) { throw IllegalStateException("boom") }),
        )
        val error = assertThrows(IllegalStateException::class.java) {
            migrator.migrate(JSONObject("""{"schemaVersion":1}"""))
        }
        assertEquals("boom", error.message)
    }

    @Test
    fun `构造校验 非逐级递增与重复 from 被拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            SchemaStep(1, 3) { it }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SchemaMigrator(3, listOf(step(1, "a"), step(1, "b")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SchemaMigrator(2, listOf(step(2, "beyond")))
        }
    }
}
