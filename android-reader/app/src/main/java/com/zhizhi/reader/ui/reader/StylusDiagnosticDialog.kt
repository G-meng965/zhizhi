package com.zhizhi.reader.ui.reader

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * Interactive native diagnostic dialog allowing the user to verify exact Android MotionEvent,
 * GenericMotionEvent (hover / stylus button press), and KeyEvent telemetry across ALL active pointers.
 */
object StylusDiagnosticDialog {

    private fun toolName(tt: Int): String = when (tt) {
        MotionEvent.TOOL_TYPE_STYLUS -> "STYLUS(触控笔✓)"
        MotionEvent.TOOL_TYPE_ERASER -> "ERASER(笔尾橡皮✓)"
        MotionEvent.TOOL_TYPE_FINGER -> "FINGER(手指✓)"
        MotionEvent.TOOL_TYPE_MOUSE -> "MOUSE(鼠标)"
        else -> "UNKNOWN($tt)"
    }

    private fun formatButtonFlags(flags: Int): String = buildList {
        if ((flags and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) add("STYLUS_PRIMARY")
        if ((flags and MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) add("STYLUS_SECONDARY")
        if ((flags and MotionEvent.BUTTON_PRIMARY) != 0) add("PRIMARY")
        if ((flags and MotionEvent.BUTTON_SECONDARY) != 0) add("SECONDARY")
        if ((flags and MotionEvent.BUTTON_TERTIARY) != 0) add("TERTIARY")
    }.joinToString(",").ifBlank { "无" }

    private fun formatMotionSummary(ev: MotionEvent): String {
        val pointers = (0 until ev.pointerCount).joinToString(" ｜ ") { idx ->
            "P#${ev.getPointerId(idx)}:${toolName(ev.getToolType(idx))}(压感=${"%.2f".format(ev.getPressure(idx))})"
        }
        val hasStylusSrc = (ev.source and InputDevice.SOURCE_STYLUS) == InputDevice.SOURCE_STYLUS
        val devName = ev.device?.name ?: "未知设备"
        return "动作：${MotionEvent.actionToString(ev.actionMasked)}（设备：$devName）\n" +
            "指针[${ev.pointerCount}]：$pointers\n" +
            "来源：0x${ev.source.toString(16)}(SOURCE_STYLUS=$hasStylusSrc) ｜ 按钮位：${formatButtonFlags(ev.buttonState)} ｜ actionButton：${formatButtonFlags(ev.actionButton)}"
    }

    fun show(context: Context, isDark: Boolean) {
        val density = context.resources.displayMetrics.density
        val padBg = Color.parseColor(if (isDark) "#272420" else "#F3EEE5")
        val lineCol = Color.parseColor(if (isDark) "#524A40" else "#CCC0AC")
        val textCol = Color.parseColor(if (isDark) "#EAE4DB" else "#27221E")
        val accentCol = Color.parseColor(if (isDark) "#8AB5D9" else "#2C5270")

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = (18 * density).toInt()
            setPadding(p, (12 * density).toInt(), p, (8 * density).toInt())
        }

        val infoView = TextView(context).apply {
            text = "请分别用「手指」「小米触控笔」「手掌+笔同时」在下方测试区划动、悬停并按侧键：\n\n等待输入信号…"
            textSize = 13f
            setTextColor(textCol)
            setLineSpacing(4f, 1.15f)
        }

        var lastTouchInfo = "尚未收到触摸 / 笔尖事件"
        var lastGenericInfo = "尚未收到悬停 / GenericMotion 按钮事件"
        var lastKeyInfo = "尚未收到侧键 / 按键事件"

        fun refreshText() {
            infoView.text =
                "【触控 / 笔尖（含多指）】\n$lastTouchInfo\n\n" +
                "【悬停 / 笔身按钮（GenericMotion）】\n$lastGenericInfo\n\n" +
                "【侧键 / 按键（KeyEvent）】\n$lastKeyInfo"
        }

        val pad = TextView(context).apply {
            text = "在此区域用笔 / 手指划动或悬停按侧键\n（原生层实时读取全部指针与按钮信号）"
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setTextColor(accentCol)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(padBg)
                setStroke((1.5f * density).toInt(), lineCol)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (144 * density).toInt()
            ).apply {
                topMargin = (12 * density).toInt()
            }
            setOnTouchListener { _, ev ->
                lastTouchInfo = formatMotionSummary(ev)
                refreshText()
                true
            }
            setOnGenericMotionListener { _, ev ->
                lastGenericInfo = formatMotionSummary(ev)
                refreshText()
                true
            }
            setOnHoverListener { _, ev ->
                lastGenericInfo = formatMotionSummary(ev)
                refreshText()
                true
            }
        }

        root.addView(infoView)
        root.addView(pad)

        val dlg = AlertDialog.Builder(context)
            .setTitle("触控笔与侧键信号检测")
            .setView(root)
            .setPositiveButton("关闭", null)
            .create()

        dlg.setOnKeyListener { _, keyCode, event ->
            val keyName = KeyEvent.keyCodeToString(keyCode)
            val devName = event.device?.name ?: "未知设备"
            val actName = if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"
            lastKeyInfo = "键值：$keyName（code=$keyCode，action=$actName，repeat=${event.repeatCount}，设备=$devName，source=0x${event.source.toString(16)}）"
            refreshText()
            if (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                return@setOnKeyListener true
            }
            false
        }
        dlg.show()
    }
}
