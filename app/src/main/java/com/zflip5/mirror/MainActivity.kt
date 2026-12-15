package com.zflip5.mirror

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var report: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val refresh = Button(this).apply {
            text = "刷新设备与显示器信息"
            setOnClickListener { refreshReport() }
        }
        report = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(24, 16, 24, 24)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(12, 12, 12, 12)
            addView(refresh, LinearLayout.LayoutParams(-1, -2))
            addView(report, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refreshReport()
    }

    private fun refreshReport() {
        report.text = DisplayInventory(this).buildReport()
    }
}
