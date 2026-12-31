package com.dsh.photobak.ui.main

import android.content.Context
import com.dsh.photobak.App
import java.io.File

/**
 * 上一次进程崩溃的堆栈展示。
 *
 * 崩溃时 App 会把堆栈写入 crash.log；这里读出来打到首页日志区，
 * 方便直接截图定位，而不是只能靠 adb logcat。
 */
object CrashLog {

    fun showLastIfAny(activity: Context, log: (String) -> Unit, toast: (String) -> Unit) {
        val file = File(activity.filesDir, App.CRASH_FILE)
        if (!file.exists()) return

        val text = runCatching { file.readText() }.getOrNull().orEmpty()
        if (text.isBlank()) {
            runCatching { file.delete() }
            return
        }

        log("==== 检测到上次崩溃记录，以下为最后 60 行 ====")
        text.lines().filter { it.isNotBlank() }.takeLast(60).forEach(log)
        log("==== 崩溃记录结束 ====")
        toast("已载入上次崩溃日志，见下方")

        // 只展示一次，避免每次启动都刷屏；原文件改名留档
        runCatching { file.renameTo(File(activity.filesDir, "crash-last.log")) }
    }
}
