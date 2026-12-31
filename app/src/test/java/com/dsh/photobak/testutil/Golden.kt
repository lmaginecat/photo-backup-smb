package com.dsh.photobak.testutil

import org.json.JSONObject
import java.io.File

/**
 * 读取 `app/src/test/resources/golden/v1.7.1/` 下的真机脱敏样本。
 * 优先走 classpath（AGP 会把 test resources 放进单测类路径），
 * 取不到时回退到相对模块目录的磁盘路径。
 */
object Golden {

    fun text(name: String): String {
        val path = "golden/v1.7.1/$name"
        Golden::class.java.classLoader?.getResourceAsStream(path)?.let { stream ->
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val candidates = listOf(
            File("src/test/resources/$path"),
            File("app/src/test/resources/$path"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("golden 样本不存在：$path（工作目录 ${File(".").absolutePath}）")
        return file.readText(Charsets.UTF_8)
    }

    fun json(name: String): JSONObject = JSONObject(text(name))
}
