package com.zflip5.mirror

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class TaskProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val info = TextView(this).apply {
            text = "ZFlip5 Mirror 独立任务测试窗口\n\n这是专门用于跨屏任务迁移的测试 Activity，不包含用户数据，也不会操作其他应用。\n\n当前 Activity Display ID：${display?.displayId ?: -1}\nTask ID：${taskId}"
            textSize = 18f
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 36, 28, 28)
            addView(info)
            addView(Button(this@TaskProbeActivity).apply {
                text = "刷新当前窗口信息"
                setOnClickListener {
                    info.text = "ZFlip5 Mirror 独立任务测试窗口\n\n当前 Activity Display ID：${display?.displayId ?: -1}\nTask ID：${taskId}\n窗口仍在运行。"
                }
            })
            addView(Button(this@TaskProbeActivity).apply {
                text = "关闭独立测试任务"
                setOnClickListener { finishAndRemoveTask() }
            })
        }
        setContentView(root)
    }
}
