package com.dsh.photobak.domain.model

/**
 * 备份源的两条入口，对应两种完全不同的取数方式：
 *
 * - [ALBUM]：走 MediaStore 的相册（bucket），用户点一下就能选，不用进系统文件选择器；
 * - [FOLDER]：走 SAF 目录树，适合相册之外的自建目录（下载、微信、NAS 同步目录等）。
 *
 * 之所以两条都保留：相册模式下用户心智最省，但社交软件下载目录不一定被
 * 登记成相册；目录模式能覆盖任意位置，代价是要过一次系统选择器。
 */
enum class SourceKind(val label: String) {
    ALBUM("相册"),
    FOLDER("目录");

    companion object {
        fun fromName(value: String): SourceKind? = values().firstOrNull { it.name == value }
    }
}

/**
 * 远程目录的组织方式。默认平铺，其余按拍摄时间（不是上传时间）分层，
 * 换机重装后时间线不会被打乱。
 */
enum class Layout(val label: String, val shortLabel: String) {
    FLAT("保存到根目录（默认）", "根目录"),
    YEAR("按年保存", "按年"),
    YEAR_MONTH("按年/月保存", "按年/月"),
    YEAR_MONTH_DAY("按年/月/日保存", "按年/月/日");

    companion object {
        fun fromName(value: String): Layout? = values().firstOrNull { it.name == value }
    }
}

/**
 * 目标目录里已存在同名文件时的处理方式。
 *
 * 索引只能记住"这台机器传过什么"，管不到换机、重装、手动拷贝进来的同名文件，
 * 所以远端仍需要一条兜底规则。[SKIP] 是最省流量的默认值。
 */
enum class ConflictPolicy(val label: String) {
    SKIP("跳过"),
    OVERWRITE("覆盖"),
    RENAME("重命名");

    companion object {
        fun fromName(value: String): ConflictPolicy? = values().firstOrNull { it.name == value }
    }
}
