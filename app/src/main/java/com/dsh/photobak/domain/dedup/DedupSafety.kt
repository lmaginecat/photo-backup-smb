package com.dsh.photobak.domain.dedup

/**
 * 跨目录去重的「安全闸」：删除远端文件不可逆，批量较大时先停下来等用户确认。
 *
 * 规则：本轮计划删除数 ≥ [MIN_COUNT] 且覆盖至少一半重复组时拦截。
 * 小批量（<20 项）照常执行，避免每次去重都要弹确认框打扰用户；
 * 首次开启去重时重复往往成百上千，正好落入拦截区，由用户在首页确认后再删。
 *
 * 纯计算，不碰 SMB，方便单测。
 */
object DedupSafety {

    /** 触发确认的最小删除数量。 */
    const val MIN_COUNT = 20

    data class Verdict(
        val blocked: Boolean,
        val count: Int,
        val groups: Int,
        val message: String,
    )

    /** 未触发安全闸时返回 null；触发时返回带说明的判定，调用方负责持久化待确认并跳过本轮删除。 */
    fun evaluate(plan: RemoteDedup.Plan): Verdict? {
        val count = plan.count
        if (count < MIN_COUNT) return null
        // 删除数至少覆盖一半重复组；常规「一组两份」场景 count == groups，必然满足，
        // 保留这个比例判断是为了将来支持「只删部分组」时仍然安全。
        if (count * 2 < plan.groups) return null
        return Verdict(
            blocked = true,
            count = count,
            groups = plan.groups,
            message = "计划删除 $count 项重复副本（${plan.groups} 组），达到安全阈值（≥$MIN_COUNT 项且覆盖半数以上重复组），已暂停执行，等待确认",
        )
    }
}
