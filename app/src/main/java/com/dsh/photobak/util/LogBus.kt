package com.dsh.photobak.util

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程内日志总线：Service 写，Activity 实时订阅。
 * 只保留最近 500 行，避免长时间运行吃内存。
 */
object LogBus {

    private const val TAG = "PhotoBak"
    private const val MAX_LINES = 500

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(message: String) {
        Log.i(TAG, message)
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        _lines.update { current -> (current + "$stamp  $message").takeLast(MAX_LINES) }
    }

    fun clear() {
        _lines.value = emptyList()
    }
}
