package com.dsh.photobak.testutil

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import java.math.BigDecimal

/**
 * JSON 语义相等断言：忽略 key 顺序，数值按数值比较（3145728 与 3145728.0 视为相等），
 * 数组按顺序逐项比较。用于 golden 往返校验。
 */
object JsonAssert {

    fun assertJsonEquals(expected: JSONObject, actual: JSONObject, path: String = "$") {
        val expectedKeys = expected.keys().asSequence().toSet()
        val actualKeys = actual.keys().asSequence().toSet()
        if (expectedKeys != actualKeys) {
            fail("$path 键集合不同：仅期望有 ${expectedKeys - actualKeys}，仅实际有 ${actualKeys - expectedKeys}")
        }
        for (key in expectedKeys) {
            assertValueEquals(expected.get(key), actual.get(key), "$path.$key")
        }
    }

    fun assertJsonEquals(expected: JSONArray, actual: JSONArray, path: String = "$") {
        if (expected.length() != actual.length()) {
            fail("$path 数组长度不同：期望 ${expected.length()} 实际 ${actual.length()}")
        }
        for (i in 0 until expected.length()) {
            assertValueEquals(expected.get(i), actual.get(i), "$path[$i]")
        }
    }

    private fun assertValueEquals(expected: Any?, actual: Any?, path: String) {
        when {
            expected is JSONObject && actual is JSONObject -> assertJsonEquals(expected, actual, path)
            expected is JSONArray && actual is JSONArray -> assertJsonEquals(expected, actual, path)
            expected is Number && actual is Number -> {
                val equal = runCatching {
                    BigDecimal(expected.toString()).compareTo(BigDecimal(actual.toString())) == 0
                }.getOrDefault(false)
                if (!equal) fail("$path 数值不同：期望 <$expected> 实际 <$actual>")
            }
            expected == null && actual == null -> Unit
            expected is JSONObject || actual is JSONObject ||
                expected is JSONArray || actual is JSONArray ||
                expected is Number || actual is Number ->
                fail("$path 类型不同：期望 ${typeOf(expected)}=<$expected> 实际 ${typeOf(actual)}=<$actual>")
            else -> if (expected != actual) fail("$path 不同：期望 <$expected> 实际 <$actual>")
        }
    }

    private fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is JSONObject -> "object"
        is JSONArray -> "array"
        is Number -> "number"
        is String -> "string"
        is Boolean -> "boolean"
        else -> value.javaClass.simpleName
    }
}
