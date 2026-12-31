package com.dsh.photobak.ui.profile

import android.content.DialogInterface
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import com.dsh.photobak.appContainer
import com.dsh.photobak.domain.schedule.ScheduleWindow

/**
 * 「定时窗口」编辑弹窗：从 ProfileActivity 抽出的协作类。
 * 星期多选 + 开始时间 + 窗口时长，校验通过后写回 [ProfileViewModel] 并回调刷新。
 */
class ScheduleDialog(
    private val activity: ComponentActivity,
    private val vm: ProfileViewModel,
    private val host: ProfileHost,
) {

    private val logs get() = activity.appContainer.logs

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    fun editSchedule() {
        val checked = ScheduleWindow.parseDays(vm.scheduleDays).ifEmpty { ScheduleWindow.ALL_DAYS }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val boxes = ArrayList<CheckBox>()
        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        for (day in 1..7) {
            val cb = CheckBox(activity).apply {
                text = ScheduleWindow.dayLabel(day)
                isChecked = day in checked
                textSize = 13f
            }
            boxes += cb
            (if (day <= 4) row1 else row2).addView(cb)
        }
        box.addView(row1)
        box.addView(row2)
        val etStart = EditText(activity).apply {
            hint = "开始时间（HH:mm，如 02:00）"
            setText(ScheduleWindow.formatTime(vm.scheduleStartMinute))
            textSize = 14f
        }
        val etHours = EditText(activity).apply {
            hint = "窗口时长（1–6 小时）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(vm.scheduleWindowHours.toString())
            textSize = 14f
        }
        box.addView(etStart)
        box.addView(etHours)

        val dialog: AlertDialog = AlertDialog.Builder(activity)
            .setTitle("定时窗口")
            .setView(box)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val days = boxes.mapIndexedNotNull { index, cb -> if (cb.isChecked) index + 1 else null }.toSet()
                if (days.isEmpty()) {
                    host.toast("至少选择一天")
                    return@setOnClickListener
                }
                val start = ScheduleWindow.parseTime(etStart.text?.toString().orEmpty())
                if (start == null) {
                    host.toast("开始时间格式应为 HH:mm，如 02:00")
                    return@setOnClickListener
                }
                val hours = etHours.text?.toString()?.trim()?.toIntOrNull()
                if (hours == null || hours !in ScheduleWindow.MIN_HOURS..ScheduleWindow.MAX_HOURS) {
                    host.toast("窗口时长需为 ${ScheduleWindow.MIN_HOURS}–${ScheduleWindow.MAX_HOURS} 小时")
                    return@setOnClickListener
                }
                vm.scheduleDays = ScheduleWindow.formatDays(days)
                vm.scheduleStartMinute = start
                vm.scheduleWindowHours = hours
                host.onScheduleApplied()
                logs.log("定时窗口已设置：${ScheduleWindow.describe(days, start, hours)}")
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
