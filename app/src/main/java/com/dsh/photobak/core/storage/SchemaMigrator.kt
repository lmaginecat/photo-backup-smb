package com.dsh.photobak.core.storage

import org.json.JSONObject

/** 数据结构版本或迁移链不满足约束时抛出；调用方应保留原文件并提示用户，不得静默覆盖。 */
class SchemaException(message: String) : RuntimeException(message)

/**
 * 单步升级：把 [from] 版本的对象升到 [to] 版本。只允许逐级 +1，且不得修改入参。
 */
class SchemaStep(
    val from: Int,
    val to: Int,
    val transform: (JSONObject) -> JSONObject,
) {
    init {
        require(from >= 1) { "起始版本必须 ≥ 1：$from" }
        require(to == from + 1) { "迁移必须逐级递增：$from → $to" }
    }
}

/**
 * v2 存储 schema 版本与迁移链。
 *
 * 约定：每个 JSON 根对象用 `schemaVersion` 标记版本（缺省按 1 处理，即旧文件无需改格式即可接入）。
 *
 * 行为契约：
 * - 同版本：返回入参的深拷贝，绝不修改入参；
 * - 低版本：按 [SchemaStep] 逐级升级到 [currentVersion]，结果写入 `schemaVersion`；
 * - 缺少某级迁移：抛 [SchemaException]（不猜测、不跳过）；
 * - 版本高于当前代码：抛 [SchemaException]（拒绝降级/破坏新数据）；
 * - 迁移函数抛异常：原样传播，不吞错；
 * - 幂等：对迁移结果再次 [migrate] 得到等值对象且不再触发迁移。
 */
class SchemaMigrator(
    val currentVersion: Int,
    steps: List<SchemaStep>,
) {
    private val stepsByFrom: Map<Int, SchemaStep>

    init {
        require(currentVersion >= 1) { "currentVersion 必须 ≥ 1：$currentVersion" }
        require(steps.map { it.from }.distinct().size == steps.size) { "同一 from 版本存在重复迁移步骤" }
        require(steps.all { it.to <= currentVersion }) { "迁移步骤超出了当前版本 $currentVersion" }
        stepsByFrom = steps.associateBy { it.from }
    }

    /** 读取对象的 schema 版本；缺失或非法值按 1 处理。 */
    fun versionOf(source: JSONObject): Int {
        if (!source.has(KEY)) return 1
        val raw = source.optInt(KEY, 1)
        return if (raw >= 1) raw else 1
    }

    fun migrate(source: JSONObject): JSONObject {
        val from = versionOf(source)
        if (from == currentVersion) return deepCopy(source)
        if (from > currentVersion) {
            throw SchemaException("数据结构版本 $from 高于当前支持的 $currentVersion，请升级应用后再读取")
        }
        var current = deepCopy(source)
        var version = from
        while (version < currentVersion) {
            val step = stepsByFrom[version]
                ?: throw SchemaException("缺少 $version → ${version + 1} 的迁移步骤，无法从 v$from 升级到 v$currentVersion")
            current = step.transform(deepCopy(current))
            version = step.to
        }
        current.put(KEY, currentVersion)
        return current
    }

    private fun deepCopy(source: JSONObject): JSONObject = JSONObject(source.toString())

    companion object {
        const val KEY = "schemaVersion"
    }
}
