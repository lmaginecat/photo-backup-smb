package com.dsh.photobak.data.storage

import org.json.JSONObject

/**
 * 整文档编解码：根 [JSONObject] ↔ 文档类型（P2 C-A 手写方案）。
 *
 * 约定：
 * - [decode] 只读根对象，不修改入参；旧字段缺失/非法时按 v1.7.1 的默认值与兜底处理
 *   （字段级兜底归 codec，不在模型里 `import org.json`）；
 * - [encode] 返回根对象，保留历史 `version` 字段（列表类=1、索引=2）；
 *   **不写 `schemaVersion`**——它由 [JsonStore] 统一写入，归 `SchemaMigrator` 管。
 *
 * 每个文档一个无状态 object，放 `data/codec/`；`org.json` 只允许出现在
 * `data/storage` 与 `data/codec`（以及测试）中。
 */
interface Codec<T> {
    /** 根对象 → 文档。旧数据兼容逻辑逐字对齐 v1.7.1。 */
    fun decode(root: JSONObject): T

    /** 文档 → 根对象（历史 `version` 原样保留；不含 `schemaVersion`）。 */
    fun encode(value: T): JSONObject
}
