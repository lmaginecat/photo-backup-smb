package com.dsh.photobak.data

/**
 * 兼容别名：枚举已迁移到 [com.dsh.photobak.domain.model]。
 *
 * v1 的 `data` 包同时承担「模型定义」与「持久化实现」，v2.0 把纯领域枚举
 * 归位到 domain。这里保留同名别名，让存量代码与既有测试的 import 零改动，
 * 后续 P4 清理 Activity/Store 时会同步去掉这些别名。
 */
typealias SourceKind = com.dsh.photobak.domain.model.SourceKind

typealias Layout = com.dsh.photobak.domain.model.Layout

typealias ConflictPolicy = com.dsh.photobak.domain.model.ConflictPolicy
