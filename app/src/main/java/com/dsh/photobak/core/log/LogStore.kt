package com.dsh.photobak.core.log

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程内日志总线：Service / 引擎 / 界面写，界面实时订阅。替代 v1 的 `util.LogBus` 全局 object。
 *
 * 只保留最近 [maxLines] 行，避免长时间运行吃内存；行为与 v1 逐条等价：
 * - 每条消息先交给 [sink]（生产环境接 `android.util.Log.i("PhotoBak", …)`，纯 JVM 单测不接）；
 * - 再以 `HH:mm:ss  message` 追加进 [lines] 并只保留最后 [maxLines] 行。
 *
 * 实例由 [com.dsh.photobak.core.AppContainer] 持有，可注入时钟、可多实例、单测互不污染。
 */
class LogStore(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sink: (String) -> Unit = {},
    private val maxLines: Int = DEFAULT_MAX_LINES,
) {
    init {
        require(maxLines > 0) { "maxLines 必须大于 0" }
    }

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(message: String) {
        sink(message)
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(clock()))
        _lines.update { current -> (current + "$stamp  $message").takeLast(maxLines) }
    }

    fun clear() {
        _lines.value = emptyList()
    }

    companion object {
        const val DEFAULT_MAX_LINES = 500
    }
}
